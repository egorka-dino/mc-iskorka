package dev.iskorka.rules;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.iskorka.Config;
import dev.iskorka.world.WorldBackup;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.metadata.pack.PackFormat;
import net.minecraft.world.level.storage.LevelResource;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.slf4j.LoggerFactory;

/**
 * Правила мира: каждое — отдельный датапак world/datapacks/iskorka_<имя>. Перечитывание — то же,
 * что /minecraft:reload. Если игра ругается на файлы правила, возвращается прежняя версия.
 */
public final class RulePacks {
	private static final org.slf4j.Logger LOG = LoggerFactory.getLogger("iskorka-rules");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private static final String PREFIX = "iskorka_";

	public record Rule(String name, String title, boolean enabled, String unload) {}

	private final MinecraftServer server;
	private final Path packs;
	private final WorldBackup backup;
	private CompletableFuture<?> running = CompletableFuture.completedFuture(null);

	public RulePacks(MinecraftServer server, WorldBackup backup) {
		this.server = server;
		this.backup = backup;
		this.packs = server.getWorldPath(LevelResource.DATAPACK_DIR).toAbsolutePath().normalize();
	}

	public List<Rule> list() {
		if (!Files.isDirectory(packs)) return List.of();
		Collection<String> selected = server.getPackRepository().getSelectedIds();
		try (Stream<Path> dirs = Files.list(packs)) {
			List<Rule> out = new ArrayList<>();
			for (Path d : dirs.sorted().toList()) {
				Path meta = d.resolve("iskorka.json");
				if (!d.getFileName().toString().startsWith(PREFIX) || !Files.exists(meta)) continue;
				JsonObject m = JsonParser.parseString(Files.readString(meta)).getAsJsonObject();
				String name = d.getFileName().toString().substring(PREFIX.length());
				out.add(new Rule(name, m.get("title").getAsString(), selected.contains(packId(name)), m.get("unload").getAsString()));
			}
			return out;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	public Rule find(String name) {
		return list().stream().filter(r -> r.name.equals(name)).findFirst()
			.orElseThrow(() -> new IllegalArgumentException("нет правила '" + name + "'. Есть: " + list().stream().map(Rule::name).toList()));
	}

	public String read(String name) {
		find(name);
		StringBuilder sb = new StringBuilder();
		Path dir = dir(name);
		try (Stream<Path> files = Files.walk(dir)) {
			for (Path f : files.filter(Files::isRegularFile).sorted().toList()) sb.append("=== ").append(dir.relativize(f)).append('\n').append(Files.readString(f)).append('\n');
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return sb.toString();
	}

	/** Ставит правило. Будущее завершается ошибкой, если игра его не приняла; прежняя версия уже возвращена. */
	public CompletableFuture<Path> install(RuleSpec spec) {
		boolean fresh = !Files.exists(dir(spec.name()));
		if (fresh && list().size() >= Config.MAX_RULES) return CompletableFuture.failedFuture(new IllegalStateException("правил уже " + Config.MAX_RULES + ", сначала удали лишнее"));
		return backup.ensure().thenComposeAsync(x -> {
			boolean wasEnabled = !fresh && find(spec.name()).enabled;
			Path old = stash(spec.name());
			write(spec);
			return reload(spec.name(), true).thenComposeAsync(problems -> {
				if (problems.isEmpty()) return CompletableFuture.completedFuture(old);
				LOG.warn("Правило {} не принято игрой, откат: {}", spec.name(), problems);
				return restore(spec.name(), old, wasEnabled).thenApply(y -> {
					throw new IllegalStateException("игра не приняла датапак, прежняя версия возвращена:\n" + String.join("\n", problems));
				});
			}, server);
		}, server);
	}

	public CompletableFuture<Void> setEnabled(String name, boolean enabled) {
		Rule rule = find(name);
		if (!enabled && rule.enabled && !rule.unload.isEmpty()) runFunction(rule.unload);
		return reload(name, enabled).thenAccept(problems -> {
			if (!problems.isEmpty()) throw new IllegalStateException(String.join("\n", problems));
		});
	}

	/** Убирает правило в архив; возвращает путь архива, чтобы удаление можно было отменить. */
	public CompletableFuture<Path> remove(String name) {
		return setEnabled(name, false).thenApplyAsync(x -> stash(name), server).thenCompose(old -> reload(name, false).thenApply(y -> old));
	}

	/** Возврат к архивной версии (old == null — правила раньше не было). */
	public CompletableFuture<Void> restore(String name, Path old, boolean enabled) {
		if (Files.exists(dir(name))) {
			Rule now = find(name);
			if (now.enabled && !now.unload.isEmpty()) runFunction(now.unload);
			stash(name);
		}
		if (old != null) {
			try {
				Files.move(old, dir(name));
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}
		return reload(name, old != null && enabled).thenAccept(p -> { });
	}

	private void runFunction(String id) {
		server.getFunctions().get(net.minecraft.resources.Identifier.parse(id))
			.ifPresent(f -> server.getFunctions().execute(f, server.getFunctions().getGameLoopSender()));
	}

	private Path dir(String name) {
		Path d = packs.resolve(PREFIX + name).normalize();
		if (!d.getParent().equals(packs)) throw new IllegalArgumentException("недопустимое имя");
		return d;
	}

	private static String packId(String name) {
		return "file/" + PREFIX + name;
	}

	private Path stash(String name) {
		Path from = dir(name);
		if (!Files.exists(from)) return null;
		try {
			Path archive = backup.dir().resolve("rules-archive");
			Files.createDirectories(archive);
			Path to = archive.resolve(name + "-" + System.nanoTime());
			return Files.move(from, to);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private void write(RuleSpec s) {
		try {
			Path dir = dir(s.name());
			PackFormat f = SharedConstants.getCurrentVersion().packVersion(PackType.SERVER_DATA);
			JsonArray version = new JsonArray();
			version.add(f.major());
			version.add(f.minor());
			JsonObject pack = new JsonObject(), root = new JsonObject(), meta = new JsonObject();
			pack.addProperty("description", "Искорка: " + s.title());
			pack.add("min_format", version);
			pack.add("max_format", version);
			root.add("pack", pack);
			save(dir.resolve("pack.mcmeta"), GSON.toJson(root));
			meta.addProperty("title", s.title());
			meta.addProperty("unload", s.unload());
			save(dir.resolve("iskorka.json"), GSON.toJson(meta));
			for (var e : s.files().entrySet()) save(dir.resolve("data/iskorka").resolve(e.getKey()), e.getValue());
			if (!s.tick().isEmpty()) save(dir.resolve("data/minecraft/tags/function/tick.json"), "{\"values\":[\"" + s.tick() + "\"]}");
			if (!s.load().isEmpty()) save(dir.resolve("data/minecraft/tags/function/load.json"), "{\"values\":[\"" + s.load() + "\"]}");
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static void save(Path p, String text) throws IOException {
		Files.createDirectories(p.getParent());
		Files.writeString(p, text);
	}

	/** Перечитать ресурсы; возвращает жалобы игры на пространство iskorka. */
	private CompletableFuture<List<String>> reload(String name, boolean enable) {
		server.getPackRepository().reload();
		Set<String> ids = new LinkedHashSet<>(server.getPackRepository().getSelectedIds());
		if (enable) ids.add(packId(name));
		else ids.remove(packId(name));
		ids.removeIf(id -> !server.getPackRepository().isAvailable(id));
		if (enable && !ids.contains(packId(name))) return CompletableFuture.completedFuture(List.of("игра не увидела датапак " + packId(name)));
		Capture capture = new Capture();
		capture.attach();
		// Не из серверного потока: иначе reloadResources остановит тики до конца чтения.
		CompletableFuture<List<String>> done = CompletableFuture.supplyAsync(() -> server.reloadResources(ids)).thenCompose(f -> f).handleAsync((ok, error) -> {
			capture.detach();
			List<String> problems = new ArrayList<>(capture.lines);
			if (error != null) problems.add("перечитывание не удалось: " + error);
			LOG.info("Ресурсы перечитаны без перезапуска: {} {}, жалоб: {}", name, enable ? "включено" : "выключено", problems.size());
			return problems;
		}, server);
		running = done;
		return done;
	}

	/** Мир закрывается: дождаться начатого перечитывания, иначе датапак останется непроверенным. */
	public void settle() {
		long until = System.nanoTime() + 20_000_000_000L;
		server.managedBlock(() -> running.isDone() || System.nanoTime() > until);
	}

	private static final class Capture extends AbstractAppender {
		final List<String> lines = java.util.Collections.synchronizedList(new ArrayList<>());

		Capture() {
			super("iskorka-reload-" + System.nanoTime(), null, null, true, Property.EMPTY_ARRAY);
		}

		void attach() {
			start();
			((Logger) LogManager.getRootLogger()).addAppender(this);
		}

		void detach() {
			((Logger) LogManager.getRootLogger()).removeAppender(this);
			stop();
		}

		@Override
		public void append(LogEvent e) {
			if (!e.getLevel().isMoreSpecificThan(Level.WARN) || e.getLoggerName().startsWith("iskorka")) return;
			String text = e.getMessage().getFormattedMessage();
			for (Throwable t = e.getThrown(); t != null; t = t.getCause()) text += " | " + t.getMessage();
			if (!text.contains("iskorka") || lines.size() >= 20) return;
			// Модели нужна причина, а не стек вызовов.
			String brief = text.lines().filter(l -> !l.startsWith("\tat ") && !l.startsWith("\t...")).distinct().collect(java.util.stream.Collectors.joining("\n"));
			lines.add(brief.length() > 1500 ? brief.substring(0, 1500) : brief);
		}
	}
}
