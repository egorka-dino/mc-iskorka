package dev.iskorka.shared.ai;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Set;

/** Отказ OpenAI, разобранный до того, что с ним делать. Текст уже без ключа; игрокам показывается только {@link #forPlayer()}. */
public final class ApiError extends RuntimeException {
	public enum Kind {
		/** Ключ неверный или отозван. */ KEY,
		/** Кончились деньги на счёте или сработал предел на стороне OpenAI: повтор не поможет. */ MONEY,
		/** Слишком часто. */ BUSY,
		/** Нет доступа к модели, стране или организации. */ ACCESS,
		/** Запрос не принят: ошибка наша или в настройках. */ BAD,
		/** Сбой или обрыв; был ли запрос выполнен, неизвестно, если {@link #unsure}. */ DOWN
	}

	/** Перечень из docs/guides/error-codes: повторять бессмысленно, пока владелец не разберётся со счётом. */
	private static final Set<String> MONEY = Set.of("insufficient_quota", "credit_balance_exhausted", "organization_usage_limit_exceeded", "billing_hard_limit_reached", "billing_not_active");

	public final Kind kind;
	/** Связь пропала посреди запроса: он мог выполниться и стоить денег. */
	public final boolean unsure;
	/** Сколько просили подождать, мс; -1 — не сказано. */
	public final long waitMillis;
	/** Сервер сам запретил повтор. */
	public final boolean noRetry;

	public ApiError(Kind kind, String text, boolean unsure, long waitMillis, boolean noRetry) {
		super(text, null, false, false);
		this.kind = kind;
		this.unsure = unsure;
		this.waitMillis = waitMillis;
		this.noRetry = noRetry;
	}

	public static ApiError broken(ApiKey key, Throwable cause, boolean unsure) {
		return new ApiError(Kind.DOWN, key.clean(cause.getClass().getSimpleName() + ": " + cause.getMessage()), unsure, -1, false);
	}

	/** Ответ HTTP с ошибкой. */
	public static ApiError of(ApiKey key, int status, String body, long waitMillis, boolean noRetry) {
		JsonObject error = null;
		try {
			if (JsonParser.parseString(body) instanceof JsonObject o && o.get("error") instanceof JsonObject e) error = e;
		} catch (RuntimeException e) {
			// Не JSON: хватит и кода.
		}
		return new ApiError(kind(status, word(error, "code"), word(error, "type")), "HTTP " + status + " " + word(error, "code") + " " + key.clean(word(error, "message")), false, waitMillis, noRetry);
	}

	/** Ошибка события Realtime или поля error в ответе. */
	public static ApiError of(ApiKey key, JsonObject error) {
		String code = word(error, "code"), type = word(error, "type");
		int status = code.contains("api_key") ? 401 : code.contains("rate_limit") || code.equals("slow_down") ? 429 : type.contains("server") || type.contains("unavailable") ? 500 : 400;
		return new ApiError(kind(status, code, type), (type + " " + code + " " + key.clean(word(error, "message"))).strip(), false, -1, false);
	}

	private static Kind kind(int status, String code, String type) {
		if (MONEY.contains(code) || MONEY.contains(type) || code.endsWith("_spend_limit_exceeded")) return Kind.MONEY;
		return switch (status) {
			case 401 -> Kind.KEY;
			case 403, 404 -> Kind.ACCESS;
			case 429 -> Kind.BUSY;
			default -> status >= 500 || status == 408 || status == 409 ? Kind.DOWN : code.equals("model_not_found") ? Kind.ACCESS : Kind.BAD;
		};
	}

	private static String word(JsonObject o, String k) {
		return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
	}

	/** Чинить это может только владелец сервера, а новые запросы сейчас ничего не дадут. */
	public boolean forOwner() {
		return kind == Kind.KEY || kind == Kind.MONEY || kind == Kind.ACCESS;
	}

	public String forPlayer() {
		return switch (kind) {
			case KEY, ACCESS -> "Мой ключ к голосу не подошёл. Позови владельца сервера, без него не починить.";
			case MONEY -> "У меня кончилась оплаченная сила. Позови владельца сервера.";
			case BUSY -> "Слишком много просьб сразу, дай мне минутку.";
			case BAD -> "Не вышло: меня не поняли. Попробуй сказать иначе.";
			case DOWN -> "Связь с моей грозовой тучкой пропала. Попробуй ещё раз чуть позже.";
		};
	}
}
