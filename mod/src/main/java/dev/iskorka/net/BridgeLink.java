package dev.iskorka.net;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Соединение мода с локальным мостом. Адрес и одноразовый токен читаются из run/bridge.json при каждой попытке. */
public final class BridgeLink {
	private static final Logger LOG = LoggerFactory.getLogger("iskorka-link");
	private final String role;
	private final Path file;
	private final Consumer<JsonObject> onJson;
	private final Consumer<byte[]> onAudio;
	private final Consumer<Boolean> onState;
	private volatile WebSocket socket;
	private volatile boolean running = true;
	private CompletableFuture<?> tail = CompletableFuture.completedFuture(null);

	public BridgeLink(String role, Path file, Consumer<JsonObject> onJson, Consumer<byte[]> onAudio, Consumer<Boolean> onState) {
		this.role = role;
		this.file = file;
		this.onJson = onJson;
		this.onAudio = onAudio;
		this.onState = onState;
	}

	public void start() {
		Thread.ofPlatform().daemon().name("iskorka-link-" + role).start(this::loop);
	}

	public boolean connected() {
		return socket != null;
	}

	private void loop() {
		HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
		while (running) {
			CompletableFuture<Void> closed = new CompletableFuture<>();
			try {
				JsonObject cfg = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
				WebSocket ws = http.newWebSocketBuilder()
					.buildAsync(URI.create("ws://127.0.0.1:" + cfg.get("port").getAsInt() + "/"), new Listener(closed)).join();
				JsonObject hello = new JsonObject();
				hello.addProperty("type", "hello");
				hello.addProperty("role", role);
				hello.addProperty("token", cfg.get("token").getAsString());
				synchronized (this) {
					tail = ws.sendText(hello.toString(), true);
					socket = ws;
				}
				LOG.info("Мост подключён ({})", role);
				onState.accept(true);
				closed.join();
			} catch (Exception e) {
				LOG.debug("Мост недоступен: {}", e.toString());
			}
			if (socket != null) {
				socket = null;
				LOG.warn("Связь с мостом потеряна ({})", role);
				onState.accept(false);
			}
			try {
				Thread.sleep(1000);
			} catch (InterruptedException e) {
				return;
			}
		}
	}

	public synchronized void send(JsonObject msg) {
		WebSocket ws = socket;
		if (ws != null) tail = tail.handle((a, b) -> null).thenCompose(x -> ws.sendText(msg.toString(), true));
	}

	public synchronized void sendAudio(byte[] pcm) {
		WebSocket ws = socket;
		if (ws != null) tail = tail.handle((a, b) -> null).thenCompose(x -> ws.sendBinary(ByteBuffer.wrap(pcm), true));
	}

	public void stop() {
		running = false;
		WebSocket ws = socket;
		if (ws != null) ws.abort();
	}

	private final class Listener implements WebSocket.Listener {
		private final CompletableFuture<Void> closed;
		private final StringBuilder text = new StringBuilder();
		private final ByteArrayOutputStream binary = new ByteArrayOutputStream();

		Listener(CompletableFuture<Void> closed) {
			this.closed = closed;
		}

		@Override
		public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
			text.append(data);
			if (last) {
				String full = text.toString();
				text.setLength(0);
				try {
					onJson.accept(JsonParser.parseString(full).getAsJsonObject());
				} catch (Exception e) {
					LOG.error("Сообщение моста не обработано", e);
				}
			}
			ws.request(1);
			return null;
		}

		@Override
		public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
			byte[] chunk = new byte[data.remaining()];
			data.get(chunk);
			binary.writeBytes(chunk);
			if (last) {
				byte[] full = binary.toByteArray();
				binary.reset();
				onAudio.accept(full);
			}
			ws.request(1);
			return null;
		}

		@Override
		public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
			closed.complete(null);
			return null;
		}

		@Override
		public void onError(WebSocket ws, Throwable error) {
			closed.complete(null);
		}
	}
}
