package dev.iskorka.shared.server;

import com.google.gson.JsonObject;
import dev.iskorka.IskorkaCore;
import dev.iskorka.Options;
import dev.iskorka.Talk;
import dev.iskorka.shared.ai.Api;
import dev.iskorka.shared.ai.ApiError;
import dev.iskorka.shared.ai.ApiKey;
import dev.iskorka.shared.ai.Brain;
import dev.iskorka.shared.ai.Ledger;
import dev.iskorka.shared.ai.Outcome;
import dev.iskorka.shared.ai.Prices;
import dev.iskorka.shared.ai.Role;
import dev.iskorka.shared.ai.Thinker;
import dev.iskorka.shared.audio.Adpcm;
import dev.iskorka.shared.memory.Memories;
import dev.iskorka.shared.memory.Place;
import dev.iskorka.shared.net.Wire;
import dev.iskorka.tool.Args;
import dev.iskorka.world.WorldView;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/**
 * Кто с Искоркой говорит, чья очередь, что она отвечает. Всё это живёт в одном своём потоке: сеть и звук игровой поток не занимают,
 * а с миром Hub общается только через Desk в серверном потоке. Игрок здесь — UUID его соединения, имена только для показа.
 */
final class Hub implements Mouth.Ears {
	private static final int TICK_MILLIS = 20;
	private static final int MAX_WAITING = 8;
	private static final double LEAST_CHAT_USD = 0.02;
	/** После отказа, который чинит только владелец, столько не стучимся в OpenAI. */
	private static final long OWNER_PAUSE = 60_000_000_000L;
	private static final double SOUND_PER_SECOND = 1000.0 / 40 * 1.3;

	/** Где игрок в этом тике. */
	record Spot(ServerPlayer player, String name, ServerLevel level, Vec3 at) {}

	private final class Person {
		final UUID id;
		/** Соединение, в котором игрок сейчас. */
		Object connection;
		String name;
		/** Мод у игрока той же версии: ему можно слать звук и подсказки. */
		boolean modded, consent;
		VoiceLine line;
		Mouth.Phrase phrase;
		final Deque<String[]> history = new ArrayDeque<>();
		final Deque<String> did = new ArrayDeque<>();
		final Deque<Long> asked = new ArrayDeque<>();
		final Gate sound = new Gate(60, SOUND_PER_SECOND), small = new Gate(20, 10);
		final Deque<Task> tasks = new ArrayDeque<>();
		Task running;
		boolean building;
		/** В открытом разговоре уже прозвучало что-то из памяти: дальше его слышит только этот игрок. */
		boolean secret;
		/** Игрок велел что-то забыть, а открытая связь это ещё помнит: на следующую реплику нужна новая. */
		boolean stale;
		CompletableFuture<Around> around;
		String lastState = "";

		Person(UUID id) {
			this.id = id;
		}

		boolean active() {
			return line != null || running != null || !tasks.isEmpty();
		}

		boolean working() {
			return running != null || !tasks.isEmpty();
		}

		/** Велено забыть: начатый разговор тоже. */
		void forget() {
			history.clear();
			did.clear();
			stale = line != null;
		}

		void remember(String role, String text) {
			if (text.isEmpty() || stale) return;
			history.add(new String[] {role, text.length() > 400 ? text.substring(0, 400) : text});
			while (history.size() > lines) history.poll();
		}
	}

	/** Что было вокруг игрока, когда он договорил, и где он был сам. */
	private record Around(String text, Place place) {}

	/** Просьба; callId — если её передал голос. */
	private record Task(String request, String text, CompletableFuture<Around> around, VoiceLine line, String callId, boolean spoken) {}

	private final MinecraftServer server;
	private final Desk desk;
	private final Options options;
	private final Api api;
	private final ApiKey key;
	private final Ledger ledger;
	/** null — выключена. */
	private final Memories memory;
	private final Prices prices;
	private final Thinker thinker;
	private final Mouth mouth;
	private final Body body;
	private final String serverId;
	private final int maxDialogs, perMinute, hear, lines;
	private final ScheduledThreadPoolExecutor thread;
	private final Executor hub;
	private final Map<UUID, Person> people = new HashMap<>();
	private final Deque<Map.Entry<UUID, Task>> waiting = new ArrayDeque<>();
	private volatile Map<UUID, Spot> spots = Map.of();
	private volatile Body.Pose pose = new Body.Pose(null, "Искорка", null);
	private volatile boolean stopped;
	private UUID last;
	private String subtitle = "";
	private long subtitleUntil, blockedUntil;
	private String blocked = "";
	private int requests;
	private volatile BlockPos work;

	Hub(MinecraftServer server, Desk desk, Options options, ApiKey key, Ledger ledger, Memories memory, String serverId) {
		this.server = server;
		this.desk = desk;
		this.options = options;
		this.key = key;
		this.ledger = ledger;
		this.memory = memory;
		this.serverId = serverId;
		api = new Api(key, serverId);
		prices = Prices.of(options);
		thinker = new Thinker(api, ledger, prices, options.text("model_fast"), options.text("model_master"), server.getServerVersion(), options.whole("max_build_blocks"));
		mouth = new Mouth(this, options.number("voice_pitch"));
		body = new Body(server);
		maxDialogs = options.whole("max_dialogs");
		perMinute = options.whole("requests_per_minute");
		hear = options.whole("hear_distance");
		lines = options.whole("history_lines");
		thread = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("iskorka-hub").factory());
		thread.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
		thread.setRejectedExecutionHandler((r, x) -> { });
		// Ошибка в одном деле не должна остановить остальные.
		hub = r -> thread.execute(() -> guard(r));
		thread.scheduleWithFixedDelay(() -> guard(this::tick), TICK_MILLIS, TICK_MILLIS, TimeUnit.MILLISECONDS);
	}

	private static void guard(Runnable r) {
		try {
			r.run();
		} catch (RuntimeException e) {
			IskorkaCore.LOG.error("Сбой Искорки", e);
		}
	}

	// ---------- серверный поток

	void serverTick() {
		Map<UUID, Spot> now = new LinkedHashMap<>();
		for (ServerPlayer p : server.getPlayerList().getPlayers()) now.put(p.getUUID(), new Spot(p, p.getGameProfile().name(), p.level(), p.position()));
		spots = now;
		body.tick(pose);
	}

	void joined(ServerPlayer p) {
		UUID id = p.getUUID();
		String name = p.getGameProfile().name();
		boolean mod = ServerPlayNetworking.canSend(p, Wire.Down.TYPE);
		if (desk.role(p) == Role.OFF) return;
		if (mod) ServerPlayNetworking.send(p, new Wire.Down(Wire.write(Wire.WELCOME, o -> {
			o.writeInt(Wire.PROTOCOL);
			o.writeUTF(serverId);
			o.writeInt(options.whole("max_phrase_seconds"));
			o.writeFloat(hear);
		})));
		p.sendSystemMessage(Talk.says("Привет, " + Brain.nick(name) + "! Я живу на этом сервере. Напиши в чат «Искорка, …»" + (mod ? " или зажми клавишу разговора" : "") + ", и я отвечу. Такие слова уходят в OpenAI." + (memory == null ? "" : " Я запоминаю, что ты мне говоришь и о чём просишь. Чтобы стереть, скажи мне: «Искорка, забудь всё».")));
		Object connection = p.connection;
		hub.execute(() -> {
			// Тот же игрок зашёл заново раньше, чем сервер попрощался со старым соединением.
			leave(people.remove(id));
			person(id, name).connection = connection;
		});
	}

	/** Игрок вышел: его разговор кончается, а начатая в мире стройка доделывается и остаётся в его журнале отмены. */
	void left(ServerPlayer player) {
		UUID id = player.getUUID();
		Object connection = player.connection;
		hub.execute(() -> {
			if (people.get(id) instanceof Person p && (p.connection == null || p.connection == connection)) leave(people.remove(id));
		});
	}

	private void leave(Person p) {
		if (p == null) return;
		waiting.removeIf(w -> w.getKey().equals(p.id));
		p.tasks.clear();
		mouth.waiting().stream().filter(x -> x.to.equals(p.id)).forEach(mouth::hush);
		if (p.line != null) p.line.close();
		if (memory != null) memory.left(p.id);
	}

	void chat(ServerPlayer from, String text) {
		UUID id = from.getUUID();
		String name = from.getGameProfile().name();
		Role role = desk.role(from);
		if (role == Role.OFF) return;
		CompletableFuture<Around> around = CompletableFuture.completedFuture(around(from));
		hub.execute(() -> {
			Person p = person(id, name);
			if (!mayAsk(p, LEAST_CHAT_USD)) return;
			ask(p, new Task(request(), text, around, null, null, false));
		});
	}

	void packet(ServerPlayer from, byte[] data) {
		if (data.length == 0) return;
		UUID id = from.getUUID();
		String name = from.getGameProfile().name();
		// Право говорить с Искоркой могли снять, пока игрок на сервере.
		boolean off = desk.role(from) == Role.OFF;
		hub.execute(() -> packet(person(id, name), data, off));
	}

	/** Что видит модель: снимок на тот миг, когда игрок договорил. */
	private Around around(ServerPlayer p) {
		Role role = desk.role(p);
		boolean operator = desk.operator(p);
		StringBuilder s = new StringBuilder(Brain.forPlayer(WorldView.describe(p, 6)));
		s.append("\nПрава игрока: ").append(role.title).append(operator ? "; он оператор сервера" : "");
		List<String> near = p.level().players().stream().filter(x -> x != p && x.distanceTo(p) < 48).limit(12).map(x -> Brain.nick(x.getGameProfile().name()) + " " + WorldView.xyz(x.blockPosition())).toList();
		if (!near.isEmpty()) s.append("\nДругие игроки рядом: ").append(String.join(", ", near));
		List<String> did = operator ? desk.othersDid(p.getUUID()) : List.of();
		if (!did.isEmpty()) s.append("\nПоследние дела других игроков (их можно отменить через undo с player): ").append(String.join(" | ", did.subList(Math.max(0, did.size() - 6), did.size())));
		return new Around(s.toString(), Place.of(p));
	}

	void stop() {
		stopped = true;
		try {
			CompletableFuture.runAsync(() -> List.copyOf(people.values()).forEach(p -> {
				if (p.line != null) p.line.close();
			}), thread).get(2, TimeUnit.SECONDS);
		} catch (InterruptedException | ExecutionException | TimeoutException e) {
			IskorkaCore.LOG.warn("Разговоры закрыты не все");
		}
		thread.shutdownNow();
		body.hide();
	}

	// ---------- поток Hub: кто говорит

	private Person person(UUID id, String name) {
		Person p = people.computeIfAbsent(id, Person::new);
		p.name = name;
		return p;
	}

	private String request() {
		return "s" + System.currentTimeMillis() + "-" + ++requests;
	}

	private void packet(Person p, byte[] data, boolean off) {
		byte kind = data[0];
		if (!(kind == Wire.SOUND ? p.sound : p.small).pass()) return;
		switch (kind) {
			case Wire.HELLO -> {
				Integer version = Wire.read(data, in -> in.readInt());
				Boolean consent = Wire.read(data, in -> in.readInt() == Wire.PROTOCOL && in.readBoolean());
				if (version == null) return;
				p.modded = version == Wire.PROTOCOL;
				p.consent = p.modded && Boolean.TRUE.equals(consent);
				if (!p.modded) tellChat(p.id, "У тебя другая версия мода Искорки, поэтому голос не работает. В чате «Искорка, …» всё по-прежнему.");
				if (!p.consent && p.line != null) p.line.close();
				p.lastState = "";
				state(p);
			}
			case Wire.PRESS -> {
				if (p.consent && !off) press(p);
			}
			case Wire.SOUND -> {
				if (!p.consent || p.line == null || !p.line.talking()) return;
				short[] pcm = Adpcm.decode(java.util.Arrays.copyOfRange(data, 1, data.length));
				if (pcm == null) return;
				p.line.sound(pcm);
				if (p.line.millis() >= options.whole("max_phrase_seconds") * 1000) release(p, true);
			}
			case Wire.RELEASE -> {
				Boolean good = Wire.read(data, in -> in.readBoolean());
				if (good != null) release(p, good);
			}
			default -> { }
		}
	}

	private void press(Person p) {
		boolean speaking = p.phrase != null && !p.phrase.over();
		if (p.stale && p.line != null) p.line.close();
		if (p.line == null || p.line.over()) {
			// Коротко нажать, чтобы Искорка замолчала, можно всегда.
			if (speaking) mouth.hush(p.phrase);
			if (!mayAsk(p, VoiceLine.LEAST_USD)) return;
			if (!p.active() && busy() >= maxDialogs) {
				notice(p, "Я сейчас говорю с другими игроками. Подожди немного и зажми клавишу ещё раз.");
				return;
			}
			p.line = line(p);
		} else if (!mayAsk(p, VoiceLine.LEAST_USD)) return;
		p.line.press();
		last = p.id;
		state(p);
	}

	private void release(Person p, boolean good) {
		if (p.line == null || !p.line.talking()) return;
		// Куда игрок смотрит, важно в миг, когда он договорил: пока модель думает, он уже отвернётся.
		p.around = CompletableFuture.supplyAsync(() -> spots.get(p.id) instanceof Spot s && server.getPlayerList().getPlayer(p.id) instanceof ServerPlayer now ? around(now) : new Around("игрок вышел", null), server);
		try {
			if (!p.line.release(good)) p.asked.pollLast();
			else if (memory != null) memory.turn(p.id, p.name);
		} catch (Ledger.Empty e) {
			empty(p, e);
			p.line.close();
		}
		state(p);
	}

	private VoiceLine line(Person p) {
		VoiceLine.Setup setup = new VoiceLine.Setup(options.text("model_voice"), options.text("model_transcribe"), options.text("voice"), Brain.voice(Brain.nick(p.name), memory != null), options.whole("silence_seconds"));
		VoiceLine[] self = new VoiceLine[1];
		return self[0] = new VoiceLine(api, key, ledger, prices, p.id, setup, List.copyOf(p.history), new VoiceLine.Host() {
			@Override
			public void heard(String text) {
				p.remember("user", text);
				if (memory != null) memory.heard(p.id, text, p.working());
				send(p, Wire.write(Wire.HEARD, o -> o.writeUTF(cut(text, 500))));
			}

			@Override
			public VoiceLine.Voice voice() {
				Mouth.Phrase f = p.phrase = mouth.phrase(p.id);
				f.secret = p.secret;
				return new VoiceLine.Voice() {
					@Override
					public void sound(short[] pcm) {
						f.sound(pcm);
					}

					@Override
					public void complete() {
						f.complete();
					}

					@Override
					public int hush() {
						int heard = f.heardMillis();
						mouth.hush(f);
						return heard;
					}

					@Override
					public boolean over() {
						return f.over();
					}
				};
			}

			@Override
			public void said(String text) {
				if (text.isEmpty()) return;
				p.remember("assistant", text);
				if (memory != null) memory.said(p.id, text, p.working());
				if (p.phrase != null) p.phrase.text = text;
				say(p.id, text, p.secret);
			}

			@Override
			public void task(String callId, String request) {
				if (memory != null) memory.handedOver(p.id, request);
				if (p.tasks.size() >= 3) p.line.tell(callId, request, Outcome.failed("Я ещё не закончила прошлые дела. Подожди немножко!"));
				else ask(p, new Task(Hub.this.request(), request, p.around, self[0], callId, true));
			}

			@Override
			public void state() {
				Hub.this.state(p);
			}

			@Override
			public void failed(RuntimeException why) {
				fail(p, why);
			}

			@Override
			public void closed() {
				if (p.line == self[0]) {
					p.line = null;
					p.secret = p.stale = false;
					if (memory != null) memory.flush(p.id);
				}
				Hub.this.state(p);
			}
		}, hub);
	}

	private long busy() {
		return people.values().stream().filter(Person::active).count();
	}

	/** Всё, что можно проверить бесплатно, до обращения к OpenAI. */
	private boolean mayAsk(Person p, double least) {
		long now = System.nanoTime();
		if (now < blockedUntil) {
			notice(p, blocked);
			return false;
		}
		try {
			ledger.check(p.id, least);
		} catch (Ledger.Empty e) {
			empty(p, e);
			return false;
		}
		p.asked.removeIf(t -> now - t > 60_000_000_000L);
		if (p.asked.size() >= perMinute) {
			notice(p, "Ух, сколько просьб сразу! Дай мне минутку передохнуть.");
			return false;
		}
		p.asked.add(now);
		return true;
	}

	private void empty(Person p, Ledger.Empty e) {
		notice(p, e.mine ? "На сегодня твоя доля моих сил закончилась. Давай продолжим завтра! Отменить последнее можно командой /iskorka undo."
			: "На сегодня мои силы закончились, я отдыхаю до завтра. Спасибо, что играли со мной! Отменить последнее можно командой /iskorka undo.");
	}

	// ---------- просьбы

	private void ask(Person p, Task t) {
		if (!t.spoken && !p.active() && busy() >= maxDialogs) {
			if (waiting.size() >= MAX_WAITING || waiting.stream().anyMatch(w -> w.getKey().equals(p.id))) {
				notice(p, "Ко мне сейчас большая очередь. Попроси чуть позже.");
				return;
			}
			waiting.add(Map.entry(p.id, t));
			notice(p, "Сейчас я говорю с другими. Ты в очереди, перед тобой: " + (waiting.size() - 1) + ".");
			return;
		}
		if (p.tasks.size() >= 3) {
			notice(p, "Я ещё не закончила прошлые твои просьбы. Подожди немного.");
			return;
		}
		p.tasks.add(t);
		last = p.id;
		run(p);
	}

	/** Просьбы одного игрока — по очереди, разных — одновременно, каждая в своём потоке. */
	private void run(Person p) {
		if (p.running != null || p.tasks.isEmpty()) return;
		Task t = p.running = p.tasks.poll();
		String recent = String.join("\n", p.did);
		Spot spot = spots.get(p.id);
		if (spot == null) {
			p.running = null;
			return;
		}
		state(p);
		CompletableFuture.supplyAsync(() -> new Object[] {desk.role(spot.player), desk.operator(spot.player)}, server).thenAcceptAsync(r -> {
			Outcome answer;
			RuntimeException problem = null;
			long t0 = System.nanoTime();
			try {
				Around around = t.around.get(20, TimeUnit.SECONDS);
				String open = memory == null ? "" : remembered(memory.begin(p.id, p.name, t.request, t.text, around.place), "");
				answer = thinker.ask(new Thinker.Ask(p.id, (Role) r[0], (Boolean) r[1], t.text, around.text, recent, open, memory != null, (tool, args) -> hands(p, t, tool, args), () -> stopped || !spots.containsKey(p.id),
					on -> hub.execute(() -> {
						p.building = on;
						state(p);
					})));
			} catch (InterruptedException | ExecutionException | TimeoutException e) {
				answer = null;
				problem = new IllegalStateException("мир не ответил вовремя");
			} catch (RuntimeException e) {
				answer = null;
				problem = e;
			}
			Outcome text = answer;
			RuntimeException why = problem;
			// И когда игрок уже вышел: сделанное для него остаётся в его памяти.
			Memories.End end = memory == null ? Memories.End.NOTHING : remembered(memory.end(p.id, t.request, why instanceof CancellationException ? null : text == null ? "" : text.text(),
				text != null && text.kind() != Outcome.Kind.FAILED && text.kind() != Outcome.Kind.REFUSED), Memories.End.NOTHING);
			IskorkaCore.LOG.info("{}: просьба ({}) {} за {} с", p.name, t.spoken ? "голос" : "чат", why == null ? "выполнена" : why instanceof CancellationException ? "прервана, игрок вышел" : "не выполнена", (System.nanoTime() - t0) / 1_000_000_000);
			hub.execute(() -> finished(p, t, text, why, end));
		}, r -> Thread.ofVirtual().name("iskorka-think").start(r)).exceptionally(e -> {
			hub.execute(() -> finished(p, t, null, new IllegalStateException("внутренний сбой"), Memories.End.NOTHING));
			return null;
		});
	}

	/** Память — не повод сорвать просьбу. Вызывать из потока, который думает. */
	private static <T> T remembered(CompletableFuture<T> act, T otherwise) {
		try {
			return act.get(15, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (ExecutionException | TimeoutException e) {
			IskorkaCore.LOG.error("Память не ответила: {}", e.toString());
		}
		return otherwise;
	}

	private String memoryTool(Person p, Task t, String tool, JsonObject args) throws InterruptedException {
		if (memory == null) return "ОТКАЗ: долгой памяти на этом сервере нет, владелец её выключил";
		try {
			// Право могли снять, пока она думала.
			boolean may = CompletableFuture.supplyAsync(() -> server.getPlayerList().getPlayer(p.id) instanceof ServerPlayer now && desk.role(now).may(tool), server).get(20, TimeUnit.SECONDS);
			return may ? remembered(memory.tool(p.id, t.request, tool, args), "НЕ ВЫШЛО: память сейчас не отвечает") : "ОТКАЗ: у игрока нет на это права";
		} catch (ExecutionException | TimeoutException e) {
			return "НЕ ВЫШЛО: память сейчас не отвечает";
		}
	}

	private String hands(Person p, Task t, String tool, JsonObject args) throws InterruptedException {
		if (Memories.TOOLS.contains(tool)) return memoryTool(p, t, tool, args);
		if (tool.equals("build")) try {
			work = Args.pos(args, "origin");
		} catch (RuntimeException e) {
			// Координаты проверит сам инструмент.
		}
		try {
			return CompletableFuture.supplyAsync(() -> desk.use(p.id, tool, args, t.request), server).thenCompose(x -> x).get(175, TimeUnit.SECONDS);
		} catch (TimeoutException e) {
			String unknown = "НЕ ВЫШЛО: мир занят другими делами и не ответил, результат неизвестен";
			if (memory != null) memory.result(p.id, t.request, tool, args, unknown, false, t.around.join().place);
			return unknown;
		} catch (ExecutionException e) {
			return "НЕ ВЫШЛО: внутренняя ошибка";
		} finally {
			if (tool.equals("build")) work = null;
		}
	}

	private void finished(Person p, Task t, Outcome answer, RuntimeException why, Memories.End end) {
		p.running = null;
		p.building = false;
		if (people.get(p.id) != p) return;
		if (end.forgot()) p.forget();
		if (!end.warning().isEmpty()) notice(p, end.warning());
		if (why != null) {
			// Голосу ответ на переданную просьбу обязателен, но денег или связи на него может уже не быть.
			if (t.spoken && p.line != null) p.line.close();
			fail(p, why);
		} else {
			if (!end.forgot()) p.did.add("- " + t.text + " → " + (answer.kind() == Outcome.Kind.ANSWER || answer.kind() == Outcome.Kind.QUESTION ? "" : answer.kind().title.toLowerCase(java.util.Locale.ROOT) + ": ") + answer.text());
			// Просьба и итог — две реплики.
			while (p.did.size() > lines / 2 + 1) p.did.poll();
			if (!t.spoken) {
				if (!end.forgot()) {
					p.remember("user", t.text);
					p.remember("assistant", answer.text());
				}
				write(p, answer.text(), end.used());
			} else speak(p, t, answer, end);
		}
		run(p);
		state(p);
	}

	/** Итог голосом. Связь за время долгого дела могла закрыться: тогда открываем новую ради одной фразы. */
	private void speak(Person p, Task t, Outcome answer, Memories.End end) {
		try {
			if (System.nanoTime() < blockedUntil) throw new IllegalStateException();
			// Эта просьба ждала за «забудь»: прежняя связь ещё помнит то, что велено забыть.
			if (p.stale && !end.forgot() && p.line != null) p.line.close();
			if (p.line == null || p.line.over()) p.line = line(p);
			p.secret |= end.used();
			if (memory != null) memory.told(p.id);
			p.line.tell(p.line == t.line ? t.callId : null, t.text, answer);
		} catch (Ledger.Empty | IllegalStateException e) {
			// Сказать голосом не на что, но дело сделано: ответ уходит текстом.
			if (p.line != null) p.line.close();
			write(p, answer.text(), end.used());
		}
	}

	/** Ответ текстом. secret — он построен на памяти игрока, соседям его видеть незачем. */
	private void write(Person p, String text, boolean secret) {
		say(p.id, text, secret);
		if (!secret) subtitle(text);
	}

	private void fail(Person p, RuntimeException why) {
		if (why instanceof CancellationException) return;
		if (why instanceof Ledger.Empty e) {
			empty(p, e);
			return;
		}
		if (why instanceof ApiError e) {
			IskorkaCore.LOG.warn("OpenAI: {} {}", e.kind, e.getMessage());
			if (e.forOwner()) {
				blocked = e.forPlayer();
				blockedUntil = System.nanoTime() + OWNER_PAUSE;
			}
			notice(p, e.forPlayer());
			return;
		}
		IskorkaCore.LOG.warn("Просьба сорвалась: {}", key.clean(why.toString()));
		notice(p, "Ой, у меня не получилось. Попробуй ещё раз.");
	}

	// ---------- что видно и слышно

	private void tick() {
		mouth.tick();
		for (Person p : List.copyOf(people.values())) {
			if (p.line != null && p.line.silent()) release(p, true);
			if (p.line != null) p.line.tick();
		}
		while (!waiting.isEmpty() && busy() < maxDialogs) {
			var w = waiting.poll();
			Person p = people.get(w.getKey());
			if (p != null) ask(p, w.getValue());
		}
		people.values().forEach(this::state);
		pose();
	}

	/** Возле кого быть и что написать над головой: сначала тот, кому она говорит, потом кого слушает, потом последний, с кем говорили. */
	private void pose() {
		Mouth.Phrase now = mouth.speaking();
		Map<UUID, Spot> here = spots;
		Person with = now != null ? people.get(now.to) : people.values().stream().filter(p -> p.line != null && p.line.talking()).findFirst()
			.orElseGet(() -> people.get(last) instanceof Person p && p.active() ? p : people.values().stream().filter(Person::active).findFirst().orElse(people.get(last)));
		UUID near = with != null && here.containsKey(with.id) ? with.id : here.keySet().stream().findFirst().orElse(null);
		String label;
		if (now != null && !now.text.isEmpty() && !now.secret) label = now.text;
		else if (System.nanoTime() < subtitleUntil) label = subtitle;
		else label = with == null ? "Искорка" : switch (stage(with)) {
			case "listening" -> "слушаю: " + Brain.nick(with.name);
			case "thinking" -> "думаю…";
			case "building" -> "строю…";
			default -> "Искорка";
		};
		pose = new Body.Pose(near, cut(label, 160), work);
	}

	private String stage(Person p) {
		if (p.line != null && p.line.talking()) return "listening";
		if (p.phrase != null && !p.phrase.over()) return "speaking";
		if (p.building) return "building";
		if (p.running != null || p.line != null && p.line.thinking()) return "thinking";
		return waiting.stream().anyMatch(w -> w.getKey().equals(p.id)) ? "waiting" : "idle";
	}

	private void state(Person p) {
		String now = stage(p);
		if (now.equals(p.lastState)) return;
		p.lastState = now;
		send(p, Wire.write(Wire.STATE, o -> o.writeUTF(now)));
	}

	private void subtitle(String text) {
		subtitle = text;
		subtitleUntil = System.nanoTime() + 7_000_000_000L;
	}

	private void send(Person p, byte[] data) {
		if (p.modded && spots.get(p.id) instanceof Spot s && !s.player.hasDisconnected()) ServerPlayNetworking.send(s.player, new Wire.Down(data));
	}

	private static String cut(String s, int n) {
		return s.length() <= n ? s : s.substring(0, n - 1) + "…";
	}

	/** Только этому игроку: дело не вышло, подождать, силы кончились. */
	private void notice(Person p, String text) {
		tellChat(p.id, text);
		send(p, Wire.write(Wire.NOTICE, o -> o.writeUTF(cut(text, 500))));
	}

	private void tellChat(UUID to, String text) {
		server.execute(() -> {
			if (server.getPlayerList().getPlayer(to) instanceof ServerPlayer p) p.sendSystemMessage(Talk.says(text));
		});
	}

	/** Ответ в чат: тому, кто просил, и, если это не из его памяти, тем, кто стоит рядом с ним. */
	private void say(UUID to, String text, boolean secret) {
		server.execute(() -> {
			ServerPlayer asker = server.getPlayerList().getPlayer(to);
			if (asker == null) return;
			Component line = Talk.says(Brain.nick(asker.getGameProfile().name()), text);
			for (ServerPlayer p : asker.level().players()) if (p == asker || !secret && p.distanceTo(asker) <= hear && desk.role(p) != Role.OFF) p.sendSystemMessage(line);
		});
	}

	@Override
	public void play(Mouth.Phrase phrase, byte[] chunk) {
		Map<UUID, Spot> here = spots;
		Spot asker = here.get(phrase.to);
		if (asker == null) return;
		Body.Place at = body.place;
		boolean there = at != null && at.level() == asker.level && at.at().distanceTo(asker.at) < 32;
		Vec3 from = there ? at.at() : asker.at.add(0, 2.3, 0);
		byte[] data = Wire.write(Wire.VOICE, o -> {
			o.writeInt(phrase.id);
			o.writeInt(there ? at.id() : -1);
			o.writeDouble(from.x);
			o.writeDouble(from.y);
			o.writeDouble(from.z);
			o.write(chunk);
		});
		eachListener(phrase, asker, p -> send(p, data));
	}

	@Override
	public void stop(Mouth.Phrase phrase) {
		if (spots.get(phrase.to) instanceof Spot asker) eachListener(phrase, asker, p -> send(p, Wire.write(Wire.HUSH, o -> o.writeInt(phrase.id))));
	}

	private void eachListener(Mouth.Phrase phrase, Spot asker, Consumer<Person> each) {
		for (Person p : new ArrayList<>(people.values())) {
			if (!p.modded || !(spots.get(p.id) instanceof Spot s)) continue;
			if (p.id.equals(phrase.to) || !phrase.secret && s.level == asker.level && s.at.distanceTo(asker.at) <= hear) each.accept(p);
		}
	}

	// ---------- команда /iskorka

	/** Счёт словами. Общий расход видят только операторы. */
	CompletableFuture<String> status(UUID player, boolean operator) {
		return CompletableFuture.supplyAsync(() -> {
			StringBuilder s = new StringBuilder();
			if (player != null) s.append(String.format(java.util.Locale.ROOT, "Твой расход сегодня: $%.3f из $%s. ", ledger.spent(player), options.text("player_daily_limit_usd")));
			if (operator) {
				s.append(String.format(java.util.Locale.ROOT, "Весь сервер: $%.3f из $%s. Разговоров сейчас: %d, в очереди: %d. ", ledger.spent(), options.text("daily_limit_usd"), busy(), waiting.size()));
				if (memory != null && memory.problem() != null) s.append("Внимание: ").append(memory.problem()).append(". ");
				if (ledger.problem() != null) s.append("Внимание: ").append(ledger.problem()).append(". ");
				if (System.nanoTime() < blockedUntil) s.append("OpenAI отказывает: подробности в журнале сервера. ");
			}
			return s.toString().strip();
		}, hub);
	}
}
