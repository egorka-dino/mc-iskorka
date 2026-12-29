package dev.iskorka;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Настройки хозяина из файла в config. Поля, стандартные значения и пределы описаны один раз, в схеме (config-schema.json
 * у личной Искорки, config-schema-server.json у общей): по ней создаётся файл с пояснениями и проверяется каждое значение.
 * Защитных запретов здесь нет намеренно.
 */
public final class Options {
	private static JsonObject schema;
	private static volatile Options current;

	private final Map<String, JsonElement> values = new LinkedHashMap<>();
	/** Что в файле не так, словами для хозяина. */
	private final List<String> warnings = new ArrayList<>();

	/** broken — ключи из непонятных строк: что хотел хозяин, неизвестно, поэтому берётся безопасное значение, если оно задано. */
	private Options(Map<String, String> written, Set<String> broken) {
		for (JsonElement e : schema.getAsJsonArray("fields")) {
			JsonObject f = e.getAsJsonObject();
			String key = f.get("key").getAsString(), text = written.get(key);
			boolean secret = secret(f);
			// У секрета стандартного значения нет, и в предупреждения он не попадает.
			JsonElement standard = secret ? new JsonPrimitive("") : f.get("default"), value = standard;
			if (text != null && !text.equals("null") && !text.equals("~")) {
				value = parse(f, text);
				if (value == null) {
					warnings.add(secret ? key + ": значение не похоже на ключ, не использую" : key + ": «" + (text.length() > 40 ? text.substring(0, 40) + "…" : text) + "» не подходит, нужно " + expected(f) + ". Взято " + (f.has("invalid") ? "безопасное: " + show(f.get("invalid")) : "стандартное: " + show(standard)));
					value = f.has("invalid") ? f.get("invalid") : standard;
				}
			}
			if (broken.contains(key) && f.has("invalid")) {
				value = f.get("invalid");
				warnings.add(key + ": не прочиталось, взято безопасное: " + show(value));
			}
			values.put(key, value);
		}
		for (String key : written.keySet()) if (!values.containsKey(key)) warnings.add("неизвестная настройка «" + key + "»");
	}

	/** Какая Искорка здесь работает. До чтения файла действуют стандартные значения. */
	public static void use(String resource) {
		schema = read(resource);
		current = new Options(Map.of(), Set.of());
	}

	public static Options get() {
		return current;
	}

	/** Перечитывает файл; если его нет — создаёт. Игру не роняет ничего из того, что может быть в файле. */
	public static Options load(Path file) {
		try {
			if (!Files.exists(file)) {
				Files.createDirectories(file.getParent());
				Files.writeString(file, template());
			}
			// При каждом чтении: файл мог появиться и без нас, например вместе с настройками от хостинга.
			if (schema.getAsJsonArray("fields").asList().stream().anyMatch(f -> secret(f.getAsJsonObject()))) hide(file);
			return current = parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
		} catch (IOException e) {
			Options o = new Options(Map.of(), schema.getAsJsonArray("fields").asList().stream().map(f -> f.getAsJsonObject().get("key").getAsString()).collect(Collectors.toSet()));
			o.warnings.add("файл настроек не читается, остальные значения взяты стандартные");
			return current = o;
		}
	}

	static Options parse(String yaml) {
		Map<String, String> written = new LinkedHashMap<>();
		List<String> bad = new ArrayList<>();
		Set<String> broken = new HashSet<>();
		int n = 0;
		for (String line : yaml.replace("\uFEFF", "").split("\\R")) {
			n++;
			if (line.isBlank() || line.strip().startsWith("#") || line.strip().equals("---")) continue;
			int colon = line.indexOf(':');
			String value = colon < 1 || Character.isWhitespace(line.charAt(0)) ? null : scalar(line.substring(colon + 1).strip());
			if (value == null) {
				bad.add("строка " + n + " непонятна, пропущена");
				if (colon > 0) broken.add(line.substring(0, colon).strip());
			} else written.put(line.substring(0, colon).strip(), value);
		}
		Options o = new Options(written, broken);
		o.warnings.addAll(bad);
		return o;
	}

	/** @return значение без кавычек и пояснения после него или null, если строка не закончена. */
	private static String scalar(String s) {
		if (s.isEmpty() || s.startsWith("#")) return "null";
		char q = s.charAt(0);
		if (q != '"' && q != '\'') {
			int note = s.indexOf(" #");
			return (note < 0 ? s : s.substring(0, note)).strip();
		}
		StringBuilder out = new StringBuilder();
		for (int i = 1; i < s.length(); i++) {
			char c = s.charAt(i);
			if (q == '"' && c == '\\' && i + 1 < s.length()) out.append(s.charAt(++i));
			else if (q == '\'' && c == q && i + 1 < s.length() && s.charAt(i + 1) == q) out.append(s.charAt(++i));
			else if (c == q) return s.substring(i + 1).isBlank() || s.substring(i + 1).strip().startsWith("#") ? out.toString() : null;
			else out.append(c);
		}
		return null;
	}

	private static JsonElement parse(JsonObject f, String text) {
		switch (f.get("type").getAsString()) {
			case "boolean" -> {
				return text.equalsIgnoreCase("true") ? new JsonPrimitive(true) : text.equalsIgnoreCase("false") ? new JsonPrimitive(false) : null;
			}
			case "integer", "number" -> {
				try {
					if (text.length() > 20) return null;
					BigDecimal n = new BigDecimal(text);
					if (f.get("type").getAsString().equals("integer") && n.stripTrailingZeros().scale() > 0) return null;
					return n.compareTo(f.get("min").getAsBigDecimal()) < 0 || n.compareTo(f.get("max").getAsBigDecimal()) > 0 ? null : new JsonPrimitive(n);
				} catch (NumberFormatException e) {
					return null;
				}
			}
			case "string" -> {
				boolean fits = text.length() <= f.get("maxLength").getAsInt() && text.chars().noneMatch(Character::isISOControl) && (!f.has("values") || f.getAsJsonArray("values").contains(new JsonPrimitive(text))) && (!f.has("pattern") || text.matches(f.get("pattern").getAsString()));
				return fits ? new JsonPrimitive(text) : null;
			}
			default -> throw new IllegalStateException("тип поля " + f);
		}
	}

	private static String expected(JsonObject f) {
		return switch (f.get("type").getAsString()) {
			case "boolean" -> "true или false";
			case "integer" -> "целое число от " + f.get("min") + " до " + f.get("max");
			case "number" -> "число от " + f.get("min") + " до " + f.get("max");
			default -> f.has("values") ? "одно из: " + String.join(", ", f.getAsJsonArray("values").asList().stream().map(JsonElement::getAsString).toList()) : "текст до " + f.get("maxLength") + " знаков" + (f.has("pattern") ? ", латиница, цифры, точка и дефис" : "");
		};
	}

	private static String show(JsonElement value) {
		return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString().isEmpty() ? "\"\"" : value.getAsString() : value.toString();
	}

	static String template() {
		StringBuilder s = new StringBuilder("# ").append(schema.get("title").getAsString()).append('\n');
		for (String part : schema.get("note").getAsString().split("(?<=\\.) ")) s.append("# ").append(part).append('\n');
		for (JsonElement e : schema.getAsJsonArray("fields")) {
			JsonObject f = e.getAsJsonObject();
			s.append("\n# ").append(f.get("label").getAsString()).append(". ").append(f.get("help").getAsString()).append(".\n");
			if (f.has("min")) s.append("# От ").append(f.get("min")).append(" до ").append(f.get("max")).append(".\n");
			if (secret(f)) s.append("# Это секрет: никому не показывай этот файл.\n# ").append(f.get("key").getAsString()).append(": \n");
			else s.append(f.get("key").getAsString()).append(": ").append(show(f.get("default"))).append('\n');
		}
		return s.toString();
	}

	private static boolean secret(JsonObject f) {
		return f.has("secret") && f.get("secret").getAsBoolean();
	}

	/** Файл с секретом читает только тот, под кем работает сервер. На Windows права другие, там остаётся как есть. */
	private static void hide(Path file) {
		try {
			if (Files.getFileStore(file).supportsFileAttributeView("posix")) Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
		} catch (IOException e) {
			// Файл принадлежит другому: настройки всё равно читаем.
		}
	}

	private static JsonObject read(String resource) {
		try (InputStream in = Options.class.getResourceAsStream(resource)) {
			return JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	public List<String> warnings() {
		return warnings;
	}

	public boolean flag(String key) {
		return values.get(key).getAsBoolean();
	}

	public int whole(String key) {
		return values.get(key).getAsBigDecimal().intValueExact();
	}

	public String text(String key) {
		return values.get(key).getAsString();
	}

	public float number(String key) {
		return values.get(key).getAsFloat();
	}
}
