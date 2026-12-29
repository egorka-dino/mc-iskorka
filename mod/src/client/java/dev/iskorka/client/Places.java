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
					yield id != null && Files.exists(world.resolve(MARK)) && Files.readString(world.resolve(MARK)).strip().equals(id);
				} catch (IOException e) {
					yield false;
				}
			}
			case UNKNOWN -> false;
		};
	}

	void enable(Place place, Path world) {
		if (place.kind() == Place.Kind.SERVER) servers.add(place.key());
		if (place.kind() == Place.Kind.WORLD) {
			String id = UUID.randomUUID().toString();
			try {
				Files.writeString(world.resolve(MARK), id);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
			worlds.put(place.key(), id);
		}
		save();
	}

	void disable(Place place) {
		if (place.kind() == Place.Kind.SERVER) servers.remove(place.key());
		if (place.kind() == Place.Kind.WORLD) worlds.remove(place.key());
		save();
	}
}
