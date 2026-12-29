package dev.iskorka.shared.ai;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.iskorka.shared.ai.Outcome.Kind;
import dev.iskorka.tool.WorldTools;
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
		assertTrue(o.forVoice().startsWith("ИСХОД: " + kind.title + "."), o.forVoice());
		return o;
	}

	@Test
	void vagueWordsDoNotHideSuccess() {
		did("look_around", "{}", "ОТКАЗ: что угодно");
		did("build", "{\"title\":\"домик\"}", BUILT);
		assertTrue(end(Kind.DONE).forVoice().contains("Сделано: стройка «домик»."));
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
		assertTrue(said.contains("Сделано: стройка «домик».") && said.contains("Не сделано: призыв мобов «sheep»."), said);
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
		assertEquals("Готово: стройка «до м и к»!", deeds.outcome("").text());
	}

	@Test
	void voiceNeverHearsAboutTheExecutor() {
		for (String s : new String[] {Brain.voice("Zvezda"), Brain.voiceTools().toString()}) assertFalse(s.toLowerCase().replace("исполнителей и помощников", "").contains("исполнител"), s);
	}
}
