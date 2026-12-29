package dev.iskorka.shared.ai;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/** Дорога к OpenAI: ключ, адрес, ошибки и повторы. Больше никуда мод не ходит. */
public final class Api {
	private static final int TRIES = 3;
	private static final long LONGEST_WAIT = 8_000;

	final ApiKey key;
	private final URI base;
	private final String salt;
	private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(8)).build();

	/** salt — случайная метка сервера: по ней ник или UUID из обезличенного номера не восстановить. */
	public Api(ApiKey key, String salt) {
		this.key = key;
		this.salt = salt;
		base = address(System.getProperty("iskorka.api"));
	}

	/** Другой адрес бывает только в проверках и только на этом же компьютере: ключ чужому серверу не отдать даже по ошибке. */
	static URI address(String test) {
		if (test == null) return URI.create("https://api.openai.com");
		URI u = URI.create(test);
		if (!"http".equals(u.getScheme()) || !"127.0.0.1".equals(u.getHost()) || u.getUserInfo() != null) throw new IllegalArgumentException("адрес для проверок должен быть http://127.0.0.1:порт");
		return u;
	}

	/** Обезличенный номер игрока для OpenAI (safety_identifier): по нему видно, что нарушает кто-то один, но не видно, кто. */
	public String anonymous(UUID player) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((salt + player).getBytes(StandardCharsets.UTF_8))).substring(0, 32);
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * POST /v1/responses. Вызывать из своего потока, не из игрового. Повторяет только то, что точно не выполнилось: 429 и 5xx;
	 * после обрыва повтора нет, потому что ответ мог быть готов и оплачен.
	 */
	public JsonObject respond(JsonObject body, Duration limit) throws InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(base.resolve("/v1/responses")).timeout(limit).header("Authorization", key.header()).header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
		long deadline = System.nanoTime() + limit.toNanos();
		for (int attempt = 1; ; attempt++) {
			ApiError error;
			try {
				HttpResponse<String> r = http.send(request, HttpResponse.BodyHandlers.ofString());
				if (r.statusCode() == 200) return JsonParser.parseString(r.body()).getAsJsonObject();
				error = ApiError.of(key, r.statusCode(), r.body(), waitMillis(r), r.headers().firstValue("x-should-retry").orElse("").equals("false"));
			} catch (java.net.ConnectException | java.net.http.HttpConnectTimeoutException e) {
				error = ApiError.broken(key, e, false);
			} catch (HttpTimeoutException e) {
				throw ApiError.broken(key, e, true);
			} catch (IOException | RuntimeException e) {
				throw ApiError.broken(key, e, true);
			}
			boolean again = (error.kind == ApiError.Kind.BUSY || error.kind == ApiError.Kind.DOWN) && !error.noRetry && attempt < TRIES;
			long wait = error.waitMillis >= 0 ? error.waitMillis : (long) (400 * Math.pow(2, attempt) * (0.75 + ThreadLocalRandom.current().nextDouble() / 2));
			if (!again || wait > LONGEST_WAIT || System.nanoTime() + wait * 1_000_000 > deadline) throw error;
			Thread.sleep(wait);
		}
	}

	/** Сначала retry-after-ms, потом Retry-After в секундах: порядок из docs/guides/rate-limits. */
	private static long waitMillis(HttpResponse<?> r) {
		for (String[] h : new String[][] {{"retry-after-ms", "1"}, {"retry-after", "1000"}}) {
			String v = r.headers().firstValue(h[0]).orElse("");
			if (v.matches("\\d{1,9}(\\.\\d{1,3})?")) return Math.round(Double.parseDouble(v) * Integer.parseInt(h[1]));
		}
		return -1;
	}

	/** Открывает разговор Realtime. События приходят из сетевого потока по порядку; ended вызывается один раз. */
	public CompletableFuture<Realtime> talk(String model, UUID player, Consumer<JsonObject> event, Consumer<ApiError> ended) {
		URI at = URI.create(base.toString().replaceFirst("^http", "ws") + "/v1/realtime?model=" + model);
		Realtime r = new Realtime(key, event, ended);
		return http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(8)).header("Authorization", key.header()).header("OpenAI-Safety-Identifier", anonymous(player))
			.buildAsync(at, r).handle((ws, e) -> {
				if (e == null) return r;
				Throwable cause = e.getCause() == null ? e : e.getCause();
				if (cause instanceof WebSocketHandshakeException h && h.getResponse() != null) throw ApiError.of(key, h.getResponse().statusCode(), h.getResponse().body() instanceof String s ? s : "", waitMillis(h.getResponse()), false);
				throw ApiError.broken(key, cause, false);
			});
	}
}
