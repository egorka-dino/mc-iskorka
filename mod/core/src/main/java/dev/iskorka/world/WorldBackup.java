package dev.iskorka.world;

import dev.iskorka.Config;
import dev.iskorka.IskorkaCore;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.world.level.storage.LevelResource;

/** Копия мира: перед первым включением и перед тем, что обычная отмена не вернёт. */
public final class WorldBackup {
	private static final String DATED = "\\d{4}-\\d\\d-\\d\\d_\\d\\d-\\d\\d-\\d\\d";
	private static final String FIRST = "before-iskorka-";
	private static final DateTimeFormatter NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
	private final MinecraftServer server;
	private final Path world;
	private final Path dir;
	private final long limit;
	private CompletableFuture<String> running;
	private String last;
	private long lastAt;

	public WorldBackup(MinecraftServer server, Path dir) {
		this(server, dir, Long.MAX_VALUE);
	}

	/** limit — мир больше этого не копируется: на хостинге место не бесконечное. Рискованное тогда просто не выполняется. */
	public WorldBackup(MinecraftServer server, Path dir, long limit) {
		this.limit = limit;
		this.server = server;
		this.dir = dir.toAbsolutePath().normalize();
		world = world(server);
	}

	public static Path world(MinecraftServer server) {
		return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
	}

	public Path dir() {
		return dir;
	}

	/** Копия перед первым включением: хранится, пока её не удалят вручную. */
	public CompletableFuture<String> first() {
		return make(FIRST + LocalDateTime.now().format(NAME));
	}

	/** Имя свежей копии. Недавняя подходит и для следующих команд. Ошибка — значит рискованное выполнять нельзя. */
	public CompletableFuture<String> ensure() {
		if (running != null && !running.isDone()) return running;
		if (last != null && System.nanoTime() - lastAt < Config.BACKUP_EVERY_SECONDS * 1_000_000_000L && Files.isDirectory(dir.resolve(last))) return CompletableFuture.completedFuture(last);
		return make(LocalDateTime.now().format(NAME));
	}

	private CompletableFuture<String> make(String name) {
		long start = System.nanoTime();
		server.saveEverything(true, true, true);
		// Пока копируем, игра не должна дописывать файлы мира.
		for (ServerLevel l : server.getAllLevels()) l.noSave = true;
		running = CompletableFuture.supplyAsync(() -> {
			copy(name);
			return name;
		}, Util.ioPool()).whenCompleteAsync((x, e) -> {
			for (ServerLevel l : server.getAllLevels()) l.noSave = false;
			if (e != null) {
				IskorkaCore.LOG.error("Копия мира не получилась: {}", e.toString());
				return;
			}
			last = name;
			lastAt = System.nanoTime();
			IskorkaCore.LOG.info("Копия мира {} за {} мс", name, (lastAt - start) / 1_000_000);
		}, server).handle((x, e) -> {
			if (e != null) throw new IllegalStateException("ничего не выполнено: перед этим нужна копия мира, а она не получилась" + (e.getCause() instanceof TooBig ? ", потому что мир больше предела в настройках" : ""));
			return x;
		});
		return running;
	}

	/** Мир закрывается: копия должна закончиться раньше, чем игра начнёт дописывать файлы. */
	public void settle() {
		CompletableFuture<String> copying = running;
		if (copying != null) server.managedBlock(copying::isDone);
	}

	/** Все копии этого мира, свежие сверху. */
	public static List<String> list(Path dir) {
		if (!Files.isDirectory(dir)) return List.of();
		try (Stream<Path> s = Files.list(dir)) {
			return s.map(p -> p.getFileName().toString()).filter(n -> n.matches("(" + FIRST + ")?" + DATED)).sorted(Comparator.comparing((String n) -> n.replace(FIRST, "")).reversed()).toList();
		} catch (IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
	}

	/** Копия, сделанная перед первым включением. */
	public static boolean isFirst(String name) {
		return name.startsWith(FIRST);
	}

	public static String time(String name) {
		return name.replace(FIRST, "");
	}

	public static void clone(Path from, Path to) throws IOException, InterruptedException {
		if (!System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("mac")) {
			copyTree(from, to);
			return;
		}
		// cp -c на APFS не дублирует данные: копия мгновенная и почти не занимает места.
		Process p = new ProcessBuilder("/bin/cp", "-cR", from.toString(), to.toString()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
		if (!p.waitFor(100, TimeUnit.SECONDS)) {
			p.destroyForcibly();
			throw new IOException("копирование не уложилось во время");
		}
		if (p.exitValue() != 0) throw new IOException("cp вернул " + p.exitValue());
		Files.deleteIfExists(to.resolve("session.lock"));
	}

	private static final class TooBig extends RuntimeException {
		TooBig(long bytes) {
			super("мир занимает " + (bytes >> 20) + " МБ, это больше предела");
		}
	}

	private static long size(Path root) throws IOException {
		long[] sum = {0};
		Files.walkFileTree(root, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
				sum[0] += a.size();
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(Path f, IOException e) {
				return FileVisitResult.CONTINUE;
			}
		});
		return sum[0];
	}

	/** Там, где нет APFS: обычное копирование. session.lock держит сама игра, и копии он не нужен. */
	static void copyTree(Path from, Path to) throws IOException {
		Files.walkFileTree(from, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) throws IOException {
				Files.createDirectories(to.resolve(from.relativize(d).toString()));
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
				if (!f.getFileName().toString().equals("session.lock")) Files.copy(f, to.resolve(from.relativize(f).toString()), StandardCopyOption.COPY_ATTRIBUTES);
				return FileVisitResult.CONTINUE;
			}
		});
	}

	private static void delete(Path root) throws IOException {
		try (Stream<Path> s = Files.walk(root)) {
			for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
		}
	}

	private void copy(String name) {
		Path part = dir.resolve(name + ".part");
		try {
			if (limit < Long.MAX_VALUE && size(world) > limit) throw new TooBig(size(world));
			// Остаток прошлой копии, которую прервали.
			if (Files.exists(part)) delete(part);
			Files.createDirectories(dir);
			clone(world, part);
			Files.move(part, dir.resolve(name), StandardCopyOption.ATOMIC_MOVE);
			prune(dir, Config.MAX_BACKUPS);
		} catch (IOException e) {
			throw new java.io.UncheckedIOException(e);
		} catch (InterruptedException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Удаляет только собственные копии с именем-датой: миры, отложенные при откате, остаются. */
	public static void prune(Path dir, int keep) throws IOException {
		List<Path> all;
		try (Stream<Path> s = Files.list(dir)) {
			all = s.filter(p -> p.getFileName().toString().matches(DATED + "(\\.part)?")).sorted().toList();
		}
		for (Path old : all.subList(0, Math.max(0, all.size() - keep))) {
			delete(old);
		}
	}
}
