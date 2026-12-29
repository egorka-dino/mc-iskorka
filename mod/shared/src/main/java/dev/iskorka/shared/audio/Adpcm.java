package dev.iskorka.shared.audio;

/**
 * IMA ADPCM: 24 кГц, моно, 4 бита на отсчёт. Речь занимает 12 КБ/с вместо 48, а кодек — эти две функции без библиотек.
 * Каждый кусок начинается со своего состояния (4 байта), поэтому потеря одного не портит следующие.
 */
public final class Adpcm {
	public static final int RATE = 24_000;
	/** Один кусок — 40 мс. */
	public static final int SAMPLES = RATE / 25;
	public static final int HEAD = 4;
	/** Больше такого куска не бывает: с запасом втрое. */
	public static final int MAX_CHUNK = HEAD + SAMPLES / 2 * 3;

	private static final int[] STEP = {7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
		337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845,
		8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767};
	private static final int[] INDEX = {-1, -1, -1, -1, 2, 4, 6, 8};

	private Adpcm() {}

	/** Состояние кодировщика между кусками. */
	public static final class Encoder {
		private int value, index;

		public byte[] encode(short[] pcm) {
			byte[] out = new byte[HEAD + (pcm.length + 1) / 2];
			out[0] = (byte) value;
			out[1] = (byte) (value >> 8);
			out[2] = (byte) index;
			for (int i = 0; i < pcm.length; i++) {
				int step = STEP[index], diff = pcm[i] - value, code = 0;
				if (diff < 0) {
					code = 8;
					diff = -diff;
				}
				if (diff >= step) {
					code |= 4;
					diff -= step;
				}
				if (diff >= step >> 1) {
					code |= 2;
					diff -= step >> 1;
				}
				if (diff >= step >> 2) code |= 1;
				value = next(value, step, code);
				index = Math.clamp(index + INDEX[code & 7], 0, 88);
				out[HEAD + i / 2] |= (byte) ((i & 1) == 0 ? code : code << 4);
			}
			return out;
		}
	}

	/** @return null, если это не наш кусок: чужие данные сервер не роняют. */
	public static short[] decode(byte[] in) {
		if (in.length <= HEAD || in.length > MAX_CHUNK || in[2] < 0 || in[2] > 88 || in[3] != 0) return null;
		int value = (short) (in[0] & 0xff | in[1] << 8), index = in[2];
		short[] out = new short[(in.length - HEAD) * 2];
		for (int i = 0; i < out.length; i++) {
			int code = (i & 1) == 0 ? in[HEAD + i / 2] & 15 : in[HEAD + i / 2] >> 4 & 15;
			value = next(value, STEP[index], code);
			index = Math.clamp(index + INDEX[code & 7], 0, 88);
			out[i] = (short) value;
		}
		return out;
	}

	private static int next(int value, int step, int code) {
		int d = step >> 3;
		if ((code & 4) != 0) d += step;
		if ((code & 2) != 0) d += step >> 1;
		if ((code & 1) != 0) d += step >> 2;
		return Math.clamp((code & 8) != 0 ? value - d : value + d, Short.MIN_VALUE, Short.MAX_VALUE);
	}

	public static byte[] bytes(short[] pcm) {
		byte[] out = new byte[pcm.length * 2];
		for (int i = 0; i < pcm.length; i++) {
			out[i * 2] = (byte) pcm[i];
			out[i * 2 + 1] = (byte) (pcm[i] >> 8);
		}
		return out;
	}

	public static short[] shorts(byte[] pcm) {
		short[] out = new short[pcm.length / 2];
		for (int i = 0; i < out.length; i++) out[i] = (short) (pcm[i * 2] & 0xff | pcm[i * 2 + 1] << 8);
		return out;
	}

	/** 48 → 24 кГц с простым фильтром: иначе шипящие превращаются в свист. */
	public static final class Halver {
		private static final float[] TAPS = {-0.0317f, 0, 0.2817f, 0.5f, 0.2817f, 0, -0.0317f};
		private short[] tail = new short[TAPS.length - 1];

		public short[] halve(short[] in) {
			short[] all = new short[tail.length + in.length];
			System.arraycopy(tail, 0, all, 0, tail.length);
			System.arraycopy(in, 0, all, tail.length, in.length);
			short[] out = new short[in.length / 2];
			for (int i = 0; i < out.length; i++) {
				float sum = 0;
				for (int t = 0; t < TAPS.length; t++) sum += TAPS[t] * all[i * 2 + t];
				out[i] = (short) Math.clamp(Math.round(sum), Short.MIN_VALUE, Short.MAX_VALUE);
			}
			tail = java.util.Arrays.copyOfRange(all, all.length - tail.length, all.length);
			return out;
		}
	}
}
