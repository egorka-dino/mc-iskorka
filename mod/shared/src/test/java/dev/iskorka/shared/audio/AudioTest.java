package dev.iskorka.shared.audio;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class AudioTest {
	private static short[] tone(double hz, int samples) {
		short[] s = new short[samples];
		for (int i = 0; i < samples; i++) s[i] = (short) (9000 * Math.sin(2 * Math.PI * hz * i / Adpcm.RATE));
		return s;
	}

	private static double hz(short[] s, int from, int to) {
		int ups = 0, first = -1, last = 0;
		for (int i = from + 1; i < to; i++) if (s[i - 1] < 0 && s[i] >= 0) {
			ups++;
			if (first < 0) first = i;
			last = i;
		}
		return (ups - 1) * (double) Adpcm.RATE / (last - first);
	}

	@Test
	void compressedSoundIsCloseToTheOriginal() {
		short[] in = tone(440, Adpcm.SAMPLES * 25);
		Adpcm.Encoder e = new Adpcm.Encoder();
		double signal = 0, noise = 0;
		for (int at = 0; at < in.length; at += Adpcm.SAMPLES) {
			byte[] chunk = e.encode(Arrays.copyOfRange(in, at, at + Adpcm.SAMPLES));
			assertTrue(chunk.length <= Adpcm.MAX_CHUNK && chunk.length < 520);
			short[] out = Adpcm.decode(chunk);
			assertEquals(Adpcm.SAMPLES, out.length);
			for (int i = 0; i < out.length; i++) {
				signal += Math.pow(in[at + i], 2);
				noise += Math.pow(in[at + i] - out[i], 2);
			}
		}
		assertTrue(10 * Math.log10(signal / noise) > 20, "шум " + 10 * Math.log10(signal / noise));
	}

	@Test
	void junkNeverBreaksTheDecoder() {
		Random r = new Random(1);
		for (int i = 0; i < 20_000; i++) {
			byte[] junk = new byte[r.nextInt(1600)];
			r.nextBytes(junk);
			short[] out = Adpcm.decode(junk);
			assertTrue(out == null || out.length <= Adpcm.SAMPLES * 3);
		}
		assertNull(Adpcm.decode(new byte[0]));
	}

	@Test
	void pitchGoesUpAndLengthStays() {
		short[] in = tone(200, Adpcm.RATE * 2);
		Pitch p = new Pitch(1.22);
		List<short[]> parts = new ArrayList<>();
		// Куски такой же неровной длины, как из сети.
		for (int at = 0, n = 700; at < in.length; at += n, n = 300 + (n * 7) % 2900) parts.add(p.push(Arrays.copyOfRange(in, at, Math.min(in.length, at + n))));
		parts.add(p.finish());
		int total = parts.stream().mapToInt(x -> x.length).sum(), at = 0;
		short[] out = new short[total];
		for (short[] x : parts) {
			System.arraycopy(x, 0, out, at, x.length);
			at += x.length;
		}
		assertEquals(in.length, total, in.length * 0.02);
		assertEquals(244, hz(out, total / 4, total * 3 / 4), 6);
	}

	@Test
	void halvingKeepsTheTone() {
		short[] in = new short[48_000];
		for (int i = 0; i < in.length; i++) in[i] = (short) (9000 * Math.sin(2 * Math.PI * 500 * i / 48_000.0));
		Adpcm.Halver h = new Adpcm.Halver();
		short[] out = new short[24_000];
		for (int at = 0; at < in.length; at += 960) System.arraycopy(h.halve(Arrays.copyOfRange(in, at, at + 960)), 0, out, at / 2, 480);
		assertEquals(500, hz(out, 1000, 23_000), 2);
	}
}
