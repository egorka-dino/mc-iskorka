package dev.iskorka.shared.ai;

import com.google.gson.JsonObject;
import dev.iskorka.tool.WorldTools;
import java.util.ArrayList;
import java.util.List;

/**
 * Чем кончилась просьба. Решают ответы инструментов, а не слова думающей модели: по словам «Надеюсь, понравится!» голос однажды решил,
 * что ничего не вышло. text — что модель сказала игроку; done и not — что сделано и что нет.
 */
public record Outcome(Kind kind, String text, List<String> done, List<String> not) {
	public enum Kind {
		DONE("СДЕЛАНО", "Просьба выполнена.", "Скажи игроку одной короткой фразой, что это уже сделано, и назови, что именно."),
		PARTLY("СДЕЛАНО ЧАСТИЧНО", "Что-то сделано, что-то нет.", "Скажи игроку коротко и то, что сделано, и то, что не вышло."),
		REFUSED("ОТКАЗАНО", "В мире ничего не изменилось.", "Скажи игроку одной короткой фразой: сначала, чего сделать нельзя, потом почему. Не говори, что ты что-то построила или сделала."),
		FAILED("НЕ ВЫШЛО", "В мире ничего не изменилось.", "Скажи игроку одной короткой фразой: сначала, что не получилось, потом почему. Не говори, что ты что-то построила или сделала."),
		ANSWER("ОТВЕТ", "В мире ничего не менялось.", "Передай этот ответ игроку одной-двумя короткими фразами. Не говори, что что-то сделано.");

		public final String title;
		private final String meaning, order;

		Kind(String title, String meaning, String order) {
			this.title = title;
			this.meaning = meaning;
			this.order = order;
		}
	}

	public static Outcome refused(String why) {
		return new Outcome(Kind.REFUSED, why, List.of(), List.of());
	}

	public static Outcome failed(String why) {
		return new Outcome(Kind.FAILED, why, List.of(), List.of());
	}

	/** Итог для голосовой модели: исход первым словом, потом чем он подтверждён. */
	public String forVoice() {
		StringBuilder s = new StringBuilder("ИСХОД: ").append(kind.title).append(". ").append(kind.meaning);
		if (!done.isEmpty()) s.append("\nСделано: ").append(String.join("; ", done)).append('.');
		if (!not.isEmpty()) s.append("\nНе сделано: ").append(String.join("; ", not)).append('.');
		if (!text.isEmpty()) s.append("\nОтвет игроку: ").append(text);
		return s.append('\n').append(kind.order).toString();
	}

	/** Дела одной просьбы по порядку. Не для нескольких потоков: просьбу ведёт один. */
	static final class Deeds {
		private enum How { OK, HALF, REFUSED, FAILED, FIXED }

		private record Deed(String tool, String what, How how) {}

		private final List<Deed> all = new ArrayList<>();
		private boolean cut;

		/** Просьбу оборвали: кончились шаги или время. */
		void cut() {
			cut = true;
		}

		int size() {
			return all.size();
		}

		void add(String tool, JsonObject args, String answer) {
			How how = tool.equals("run_commands") ? commands(args, answer) : how(tool, answer);
			if (Role.LOOKING.contains(tool) || how == null) return;
			// Модель исправила ошибку и повторила: прежняя неудача больше не в счёт. Отказ по правам повтором не снимается.
			if (how == How.OK) all.replaceAll(d -> d.how == How.FAILED && (d.tool.equals(tool) || tool.equals("build") && d.tool.equals("big_task")) ? new Deed(d.tool, d.what, How.FIXED) : d);
			all.add(new Deed(tool, what(tool, args), how));
		}

		void failed(String tool, JsonObject args) {
			all.add(new Deed(tool, what(tool, args), How.FAILED));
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

		private static String what(String tool, JsonObject args) {
			return switch (tool) {
				case "build" -> "стройка" + name(args, "title");
				case "big_task" -> args.has("kind") && args.get("kind").toString().contains("rule") ? "новое правило мира" : "стройка";
				case "undo" -> "отмена прошлой просьбы";
				case "summon" -> "призыв мобов" + name(args, "mob");
				case "give" -> "выдача предмета" + name(args, "item");
				case "effect" -> "эффект" + name(args, "effect");
				case "set_world" -> "смена времени или погоды";
				case "move_player" -> "перенос игрока";
				case "structure_edit" -> "переделка постройки";
				case "rule_write", "rule_enable", "rule_delete" -> "правило мира";
				default -> "изменения в мире";
			};
		}

		private static String name(JsonObject args, String key) {
			if (!args.has(key) || !args.get(key).isJsonPrimitive()) return "";
			String s = args.get(key).getAsString().replaceAll("[\\s«»]+", " ").strip();
			return s.isEmpty() ? "" : " «" + (s.length() > 60 ? s.substring(0, 60) : s) + "»";
		}

		private List<Deed> since(int from) {
			return all.subList(from, all.size()).stream().filter(d -> d.how != How.FIXED).toList();
		}

		private List<String> list(int from, boolean good) {
			return since(from).stream().filter(d -> good == (d.how == How.OK)).map(d -> d.what + (d.how == How.HALF ? " (не до конца)" : "")).distinct().toList();
		}

		Outcome outcome(String text) {
			return outcome(0, text);
		}

		/** Итог дел начиная с номера from. */
		Outcome outcome(int from, String text) {
			List<Deed> mine = since(from);
			boolean good = mine.stream().anyMatch(d -> d.how == How.OK || d.how == How.HALF), bad = mine.stream().anyMatch(d -> d.how != How.OK);
			Kind kind = good ? bad || cut ? Kind.PARTLY : Kind.DONE : !bad ? cut ? Kind.FAILED : Kind.ANSWER : mine.stream().allMatch(d -> d.how == How.REFUSED) ? Kind.REFUSED : Kind.FAILED;
			List<String> done = list(from, true), not = list(from, false);
			String said = text.isEmpty() ? switch (kind) {
				case DONE -> "Готово: " + String.join(", ", done) + "!";
				case PARTLY -> "Получилось не всё." + (done.isEmpty() ? "" : " Сделано: " + String.join(", ", done) + ".") + (not.isEmpty() ? "" : " Не вышло: " + String.join(", ", not) + ".");
				case REFUSED -> "Этого мне здесь нельзя.";
				case FAILED -> "Не получилось.";
				case ANSWER -> "Не знаю, что сказать. Спроси по-другому!";
			} : text;
			return new Outcome(kind, said, done, not);
		}
	}
}
