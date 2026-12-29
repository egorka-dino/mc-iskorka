package dev.iskorka.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import net.fabricmc.loader.api.FabricLoader;

/** Где Искорка разрешена: iskorka/places.json в папке игры. По умолчанию нигде; меняет только меню в игре. */
final class Places {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private static final Path FILE = FabricLoader.getInstance().getGameDir().resolve("iskorka/places.json");
	private static final String MARK = "iskorka.id";

	/** Папка мира → метка, лежащая в самом мире. Новый мир в папке с прежним именем или чужой скачанный мир разрешения не наследуют. */
	private Map<String, String> worlds = new TreeMap<>();
	private Set<String> servers = new TreeSet<>();
	/** То же, но не забывается при выключении: по этой метке мир узнаёт свою память, когда Искорку включат снова. */
	private Map<String, String> known = new TreeMap<>();

	static Places load() {
		try {
			Places s = Files.exists(FILE) ? GSON.fromJson(Files.readString(FILE), Places.class) : null;
			return s == null ? new Places() : s;
		} catch (IOException | RuntimeException e) {
			// Испорченный файл — не повод включаться без спроса.
			return new Places();
		}
	}

	private void save() {
		try {
			Files.createDirectories(FILE.getParent());
			Files.writeString(FILE, GSON.toJson(this));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	boolean enabled(Place place, Path world) {
		return switch (place.kind()) {
			case PROTOTYPE -> true;
			case SERVER -> servers.contains(place.key());
			case WORLD -> {
				String id = worlds.get(place.key());
				try {
					yield id != null && id.equals(mark(world));
				} catch (IOException e) {
					yield false;
				}
			}
			case UNKNOWN -> false;
		};
	}

	private static String mark(Path world) throws IOException {
		Path file = world.resolve(MARK);
		return Files.exists(file) ? Files.readString(file).strip() : null;
	}

	/** Файл долгой памяти этого места; null — место в следующий раз не узнать, поэтому на диск не пишем. */
	Path memory(Place place) {
		String name = switch (place.kind()) {
			case WORLD -> worlds.get(place.key()) instanceof String id && id.matches("[0-9a-f-]{36}") ? "world-" + id : null;
			case SERVER -> "server-" + place.key().replaceAll("[^a-z0-9.-]", "_") + "-" + Integer.toHexString(place.key().hashCode());
			case PROTOTYPE, UNKNOWN -> null;
		};
		return name == null ? null : FILE.resolveSibling("memory").resolve(name + ".jsonl").toAbsolutePath().normalize();
	}

	void enable(Place place, Path world) {
		if (place.kind() == Place.Kind.SERVER) servers.add(place.key());
		if (place.kind() == Place.Kind.WORLD) {
			String id = worlds.getOrDefault(place.key(), known.get(place.key()));
			try {
				// Копия мира лежит в другой папке, а новый мир в прежней папке метки не имеет: им достанется новая.
				if (id == null || !id.equals(mark(world))) Files.writeString(world.resolve(MARK), id = UUID.randomUUID().toString());
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
			worlds.put(place.key(), id);
			known.put(place.key(), id);
		}
		save();
	}

	void disable(Place place) {
		if (place.kind() == Place.Kind.SERVER) servers.remove(place.key());
		if (place.kind() == Place.Kind.WORLD && worlds.remove(place.key()) instanceof String id) known.put(place.key(), id);
		save();
	}
}
