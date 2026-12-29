package dev.iskorka.client;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Чья память достанется миру: у одноимённых, скопированных и заново созданных она своя, у прежнего — прежняя. */
class PlacesTest {
	private static final Place HOME = new Place(Place.Kind.WORLD, "Мир", "мир «Мир»"), TWIN = new Place(Place.Kind.WORLD, "Мир (1)", "мир «Мир»");

	@AfterEach
	void clean() throws Exception {
		Files.deleteIfExists(Path.of("iskorka/places.json"));
	}

	@Test
	void eachWorldHasItsOwnMemory(@TempDir Path saves) throws Exception {
		Path home = Files.createDirectories(saves.resolve("Мир")), twin = Files.createDirectories(saves.resolve("Мир (1)"));
		Places p = Places.load();
		assertNull(p.memory(HOME), "до включения памяти нет");
		p.enable(HOME, home);
		Path mine = p.memory(HOME);
		// Копия мира уносит с собой и метку, но папка у неё другая.
		Files.copy(home.resolve("iskorka.id"), twin.resolve("iskorka.id"));
		assertFalse(p.enabled(TWIN, twin));
		p.enable(TWIN, twin);
		assertNotEquals(mine, p.memory(TWIN));
		assertTrue(p.enabled(HOME, home));

		p.disable(HOME);
		p = Places.load();
		assertFalse(p.enabled(HOME, home));
		p.enable(HOME, home);
		assertEquals(mine, p.memory(HOME), "выключили и включили — память та же");
		assertEquals(mine, Places.load().memory(HOME));

		// Мир удалили и создали другой в папке с тем же именем: метки в нём нет.
		Files.delete(home.resolve("iskorka.id"));
		assertFalse(p.enabled(HOME, home));
		p.enable(HOME, home);
		assertNotEquals(mine, p.memory(HOME));
	}

	@Test
	void serversDifferByAddressAndUnknownIsNotKept() {
		Places p = Places.load();
		Path a = p.memory(new Place(Place.Kind.SERVER, "a.example:25565", "")), b = p.memory(new Place(Place.Kind.SERVER, "a.example:25566", ""));
		assertNotEquals(a, b);
		assertNotEquals(p.memory(new Place(Place.Kind.SERVER, "[::1]:1", "")), p.memory(new Place(Place.Kind.SERVER, "[:_1]:1", "")));
		assertEquals("memory", a.getParent().getFileName().toString());
		assertNull(p.memory(new Place(Place.Kind.UNKNOWN, "", "")));
		assertNull(p.memory(new Place(Place.Kind.PROTOTYPE, "", "")));
	}
}
