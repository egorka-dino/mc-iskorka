package dev.iskorka.shared.ai;

import java.util.regex.Pattern;

/** Ключ владельца. Наружу выходит только в заголовок запроса: в строку, журнал и сообщения не превращается. */
public final class ApiKey {
	/** OpenAI сама показывает в ошибках начало и конец ключа, поэтому вычищаем всё похожее. */
	private static final Pattern LOOKS_LIKE_KEY = Pattern.compile("(sk|sess|ek)[-_][A-Za-z0-9_*.\\-]{4,}|Bearer\\s+\\S+");
	private final String value;

	public ApiKey(String value) {
		this.value = value.strip();
	}

	public boolean missing() {
		return value.isEmpty();
	}

	String header() {
		return "Bearer " + value;
	}

	public String clean(String text) {
		if (text == null) return "";
		String t = value.length() > 3 ? text.replace(value, "[ключ]") : text;
		t = LOOKS_LIKE_KEY.matcher(t).replaceAll("[ключ]").replaceAll("\\p{Cntrl}+", " ");
		return t.length() > 300 ? t.substring(0, 300) + "…" : t;
	}

	@Override
	public String toString() {
		return missing() ? "ключа нет" : "ключ задан";
	}
}
