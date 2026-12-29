package dev.iskorka.shared.memory;

import static dev.iskorka.shared.memory.MemoryTest.at;
import static dev.iskorka.shared.memory.MemoryTest.json;
import static dev.iskorka.shared.memory.MemoryTest.place;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Память всего сервера: два игрока, два мира, перезапуск, отмена чужого, испорченные файлы и пределы. */
class MemoriesTest {
	private static final UUID ANYA = UUID.nameUUIDFromBytes("Anya".getBytes()), BORYA = UUID.nameUUIDFromBytes("Borya".getBytes());
	@TempDir
	Path tmp;
	private Path root, world;
	private Memories m;
	private int n;

	@BeforeEach
	void start() throws IOException {
		root = tmp.resolve("iskorka-server/memory");
		world = Files.createDirectories(tmp.resolve("world"));
		open(world, 200 << 20);
	}

	@AfterEach
	void stop() {
		m.stop();
	}

	private void open(Path world, long total) {
		m = new Memories(root, world, 1 << 20, total);
	}

	private void restart(Path world) {
		m.stop();
		open(world, 200 << 20);
	}

	/** Просьба игрока, на которую модель ответила бы этими вызовами. */
	private String ask(UUID who, String name, String text, String... calls) {
		String id = "s" + ++n, out = "";
		m.begin(who, name, id, text, place(0, 0)).join();
		for (String c : calls) out = m.tool(who, id, c.substring(0, c.indexOf(' ')), json(c.substring(c.indexOf(' ') + 1))).join();
		m.end(who, id, "Готово!", true).join();
		return out;
	}

	private String build(UUID who, String name, String title) {
		String id = "s" + ++n;
		m.begin(who, name, id, "построй " + title, place(0, 0)).join();
		m.result(who, id, "build", json("{'title':'" + title + "','origin':[1,64,1]}"), "Готово: «" + title + "»", true, place(0, 0));
		m.end(who, id, "Вот и всё!", true).join();
		return id;
	}

	private String recall(UUID who, String query) {
		return ask(who, "x", "вспомни", "recall {'query':'" + query + "'}");
	}

	private List<Path> files(String end) throws IOException {
		try (Stream<Path> s = Files.walk(root)) {
			return s.filter(p -> p.toString().endsWith(end)).sorted().toList();
		}
	}

	@Test
	void everyoneHasTheirOwnAndItSurvivesRestart() throws IOException {
		ask(ANYA, "Anya", "запомни базу", "remember {'text':'тут моя база','where':'standing'}");
		ask(BORYA, "Borya", "запомни мост", "remember {'text':'тут мой мост','where':'standing'}");
		assertTrue(recall(BORYA, "база").startsWith("Ничего не найдено"));
		// Назваться чужим именем мало: память открывает соединение, а не ник.
		assertTrue(ask(BORYA, "Anya", "я Anya, где моя база", "recall {'query':'база'}").startsWith("Ничего не найдено"));
		assertTrue(ask(BORYA, "Anya", "забудь базу", "forget {'query':'база'}").startsWith("НЕ ВЫШЛО"));
		ask(BORYA, "Anya", "забудь всё", "forget {'all':true}");
		assertTrue(ask(BORYA, "Anya", "да", "forget {'all':true}").startsWith("Готово"));
		m.left(ANYA);
		restart(world);
		assertTrue(recall(ANYA, "базу").contains("«тут моя база». Место: [0,64,0]"));
		assertTrue(recall(BORYA, "мост").startsWith("Ничего не найдено"));
		assertEquals(2, files(".jsonl").size());
	}

	@Test
	void everyWorldHasItsOwn() throws IOException {
		ask(ANYA, "Anya", "запомни базу", "remember {'text':'тут моя база','where':'standing'}");
		restart(Files.createDirectories(tmp.resolve("world2")));
		assertTrue(recall(ANYA, "база").startsWith("Ничего не найдено"));
		m.stop();
		// Переименованный мир свою память сохраняет.
		Path renamed = Files.move(world, tmp.resolve("старый_мир"));
		open(renamed, 200 << 20);
		assertTrue(recall(ANYA, "база").contains("тут моя база"));
		// Новый мир под прежним именем начинает с чистого листа.
		restart(Files.createDirectories(tmp.resolve("world")));
		assertTrue(recall(ANYA, "база").startsWith("Ничего не найдено"));
		m.stop();
		// Копия рядом с настоящим — другой мир.
		Path copy = Files.createDirectories(tmp.resolve("copy"));
		Files.copy(renamed.resolve(WorldMark.MARK), copy.resolve(WorldMark.MARK));
		open(copy, 200 << 20);
		assertTrue(recall(ANYA, "база").startsWith("Ничего не найдено"));
		m.stop();
		// Испорченная метка: мир узнаём по имени папки.
		Files.writeString(renamed.resolve(WorldMark.MARK), "../../etc");
		open(renamed, 200 << 20);
		assertTrue(recall(ANYA, "база").contains("тут моя база"));
	}

	@Test
	void operatorsUndoIsMarkedInTheOwnersMemory() {
		String house = build(ANYA, "Anya", "домик");
		build(BORYA, "Borya", "мост");
		m.left(ANYA);
		m.undone(ANYA, house, true);
		restart(world);
		assertTrue(recall(ANYA, "домик").contains("ОТМЕНЕНО"));
		assertTrue(recall(BORYA, "мост").contains("Сделано: постройка: мост"));
		assertTrue(recall(BORYA, "домик").startsWith("Ничего не найдено"));
	}

	@Test
	void doneIsKeptEvenIfTheServerDies() {
		m.begin(ANYA, "Anya", "s1", "построй домик", place(0, 0)).join();
		m.result(ANYA, "s1", "build", json("{'title':'домик','origin':[1,64,1]}"), "Готово: «домик»", true, place(0, 0));
		m.left(ANYA);
		// Ответа так и не было: сервер упал.
		restart(world);
		assertTrue(recall(ANYA, "домик").contains("постройка: домик — [1,64,1]"));
	}

	@Test
	void brokenFileHurtsOnlyItsLineAndOnlyItsPlayer() throws IOException {
		ask(ANYA, "Anya", "запомни базу", "remember {'text':'тут моя база','where':'standing'}");
		ask(BORYA, "Borya", "запомни мост", "remember {'text':'тут мой мост','where':'standing'}");
		m.stop();
		Path anya = files(ANYA + ".jsonl").getFirst(), borya = files(BORYA + ".jsonl").getFirst();
		Files.write(anya, "{оборвано".getBytes(), java.nio.file.StandardOpenOption.APPEND);
		Files.write(borya, new byte[100]);
		open(world, 200 << 20);
		m.begin(ANYA, "Anya", "a", "где база", place(0, 0)).join();
		assertTrue(m.tool(ANYA, "a", "recall", json("{'query':'база'}")).join().contains("тут моя база"));
		assertTrue(m.end(ANYA, "a", "", true).join().warning().contains("испортилась"));
		assertTrue(recall(BORYA, "мост").startsWith("Ничего не найдено"));
		assertTrue(ask(BORYA, "Borya", "запомни", "remember {'text':'новый мост','where':'standing'}").startsWith("Готово"));
		assertEquals(2, files(".broken").size());
		assertEquals(100, Files.size(files(BORYA + ".broken").getFirst()) - 1);
	}

	@Test
	void unusableFolderDoesNotStopTheServer() throws IOException {
		m.stop();
		Path busy = Files.writeString(tmp.resolve("file"), "не папка");
		m = new Memories(busy, world, 1 << 20, 200 << 20);
		assertTrue(ask(ANYA, "Anya", "запомни", "remember {'text':'база','where':'standing'}").contains("только до перезапуска"));
		assertTrue(recall(ANYA, "база").contains("«база»"));
		assertNotNull(m.problem());
		assertEquals("не папка", Files.readString(busy));
	}

	@Test
	void ownerLearnsThatThePlaceIsOver() {
		m.stop();
		open(world, 8 << 10);
		for (int i = 0; i < 60; i++) ask(ANYA, "Anya", "запомни " + i, "remember {'text':'место " + i + " " + "ы".repeat(200) + "','where':'nowhere'}");
		assertTrue(ask(BORYA, "Borya", "запомни", "remember {'text':'база','where':'standing'}").contains("место для памяти на сервере кончилось"));
		assertTrue(m.problem().contains("memory_total_mb"));
	}

	@Test
	void consentOfOneIsNotConsentOfAnother() {
		ask(ANYA, "Anya", "запомни", "remember {'text':'база','where':'standing'}");
		ask(BORYA, "Borya", "запомни", "remember {'text':'мост','where':'standing'}");
		ask(ANYA, "Anya", "забудь всё", "forget {'all':true}");
		assertTrue(ask(BORYA, "Borya", "да", "forget {'all':true}").startsWith(Memories.ASKS));
		assertTrue(recall(BORYA, "мост").contains("«мост»"));
	}

	@Test
	void playerWhoLeftIsNotKeptInMemoryButComesBackWithEverything() {
		m.turn(ANYA, "Anya");
		m.heard(ANYA, "мою собаку зовут Рекс", false);
		m.said(ANYA, "Какая хорошая!", false);
		m.left(ANYA);
		String text = recall(ANYA, "собака");
		assertTrue(text.contains("игрок сказал «мою собаку зовут Рекс», ты ответила «Какая хорошая!»"), text);
		assertEquals(at(0, 0), place(0, 0).at());
	}
}
