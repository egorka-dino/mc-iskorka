package dev.iskorka.shared.server;

import dev.iskorka.shared.audio.Adpcm;
import dev.iskorka.shared.audio.Pitch;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

/** Рот у Искорки один: фразы разным игрокам звучат по очереди и не смешиваются. Звук отдаётся чуть быстрее, чем играет, чтобы его можно было прервать. Только поток Hub. */
final class Mouth {
	/** Насколько вперёд отдавать звук: столько клиент держит про запас. */
	private static final int LEAD_MILLIS = 320;
	private static final int CHUNK_MILLIS = 40;
	/** Модель замолчала посреди фразы и не закончила её: рот не должен ждать вечно. */
	private static final long STUCK_NANOS = 8_000_000_000L;
	private static final int LONGEST_MILLIS = 90_000;

	interface Ears {
		/** Раздать кусок звука тем, кому слышно. */
		void play(Phrase phrase, byte[] chunk);

		void stop(Phrase phrase);
	}

	static final class Phrase {
		final int id;
		final UUID to;
		String text = "";
		/** Сказано по памяти игрока: слышит и видит только он. */
		boolean secret;
		private final Pitch pitch;
		private final Adpcm.Encoder encoder = new Adpcm.Encoder();
		private final Deque<byte[]> chunks = new ArrayDeque<>();
		private short[] rest = new short[0];
		private boolean complete, over;
		private long startedAt, touchedAt = System.nanoTime();
		private int sent, received;

		private Phrase(int id, UUID to, double pitch) {
			this.id = id;
			this.to = to;
			this.pitch = new Pitch(pitch);
		}

		void sound(short[] pcm) {
			received += pcm.length;
			if (over || received / (Adpcm.RATE / 1000) > LONGEST_MILLIS) return;
			touchedAt = System.nanoTime();
			cut(pitch.push(pcm), false);
		}

		void complete() {
			if (complete) return;
			complete = true;
			cut(pitch.finish(), true);
		}

		private void cut(short[] more, boolean all) {
			short[] have = new short[rest.length + more.length];
			System.arraycopy(rest, 0, have, 0, rest.length);
			System.arraycopy(more, 0, have, rest.length, more.length);
			int at = 0;
			for (; at + Adpcm.SAMPLES <= have.length; at += Adpcm.SAMPLES) chunks.add(encoder.encode(java.util.Arrays.copyOfRange(have, at, at + Adpcm.SAMPLES)));
			rest = java.util.Arrays.copyOfRange(have, at, have.length);
			if (all && rest.length > 0) {
				chunks.add(encoder.encode(java.util.Arrays.copyOf(rest, Adpcm.SAMPLES)));
				rest = new short[0];
			}
		}

		boolean over() {
			return over;
		}

		/** Сколько уже прозвучало у слушателей, мс. */
		int heardMillis() {
			return startedAt == 0 ? 0 : (int) Math.min(sent * CHUNK_MILLIS, (System.nanoTime() - startedAt) / 1_000_000);
		}
	}

	private final Ears ears;
	private final double pitch;
	private final Deque<Phrase> queue = new ArrayDeque<>();
	private int ids;

	Mouth(Ears ears, double pitch) {
		this.ears = ears;
		this.pitch = pitch;
	}

	Phrase phrase(UUID to) {
		Phrase p = new Phrase(++ids, to, pitch);
		queue.add(p);
		return p;
	}

	/** Кому она говорит прямо сейчас; null — молчит. */
	Phrase speaking() {
		Phrase p = queue.peek();
		return p != null && p.startedAt != 0 ? p : null;
	}

	void hush(Phrase p) {
		if (p == null || p.over) return;
		p.over = true;
		queue.remove(p);
		if (p.startedAt != 0) ears.stop(p);
	}

	void tick() {
		long now = System.nanoTime();
		// Пустая фраза в начале очереди никого не держит: первой звучит та, у которой уже есть звук.
		if (!queue.isEmpty() && queue.peek().startedAt == 0) {
			for (Phrase p : new ArrayList<>(queue)) if (p.complete && p.chunks.isEmpty()) {
				p.over = true;
				queue.remove(p);
			}
			Phrase ready = queue.stream().filter(p -> p.chunks.size() >= 3 || p.complete).findFirst().orElse(null);
			if (ready == null) {
				queue.removeIf(p -> now - p.touchedAt > STUCK_NANOS && (p.over = true));
				return;
			}
			queue.remove(ready);
			queue.addFirst(ready);
			ready.startedAt = now;
		}
		Phrase p = queue.peek();
		if (p == null) return;
		// Модель отстала от собственной речи: сдвигаем начало, чтобы потом не выпалить всё разом.
		if (p.chunks.isEmpty() && !p.complete && now - p.startedAt > p.sent * CHUNK_MILLIS * 1_000_000L) p.startedAt = now - p.sent * CHUNK_MILLIS * 1_000_000L;
		while (!p.chunks.isEmpty() && p.sent * CHUNK_MILLIS < (now - p.startedAt) / 1_000_000 + LEAD_MILLIS) {
			ears.play(p, p.chunks.poll());
			p.sent++;
		}
		boolean stuck = !p.complete && p.chunks.isEmpty() && now - p.touchedAt > STUCK_NANOS;
		if (stuck || p.complete && p.chunks.isEmpty() && (now - p.startedAt) / 1_000_000 >= p.sent * CHUNK_MILLIS) {
			p.over = true;
			queue.remove(p);
		}
	}

	List<Phrase> waiting() {
		return List.copyOf(queue);
	}
}
