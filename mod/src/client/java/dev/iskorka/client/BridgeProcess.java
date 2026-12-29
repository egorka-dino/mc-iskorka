package dev.iskorka.client;

import dev.iskorka.Config;
import dev.iskorka.Options;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Мост как дочерний процесс игры. Первый раз ставит ему Python в папку игры (iskorka/), дальше только запускает.
 * Один мир — один процесс: разговор в другой мир не переходит, а долгая память у каждого места в своём файле. Если игра упадёт, мост закроется сам,
 * потому что закроется его стандартный ввод.
 */
final class BridgeProcess {
	private static final Logger LOG = LoggerFactory.getLogger("iskorka-bridge");
	private static final String UV_VERSION = "0.14.0";
	private static final Map<String, String> UV = Map.of(
		"aarch64", "9f29a3f22aff771cb5695eb5e3f77e359177e6d09ea0278b0aa3928ec6b63fb1",
		"x86_64", "07fdb9ee2c47f75a690aa112499a47795d16f4d4c6003e1fb039d129a7f75f45");
	private static final List<String> SOURCES = List.of("__init__.py", "__main__.py", "app.py", "codex.py", "diary.py", "memory.py", "prompts.json", "prompts.py", "thinker.py", "tools.json", "tools.py", "voice.py", "words.py");
	private static final int QUICK_FAILS = 3;

	static final String NO_CODEX = "Не найдена программа Codex. Открой Терминал, установи её командой «brew install --cask codex» (или по инструкции на developers.openai.com/codex/cli), затем выполни «codex login» и войди в ChatGPT. После этого включи Искорку ещё раз.";

	private final Path home = FabricLoader.getInstance().getGameDir().toAbsolutePath().normalize().resolve("iskorka");
	private final Path run = home.resolve("run");
	/** Две игры из одной папки не должны перехватывать мост друг у друга. */
	private final Path link = run.resolve("bridge-" + ProcessHandle.current().pid() + ".json");
	private final Path memory;
	private final String title;
	private final Consumer<String> progress;
	private final Consumer<String> failed;
	private volatile boolean stopped;
	private volatile Process process;
	private Thread thread;

	/** memory — файл долгой памяти, null — помнить только до выхода; progress — что происходит сейчас, пустая строка — готово; failed — почему не вышло и что сделать. */
	BridgeProcess(Path memory, String title, Consumer<String> progress, Consumer<String> failed) {
		this.memory = memory;
		this.title = title;
		this.progress = progress;
		this.failed = failed;
	}

	Path linkFile() {
		return link;
	}

	void start() {
		thread = Thread.ofPlatform().daemon().name("iskorka-bridge").start(this::work);
	}

	void stop() {
		stopped = true;
		Process p = process;
		if (p != null) closeInput(p);
		thread.interrupt();
	}

	/** Игра закрывается: дождаться, чтобы после неё не осталось процессов. */
	void stopAndWait() {
		Process p = process;
		stop();
		if (p == null) return;
		try {
			if (!p.waitFor(6, TimeUnit.SECONDS)) p.destroyForcibly();
		} catch (InterruptedException e) {
			p.destroyForcibly();
		}
	}

	private static void closeInput(Process p) {
		try {
			p.getOutputStream().close();
		} catch (IOException e) {
			p.destroy();
		}
	}

	private void work() {
		try {
			if (!System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("mac")) throw new IOException("Личная Искорка пока работает только на Mac.");
			String fake = Config.TEST ? System.getProperty("iskorka.codexCommand") : null;
			Path codex = fake != null ? null : findCodex();
			if (fake == null && codex == null) throw new IOException(NO_CODEX);
			Path python = prepare();
			Path sources = unpack();
			progress.accept("");
			int fails = 0;
			while (!stopped) {
				long t0 = System.nanoTime();
				int code = runOnce(python, sources, codex, fake);
				if (stopped) return;
				fails = System.nanoTime() - t0 < 20_000_000_000L ? fails + 1 : 1;
				LOG.warn("Мост закрылся с кодом {}, запускаю снова", code);
				if (fails >= QUICK_FAILS) throw new IOException("Мост Искорки не запускается. Подробности в файле logs/iskorka-bridge.log. Попробуй выключить и включить Искорку.");
				Thread.sleep(1000);
			}
		} catch (InterruptedException e) {
			// Остановили посреди подготовки: незаконченное доделается в следующий раз.
		} catch (Exception e) {
			LOG.error("Мост не запущен", e);
			if (!stopped) failed.accept(e instanceof IOException && e.getMessage() != null ? e.getMessage() : "Не вышло подготовить мост: " + e);
		} finally {
			Process p = process;
			if (p != null && p.isAlive()) closeInput(p);
		}
	}

	private int runOnce(Path python, Path sources, Path codex, String fake) throws IOException, InterruptedException {
		Files.createDirectories(run);
		Files.deleteIfExists(link);
		List<String> cmd = new ArrayList<>(List.of(python.toString(), "-m", "iskorka", "--run-dir", run.toString(), "--link-file", link.toString(), "--with-parent"));
		Options o = Options.get();
		cmd.addAll(List.of("--pitch", o.text("voice_pitch"), "--idle-seconds", o.text("silence_seconds"), "--limit-percent", o.text("limit_percent"),
			"--fast-model", o.text("model_fast"), "--master-model", o.text("model_master"), "--max-blocks", o.text("max_build_blocks"), "--history-lines", o.text("history_lines")));
		if (memory != null) cmd.addAll(List.of("--memory-file", memory.toString(), "--memory-title=" + title));
		if (fake != null) cmd.addAll(List.of("--codex-cmd", fake));
		else cmd.addAll(List.of("--codex", codex.toString()));
		File log = FabricLoader.getInstance().getGameDir().resolve("logs/iskorka-bridge.log").toFile();
		ProcessBuilder b = command(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log));
		b.environment().put("PYTHONPATH", sources.toString());
		if (codex != null) b.environment().merge("PATH", codex.toAbsolutePath().getParent().toString(), (was, more) -> was + ":" + more);
		// Журнал растёт сеансами; старое больше нескольких мегабайт никому не нужно.
		if (log.length() > 4_000_000) Files.delete(log.toPath());
		Process p = process = b.start();
		LOG.info("Мост запущен, pid {}", p.pid());
		if (stopped) closeInput(p);
		return p.waitFor();
	}

	/** Окружение без ключей и адресов OpenAI: только подписка. */
	private ProcessBuilder command(List<String> cmd) {
		ProcessBuilder b = new ProcessBuilder(cmd).directory(home.toFile());
		b.environment().keySet().removeIf(k -> k.startsWith("OPENAI_") || k.startsWith("CODEX_API") || k.startsWith("PYTHON") || k.startsWith("UV_"));
		// Codex, поставленный через npm, — скрипт для node: игра из лаунчера не знает, где он лежит.
		b.environment().merge("PATH", "/opt/homebrew/bin:/usr/local/bin", (was, more) -> was + ":" + more);
		b.environment().put("UV_PYTHON_INSTALL_DIR", home.resolve("python").toString());
		b.environment().put("UV_CACHE_DIR", home.resolve("cache").toString());
		b.environment().put("PYTHONDONTWRITEBYTECODE", "1");
		return b;
	}

	/** Игра, запущенная из лаунчера, не видит PATH терминала, поэтому смотрим обычные места сами. */
	private Path findCodex() throws IOException {
		List<String> places = new ArrayList<>();
		String own = Options.get().text("codex_path");
		if (!own.isBlank()) {
			Path p = Path.of(own.startsWith("~/") ? System.getProperty("user.home") + own.substring(1) : own);
			if (!Files.isExecutable(p) || Files.isDirectory(p)) throw new IOException("По пути codex_path из config/iskorka.yaml программы нет: " + own + ". Исправь путь или оставь его пустым, потом войди в мир заново.");
			return p;
		}
		String user = System.getProperty("user.home");
		for (String dir : (System.getenv().getOrDefault("PATH", "") + ":" + user + "/.local/bin:/opt/homebrew/bin:/usr/local/bin").split(":")) if (!dir.isBlank()) places.add(dir + "/codex");
		for (String p : places) if (Files.isExecutable(Path.of(p)) && !Files.isDirectory(Path.of(p))) return Path.of(p);
		return null;
	}

	// ---------- первая подготовка

	private Path prepare() throws IOException, InterruptedException {
		String lock = resource("requirements.lock");
		Path venv = home.resolve("venv"), python = venv.resolve("bin/python"), ready = home.resolve("ready");
		String mark = UV_VERSION + " " + sha256(lock.getBytes(StandardCharsets.UTF_8));
		if (Files.isExecutable(python) && Files.exists(ready) && Files.readString(ready).equals(mark)) return python;
		Files.createDirectories(home);
		Files.deleteIfExists(ready);
		Path uv = uv();
		tool("Шаг 2 из 3: ставлю Python", uv.toString(), "venv", "--clear", "--managed-python", "--python", "3.12", venv.toString());
		Path list = home.resolve("requirements.lock");
		Files.writeString(list, lock);
		tool("Шаг 3 из 3: ставлю библиотеки для голоса", uv.toString(), "pip", "install", "--require-hashes", "--python", python.toString(), "-r", list.toString());
		delete(home.resolve("cache"));
		Files.writeString(ready, mark);
		return python;
	}

	private Path uv() throws IOException, InterruptedException {
		String arch = System.getProperty("os.arch").equals("aarch64") ? "aarch64" : "x86_64";
		Path uv = home.resolve("uv-" + UV_VERSION);
		if (Files.isExecutable(uv)) return uv;
		String name = "uv-" + arch + "-apple-darwin";
		Path archive = home.resolve("uv.tar.gz");
		HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
		HttpResponse<InputStream> r = http.send(HttpRequest.newBuilder(URI.create("https://github.com/astral-sh/uv/releases/download/" + UV_VERSION + "/" + name + ".tar.gz")).build(), HttpResponse.BodyHandlers.ofInputStream());
		if (r.statusCode() != 200) throw new IOException("Не скачался установщик Python (ответ " + r.statusCode() + "). Проверь интернет и включи Искорку ещё раз.");
		long size = r.headers().firstValueAsLong("content-length").orElse(0), got = 0;
		try (InputStream in = r.body(); OutputStream out = Files.newOutputStream(archive)) {
			byte[] buf = new byte[1 << 16];
			for (int n; (n = in.read(buf)) > 0; ) {
				if (stopped) throw new InterruptedException();
				out.write(buf, 0, n);
				got += n;
				progress.accept("Шаг 1 из 3: скачиваю установщик" + (size > 0 ? ", " + got * 100 / size + "%" : ""));
			}
		}
		if (!sha256(Files.readAllBytes(archive)).equals(UV.get(arch))) {
			Files.delete(archive);
			throw new IOException("Скачанный установщик повреждён или подменён, не запускаю его. Попробуй ещё раз позже.");
		}
		tool("Шаг 1 из 3: распаковываю", "/usr/bin/tar", "xzf", archive.toString(), "-C", home.toString());
		Files.move(home.resolve(name).resolve("uv"), uv, StandardCopyOption.REPLACE_EXISTING);
		delete(home.resolve(name));
		Files.delete(archive);
		return uv;
	}

	/** Запускает шаг подготовки и показывает его последнюю строку вместе с прошедшим временем. */
	private void tool(String what, String... cmd) throws IOException, InterruptedException {
		Path log = home.resolve("prepare.log");
		Process p = command(List.of(cmd)).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
		p.getOutputStream().close();
		long t0 = System.nanoTime();
		try {
			while (!p.waitFor(500, TimeUnit.MILLISECONDS)) progress.accept(what + ", " + (System.nanoTime() - t0) / 1_000_000_000L + " с");
		} finally {
			if (p.isAlive()) p.destroy();
		}
		if (p.exitValue() != 0) throw new IOException(what + ": не получилось. Проверь интернет и место на диске, потом включи Искорку ещё раз. Подробности в iskorka/prepare.log");
	}

	private Path unpack() throws IOException {
		Path dir = home.resolve("bridge/iskorka");
		Files.createDirectories(dir);
		for (String name : SOURCES) Files.writeString(dir.resolve(name), resource("iskorka/" + name));
		return dir.getParent();
	}

	private static String resource(String name) throws IOException {
		try (InputStream in = BridgeProcess.class.getResourceAsStream("/iskorka-bridge/" + name)) {
			if (in == null) throw new IOException("В моде нет файла " + name + ", скачай его заново.");
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private static String sha256(byte[] data) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static void delete(Path root) throws IOException {
		if (!Files.exists(root)) return;
		try (Stream<Path> s = Files.walk(root)) {
			for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
		}
	}
}
