package dev.iskorka.shared.ai;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.http.WebSocket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Одно соединение Realtime API. Только доставка сообщений: что они значат, решает VoiceLine. */
public final class Realtime implements WebSocket.Listener {
	/** Больше такого события не бывает; иначе чужой ответ съел бы память сервера. */
	private static final int LARGEST = 4 << 20;
	private final ApiKey key;
	private final Consumer<JsonObject> event;
	private final Consumer<ApiError> ended;
	private final AtomicBoolean over = new AtomicBoolean();
	private final StringBuilder text = new StringBuilder();
	private volatile WebSocket socket;
	private CompletableFuture<?> tail = CompletableFuture.completedFuture(null);

	Realtime(ApiKey key, Consumer<JsonObject> event, Consumer<ApiError> ended) {
		this.key = key;
		this.event = event;
		this.ended = ended;
	}

	public synchronized void send(JsonObject message) {
		WebSocket ws = socket;
		if (ws == null || over.get()) return;
		String data = message.toString();
		tail = tail.thenCompose(x -> ws.sendText(data, true)).whenComplete((x, e) -> {
			if (e != null) end(ApiError.broken(key, e, true));
		});
	}

	/** Закрыть самим: ended после этого не вызывается. */
	public void close() {
		if (!over.compareAndSet(false, true)) return;
		WebSocket ws = socket;
		if (ws == null) return;
		synchronized (this) {
			tail.handle((x, e) -> ws.sendClose(WebSocket.NORMAL_CLOSURE, "")).whenComplete((x, e) -> CompletableFuture.delayedExecutor(2, java.util.concurrent.TimeUnit.SECONDS).execute(ws::abort));
		}
	}

	private void end(ApiError why) {
		if (over.compareAndSet(false, true)) ended.accept(why);
	}

	@Override
	public void onOpen(WebSocket ws) {
		socket = ws;
		if (over.get()) ws.abort();
		else ws.request(1);
	}

	@Override
	public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
		text.append(data);
		if (text.length() > LARGEST) {
			ws.abort();
			end(new ApiError(ApiError.Kind.DOWN, "слишком большое событие", true, -1, false));
			return null;
		}
		if (last) {
			String full = text.toString();
			text.setLength(0);
			try {
				JsonObject m = JsonParser.parseString(full).getAsJsonObject();
				if (!over.get()) event.accept(m);
			} catch (RuntimeException e) {
				ws.abort();
				end(ApiError.broken(key, e, true));
			}
		}
		ws.request(1);
		return null;
	}

	@Override
	public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
		end(new ApiError(ApiError.Kind.DOWN, "соединение закрыто: " + code + " " + key.clean(reason), true, -1, false));
		return null;
	}

	@Override
	public void onError(WebSocket ws, Throwable error) {
		end(ApiError.broken(key, error, true));
	}
}
