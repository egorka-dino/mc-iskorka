package dev.iskorka.client;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import org.lwjgl.BufferUtils;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.ALC11;

/** Запись, пока зажата клавиша: 48 кГц, моно, 16 бит, кусками по 20 мс. Микрофон открыт только на это время. */
public final class MicRecorder {
	public static final int RATE = 48_000;
	private static final int CHUNK = RATE / 50;

	/** Что вышло: длительность и громкость; peak == 0 означает, что macOS отдаёт тишину вместо звука. */
	public record Take(int millis, int peak, String error) {}

	private volatile boolean recording;
	private Thread thread;

	public boolean active() {
		return recording;
	}

	public void start(Consumer<byte[]> onChunk, Consumer<Take> onEnd) {
		run("iskorka-mic", onEnd, (chunk, take) -> capture(onChunk, take));
	}

	/** Проверка без микрофона: файл проходит тем же путём и в реальном темпе. */
	public void startFile(java.nio.file.Path wav, Consumer<byte[]> onChunk, Consumer<Take> onEnd) {
		run("iskorka-wav", onEnd, (chunk, take) -> play(wav, onChunk, take));
	}

	public void stop() {
		recording = false;
	}

	private void run(String name, Consumer<Take> onEnd, BiConsumer<Object, int[]> body) {
		if (recording || (thread != null && thread.isAlive())) return;
		recording = true;
		thread = Thread.ofPlatform().daemon().name(name).start(() -> {
			int[] take = {0, 0}; // сэмплы, пик
			String error = null;
			try {
				body.accept(null, take);
			} catch (RuntimeException e) {
				error = e.getMessage();
			}
			recording = false;
			onEnd.accept(new Take(take[0] / (RATE / 1000), take[1], error));
		});
	}

	private void capture(Consumer<byte[]> onChunk, int[] take) {
		long device = ALC11.alcCaptureOpenDevice((ByteBuffer) null, RATE, AL10.AL_FORMAT_MONO16, RATE);
		if (device == 0) throw new IllegalStateException("микрофон не открылся");
		try {
			ALC11.alcCaptureStart(device);
			ShortBuffer buf = BufferUtils.createShortBuffer(CHUNK);
			while (true) {
				boolean last = !recording;
				while (ALC10.alcGetInteger(device, ALC11.ALC_CAPTURE_SAMPLES) >= CHUNK) {
					buf.clear();
					ALC11.alcCaptureSamples(device, buf, CHUNK);
					byte[] out = new byte[CHUNK * 2];
					ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(buf);
					emit(out, onChunk, take);
				}
				if (last) break;
				Thread.sleep(5);
			}
			ALC11.alcCaptureStop(device);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} finally {
			ALC11.alcCaptureCloseDevice(device);
		}
	}

	private void play(java.nio.file.Path wav, Consumer<byte[]> onChunk, int[] take) {
		AudioFormat want = new AudioFormat(RATE, 16, 1, true, false);
		try (AudioInputStream in = AudioSystem.getAudioInputStream(want, AudioSystem.getAudioInputStream(wav.toFile()))) {
			long t0 = System.nanoTime();
			byte[] b;
			for (int i = 1; recording && (b = in.readNBytes(CHUNK * 2)).length > 0; i++) {
				emit(b, onChunk, take);
				long wait = t0 + i * 20_000_000L - System.nanoTime();
				if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
			}
		} catch (Exception e) {
			throw new IllegalStateException("файл не читается: " + e.getMessage());
		}
	}

	private static void emit(byte[] pcm, Consumer<byte[]> onChunk, int[] take) {
		take[0] += pcm.length / 2;
		take[1] = Math.max(take[1], peak(pcm));
		onChunk.accept(pcm);
	}

	static int peak(byte[] pcm) {
		int max = 0;
		for (int i = 0; i + 1 < pcm.length; i += 2) max = Math.max(max, Math.abs((short) ((pcm[i] & 0xff) | pcm[i + 1] << 8)));
		return max;
	}
}
