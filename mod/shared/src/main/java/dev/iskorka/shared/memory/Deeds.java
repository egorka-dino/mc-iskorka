package dev.iskorka.shared.memory;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.iskorka.shared.memory.Memory.Deed;
import dev.iskorka.shared.memory.Place.Spot;
import dev.iskorka.tool.WorldTools;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Что из ответа инструмента стоит помнить. Место — только из игры: туда Искорка поставила или там стоял игрок. */
final class Deeds {
	/** Так игра помечает таблички, книги и имена (Feedback.java). */
	static final String FOREIGN = "[чужой текст";
	private static final String UNKNOWN = "результат неизвестен";
	private static final String XYZ = "\\[(-?\\d+),(-?\\d+|\\?),(-?\\d+)]";
	private static final Pattern PLACE = Pattern.compile(XYZ), FOUND = Pattern.compile("найдено: (\\S+), координаты " + XYZ), NUMBERS = Pattern.compile("(?<![\\w.~^-])(-?\\d{1,9}) (-?\\d{1,9}) (-?\\d{1,9})(?![\\w.])");
	private static final Set<String> CHANGES_BLOCKS = Set.of("place", "fill", "setblock", "clone", "fillbiome");

	private Deeds() {}

	static List<Deed> of(String tool, JsonObject args, String answer, boolean ok, Place place) {
		boolean unsure = !ok && answer.contains(UNKNOWN);
		if (!ok && !unsure) return List.of();
		Spot here = place == null ? null : place.at();
		String line = answer.contains(FOREIGN) ? "" : Memory.clip(answer.replaceFirst("Готово: ", "").lines().findFirst().orElse(""), 160);
		List<Deed> out = switch (tool) {
			case "build" -> List.of(new Deed("постройка: " + name(args, "title", "без названия"), true, origin(args, here)));
			case "structure_edit" -> List.of(new Deed(switch (name(args, "action", "")) {
				case "burn" -> "сожжено";
				case "remove" -> "убрано";
				case "replace" -> "перекрашено";
				default -> "изменено";
			} + ": " + line, true, here));
			case "run_commands" -> unsure ? List.of(new Deed("команды: " + Memory.clip(commands(args), 160), true, here)) : answer.lines().map(l -> command(l, here)).filter(d -> d != null).toList();
			case "rule_write" -> List.of(new Deed("правило мира создано: " + name(args, "title", name(args, "name", "")), true, null));
			case "rule_delete" -> List.of(new Deed("правило мира удалено: " + name(args, "name", ""), false, null));
			case "rule_enable" -> List.of(new Deed("правило мира " + (args.has("enabled") && args.get("enabled").isJsonPrimitive() && args.get("enabled").getAsBoolean() ? "включено: " : "выключено: ") + name(args, "name", ""), false, null));
			case "summon", "give", "set_world", "effect", "move_player" -> {
				Matcher m = PLACE.matcher(answer);
				yield List.of(new Deed(line.isEmpty() ? tool : line, false, here != null && m.find() ? spot(here.dim(), m, 1) : here));
			}
			default -> List.of();
		};
		return unsure ? out.stream().map(d -> new Deed(d.what() + " (чем кончилось, неизвестно)", d.thing(), d.at())).toList() : out;
	}

	private static String name(JsonObject args, String key, String other) {
		String s = args.has(key) && args.get(key).isJsonPrimitive() ? Memory.clip(args.get(key).getAsString(), 80) : "";
		return s.isEmpty() ? other : s;
	}

	private static String commands(JsonObject args) {
		return args.get("commands") instanceof JsonArray a ? a.asList().stream().map(JsonElement::toString).collect(Collectors.joining("; ")) : "";
	}

	private static Spot origin(JsonObject args, Spot here) {
		if (here == null || !(args.get("origin") instanceof JsonArray a) || a.size() != 3) return here;
		try {
			int[] at = a.asList().stream().mapToInt(e -> (int) Math.floor(e.getAsDouble())).toArray();
			return new Spot(here.dim(), at[0], at[1], at[2]);
		} catch (RuntimeException e) {
			return here;
		}
	}

	private static Spot spot(String dim, Matcher m, int first) {
		try {
			return new Spot(dim, Integer.parseInt(m.group(first)), m.group(first + 1).equals("?") ? null : Integer.valueOf(m.group(first + 1)), Integer.parseInt(m.group(first + 2)));
		} catch (NumberFormatException e) {
			return null;
		}
	}

	/** Одна строка «команда → ответ». null — запоминать нечего: не вышло или только спрашивали. */
	private static Deed command(String line, Spot here) {
		int arrow = line.indexOf(" → ");
		if (arrow < 0) return null;
		String command = line.substring(0, arrow), answer = line.substring(arrow + 3);
		if (answer.startsWith(WorldTools.NOT_DONE) || answer.startsWith("НЕ ")) return null;
		List<String> words = List.of(command.replaceFirst("^/", "").strip().split("\\s+"));
		if (words.getFirst().replaceFirst("^minecraft:", "").equals("locate")) {
			Matcher m = FOUND.matcher(answer);
			return here != null && m.find() ? new Deed("найдено место " + m.group(1), true, spot(here.dim(), m, 2)) : null;
		}
		if (WorldTools.asks(command)) return null;
		boolean changes = words.stream().anyMatch(CHANGES_BLOCKS::contains);
		Matcher m = NUMBERS.matcher(command);
		return new Deed("команда " + Memory.clip(command, 100), changes, changes && here != null && m.find() ? spot(here.dim(), m, 1) : here);
	}
}
