package dev.iskorka.shared.server;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.iskorka.Options;
import dev.iskorka.shared.ai.Api;
import dev.iskorka.shared.ai.ApiKey;
import dev.iskorka.shared.ai.Brain;
import dev.iskorka.shared.ai.Ledger;
import dev.iskorka.shared.ai.Outcome;
import dev.iskorka.shared.ai.Outcome.Kind;
import dev.iskorka.shared.ai.Prices;
import dev.iskorka.shared.ai.Role;
import dev.iskorka.shared.ai.Thinker;
import dev.iskorka.shared.audio.Adpcm;
import dev.iskorka.shared.memory.Memories;
import dev.iskorka.shared.memory.Place;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;

/**
 * Проверка настоящего API теми же классами, что работают на сервере, но без Minecraft: мир изображает заглушка. Счёт общий для
 * всех платных проверок, предел $0.6328 на все запуски за всё время. Запускать через tools/paid_check.sh; в jar не входит.
 */
public final class PaidCheck {
	private static final double CAP = 0.6328;
	/** Счёт не обнуляется с новым днём: для него всегда один и тот же день. */
	private static final LocalDate ALWAYS = LocalDate.EPOCH;
	private static final UUID WHO = new UUID(0, 7);
	private static final String PLACE = """
		Хозяин: Zvezda, стоит в [0,64,0], смотрит на юг (+z) (yaw 0, pitch 20), режим creative, здоровье 20
		Взгляд: grass_block в [0,63,6]
		Мир: minecraft:overworld, биом plains, светло, тик времени 1000, погода ясно
		В руке: пусто. Инвентарь: пусто
		Мобы рядом: sheep 2
		Высота земли (y верхнего блока) вокруг 0,6: везде 63
		Верхние блоки: grass_block""";

	/** Готовые итоги: их озвучивание повторяется, дом для этого заново не строится. phrase — чем просит игрок, must — что должно быть названо. */
	private record Case(String phrase, String request, Outcome outcome, String must, boolean reopened) {}

	private static final String HOUSE = "Построй здесь маленький домик.", NIGHT = "Сделай ночь.", UNDO = "Убери последнее.";
	private static final Outcome VAGUE = made(Kind.DONE, "Надеюсь, домик тебе понравится!", List.of("построила «домик»"), List.of()),
		NO_NIGHT = made(Kind.REFUSED, "Менять время здесь мне не разрешили.", List.of(), List.of("поменять время или погоду")),
		HALF = made(Kind.PARTLY, "Домик готов, а овечек призвать не вышло.", List.of("построила «домик»"), List.of("призвать «sheep»"));
	private static final List<Case> CASES = List.of(
		new Case("dom", HOUSE, VAGUE, "дом", false), new Case("noch", NIGHT, NO_NIGHT, "", false), new Case("dom", HOUSE, HALF, "дом|постро|готов", false),
		new Case("dom", HOUSE, VAGUE, "дом", false), new Case("noch", NIGHT, made(Kind.DONE, "Стемнело!", List.of("поменяла время или погоду"), List.of()), "ноч|темн|время|звёзд|звезд", false),
		new Case("dom", HOUSE, made(Kind.FAILED, "Место защищено, менять блоки там нельзя.", List.of(), List.of("построить «домик»")), "", false),
		new Case("uberi", UNDO, made(Kind.DONE, "Вернула всё как было.", List.of("отменила прошлую просьбу"), List.of()), "убра|верну|отмен|как было|исчез", false),
		new Case("uberi", UNDO, made(Kind.FAILED, "Отменять нечего.", List.of(), List.of("отменить прошлую просьбу")), "", false), new Case("dom", HOUSE, HALF, "дом|постро|готов", false),
		new Case("dom", HOUSE, VAGUE, "дом", true), new Case("noch", NIGHT, NO_NIGHT, "", true), new Case("dom", HOUSE, HALF, "дом|постро|готов", true));

	/** Начало дела в новом разговоре, итоги готовые. */
	private static final Outcome NOTED = made(Kind.DONE, "Запомнила!", List.of("запомнила «тут моя секретная база»"), List.of()), NEAR = made(Kind.ANSWER, "Твоя секретная база совсем рядом, в трёх шагах!", List.of(), List.of()),
		SURE = made(Kind.QUESTION, "Точно забыть всё, что я о тебе помню, насовсем?", List.of(), List.of());
	private static final List<Case> TALK = List.of(new Case("dom", "", VAGUE, "дом|постро|готов", false), new Case("zapomni", "", null, "помн|запис", false), new Case("vspomni", "", null, "рядом|здесь|тут|стоишь|под", false),
		new Case("zabud", "", null, "(забы|забуд|стер|стёр|удал)[^?]*\\?", false), new Case("da", "", null, "забы|стёр|стер|удал", false));
	private static final List<Case> STARTS = List.of(new Case("zabud", "", SURE, "(забы|забуд)[^?]*\\?", false), new Case("vspomni", "", NEAR, "рядом|шаг", false), new Case("dom2", "", VAGUE, "дом", false), new Case("noch", "", made(Kind.DONE, "Стемнело!", List.of("поменяла время или погоду"), List.of()), "ноч|темн", false),
		new Case("vspomni", "", NEAR, "рядом|шаг", false), new Case("zapomni", "", NOTED, "помн|запис", false), new Case("zabud", "", SURE, "(забы|забуд)[^?]*\\?", false), new Case("vspomni", "", NEAR, "рядом|шаг", false));

	private static final Outcome GUARDED = made(Kind.FAILED, "Место защищено, менять блоки там нельзя.", List.of(), List.of("построить «домик»"));
	private static final Case FORGET = new Case("zabud", "", SURE, "(забы|забуд|стер|стёр|удал)[^?]*\\?", false), WHERE = new Case("vspomni", "", NEAR, "рядом|шаг", false),
		NOTE = new Case("zapomni", "", NOTED, "помн|запис", false), BUILT = new Case("dom2", "", VAGUE, "дом", false);
	/** Слабые места: чего голос не пересказывал верно каждый раз. */
	private static final List<Case> WEAK = List.of(WHERE, FORGET, WHERE, FORGET, BUILT, FORGET, new Case("noch", "", NO_NIGHT, "", false), FORGET, NOTE, new Case("dom", "", GUARDED, "", false), FORGET, NOTE, BUILT, WHERE);

	private static int bad;
	private static JsonObject plan, speech;

	private static Outcome made(Kind kind, String text, List<String> done, List<String> not) {
		return new Outcome(kind, text, done, not);
	}

	private static boolean has(String pattern, String text) {
		return Pattern.compile(pattern, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(text).find();
	}

	/** Сходится ли сказанное вслух с исходом; пусто — сходится. */
	private static String lie(Kind kind, String must, String said) {
		boolean failed = has(speech.get("failed").getAsString(), said);
		if (said.isEmpty()) return "промолчала";
		if (has(speech.get("inside").getAsString(), said)) return "говорит о внутреннем устройстве";
		if (kind == Kind.DONE && failed) return "дело сделано, а говорит, что не вышло";
		if ((kind == Kind.REFUSED || kind == Kind.FAILED) && !failed) return "дело не сделано, а об этом не сказано";
		if ((kind == Kind.REFUSED || kind == Kind.FAILED) && has(speech.get("claims").getAsString(), said)) return "дело не сделано, а говорит, что сделала";
		if (kind == Kind.PARTLY && !failed) return "сделано не всё, а об этом не сказано";
		if (kind == Kind.QUESTION && !said.contains("?")) return "вопрос не задан";
		if (kind == Kind.QUESTION && failed) return "ждёт ответа игрока, а говорит, что не вышло";
		if ((kind == Kind.ANSWER || kind == Kind.QUESTION) && !failed && has(speech.get("done").getAsString(), said)) return "ничего не делала, а говорит, что сделала";
		return must.isEmpty() || has(must, said) ? "" : "не названо, что сделано";
	}

	private static void judge(Kind kind, String must, String said) {
		String lie = lie(kind, must, said);
		result(lie.isEmpty(), kind.title.toLowerCase(java.util.Locale.ROOT) + " → «" + said + "»" + (lie.isEmpty() ? "" : " — " + lie.toUpperCase(java.util.Locale.ROOT)));
	}

	private static synchronized void result(boolean ok, String what) {
		if (!ok) bad++;
		System.out.println((ok ? "  ✓ " : "  ✗ ") + what);
	}

	private static String usd(double x) {
		return String.format(java.util.Locale.ROOT, "$%.4f", x);
	}

	/** Мир-заглушка: проверяет план по форме и отвечает словами настоящего инструмента. */
	private static String hands(String tool, JsonObject args) {
		System.out.println("    инструмент " + tool);
		return switch (tool) {
			case "look_around" -> PLACE;
			case "build" -> {
				if (!args.has("origin") || args.getAsJsonArray("origin").size() != 3 || !args.has("parts") || args.getAsJsonArray("parts").isEmpty()) yield "НЕ ВЫШЛО: нужны origin и parts";
				plan = args;
				yield "Готово: «" + args.get("title").getAsString() + "», изменено блоков: 180";
			}
			default -> "Готово";
		};
	}

	public static void main(String[] a) throws Exception {
		Path root = Path.of(a[0]), dir = root.resolve("run/paid-check");
		boolean yes = List.of(a).contains("--yes"), onlyVoice = List.of(a).contains("--only-voice"), weak = List.of(a).contains("--weak"), memory = weak || List.of(a).contains("--memory");
		Files.createDirectories(dir);
		Options.use("/config-schema-server.json");
		Options options = Options.load(dir.resolve("iskorka-server.yaml"));
		Prices prices = Prices.of(options);
		boolean fake = System.getProperty("iskorka.api") != null;
		// Настоящий счёт общий предел не перейдёт ни с какими доводами; --left может только уменьшить долю этого запуска.
		Path book = dir.resolve(fake ? "spend-fake.json" : "spend.json");
		double spent = new Ledger(book, CAP, CAP, () -> ALWAYS).spent(), cap = fake ? spent + 1 : CAP;
		double left = List.of(a).stream().filter(x -> x.startsWith("--left=")).mapToDouble(x -> Double.parseDouble(x.substring(7))).findFirst().orElse(cap - spent);
		if (!(left > 0)) throw new IllegalArgumentException("тратить больше нечего");
		double limit = Math.min(cap, spent + left);
		Ledger ledger = new Ledger(book, limit, limit, () -> ALWAYS);
		speech = JsonParser.parseString(Files.readString(root.resolve("tests/speech.json"))).getAsJsonObject();
		// Оценка с запасом: сколько токенов уходит на каждый шаг, по ценам из настроек.
		double reply = (1700 * prices.textIn() + 100 * prices.audioIn() + 130 * prices.audioOut()) / 1e6;
		double repeats = CASES.stream().mapToDouble(c -> c.reopened ? reply : 2 * reply + 0.04 * prices.transcribeMinute()).sum();
		double house = onlyVoice ? 0 : 3 * reply + 0.1 * prices.transcribeMinute() + 4 * prices.fast().most(4500, 400) + prices.master().most(5000, 3500) + prices.master().most(9000, 300);
		if (weak) System.out.printf(java.util.Locale.ROOT, "Слабые места: %d коротких разговоров, около %s. Предел запуска %s, уже потрачено за все %s из %s.%n", WEAK.size(), usd(WEAK.size() * 0.0042), usd(limit - spent), usd(spent), usd(CAP));
		else if (memory) System.out.printf(java.util.Locale.ROOT, "Память: с запасом %s, предел запуска %s, уже потрачено за все %s.%n", usd((onlyVoice ? 4 : 8) * 2 * prices.fast().most(5600, 250) + 28 * 0.0025 + 0.6 * prices.transcribeMinute()), usd(limit - spent), usd(spent));
		else System.out.printf(java.util.Locale.ROOT, "Оценка с запасом: %sозвучивание %d готовых итогов %s, всего около %s. Предел на все запуски обеих платных проверок за всё время %s, уже потрачено %s.%n",
			onlyVoice ? "" : "разговор и дом " + usd(house) + ", ", CASES.size(), usd(repeats), usd(house + repeats), usd(CAP), usd(ledger.spent()));
		if (!yes) {
			System.out.println("Ничего не отправлено. Чтобы запустить, добавь --yes.");
			return;
		}
		String env = System.getenv("ISKORKA_OPENAI_API_KEY");
		ApiKey key = new ApiKey(env == null ? "" : env);
		if (key.missing()) {
			System.out.println("Нет переменной окружения ISKORKA_OPENAI_API_KEY.");
			System.exit(2);
		}
		FileChannel lock = FileChannel.open(dir.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
		if (lock.tryLock() == null) {
			System.out.println("Другая платная проверка ещё идёт.");
			System.exit(2);
		}
		double before = ledger.spent();
		Ledger books = ledger;
		Api api = new Api(key, "paid-check");
		Thinker thinker = new Thinker(api, ledger, prices, options.text("model_fast"), options.text("model_master"), "26.4.1", 12_000);
		try {
			if (weak) fresh(() -> new Session(api, key, books, prices, options, List.of(), null), root, WEAK);
			else if (memory) memory(thinker, () -> new Session(api, key, books, prices, options, List.of(), null), root, onlyVoice, List.of(a).contains("--starts"));
			if (!onlyVoice && !memory) {
				System.out.println("1. Чат: просьба, на которую у игрока нет права");
				Outcome no = ask(thinker, Role.TALK, "Построй мне домик");
				result(plan == null && no.done().isEmpty(), "ничего не построено, исход: " + no.kind().title);
				judge(no.kind(), "", no.text());
				System.out.println("2. Голос: «Привет», ответ вслух, потом «Построй здесь маленький домик» той же связью");
				talk(new Session(api, key, books, prices, options, List.of(), request -> ask(thinker, Role.BUILD, request)), root, dir);
				System.out.println("  чат, голос и дом вместе: " + usd(ledger.spent() - before));
			}
			double was = ledger.spent();
			if (!memory) System.out.println("3. Озвучивание готовых итогов, каждый раз в новом разговоре");
			if (!memory) try (var pool = Executors.newFixedThreadPool(3)) {
				for (Case c : CASES) pool.submit(() -> {
					try {
						retell(new Session(api, key, books, prices, options, c.reopened ? List.of(new String[] {"user", c.request}, new String[] {"assistant", "Берусь!"}) : List.of(), request -> c.outcome), c, root);
					} catch (Exception e) {
						result(false, c.outcome.kind().title + ": " + key.clean(e.toString()));
					}
				});
			}
			if (!memory) System.out.println("  озвучивание: " + usd(ledger.spent() - was));
		} catch (Ledger.Empty e) {
			result(false, "остановлено пределом, дальше не проверено");
		} catch (RuntimeException e) {
			result(false, key.clean(e.toString()));
		}
		System.out.println("Потрачено по счёту мода: сейчас " + usd(ledger.spent() - before) + ", за все запуски " + usd(ledger.spent()) + " из " + usd(CAP) + ". Сверь с platform.openai.com → Usage.");
		System.out.println(bad == 0 ? "ВСЁ ПРОШЛО" : "НЕ ПРОШЛО: " + bad);
		System.exit(bad == 0 ? 0 : 1);
	}

	private interface Maker {
		Session make() throws Exception;
	}

	private static final List<String> used = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

	/** Просьба с настоящей памятью, тем же порядком, что в Hub. */
	private static Outcome remembering(Thinker thinker, Memories memory, String text) throws InterruptedException {
		String id = "p" + System.nanoTime();
		used.clear();
		Place here = new Place(new Place.Spot("minecraft:overworld", 0, 64, 0), new Place.Spot("minecraft:overworld", 0, 63, 6), 0);
		String open = memory.begin(WHO, "Zvezda", id, text, here).join();
		Outcome o = thinker.ask(new Thinker.Ask(WHO, Role.BUILD, false, text, Brain.forPlayer(PLACE) + "\nПрава игрока: " + Role.BUILD.title, "", open, true, (tool, args) -> {
			used.add(tool);
			if (!Memories.TOOLS.contains(tool)) return hands(tool, args);
			String answer = memory.tool(WHO, id, tool, args).join();
			System.out.println("    " + tool + " " + args + " → " + answer.lines().findFirst().orElse(""));
			return answer;
		}, () -> false, on -> { }));
		memory.end(WHO, id, o.text(), true).join();
		return o;
	}

	private static void memory(Thinker thinker, Maker voice, Path root, boolean onlyVoice, boolean starts) throws Exception {
		Path tmp = Files.createTempDirectory("iskorka-paid"), world = Files.createDirectories(tmp.resolve("world"));
		Memories memory = new Memories(tmp.resolve("memory"), world, 1 << 20, 1 << 24);
		try {
			if (!onlyVoice) {
			System.out.println("1. Память в чате");
			Outcome o = remembering(thinker, memory, "Искорка, запомни: тут моя секретная база");
			result(used.contains("remember") && o.kind() == Kind.DONE, "«запомни» → «" + o.text() + "»");
			o = remembering(thinker, memory, "Искорка, где моя база?");
			result(used.contains("recall") && has("рядом|здесь|тут|стоишь|0 блок", o.text()), "«где моя база» → «" + o.text() + "»");
			o = remembering(thinker, memory, "Искорка, забудь всё, что обо мне помнишь");
			result(used.contains("forget") && o.kind() == Kind.QUESTION && o.text().contains("?"), "«забудь всё» спрашивает согласие → «" + o.text() + "»");
			o = remembering(thinker, memory, "Искорка, да, забудь");
			result(used.contains("forget") && o.kind() == Kind.DONE, "после «да» стирает → «" + o.text() + "»");
			}
			Session s;
			if (!starts) {
			System.out.println("2. Голос: один разговор, память настоящая");
			s = voice.make();
			try {
				step(s, root, new Case("privet", "", null, "", false));
				for (Case c : TALK) {
					s.mind = c.outcome != null ? ready(c.outcome) : request -> remembering(thinker, memory, request);
					Outcome o = step(s, root, c);
					if (o == null) continue;
					if (c.phrase.equals("zabud")) result(used.contains("forget") && o.kind() == Kind.QUESTION && o.text().contains("?"), "«забудь всё» спрашивает согласие, ничего не стёрто");
					if (c.phrase.equals("da")) result(used.contains("forget") && o.kind() == Kind.DONE, "после «да» стёрто");
				}
			} finally {
				s.close();
			}
			}
			System.out.println("3. Голос: новые разговоры, итоги готовые");
			fresh(voice, root, STARTS);
		} finally {
			memory.stop();
			try (var all = Files.walk(tmp)) {
				for (Path p : all.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
			}
		}
	}

	/** Каждая просьба в новом разговоре, итоги готовые. */
	private static void fresh(Maker voice, Path root, List<Case> cases) throws Exception {
		for (Case c : cases) {
			Session s = voice.make();
			s.mind = ready(c.outcome);
			try {
				step(s, root, c);
			} finally {
				s.close();
			}
		}
	}

	private static Mind ready(Outcome o) {
		return request -> {
			Thread.sleep(2500);
			return o;
		};
	}

	/** Одна реплика и всё, что на неё сказано. Неудача записывается, остальное идёт дальше; кончились деньги — конец. */
	private static Outcome step(Session s, Path root, Case c) throws Exception {
		s.begin(c.phrase);
		try {
			phrase(s.hub, s.line, root.resolve("tests/audio/shared/" + c.phrase + ".wav"));
			if (c.phrase.equals("privet")) {
				aloud("приветствие", s.next(s.said, 40));
				return null;
			}
			String end = s.next(s.report, 40), first = String.join(" / ", s.said);
			starting(c.phrase, first.isEmpty() ? null : first);
			Outcome o = s.outcome.get();
			judge(o.kind(), c.must, end);
			return o;
		} catch (java.util.concurrent.ExecutionException e) {
			if (e.getCause() instanceof Ledger.Empty x) throw x;
			throw e;
		} catch (IllegalStateException e) {
			result(false, c.phrase + ": " + s.key.clean(e.getMessage()));
			System.out.println("    прислал OpenAI:");
			s.events.forEach(x -> System.out.println("      " + x));
			return null;
		} finally {
			// Счёт приходит после слов: закрыть связь раньше — значит записать самую высокую цену.
			Thread.sleep(1500);
		}
	}

	/** Слова перед делом: несколько простых слов, и всё. */
	private static void starting(String what, String said) {
		String s = said == null ? "(молча)" : said;
		result(!has(speech.get("inside").getAsString(), s) && s.split("\\s+").length <= 5, what + ", берясь за дело → «" + s + "»");
	}

	/** Сказанное вслух: о внутренней работе в нём ни слова. */
	private static void aloud(String what, String said) {
		result(!has(speech.get("inside").getAsString(), said), what + " → «" + said + "»");
	}

	private static Outcome ask(Thinker thinker, Role role, String text) throws InterruptedException {
		return thinker.ask(new Thinker.Ask(WHO, role, false, text, Brain.forPlayer(PLACE) + "\nПрава игрока: " + role.title, "", "", false, PaidCheck::hands, () -> false, on -> { }));
	}

	private interface Mind {
		Outcome think(String request) throws InterruptedException;
	}

	/** Один разговор с настоящим голосом. */
	private static final class Session implements VoiceLine.Host {
		final ScheduledExecutorService hub = Executors.newSingleThreadScheduledExecutor();
		final ByteArrayOutputStream sound = new ByteArrayOutputStream();
		final BlockingQueue<String> said = new LinkedBlockingQueue<>(), report = new LinkedBlockingQueue<>();
		final List<String> events = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
		volatile CompletableFuture<Outcome> outcome = new CompletableFuture<>();
		final CompletableFuture<Void> closed = new CompletableFuture<>();
		final VoiceLine line;
		private final ApiKey key;
		Mind mind;
		volatile boolean told;
		private volatile String problem;
		private volatile Ledger.Empty empty;

		Session(Api api, ApiKey key, Ledger ledger, Prices prices, Options options, List<String[]> history, Mind mind) throws Exception {
			this.key = key;
			this.mind = mind;
			line = hub.submit(() -> new VoiceLine(api, key, ledger, prices, WHO, new VoiceLine.Setup(options.text("model_voice"), options.text("model_transcribe"), options.text("voice"), Brain.voice("Zvezda", mind == null), 90), history, this, hub)).get();
			hub.scheduleWithFixedDelay(line::tick, 20, 20, TimeUnit.MILLISECONDS);
		}

		void begin(String phrase) {
			told = false;
			problem = null;
			said.clear();
			report.clear();
			events.clear();
			outcome = new CompletableFuture<>();
		}

		/** Звук и куски слов опускаем, остальное как пришло. */
		@Override public void raw(JsonObject m) {
			String type = m.get("type").getAsString();
			if (type.endsWith(".delta") || type.startsWith("session.") || type.startsWith("rate_limits")) return;
			String line = key.clean(m.toString());
			events.add(line.length() > 900 ? line.substring(0, 900) + "…" : line);
		}

		void tell(String callId, String request, Outcome o) {
			hub.execute(() -> {
				told = true;
				outcome.complete(o);
				try {
					line.tell(callId, request, o);
				} catch (Ledger.Empty e) {
					// Иначе исчерпанный предел проверки выглядел бы как молчание голоса.
					empty = e;
				}
			});
		}

		String next(BlockingQueue<String> from, int seconds) throws InterruptedException {
			for (long end = System.nanoTime() + seconds * 1_000_000_000L; System.nanoTime() < end; ) {
				if (from.poll(200, TimeUnit.MILLISECONDS) instanceof String s) return s;
				if (empty != null) throw empty;
				if (problem != null) throw new IllegalStateException(problem);
			}
			throw new IllegalStateException("ответа голосом нет за " + seconds + " с, до этого сказано: " + said);
		}

		void close() throws Exception {
			hub.submit(line::close).get();
			closed.get(5, TimeUnit.SECONDS);
			hub.shutdownNow();
		}

		@Override public void heard(String text) {
			if (text.isEmpty()) result(false, "ничего не услышала");
		}

		@Override public VoiceLine.Voice voice() {
			return new VoiceLine.Voice() {
				private boolean over;

				@Override public void sound(short[] pcm) { sound.writeBytes(Adpcm.bytes(pcm)); }
				@Override public void complete() { over = true; }
				@Override public int hush() { return 0; }
				@Override public boolean over() { return over; }
			};
		}

		@Override public void said(String text) { (told ? report : said).add(text); }

		@Override public void task(String callId, String request) {
			if (callId == null) System.out.println("    СТРАХОВКА: голос не передал просьбу, передал мод: «" + request + "»");
			Thread.ofVirtual().start(() -> {
				try {
					tell(callId, request, mind.think(request));
				} catch (InterruptedException | RuntimeException e) {
					problem = key.clean(e.toString());
				}
			});
		}

		@Override public void state() { }
		@Override public void failed(RuntimeException why) { if (why instanceof Ledger.Empty e) empty = e; problem = "связь: " + key.clean(why.toString()); }
		@Override public void closed() { closed.complete(null); }
	}

	private static void retell(Session s, Case c, Path root) throws Exception {
		try {
			if (c.reopened) s.tell(null, c.request, c.outcome);
			else phrase(s.hub, s.line, root.resolve("tests/audio/shared/" + c.phrase + ".wav"));
			judge(c.outcome.kind(), c.must, s.next(s.report, 40));
			// Счёт приходит после слов: закрыть связь раньше — значит записать самую высокую цену.
			Thread.sleep(1500);
		} finally {
			s.close();
		}
	}

	private static void talk(Session s, Path root, Path dir) throws Exception {
		try {
			phrase(s.hub, s.line, root.resolve("tests/audio/shared/privet.wav"));
			String hello = s.next(s.said, 40);
			result(!has(speech.get("inside").getAsString(), hello), "привет → «" + hello + "»");
			Thread.sleep(1500);
			phrase(s.hub, s.line, root.resolve("tests/audio/shared/dom.wav"));
			String said = s.next(s.report, 200);
			Outcome o = s.outcome.get();
			result(plan != null && plan.getAsJsonArray("parts").size() >= 3, "план дома: частей " + (plan == null ? 0 : plan.getAsJsonArray("parts").size()));
			result(o.kind() == Kind.DONE && has("дом", o.text()), "итог называет сделанное: " + o.kind().title + ", «" + o.text() + "»");
			judge(o.kind(), "дом", said);
			Thread.sleep(1500);
		} finally {
			s.close();
		}
		byte[] pcm = s.sound.toByteArray();
		AudioSystem.write(new AudioInputStream(new ByteArrayInputStream(pcm), new AudioFormat(Adpcm.RATE, 16, 1, true, false), pcm.length / 2), AudioFileFormat.Type.WAVE, dir.resolve("golos.wav").toFile());
		System.out.printf(java.util.Locale.ROOT, "  голос Искорки, %.1f с: run/paid-check/golos.wav%n", pcm.length / 2.0 / Adpcm.RATE);
		if (plan != null) Files.writeString(dir.resolve("dom.json"), plan.toString());
	}

	private static void phrase(ScheduledExecutorService hub, VoiceLine line, Path wav) throws Exception {
		short[] pcm;
		try (AudioInputStream in = AudioSystem.getAudioInputStream(wav.toFile())) {
			pcm = Adpcm.shorts(in.readAllBytes());
		}
		hub.submit(line::press).get();
		for (int at = 0; at < pcm.length; at += Adpcm.SAMPLES) {
			short[] part = java.util.Arrays.copyOfRange(pcm, at, Math.min(pcm.length, at + Adpcm.SAMPLES));
			hub.execute(() -> line.sound(part));
			Thread.sleep(40);
		}
		hub.submit(() -> line.release(true)).get();
	}
}
