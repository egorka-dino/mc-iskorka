package dev.iskorka.shared.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Думает над одной просьбой: Responses API, инструменты, большие дела — мастеру. Работает в своём потоке, игровой не ждёт. */
public final class Thinker {
	/** Выполняет инструмент в мире. Ошибку возвращает текстом, модель должна её увидеть: «ОТКАЗ: » — нет права, «НЕ ВЫШЛО: » — остальное. */
	public interface Hands {
		String use(String tool, JsonObject args) throws InterruptedException;
	}

	/**
	 * Просьба. context — что вокруг игрока в тот миг, когда он договорил; recent — его прошлые просьбы; open — о чём
	 * он ещё не ответил; memory — включена ли долгая память; gone — игрок вышел, продолжать незачем; building — сказать, что началась стройка.
	 */
	public record Ask(UUID player, Role role, boolean operator, String text, String context, String recent, String open, boolean memory, Hands hands, BooleanSupplier gone, java.util.function.Consumer<Boolean> building) {}

	private static final int MAX_STEPS = 25, MAX_SECONDS = 240;
	private static final int FAST_OUT = 4_000, MASTER_OUT = 12_000, LEAST_OUT = 600;

	private final Api api;
	private final Ledger ledger;
	private final Prices prices;
	private final String fast, master, version;
	private final int maxBlocks;

	public Thinker(Api api, Ledger ledger, Prices prices, String fast, String master, String version, int maxBlocks) {
		this.api = api;
		this.ledger = ledger;
		this.prices = prices;
		this.fast = fast;
		this.master = master;
		this.version = version;
		this.maxBlocks = maxBlocks;
	}

	private static final class Budget {
		int steps;
		final Outcome.Deeds deeds = new Outcome.Deeds();
		final long deadline = System.nanoTime() + MAX_SECONDS * 1_000_000_000L;

		long secondsLeft() {
			return (deadline - System.nanoTime()) / 1_000_000_000L;
		}
	}

	/** @throws ApiError если OpenAI отказала; Ledger.Empty — если кончились деньги; CancellationException — если игрок вышел. Всё это — только пока в мире ничего не сделано. */
	public Outcome ask(Ask a) throws InterruptedException {
		String text = "[Обстановка]\n" + a.context + (a.recent.isEmpty() ? "" : "\n\n[Недавние просьбы этого игрока и итоги, уже выполнены]\n" + a.recent) + (a.open.isEmpty() ? "" : "\n\n[Вопрос без ответа]\n" + a.open) + "\n\n[Просьба игрока]\n" + a.text;
		Budget budget = new Budget();
		try {
			return budget.deeds.outcome(loop(a, false, Brain.fast(a.role, a.memory), text, budget));
		} catch (ApiError | Ledger.Empty e) {
			// Дело сделано, а сказать об этом модель не успела: говорить «не получилось» было бы неправдой.
			Outcome done = budget.deeds.outcome("");
			if (done.done().isEmpty() && done.kind() != Outcome.Kind.PARTLY && done.kind() != Outcome.Kind.QUESTION) throw e;
			return done;
		}
	}

	private String loop(Ask a, boolean big, String instructions, String text, Budget budget) throws InterruptedException {
		JsonArray tools = Brain.tools(big, a.role, a.operator, maxBlocks, a.memory), input = new JsonArray();
		input.add(message(text));
		while (true) {
			if (a.gone.getAsBoolean()) throw new CancellationException("игрок вышел");
			if (budget.secondsLeft() < 5) {
				budget.deeds.cut();
				return "Слишком долгое дело, я остановилась.";
			}
			JsonObject reply = call(a, big, instructions, tools, input, budget);
			JsonArray calls = new JsonArray();
			StringBuilder said = new StringBuilder();
			for (JsonElement e : reply.getAsJsonArray("output")) {
				JsonObject item = e.getAsJsonObject();
				// Всё сказанное и обдуманное возвращается модели как есть и в том же порядке: так велит docs/guides/reasoning.
				input.add(item);
				switch (item.get("type").getAsString()) {
					case "function_call" -> calls.add(item);
					case "message" -> {
						if (item.has("phase") && !item.get("phase").isJsonNull() && item.get("phase").getAsString().equals("commentary")) continue;
						for (JsonElement c : item.getAsJsonArray("content")) if (c.getAsJsonObject().get("type").getAsString().equals("output_text")) said.append(c.getAsJsonObject().get("text").getAsString());
					}
					default -> { }
				}
			}
			String status = reply.get("status").getAsString();
			if (status.equals("incomplete")) {
				budget.deeds.cut();
				return said.isEmpty() ? "Дело вышло слишком длинным, я не закончила. Попроси поменьше." : said.toString().strip();
			}
			if (!status.equals("completed")) throw reply.get("error") instanceof JsonObject error ? ApiError.of(api.key, error) : new ApiError(ApiError.Kind.DOWN, "ответ " + status, false, -1, false);
			if (calls.isEmpty()) return said.toString().strip();
			for (JsonElement c : calls) input.add(answer(c.getAsJsonObject(), use(a, big, c.getAsJsonObject(), budget)));
		}
	}

	private String use(Ask a, boolean big, JsonObject call, Budget budget) throws InterruptedException {
		String name = call.get("name").getAsString();
		if (++budget.steps > MAX_STEPS || budget.secondsLeft() < 5) {
			budget.deeds.cut();
			return "НЕ ВЫШЛО: предел шагов на одну просьбу исчерпан. Больше не вызывай инструменты, скажи, что успела.";
		}
		if (a.gone.getAsBoolean()) throw new CancellationException("игрок вышел");
		JsonObject args;
		try {
			args = JsonParser.parseString(call.get("arguments").getAsString()).getAsJsonObject();
		} catch (RuntimeException e) {
			budget.deeds.failed(name, new JsonObject());
			return "НЕ ВЫШЛО: параметры — не JSON";
		}
		if (!name.equals("big_task")) {
			if (name.equals("build")) a.building.accept(true);
			try {
				String answer = a.hands.use(name, args);
				budget.deeds.add(name, args, answer);
				return answer;
			} finally {
				if (name.equals("build")) a.building.accept(false);
			}
		}
		boolean build = args.has("kind") && args.get("kind").getAsString().equals("build");
		if (big || !a.role.may(build ? "build" : "rule_write")) {
			String no = "ОТКАЗ: у этого игрока нет на это права";
			budget.deeds.add(name, args, no);
			return no;
		}
		a.building.accept(true);
		try {
			JsonObject around = new JsonObject();
			around.addProperty("radius", build ? 10 : 4);
			String task = args.has("task") ? args.get("task").getAsString() : a.text;
			int before = budget.deeds.size();
			String said = loop(a, true, Brain.master(build, version), "[Обстановка]\n" + a.hands.use("look_around", around) + "\n\n[Просьба игрока]\n" + task, budget);
			if (budget.deeds.size() == before) budget.deeds.failed(name, args);
			Outcome o = budget.deeds.outcome(before, said);
			return switch (o.kind()) {
				case DONE -> "Готово: ";
				case PARTLY -> "Сделано частично: ";
				default -> "НЕ ВЫШЛО: ";
			} + String.join("; ", o.done()) + (o.done().isEmpty() ? "" : ". ") + o.text();
		} finally {
			a.building.accept(false);
		}
	}

	private JsonObject call(Ask a, boolean big, String instructions, JsonArray tools, JsonArray input, Budget budget) throws InterruptedException {
		JsonObject body = new JsonObject(), reasoning = new JsonObject();
		reasoning.addProperty("effort", "low");
		body.addProperty("model", big ? master : fast);
		body.addProperty("instructions", instructions);
		body.add("tools", tools);
		body.add("input", input);
		body.add("reasoning", reasoning);
		body.addProperty("store", false);
		body.add("include", JsonParser.parseString("[\"reasoning.encrypted_content\"]"));
		body.addProperty("safety_identifier", api.anonymous(a.player));
		// Денег осталось мало — разрешаем ответ короче, но предел не превышаем.
		Prices.Text price = big ? prices.master() : prices.fast();
		long in = Prices.tokens(body.toString());
		double left = ledger.left(a.player) - 1e-6;
		long out = (long) Math.min(big ? MASTER_OUT : FAST_OUT, price.out() == 0 ? Long.MAX_VALUE : (left - price.most(in, 0)) * 1e6 / price.out());
		double most = price.most(in, Math.max(out, LEAST_OUT));
		Ledger.Hold hold = ledger.hold(a.player, most);
		body.addProperty("max_output_tokens", Math.max(out, LEAST_OUT));
		try {
			JsonObject reply = api.respond(body, Duration.ofSeconds(Math.min(150, Math.max(5, budget.secondsLeft()))));
			if (reply.get("usage") instanceof JsonObject usage) {
				hold.settle(price.cost(usage));
				UsageLog.note(big ? master : fast, usage);
			} else hold.keep();
			return reply;
		} catch (ApiError e) {
			if (e.unsure) hold.keep();
			else hold.settle(0);
			throw e;
		} catch (InterruptedException | RuntimeException e) {
			hold.keep();
			throw e;
		}
	}

	private static JsonObject message(String text) {
		JsonObject m = new JsonObject();
		m.addProperty("role", "user");
		m.addProperty("content", text);
		return m;
	}

	private static JsonObject answer(JsonObject call, String text) {
		JsonObject o = new JsonObject();
		o.addProperty("type", "function_call_output");
		o.add("call_id", call.get("call_id"));
		o.addProperty("output", text);
		return o;
	}
}
