package dev.iskorka.shared.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.iskorka.IskorkaCore;
import dev.iskorka.shared.ai.Api;
import dev.iskorka.shared.ai.ApiError;
import dev.iskorka.shared.ai.ApiKey;
import dev.iskorka.shared.ai.Brain;
import dev.iskorka.shared.ai.Ledger;
import dev.iskorka.shared.ai.Outcome;
import dev.iskorka.shared.ai.Prices;
import dev.iskorka.shared.ai.Realtime;
import dev.iskorka.shared.ai.UsageLog;
import dev.iskorka.shared.audio.Adpcm;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;

/**
 * Разговор одного игрока с Realtime API. Соединение открывается, когда он зажал клавишу, и закрывается вскоре после ответа; прошлое
 * передаётся следующему соединению текстом. Все методы — в потоке Hub.
 */
public final class VoiceLine {
	/** Что нужно от того, кто ведёт разговор. */
	public interface Host {
		void heard(String text);

		/** Искорка начала фразу: сюда пойдёт её звук. */
		Voice voice();

		void said(String text);

		/** Модель передала просьбу. Итог вернуть через {@link VoiceLine#tell}. callId — null, если передать она забыла и просьбу отдаёт мод. */
		void task(String callId, String request);

		void state();

		void failed(RuntimeException why);

		void closed();

		/** Всё, что прислал OpenAI: для платной проверки. */
		default void raw(JsonObject event) {}
	}

	/** Одна фраза Искорки. */
	public interface Voice {
		void sound(short[] pcm);

		void complete();

		/** Перебили: замолчать и сказать, сколько мс успело прозвучать. */
		int hush();

		boolean over();
	}

	public record Setup(String model, String transcriber, String voice, String instructions, int silenceSeconds) {}

	/** Короче этого — не речь, а случайное нажатие. */
	static final int LEAST_MILLIS = 250;
	private static final int MOST_OUT = 900;
	/** Столько стоит самый скромный голосовой ответ с запасом: меньше — не начинаем. */
	public static final double LEAST_USD = 0.03;
	private static final long STUCK_NANOS = 30_000_000_000L;
	/** Столько ждём распознанных слов, чтобы передать просьбу самим. */
	private static final long WORDS_NANOS = 10_000_000_000L;
	/** Обещание или слова о сделанном в начале короткой фразы. */
	private static final Pattern PROMISE = Pattern.compile("^[^а-яё]*(?:(?:хорошо|ладно|конечно|ага|да|ок|окей|так|ой|я)[^а-яё]+)*(?:сейчас|уже|секунд|минут|момент|погоди|подожди|дай|берусь|бегу|лечу|ищу|поищу|готово|сделан|сдела|запомн|вспомн|не помню"
		+ "|постро|забуд|забыл|убер|убра|отмен|посмотр|провер|попрошу|узна)");
	private static final int PROMISE_WORDS = 9;

	private final Api api;
	private final Ledger ledger;
	private final Prices prices;
	private final UUID player;
	private final Setup setup;
	private final Host host;
	private final Executor hub;
	private final ApiKey key;

	private Realtime socket;
	private boolean over;
	private final List<JsonObject> early = new ArrayList<>();
	private boolean talking;
	/** Пока игрок говорил, поспел итог дела: ответим на всё сразу, когда он договорит. */
	private boolean owed;
	private int samples;
	/** От response.create до response.done. */
	private boolean responding, cancelled;
	private String responseId, itemId;
	private long textTokens, audioTokens;
	private Ledger.Hold answerHold;
	private final Deque<Ledger.Hold> heardHolds = new ArrayDeque<>();
	private final Deque<Runnable> next = new ArrayDeque<>();
	/** Реплики игрока по порядку: сколько отправлено и сколько распознано. */
	private int turns, heard;
	/** На какую реплику идёт ответ; 0 — это пересказ итога. fresh — на последнюю ещё не отвечали. */
	private int answering;
	private boolean fresh;
	private String spoken = "";
	/** Реплика, просьбу из которой модель пообещала исполнить, но не передала; 0 — такой нет. */
	private int dropped;
	private long droppedAt;
	private String heardText = "";
	private Voice voice;
	private String cancelEvent;
	private long touched = System.nanoTime();
	private long respondedAt;

	public VoiceLine(Api api, ApiKey key, Ledger ledger, Prices prices, UUID player, Setup setup, List<String[]> history, Host host, Executor hub) {
		this.api = api;
		this.key = key;
		this.ledger = ledger;
		this.prices = prices;
		this.player = player;
		this.setup = setup;
		this.host = host;
		this.hub = hub;
		send(session());
		for (String[] h : history) send(item(h[0], h[1]));
		api.talk(setup.model, player, m -> hub.execute(() -> event(m)), e -> hub.execute(() -> broken(e))).whenComplete((r, e) -> hub.execute(() -> {
			if (e != null) {
				broken(e.getCause() instanceof ApiError a ? a : e instanceof ApiError a ? a : ApiError.broken(key, e, false));
				return;
			}
			socket = r;
			if (over) r.close();
			else early.forEach(r::send);
			early.clear();
		}));
	}

	// ---------- что отправляем

	private static JsonObject event(String type) {
		JsonObject o = new JsonObject();
		o.addProperty("type", type);
		return o;
	}

	private void send(JsonObject m) {
		if (over) return;
		if (socket == null) early.add(m);
		else socket.send(m);
	}

	private JsonObject session() {
		JsonObject s = JsonParser.parseString("""
			{"type":"realtime","output_modalities":["audio"],"tool_choice":"auto",
			 "audio":{"input":{"format":{"type":"audio/pcm","rate":24000},"turn_detection":null,"noise_reduction":{"type":"near_field"},"transcription":{"languages":["ru"]}},
			          "output":{"format":{"type":"audio/pcm","rate":24000}}}}""").getAsJsonObject();
		s.addProperty("instructions", setup.instructions);
		s.addProperty("max_output_tokens", MOST_OUT);
		s.add("tools", Brain.voiceTools());
		s.getAsJsonObject("audio").getAsJsonObject("input").getAsJsonObject("transcription").addProperty("model", setup.transcriber);
		s.getAsJsonObject("audio").getAsJsonObject("output").addProperty("voice", setup.voice);
		textTokens += Prices.tokens(s.toString());
		JsonObject o = event("session.update");
		o.add("session", s);
		return o;
	}

	private JsonObject item(String role, String text) {
		JsonObject c = event(role.equals("assistant") ? "output_text" : "input_text"), item = event("message"), o = event("conversation.item.create");
		c.addProperty("text", text);
		item.addProperty("role", role);
		JsonArray content = new JsonArray();
		content.add(c);
		item.add("content", content);
		o.add("item", item);
		textTokens += Prices.tokens(text);
		return o;
	}

	// ---------- игрок

	/** Зажал клавишу: Искорка замолкает и слушает. */
	public void press() {
		touched = System.nanoTime();
		talking = true;
		samples = 0;
		// Игрок уже говорит другое.
		dropped = 0;
		if (voice != null && !voice.over()) {
			int heard = voice.hush();
			if (responding) cancel();
			if (itemId != null) {
				// Модель должна знать, что игрок услышал не всё.
				JsonObject o = event("conversation.item.truncate");
				o.addProperty("item_id", itemId);
				o.addProperty("content_index", 0);
				o.addProperty("audio_end_ms", heard);
				if (responding) next.addFirst(() -> send(o));
				else send(o);
			}
			voice = null;
		} else if (responding && voice == null) cancel();
	}

	private void cancel() {
		if (cancelled) return;
		cancelled = true;
		JsonObject o = event("response.cancel");
		o.addProperty("event_id", cancelEvent = "cancel_" + System.nanoTime());
		send(o);
	}

	public void sound(short[] pcm) {
		if (!talking) return;
		touched = System.nanoTime();
		samples += pcm.length;
		JsonObject o = event("input_audio_buffer.append");
		o.addProperty("audio", Base64.getEncoder().encodeToString(Adpcm.bytes(pcm)));
		send(o);
	}

	/** Клавиша зажата, а звука нет: клиент завис или хитрит. */
	boolean silent() {
		return talking && System.nanoTime() - touched > 2_000_000_000L;
	}

	int millis() {
		return samples / (Adpcm.RATE / 1000);
	}

	/** @return false, если отправлять нечего: коротко нажал или передумал. */
	public boolean release(boolean good) {
		if (!talking) return false;
		talking = false;
		touched = System.nanoTime();
		if (!good || millis() < LEAST_MILLIS) {
			if (samples > 0) send(event("input_audio_buffer.clear"));
			if (owed) respond();
			return false;
		}
		double seconds = samples / (double) Adpcm.RATE;
		audioTokens += (long) Math.ceil(seconds * 10) + 5;
		// Распознавание оплачивается отдельно и начинается сразу после commit.
		heardHolds.add(ledger.hold(player, seconds / 60 * prices.transcribeMinute() + 0.0001));
		send(event("input_audio_buffer.commit"));
		turns++;
		fresh = true;
		respond();
		return true;
	}

	private void respond() {
		if (over) return;
		if (talking) {
			owed = true;
			return;
		}
		if (responding) {
			next.add(this::respond);
			return;
		}
		owed = false;
		answerHold = ledger.hold(player, (textTokens * prices.textIn() + audioTokens * prices.audioIn() + MOST_OUT * Math.max(prices.audioOut(), prices.textOut())) / 1e6);
		responding = true;
		cancelled = false;
		answering = fresh ? turns : 0;
		fresh = false;
		spoken = "";
		respondedAt = touched = System.nanoTime();
		send(event("response.create"));
		host.state();
	}

	/** Перед итогом просьбы из прошлого соединения: там вызова, на который отвечать, уже нет. */
	static final String AGAIN = "Раньше игрок просил: «%s». Второй раз это не начинай, а скажи ему:\n";

	/** Итог просьбы: пересказать голосом. callId — null, если просьба была в прошлом соединении. */
	public void tell(String callId, String request, Outcome result) {
		String text = result.forVoice();
		touched = System.nanoTime();
		if (callId == null) send(item("system", AGAIN.formatted(request) + text));
		else {
			JsonObject item = event("function_call_output"), o = event("conversation.item.create");
			item.addProperty("call_id", callId);
			item.addProperty("output", text);
			o.add("item", item);
			textTokens += Prices.tokens(text);
			if (responding) next.add(() -> send(o));
			else send(o);
		}
		respond();
	}

	// ---------- OpenAI

	private void event(JsonObject m) {
		try {
			handle(m);
		} catch (Ledger.Empty e) {
			// Деньги кончились посреди разговора: связь закрываем, игроку говорим почему.
			close();
			host.failed(e);
		}
	}

	private void handle(JsonObject m) {
		if (over) return;
		touched = System.nanoTime();
		host.raw(m);
		switch (str(m, "type")) {
			case "response.created" -> responseId = str(m.getAsJsonObject("response"), "id");
			case "response.output_item.added" -> {
				if (!cancelled && str(m.getAsJsonObject("item"), "type").equals("message")) itemId = str(m.getAsJsonObject("item"), "id");
			}
			case "response.output_audio.delta" -> {
				// Перебитый ответ ещё договаривает по сети: его звук уже не нужен.
				if (cancelled || !str(m, "response_id").equals(responseId)) return;
				if (voice == null) {
					voice = host.voice();
					host.state();
				}
				voice.sound(Adpcm.shorts(Base64.getDecoder().decode(str(m, "delta"))));
			}
			case "response.output_audio_transcript.done" -> {
				if (cancelled) return;
				String text = str(m, "transcript").strip();
				spoken = (spoken + " " + text).strip();
				host.said(text);
			}
			case "conversation.item.input_audio_transcription.completed" -> {
				Ledger.Hold h = heardHolds.poll();
				if (h != null) {
					UsageLog.note(setup.transcriber, m.get("usage") instanceof JsonObject u ? u : null);
					if (m.get("usage") instanceof JsonObject u && u.has("seconds")) h.settle(prices.transcription(u, 0));
					else h.keep();
				}
				heardText = str(m, "transcript").strip();
				host.heard(heardText);
				heard++;
				rescue();
			}
			case "conversation.item.input_audio_transcription.failed" -> {
				if (heardHolds.poll() instanceof Ledger.Hold h) h.keep();
				heardText = "";
				heard++;
				rescue();
			}
			case "response.done" -> done(m.getAsJsonObject("response"));
			case "error" -> {
				JsonObject e = m.getAsJsonObject("error");
				// Ответ успел закончиться раньше, чем его отменили: это не беда.
				if (cancelEvent != null && cancelEvent.equals(str(e, "event_id"))) return;
				broken(ApiError.of(key, e));
			}
			default -> { }
		}
	}

	private void done(JsonObject response) {
		responding = false;
		if (response.get("usage") instanceof JsonObject usage) {
			answerHold.settle(prices.voice(usage));
			UsageLog.note(setup.model, usage);
			JsonObject d = usage.get("input_token_details") instanceof JsonObject x ? x : new JsonObject();
			// Дальше считаем от настоящего размера разговора, а не от своей оценки.
			long all = usage.get("input_tokens").getAsLong() + usage.get("output_tokens").getAsLong(), text = d.has("text_tokens") ? d.get("text_tokens").getAsLong() : 0;
			textTokens = text + 50;
			audioTokens = Math.max(0, all - text);
		} else answerHold.keep();
		answerHold = null;
		if (voice != null) voice.complete();
		voice = voice != null && voice.over() ? null : voice;
		String status = str(response, "status");
		if (status.equals("failed")) {
			JsonObject why = response.get("status_details") instanceof JsonObject d && d.get("error") instanceof JsonObject e ? e : new JsonObject();
			broken(ApiError.of(key, why));
			return;
		}
		boolean passed = false;
		if (!cancelled) for (JsonElement e : response.getAsJsonArray("output")) {
			JsonObject item = e.getAsJsonObject();
			if (!str(item, "type").equals("function_call")) continue;
			passed = true;
			String request = "";
			try {
				request = str(JsonParser.parseString(str(item, "arguments")).getAsJsonObject(), "request").strip();
			} catch (RuntimeException x) {
				// Пустая просьба ниже.
			}
			if (request.isEmpty()) tell(str(item, "call_id"), "", Outcome.failed("Я не расслышала. Повтори, пожалуйста!"));
			else host.task(str(item, "call_id"), request);
		}
		if (!cancelled && !passed && answering > 0 && !talking && promised(spoken)) {
			dropped = answering;
			droppedAt = System.nanoTime();
		}
		cancelled = false;
		while (!next.isEmpty() && !responding && !over) next.poll().run();
		rescue();
		host.state();
	}

	/** Пусто или коротко обещает: без переданной просьбы игрок останется ни с чем. Болтовня сюда не попадает. */
	static boolean promised(String said) {
		String s = said.toLowerCase(java.util.Locale.ROOT).strip();
		return s.isEmpty() || !s.endsWith("?") && s.split("\\s+").length <= PROMISE_WORDS && PROMISE.matcher(s).find();
	}

	/**
	 * Модель пообещала, а просьбу не передала: передаём сами то, что сказал игрок. Только один раз и только если в том ответе не было ни
	 * одного вызова, поэтому дважды просьба не исполнится. Расход тот же, что у обычной просьбы, и под теми же пределами.
	 */
	private void rescue() {
		if (over || dropped == 0 || heard < dropped) return;
		dropped = 0;
		IskorkaCore.LOG.info("Голос не передал просьбу, передаёт мод");
		if (heardText.isEmpty()) tell(null, "", Outcome.failed("Я не расслышала. Повтори, пожалуйста!"));
		else {
			// Чтобы на следующей реплике модель не спохватилась и не передала её второй раз.
			send(item("system", "Просьба «" + heardText + "» уже передана и исполняется. Ещё раз её не передавай, итог придёт."));
			host.task(null, heardText);
		}
	}

	private static String str(JsonObject o, String k) {
		return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
	}

	/** Связь пропала или OpenAI отказала. */
	private void broken(ApiError why) {
		if (over) return;
		IskorkaCore.LOG.warn("Голос: {} {}", why.kind, why.getMessage());
		close();
		host.failed(why);
	}

	public void close() {
		if (over) return;
		over = true;
		if (socket != null) socket.close();
		// Что из начатого успело посчитаться, неизвестно.
		if (answerHold != null) answerHold.keep();
		heardHolds.forEach(Ledger.Hold::keep);
		heardHolds.clear();
		if (voice != null) voice.complete();
		host.closed();
	}

	/** Молчим и ничего не ждём — связь закрывается. Долгое дело её тоже не держит. */
	public void tick() {
		if (over) return;
		long now = System.nanoTime();
		if (voice != null && voice.over()) {
			voice = null;
			touched = now;
			host.state();
		}
		if (responding && now - Math.max(respondedAt, touched) > STUCK_NANOS) {
			broken(new ApiError(ApiError.Kind.DOWN, "ответ не пришёл за " + STUCK_NANOS / 1_000_000_000 + " с", true, -1, false));
			return;
		}
		if (dropped > 0 && now - droppedAt > WORDS_NANOS) {
			heardText = "";
			heard = dropped;
			try {
				rescue();
			} catch (Ledger.Empty e) {
				close();
				host.failed(e);
				return;
			}
		}
		if (!talking && !responding && voice == null && heardHolds.isEmpty() && now - touched > setup.silenceSeconds * 1_000_000_000L) close();
		else if (!talking && !responding && voice == null && now - touched > (setup.silenceSeconds + 10) * 1_000_000_000L) close();
	}

	public boolean over() {
		return over;
	}

	public boolean talking() {
		return talking;
	}

	/** Ждём, что она скажет. */
	boolean thinking() {
		return responding && voice == null;
	}
}
