package dev.iskorka.shared.ai;

import com.google.gson.JsonObject;
import dev.iskorka.shared.memory.Memories;
import dev.iskorka.tool.WorldTools;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Чем кончилась просьба. Решают ответы инструментов, а не слова думающей модели: по словам «Надеюсь, понравится!» голос однажды решил,
 * что ничего не вышло. text — что сказать игроку; done — что сделано («построила «домик»»), not — чего не вышло («построить «домик»»).
 */
public record Outcome(Kind kind, String text, List<String> done, List<String> not) {
	/** start — с чего начинается итог для голоса, у каждого вида своё. Без начала голос приставлял к ответу чужое: «Готово, всё получилось!» */
	public enum Kind {
		DONE("СДЕЛАНО", "Готово, всё получилось!"),
		PARTLY("СДЕЛАНО ЧАСТИЧНО", "Получилось не всё."),
		REFUSED("ОТКАЗАНО", "Мне нельзя"),
		FAILED("НЕ ВЫШЛО", "Не получилось"),
		/** Без слова игрока дальше нельзя: согласие на «забудь» или выбор из похожего. */
		QUESTION("ВОПРОС", "Сначала спрошу тебя."),
		ANSWER("ОТВЕТ", "Слушай!");

		/** Для журнала и думающей модели; голос этого слова не видит. */
		public final String title;
		public final String start;

		Kind(String title, String start) {
			this.title = title;
			this.start = start;
		}
	}

	/** Метки из ответов инструментов: думающая модель иногда повторяет их вслед за инструментом. */
	private static final Pattern LABEL = Pattern.compile("(?m)(?<![А-ЯЁа-яё])(?:ИСХОД|СДЕЛАНО(?: ЧАСТИЧНО)?|ОТКАЗАНО|ОТКАЗ|НЕ ВЫШЛО|ВОПРОС(?: ИГРОКУ)?|ОТВЕТ)\\s*:\\s*|^(?:Ответ(?: игроку)?|Исход)\\s*:\\s*");

	/** why — словами Искорки: голос может прочесть их вслух как есть. */
	public static Outcome failed(String why) {
		return new Outcome(Kind.FAILED, why, List.of(), List.of());
	}

	/**
	 * Итог для голосовой модели: обычные слова от лица Искорки, без меток и указаний. Метки («ИСХОД: ОТВЕТ», «Ответ игроку:») она читала вслух,
	 * а то и называла ответ отказом. Как с этими словами быть, сказано в подсказке shared_voice.
	 */
	public String forVoice() {
		String first = opening(kind, done, not), said = plain(text);
		if (kind == Kind.QUESTION && !said.contains("?")) said = (said + " Что скажешь?").strip();
		// Своих слов у модели не было: text и есть это начало.
		return said.startsWith(first) ? said : (first + " " + said).strip();
	}

	private static String plain(String s) {
		return LABEL.matcher(s).replaceAll("").strip();
	}

	private static String opening(Kind kind, List<String> done, List<String> not) {
		String did = done.isEmpty() ? "" : " Я " + listed(done) + ".", no = not.isEmpty() ? "" : " " + listed(not);
		return switch (kind) {
			case DONE, PARTLY -> kind.start + did + (no.isEmpty() ? "" : (did.isEmpty() ? " Не получилось" : " А вот что не получилось:") + no + ".");
			case REFUSED -> kind.start + (no.isEmpty() ? " это делать" : no) + ".";
			case FAILED -> kind.start + no + ".";
			case QUESTION, ANSWER -> kind.start;
		};
	}

	private static String listed(List<String> all) {
		return all.size() < 2 ? all.getFirst() : String.join(", ", all.subList(0, all.size() - 1)) + " и " + all.getLast();
	}

	/** Дела одной просьбы по порядку. Не для нескольких потоков: просьбу ведёт один. */
	static final class Deeds {
		private enum How { OK, HALF, REFUSED, FAILED, FIXED }

		/** did — «построила «домик»», todo — «построить «домик»». */
		private record Deed(String tool, String did, String todo, How how) {
			Deed(String tool, String did, String todo, String what, How how) {
				this(tool, did + " " + what, todo + " " + what, how);
			}
		}

		private final List<Deed> all = new ArrayList<>();
		private boolean cut;
		/** Вопрос, на котором остановилось «забудь». Пусто — не спрашивали или уже решено. */
		private String asked = "";

		/** Просьбу оборвали: кончились шаги или время. */
		void cut() {
			cut = true;
		}

		int size() {
			return all.size();
		}

		void add(String tool, JsonObject args, String answer) {
			// Нужен ответ игрока: это не дело и не неудача, и прежняя ошибка того же инструмента больше не в счёт.
			if (answer.startsWith(Memories.ASKS)) {
				asked = args.has("all") && args.get("all").toString().equals("true") ? "Точно забыть всё, что я о тебе помню, насовсем?" : "Я не поняла, что именно забыть. Расскажешь точнее?";
				fixed(d -> d.tool.equals(tool));
				return;
			}
			if (tool.equals("forget")) asked = "";
			How how = tool.equals("run_commands") ? commands(args, answer) : how(tool, answer);
			// Нашлось в памяти: это слова, а не дело.
			if (Role.LOOKING.contains(tool) || tool.equals("recall") || how == null) return;
			// Модель исправила ошибку и повторила: прежняя неудача больше не в счёт. Отказ по правам повтором не снимается.
			if (how == How.OK) fixed(d -> d.tool.equals(tool) || tool.equals("build") && d.tool.equals("big_task"));
			all.add(deed(tool, args, how));
		}

		private void fixed(Predicate<Deed> which) {
			all.replaceAll(d -> d.how == How.FAILED && which.test(d) ? new Deed(d.tool, d.did, d.todo, How.FIXED) : d);
		}

		void failed(String tool, JsonObject args) {
			all.add(deed(tool, args, How.FAILED));
		}

		private static How how(String tool, String answer) {
			if (answer.startsWith("ОТКАЗ")) return How.REFUSED;
			if (answer.startsWith("НЕ ВЫШЛО")) return How.FAILED;
			if (!tool.equals("undo")) return How.OK;
			if (!answer.startsWith("Отменено")) return How.FAILED;
			return answer.startsWith("Отменено не всё") || answer.contains("НЕ удалось: ") || answer.contains("Вернуть нельзя: ") ? How.HALF : How.OK;
		}

		/** На каждую команду — строка «команда → ответ». null — команды только спрашивали. */
		private static How commands(JsonObject args, String answer) {
			if (answer.startsWith("ОТКАЗ")) return How.REFUSED;
			if (answer.startsWith("НЕ ВЫШЛО")) return How.FAILED;
			int good = 0, bad = 0;
			for (String line : answer.split("\n")) {
				int at = line.indexOf(" → ");
				if (at < 0 || WorldTools.asks(line.substring(0, at)) || line.startsWith("locate") || line.startsWith("/locate")) continue;
				if (line.startsWith(WorldTools.NOT_DONE, at + 3)) bad++;
				else good++;
			}
			return good + bad == 0 ? null : bad == 0 ? How.OK : good == 0 ? How.FAILED : How.HALF;
		}

		private static Deed deed(String tool, JsonObject args, How how) {
			return switch (tool) {
				case "build" -> new Deed(tool, "построила", "построить", name(args, "title", "то, о чём была просьба"), how);
				case "big_task" -> args.has("kind") && args.get("kind").toString().contains("rule") ? new Deed(tool, "придумала", "придумать", "новое правило мира", how) : new Deed(tool, "построила", "построить", "это", how);
				case "undo" -> new Deed(tool, "отменила", "отменить", "прошлую просьбу", how);
				case "summon" -> new Deed(tool, "призвала", "призвать", name(args, "mob", "мобов"), how);
				case "give" -> new Deed(tool, "дала тебе", "дать тебе", name(args, "item", "предмет"), how);
				case "effect" -> new Deed(tool, "наложила", "наложить", "эффект" + name(args, "effect", "").replaceFirst("^(?=.)", " "), how);
				case "set_world" -> new Deed(tool, "поменяла", "поменять", "время или погоду", how);
				case "move_player" -> new Deed(tool, "перенесла", "перенести", "тебя", how);
				case "remember" -> new Deed(tool, "запомнила", "запомнить", name(args, "text", "это"), how);
				case "forget" -> new Deed(tool, "забыла", "забыть", "это", how);
				case "structure_edit" -> new Deed(tool, "переделала", "переделать", "постройку", how);
				case "rule_write", "rule_enable", "rule_delete" -> new Deed(tool, "поменяла", "поменять", "правило мира", how);
				default -> new Deed(tool, "поменяла", "поменять", "кое-что в мире", how);
			};
		}

		private static String name(JsonObject args, String key, String none) {
			if (!args.has(key) || !args.get(key).isJsonPrimitive()) return none;
			String s = args.get(key).getAsString().replaceAll("[\\s«»]+", " ").strip();
			return s.isEmpty() ? none : "«" + (s.length() > 60 ? s.substring(0, 60) : s) + "»";
		}

		private List<Deed> since(int from) {
			return all.subList(from, all.size()).stream().filter(d -> d.how != How.FIXED).toList();
		}

		private List<String> list(int from, boolean good) {
			return since(from).stream().filter(d -> good == (d.how == How.OK)).map(d -> good ? d.did : (d.how == How.HALF ? "до конца " : "") + d.todo).distinct().toList();
		}

		Outcome outcome(String text) {
			return outcome(0, text);
		}

		/** Итог дел начиная с номера from. */
		Outcome outcome(int from, String text) {
			List<Deed> mine = since(from);
			boolean good = mine.stream().anyMatch(d -> d.how == How.OK || d.how == How.HALF), bad = mine.stream().anyMatch(d -> d.how != How.OK);
			Kind kind = good ? bad || cut ? Kind.PARTLY : Kind.DONE
				: bad ? mine.stream().allMatch(d -> d.how == How.REFUSED) ? Kind.REFUSED : Kind.FAILED
				: cut ? Kind.FAILED : asked.isEmpty() ? Kind.ANSWER : Kind.QUESTION;
			List<String> done = list(from, true), not = list(from, false);
			String said = plain(text);
			if (said.isEmpty()) said = kind == Kind.ANSWER ? "Не знаю, что сказать. Спроси по-другому!" : (kind == Kind.QUESTION ? "" : opening(kind, done, not) + " ") + asked;
			return new Outcome(kind, said.strip(), done, not);
		}
	}
}
