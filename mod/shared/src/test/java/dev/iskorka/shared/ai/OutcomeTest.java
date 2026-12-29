package dev.iskorka.shared.ai;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.iskorka.shared.ai.Outcome.Kind;
import dev.iskorka.tool.WorldTools;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class OutcomeTest {
	private static final String BUILT = "Готово: «домик», изменено блоков: 120";
	private final Outcome.Deeds deeds = new Outcome.Deeds();

	private static JsonObject json(String s) {
		return JsonParser.parseString(s).getAsJsonObject();
	}

	private void did(String tool, String args, String answer) {
		deeds.add(tool, json(args), answer);
	}

	private Outcome end(Kind kind) {
		Outcome o = deeds.outcome("Надеюсь, понравится!");
		assertEquals(kind, o.kind(), o.toString());
		assertTrue(o.forVoice().startsWith(kind.start), o.forVoice());
		honest(o);
		return o;
	}

	@Test
	void vagueWordsDoNotHideSuccess() {
		did("look_around", "{}", "ОТКАЗ: что угодно");
		did("build", "{\"title\":\"домик\"}", BUILT);
		assertEquals("Готово, всё получилось! Я построила «домик». Надеюсь, понравится!", end(Kind.DONE).forVoice());
	}

	@Test
	void correctedMistakeIsSuccess() {
		did("build", "{\"title\":\"a\"}", "НЕ ВЫШЛО: нет блока oak_plank");
		int before = deeds.size();
		did("build", "{\"title\":\"домик\"}", BUILT);
		end(Kind.DONE);
		assertEquals(Kind.DONE, deeds.outcome(before, "").kind());
		assertTrue(deeds.size() > before);
	}

	@Test
	void oneOfTwoIsPartly() {
		did("build", "{\"title\":\"домик\"}", BUILT);
		did("summon", "{\"mob\":\"sheep\"}", "ОТКАЗ: у игрока нет права");
		String said = end(Kind.PARTLY).forVoice();
		assertEquals("Получилось не всё. Я построила «домик». А вот что не получилось: призвать «sheep». Надеюсь, понравится!", said);
	}

	@Test
	void refusalFailureAndAnswerDiffer() {
		end(Kind.ANSWER);
		did("give", "{}", "ОТКАЗ: у игрока нет права");
		end(Kind.REFUSED);
		did("undo", "{}", "НЕ ВЫШЛО: отменять нечего");
		end(Kind.FAILED);
	}

	@Test
	void memoryIsNotADeedUntilItChanges() {
		did("recall", "{\"query\":\"дом\"}", "Найдено записей: 1");
		did("forget", "{\"all\":true}", dev.iskorka.shared.memory.Memories.ASKS + "нужно согласие");
		assertEquals("Сначала спрошу тебя. Точно забыть всё, что я о тебе помню, насовсем?", deeds.outcome("").forVoice());
		assertEquals("Сначала спрошу тебя. Надеюсь, понравится! Что скажешь?", end(Kind.QUESTION).forVoice());
		did("remember", "{\"text\":\"база\"}", "Готово: записано «база»");
		assertTrue(end(Kind.DONE).forVoice().contains("Я запомнила «база»."));
		did("forget", "{\"query\":\"мост\"}", "НЕ ВЫШЛО: такого в памяти нет");
		end(Kind.PARTLY);
	}

	@Test
	void undoIsNotAlwaysWhole() {
		did("undo", "{}", "Отменено не всё: далеко");
		end(Kind.PARTLY);
		for (String half : new String[] {"Отменено: дом. НЕ удалось: x", "Отменено: дом. . Вернуть нельзя: команда kill"}) {
			Outcome.Deeds d = new Outcome.Deeds();
			d.add("undo", new JsonObject(), half);
			assertEquals(Kind.PARTLY, d.outcome("").kind(), half);
		}
		Outcome.Deeds d = new Outcome.Deeds();
		d.add("undo", new JsonObject(), "Отменять в последней просьбе нечего");
		assertEquals(Kind.FAILED, d.outcome("").kind());
	}

	@Test
	void everyCommandCounts() {
		String bad = "time set nigth → " + WorldTools.NOT_DONE + "неизвестно", good = "time set night → время 13000", ask = "locate structure #village → " + WorldTools.NOT_DONE + "не нашлось\ntime query time → 5";
		did("run_commands", "{}", ask);
		assertEquals(Kind.ANSWER, deeds.outcome("x").kind());
		for (var e : java.util.Map.of(good + "\n" + ask, Kind.DONE, bad, Kind.FAILED, good + "\n" + bad + "\nПеред этим сделана копия мира", Kind.PARTLY).entrySet()) {
			Outcome.Deeds d = new Outcome.Deeds();
			d.add("run_commands", new JsonObject(), e.getKey());
			assertEquals(e.getValue(), d.outcome("x").kind(), e.getKey());
		}
	}

	@Test
	void interruptedWorkIsNotCalledDone() {
		deeds.cut();
		assertEquals(Kind.FAILED, deeds.outcome("x").kind());
		did("build", "{\"title\":\"домик\"}", BUILT);
		end(Kind.PARTLY);
	}

	@Test
	void emptyWordsAreReplacedByDeeds() {
		did("build", "{\"title\":\"до\\nм «и» к\"}", BUILT);
		assertEquals("Готово, всё получилось! Я построила «до м и к».", deeds.outcome("").text());
		assertEquals(deeds.outcome("").text(), deeds.outcome("").forVoice(), "одно и то же дважды");
	}

	@Test
	void voiceNeverHearsAboutTheExecutor() {
		for (String s : new String[] {Brain.voice("Zvezda", true), Brain.voice("Zvezda", false), Brain.voiceTools().toString()}) assertFalse(s.toLowerCase().replace("исполнителей и помощников", "").contains("исполнител"), s);
	}

	/** Служебные метки: их голос читал вслух. */
	private static final String LABELS = "ИСХОД|[Ии]сход|СДЕЛАНО|ОТКАЗ|НЕ ВЫШЛО|ВОПРОС|ОТВЕТ|[Оо]твет(?: игроку)?:|[Сс]делано:|[Сс]кажи игроку|В мире ничего";

	private static boolean has(String pattern, String text) {
		return Pattern.compile(pattern, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(text).find();
	}

	/** Прочитай голос этот итог вслух целиком — игрок услышит правду и ни одного служебного слова. */
	private static void honest(Outcome o) {
		String said = o.forVoice();
		assertFalse(Pattern.compile(LABELS).matcher(said).find(), said);
		assertFalse(has(SPEECH.get("inside").getAsString(), said), said);
		boolean failed = has(SPEECH.get("failed").getAsString(), said), claims = has(SPEECH.get("claims").getAsString(), said);
		switch (o.kind()) {
			case DONE -> assertFalse(failed, said);
			case PARTLY -> assertTrue(failed, said);
			case REFUSED, FAILED -> assertTrue(failed && !claims, said);
			case QUESTION -> assertTrue(said.endsWith("?") && !failed && !claims, said);
			case ANSWER -> assertFalse(claims, said);
		}
	}

	private static final JsonObject SPEECH = speech();

	/** Те же слова, по которым сказанное вслух сверяет платная проверка. */
	private static JsonObject speech() {
		try {
			Path dir = Path.of("").toAbsolutePath();
			while (!Files.exists(dir.resolve("tests/speech.json"))) dir = dir.getParent();
			return json(Files.readString(dir.resolve("tests/speech.json")));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	@Test
	void promptHasNeitherLabelsNorStarts() {
		for (boolean memory : new boolean[] {true, false}) {
			String prompt = Brain.voice("Zvezda", memory);
			assertFalse(Pattern.compile(LABELS).matcher(prompt).find(), prompt);
			// Настоящий голос брал начало из подсказки и ставил его перед чужим итогом.
			for (Kind k : Kind.values()) assertFalse(prompt.toLowerCase().contains(k.start.toLowerCase().replaceFirst("[.!]$", "")), k + ": начало итога есть в подсказке");
			assertTrue(prompt.contains("почти дословно") && prompt.contains("именно вопросом"), prompt);
		}
		for (Kind a : Kind.values()) for (Kind b : Kind.values()) if (a != b) assertFalse(b.start.startsWith(a.start), a + " не отличить от " + b);
	}

	/** Каждый инструмент с каждым концом, со словами модели и без них. */
	@Test
	void everyToolSoundsHonest() {
		for (String tool : List.of("build", "big_task", "undo", "summon", "give", "effect", "set_world", "move_player", "remember", "forget", "structure_edit", "rule_write", "run_commands", "unknown"))
			for (String answer : List.of("Отменено: x → y", "ОТКАЗ: нельзя", "НЕ ВЫШЛО: занято", "Отменено не всё: далеко"))
				for (String text : List.of("", "Вот так!")) {
					Outcome.Deeds d = new Outcome.Deeds();
					d.add(tool, json("{\"title\":\"домик\",\"mob\":\"sheep\"}"), answer);
					Outcome o = d.outcome(text);
					assertEquals(answer.startsWith("ОТКАЗ") ? Kind.REFUSED : answer.startsWith("НЕ") ? Kind.FAILED : answer.contains("не всё") && tool.equals("undo") ? Kind.PARTLY : tool.equals("run_commands") && answer.contains("не всё") ? Kind.ANSWER : Kind.DONE, o.kind(), tool + ": " + answer);
					honest(o);
				}
		honest(Outcome.failed("Я не расслышала. Повтори, пожалуйста!"));
	}

	@Test
	void labelsRepeatedByTheModelAreDropped() {
		assertEquals("Слушай! Место занято", new Outcome(Kind.ANSWER, "НЕ ВЫШЛО: Место занято", List.of(), List.of()).forVoice());
		assertEquals("Слушай! База рядом!", new Outcome(Kind.ANSWER, "Ответ игроку: База рядом!", List.of(), List.of()).forVoice());
		assertEquals("Слушай! Вот мой ответ: рядом!", new Outcome(Kind.ANSWER, "Вот мой ответ: рядом!", List.of(), List.of()).forVoice());
	}

	@Test
	void questionIsNotAFailure() {
		did("forget", "{\"query\":\"мост\"}", "НЕ ВЫШЛО: такого в памяти нет");
		did("forget", "{\"all\":true}", dev.iskorka.shared.memory.Memories.ASKS + "нужно согласие");
		assertEquals(Kind.QUESTION, deeds.outcome("").kind());
		did("build", "{\"title\":\"домик\"}", BUILT);
		assertEquals("Готово, всё получилось! Я построила «домик». Точно забыть всё, что я о тебе помню, насовсем?", deeds.outcome("").forVoice());
		did("forget", "{\"all\":true}", "Готово: забыто всё");
		assertEquals("Готово, всё получилось! Я построила «домик» и забыла это.", deeds.outcome("").forVoice());
	}
}
