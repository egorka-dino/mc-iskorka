package dev.iskorka.rules;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.iskorka.Config;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Правило мира от модели и его проверка до записи на диск. Файлы живут только в data/iskorka/<тип>/<имя правила>/. */
public record RuleSpec(String name, String title, Map<String, String> files, String tick, String load, String unload) {
	private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{1,31}");
	private static final Pattern PATH = Pattern.compile("(function|recipe|loot_table|predicate|item_modifier|advancement|tags/(?:function|block|item|entity_type))/([a-z0-9_]+)((?:/[a-z0-9_]+)*)\\.(mcfunction|json)");
	private static final Pattern RESTART = Pattern.compile("(worldgen|dimension|dimension_type|enchantment|damage_type|chat_type|trim_.*|painting_variant|.*_variant|jukebox_song|banner_pattern|instrument|timeline|world_clock|dialog)(/.*)?");
	private static final Pattern FUNCTION_REF = Pattern.compile("#?([a-z0-9_.-]+):[a-z0-9_./-]+");
	private static final Pattern CALL = Pattern.compile("\\bfunction\\s+(iskorka:[a-z0-9_/]+)");

	public static RuleSpec parse(JsonObject a) {
		Map<String, String> files = new LinkedHashMap<>();
		if (a.has("files")) for (JsonElement e : a.getAsJsonArray("files")) {
			JsonObject f = e.getAsJsonObject();
			files.put(f.get("path").getAsString(), f.get("content").getAsString());
		}
		return new RuleSpec(a.get("name").getAsString(), str(a, "title"), files, str(a, "tick_function"), str(a, "load_function"), str(a, "unload_function"));
	}

	private static String str(JsonObject o, String key) {
		return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString().strip() : "";
	}

	public List<String> validate(CommandGuard guard) {
		List<String> errors = new ArrayList<>();
		if (!NAME.matcher(name).matches()) return List.of("имя правила: латиница, цифры и _, например sheep_jump");
		if (files.isEmpty()) errors.add("нет ни одного файла");
		if (files.size() > Config.MAX_RULE_FILES) errors.add("файлов больше " + Config.MAX_RULE_FILES);
		if (files.values().stream().mapToInt(String::length).sum() > Config.MAX_RULE_CHARS) errors.add("слишком большой датапак");
		for (var f : files.entrySet()) checkFile(f.getKey(), f.getValue(), guard, errors);
		for (String fn : List.of(tick, load, unload)) if (!fn.isEmpty() && !hasFunction(fn)) errors.add("функции " + fn + " нет среди файлов (ожидаю id вида iskorka:" + name + "/tick)");
		for (var f : files.entrySet()) if (f.getKey().endsWith(".mcfunction")) {
			Matcher m = CALL.matcher(f.getValue());
			while (m.find()) if (!hasFunction(m.group(1))) errors.add(f.getKey() + ": вызывается несуществующая функция " + m.group(1));
		}
		return errors;
	}

	private void checkFile(String path, String content, CommandGuard guard, List<String> errors) {
		if (RESTART.matcher(path).matches()) {
			errors.add(path + ": биомы, измерения, зачарования и подобное читаются только при запуске мира; на лету это сделать нельзя, честно скажи об этом");
			return;
		}
		Matcher m = PATH.matcher(path);
		if (!m.matches()) {
			errors.add(path + ": путь не разрешён. Пиши <тип>/" + name + "/<файл>, типы: function, recipe, loot_table, predicate, item_modifier, advancement, tags/function|block|item|entity_type");
			return;
		}
		if (!m.group(2).equals(name) || m.group(3).isEmpty()) errors.add(path + ": файл должен лежать в папке правила: " + m.group(1) + "/" + name + "/...");
		boolean function = m.group(1).equals("function");
		if (function != path.endsWith(".mcfunction")) {
			errors.add(path + ": функции — .mcfunction, остальное — .json");
			return;
		}
		if (function) {
			if (content.lines().count() > Config.MAX_FUNCTION_LINES) errors.add(path + ": больше " + Config.MAX_FUNCTION_LINES + " строк");
			errors.addAll(guard.checkFunction(path, content));
			return;
		}
		try {
			checkJson(path, m.group(1), JsonParser.parseString(content), errors);
		} catch (RuntimeException e) {
			errors.add(path + ": это не JSON: " + e.getMessage());
		}
	}

	private static void checkJson(String path, String type, JsonElement json, List<String> errors) {
		String raw = json.toString();
		if (raw.contains("run_command") || raw.contains("command_block")) errors.add(path + ": запрещены командные блоки и тексты, запускающие команды");
		if (type.equals("advancement") && json.isJsonObject() && json.getAsJsonObject().get("rewards") instanceof JsonObject r && r.has("function")) ownFunction(path, r.get("function").getAsString(), errors);
		if (type.equals("tags/function") && json.isJsonObject() && json.getAsJsonObject().get("values") instanceof JsonArray values)
			for (JsonElement v : values) ownFunction(path, v.isJsonObject() ? v.getAsJsonObject().get("id").getAsString() : v.getAsString(), errors);
	}

	private static void ownFunction(String path, String id, List<String> errors) {
		Matcher m = FUNCTION_REF.matcher(id);
		if (!m.matches() || !m.group(1).equals("iskorka")) errors.add(path + ": можно ссылаться только на функции iskorka:, а не " + id);
	}

	private boolean hasFunction(String id) {
		return id.startsWith("iskorka:") && files.containsKey("function/" + id.substring("iskorka:".length()) + ".mcfunction");
	}
}
