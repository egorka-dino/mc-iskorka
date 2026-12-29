package dev.iskorka.client;

import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.BufferUtils;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.AL11;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Речь из точки, где летит Allay. Свой источник OpenAL в контексте игры: обычные потоковые звуки игры буферизуют по секунде. */
public final class VoicePlayer {
	private static final Logger LOG = LoggerFactory.getLogger("iskorka-voice");
	private static final int PREBUFFER = 4;
	private final ConcurrentLinkedQueue<byte[]> queue = new ConcurrentLinkedQueue<>();
	private final Runnable onStarted;
	private final int rate;
	/** Дальше этого не слышно. */
	private volatile float reach = 40;
	private volatile Vec3 position;
	private volatile float volume = 1;
	private volatile boolean flush;
	private volatile boolean speaking;
	private int source;
	private long firstQueued;

	public VoicePlayer(int rate, Runnable onStarted) {
		this.rate = rate;
		this.onStarted = onStarted;
		Thread.ofPlatform().daemon().name("iskorka-voice").start(this::loop);
	}

	public void add(byte[] pcm) {
		queue.add(pcm);
	}

	public void stop() {
		queue.clear();
		flush = true;
	}

	public boolean speaking() {
		return speaking;
	}

	public void reach(float blocks) {
		reach = Math.max(8, blocks);
	}

	public void update(Vec3 pos, float vol) {
		position = pos;
		volume = vol;
	}

	private void loop() {
		while (true) {
			try {
				Thread.sleep(8);
				if (source != 0 || !queue.isEmpty() || flush) pump();
			} catch (InterruptedException e) {
				return;
			} catch (Throwable t) {
				LOG.warn("Звук: {}", t.toString());
				source = 0;
				speaking = false;
			}
		}
	}

	private void pump() {
		if (source == 0 || !AL10.alIsSource(source)) {
			// Звуковое устройство могло смениться: старый источник пропал вместе с контекстом.
			source = AL10.alGenSources();
			// Игра включила AL_SOURCE_DISTANCE_MODEL, поэтому затухание задаётся самому источнику.
			AL10.alSourcei(source, AL10.AL_DISTANCE_MODEL, AL11.AL_LINEAR_DISTANCE_CLAMPED);
			AL10.alSourcef(source, AL10.AL_REFERENCE_DISTANCE, 4);
			AL10.alSourcef(source, AL10.AL_MAX_DISTANCE, reach);
			AL10.alSourcef(source, AL10.AL_ROLLOFF_FACTOR, 1);
		}
		if (flush) {
			flush = false;
			AL10.alSourceStop(source);
		}
		for (int n = AL10.alGetSourcei(source, AL10.AL_BUFFERS_PROCESSED); n > 0; n--) AL10.alDeleteBuffers(AL10.alSourceUnqueueBuffers(source));
		Vec3 p = position;
		if (p != null) AL10.alSource3f(source, AL10.AL_POSITION, (float) p.x, (float) p.y, (float) p.z);
		AL10.alSourcef(source, AL10.AL_GAIN, volume);
		boolean playing = AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE) == AL10.AL_PLAYING;
		if (!playing) {
			if (speaking) speaking = false;
			if (queue.isEmpty()) return;
			if (firstQueued == 0) firstQueued = System.nanoTime();
			if (queue.size() < PREBUFFER && System.nanoTime() - firstQueued < 120_000_000L) return;
			firstQueued = 0;
		}
		byte[] pcm;
		while (AL10.alGetSourcei(source, AL10.AL_BUFFERS_QUEUED) < 50 && (pcm = queue.poll()) != null) {
			ByteBuffer data = BufferUtils.createByteBuffer(pcm.length).put(pcm).flip();
			int buffer = AL10.alGenBuffers();
			AL10.alBufferData(buffer, AL10.AL_FORMAT_MONO16, data, rate);
			AL10.alSourceQueueBuffers(source, buffer);
		}
		if (!playing) {
			AL10.alSourcePlay(source);
			int error = AL10.alGetError();
			if (error != AL10.AL_NO_ERROR) LOG.warn("OpenAL: ошибка {}", error);
			speaking = true;
			onStarted.run();
		}
	}
}
