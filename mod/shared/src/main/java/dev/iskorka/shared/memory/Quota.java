package dev.iskorka.shared.memory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Сколько памяти можно одному игроку и всему серверу. Считает все файлы памяти, и прежних миров тоже. Только поток памяти. */
final class Quota {
	/** Меньше диск всё равно не выделяет: тысяча крошечных файлов места занимает немало. */
	private static final long LEAST = 4096;
	private final long perPlayer, perServer;
	private final Map<Path, Long> files = new HashMap<>();
	private long total;

	Quota(long perPlayer, long perServer) {
		this.perPlayer = perPlayer;
		this.perServer = perServer;
	}

	void scan(Path root) throws IOException {
		if (!Files.isDirectory(root)) return;
		List<Path> all;
		try (Stream<Path> s = Files.walk(root, 2)) {
			all = s.filter(p -> p.toString().endsWith(".jsonl") || p.toString().endsWith(".broken")).filter(Files::isRegularFile).toList();
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
		for (Path p : all) set(p, Files.size(p));
	}

	/** size 0 — файла больше нет. */
	void set(Path file, long size) {
		long now = size == 0 ? 0 : Math.max(LEAST, size);
		Long was = now == 0 ? files.remove(file) : files.put(file, now);
		total += now - (was == null ? 0 : was);
	}

	/**
	 * Сколько байт может занять файл после записи. Место на сервере кончилось — расти нельзя, но уже записанное ради этого не стирается.
	 * file — null, если память живёт только до перезапуска.
	 */
	long room(Path file) {
		if (file == null) return perPlayer;
		long mine = files.getOrDefault(file, 0L), left = perServer - total + mine;
		return Math.min(perPlayer, left < LEAST && mine == 0 ? 0 : Math.max(mine, left));
	}

	/** Упёрлись не в предел игрока, а в общий. */
	boolean full() {
		return perServer - total < LEAST;
	}
}
