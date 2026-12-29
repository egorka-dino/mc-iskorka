package dev.iskorka.shared.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

/** Подсказки и описания инструментов. Тексты общие с личной Искоркой; здесь её «хозяин» становится игроком, который сейчас говорит. */
public final class Brain {
	private static final JsonObject PROMPTS = read("/iskorka-brain/prompts.json"), TOOLS = read("/iskorka-brain/tools.json"), OWN = read("/iskorka-shared-prompts.json");

	private Brain() {}

	private static JsonObject read(String name) {
		try (InputStream in = Brain.class.getResourceAsStream(name)) {
			return JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Склоняются эти два слова одинаково, поэтому хватает замены основы. */
	public static String forPlayer(String text) {
		return text.replace("хозяин", "игрок").replace("Хозяин", "Игрок");
	}

	private static String prompt(String name) {
		return prompt(PROMPTS, name);
	}

	private static String prompt(JsonObject from, String name) {
		JsonElement e = from.get(name);
		return e.isJsonArray() ? e.getAsJsonArray().asList().stream().map(JsonElement::getAsString).collect(Collectors.joining("\n")) : e.getAsString();
	}

	/** memory — включена ли долгая память. */
	public static String voice(String player, boolean memory) {
		return prompt("shared_character") + "\n" + forPlayer(prompt("voice")) + "\n" + prompt(OWN, "shared_voice").replace("{name}", player) + "\n" + (memory ? forPlayer(prompt("voice_memory")) : prompt(OWN, "voice_no_memory")) + "\n" + prompt(OWN, "voice");
	}

	public static String fast(Role role, boolean memory) {
		String more = role == Role.TALK ? "\n\n" + prompt("shared_talk") : role == Role.BUILD ? "\n\n" + prompt("shared_build") : "";
		return prompt("shared_character") + "\n" + forPlayer(prompt("fast")) + "\n\n" + prompt("shared_fast") + "\n\n" + (memory ? forPlayer(prompt("memory")) + "\n" + prompt(OWN, "memory") : prompt(OWN, "no_memory")) + more;
	}

	public static String master(boolean build, String version) {
		return forPlayer(prompt(build ? "master_build" : "master_rule")).replace("{version}", version);
	}

	/** Инструменты в виде Responses API. Чего роли нельзя, того модель и не видит; проверка перед самим делом — отдельно, в Desk. */
	public static JsonArray tools(boolean master, Role role, boolean operator, int maxBlocks, boolean memory) {
		JsonArray out = new JsonArray(), names = TOOLS.getAsJsonArray(master ? "master" : "fast").deepCopy();
		if (memory && !master) names.addAll(TOOLS.getAsJsonArray("memory"));
		for (JsonElement e : names) {
			String name = e.getAsString();
			boolean big = name.equals("big_task");
			if (big ? !role.may("build") : !role.may(name)) continue;
			JsonObject spec = TOOLS.getAsJsonObject("tools").getAsJsonObject(name).deepCopy(), t = new JsonObject();
			JsonObject props = spec.getAsJsonObject("parameters").getAsJsonObject("properties");
			if (big && !role.may("rule_write")) props.getAsJsonObject("kind").add("enum", JsonParser.parseString("[\"build\"]"));
			if (name.equals("undo") && operator) props.add("player", JsonParser.parseString("{\"type\":\"string\",\"description\":\"ник другого игрока, чью последнюю просьбу отменить; без него — просьбу самого говорящего\"}"));
			t.addProperty("type", "function");
			t.addProperty("name", name);
			t.addProperty("description", forPlayer(spec.get("description").getAsString()).replace("{max_blocks}", Integer.toString(maxBlocks)));
			t.add("parameters", JsonParser.parseString(forPlayer(spec.get("parameters").toString())));
			// Необязательные поля со строгой схемой несовместимы.
			t.addProperty("strict", false);
			out.add(t);
		}
		return out;
	}

	/** Единственное, что умеет голос: передать просьбу тому, кто думает. */
	public static JsonArray voiceTools() {
		return JsonParser.parseString("[{\"type\":\"function\",\"name\":\"ask_spirit\",\"description\":\"Исполнить любую просьбу игрока что-то сделать, отменить, узнать о мире вокруг него, запомнить, вспомнить или забыть. Возвращает исход: что сделано, а что нет.\","
			+ "\"parameters\":{\"type\":\"object\",\"properties\":{\"request\":{\"type\":\"string\",\"description\":\"слова игрока дословно\"}},\"required\":[\"request\"],\"additionalProperties\":false}}]").getAsJsonArray();
	}

	/** Слова одного вида с ником: в подсказку и журнал чужие символы не попадают. */
	public static String nick(String name) {
		String clean = name.replaceAll("[^\\p{L}\\p{N}_ .\\-]", "");
		return clean.length() > 32 ? clean.substring(0, 32) : clean;
	}

	static List<String> names(JsonArray tools) {
		return tools.asList().stream().map(t -> t.getAsJsonObject().get("name").getAsString()).toList();
	}
}
