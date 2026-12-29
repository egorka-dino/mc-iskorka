package dev.iskorka.shared.memory;

import dev.iskorka.IskorkaCore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * По чему мир узнаёт свою память: метка лежит в папке самого мира. Новый мир под прежним именем её не имеет и начинает с чистого листа,
 * переименованный — сохраняет, копия рядом с настоящим получает свою.
 */
final class WorldMark {
	static final String MARK = "iskorka-server.id";
	/** В папке памяти: чья она, словами. По ней же владелец сервера найдёт нужную. */
	static final String ABOUT = "world.txt";

	private WorldMark() {}

	/** Папка памяти этого мира. */
	static Path folder(Path world, Path root) throws IOException {
		String name = world.getFileName().toString(), id = read(world.resolve(MARK));
		if (id != null && !id.matches("[0-9a-f-]{36}")) {
			id = lastKnown(root, name);
			IskorkaCore.LOG.warn("Метка мира {} испорчена, {}", MARK, id == null ? "память начинается заново, прежняя осталась на диске" : "мир узнан по имени папки");
			if (id != null) write(world.resolve(MARK), id);
		}
		if (id != null) {
			String owner = read(root.resolve(id).resolve(ABOUT));
			if (owner != null && !owner.equals(name) && owner.matches("[^/\\\\]+") && id.equals(read(world.resolveSibling(owner).resolve(MARK)))) id = null;
		}
		if (id == null) write(world.resolve(MARK), id = UUID.randomUUID().toString());
		Path dir = root.resolve(id);
		Files.createDirectories(dir);
		Memory.own(dir, true);
		if (!name.equals(read(dir.resolve(ABOUT)))) write(dir.resolve(ABOUT), name);
		else Files.setLastModifiedTime(dir.resolve(ABOUT), FileTime.fromMillis(System.currentTimeMillis()));
		return dir;
	}

	/** Папка памяти, с которой мир с таким именем работал последним. */
	private static String lastKnown(Path root, String name) throws IOException {
		List<Path> all;
		try (Stream<Path> s = Files.list(root)) {
			all = s.filter(p -> p.getFileName().toString().matches("[0-9a-f-]{36}")).toList();
		}
		Comparator<Path> byTime = Comparator.comparingLong(p -> p.resolve(ABOUT).toFile().lastModified());
		Path best = null;
		for (Path p : all) if (name.equals(read(p.resolve(ABOUT))) && (best == null || byTime.compare(p, best) > 0)) best = p;
		return best == null ? null : best.getFileName().toString();
	}

	private static String read(Path file) throws IOException {
		return Files.isRegularFile(file) ? new String(Files.readAllBytes(file), StandardCharsets.UTF_8).strip() : null;
	}

	private static void write(Path file, String text) throws IOException {
		Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
		Files.writeString(tmp, text + "\n");
		Memory.replace(tmp, file);
	}
}
