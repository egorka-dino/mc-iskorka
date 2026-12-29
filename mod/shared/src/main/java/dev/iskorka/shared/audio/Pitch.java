package dev.iskorka.shared.audio;

/**
 * Поднимает голос до детского, не меняя темпа: сначала речь растягивается наложением похожих кусочков (WSOLA),
 * потом читается во столько же раз быстрее.
 */
public final class Pitch {
	private static final int HOP = 360, FRAME = HOP * 2, SEARCH = 150;
	private static final float[] WINDOW = new float[FRAME];

	static {
		for (int i = 0; i < FRAME; i++) WINDOW[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / FRAME));
	}

	private final double factor;
	private float[] in = new float[0];
	/** Где в in начинается следующий кусочек по расписанию и где кончился прошлый на самом деле. */
	private double plan = 0;
	private int last = -1;
	private float[] overlap = new float[HOP];
	private float[] stretched = new float[0];
	private double read = 0;

	public Pitch(double factor) {
		this.factor = factor;
	}

	public short[] push(short[] pcm) {
		if (factor == 1) return pcm;
		float[] more = new float[in.length + pcm.length];
		System.arraycopy(in, 0, more, 0, in.length);
		for (int i = 0; i < pcm.length; i++) more[in.length + i] = pcm[i];
		in = more;
		stretch();
		return resample();
	}

	/** Конец фразы: дослать то, что ждало продолжения. */
	public short[] finish() {
		return factor == 1 ? new short[0] : push(new short[FRAME + SEARCH * 2 + HOP]);
	}

	private void stretch() {
		java.util.ArrayList<float[]> out = new java.util.ArrayList<>();
		while ((int) plan + SEARCH + FRAME + HOP < in.length) {
			int at = last < 0 ? (int) plan : best((int) plan, last + HOP);
			float[] block = new float[HOP];
			for (int i = 0; i < HOP; i++) {
				block[i] = overlap[i] + in[at + i] * (last < 0 ? 1 : WINDOW[i]);
				overlap[i] = in[at + HOP + i] * WINDOW[HOP + i];
			}
			out.add(block);
			last = at;
			plan += HOP / factor;
		}
		// Прочитанное больше не нужно.
		int drop = Math.max(0, Math.min((int) plan - SEARCH, last));
		if (drop > 4096) {
			in = java.util.Arrays.copyOfRange(in, drop, in.length);
			plan -= drop;
			last -= drop;
		}
		float[] all = new float[stretched.length + out.size() * HOP];
		System.arraycopy(stretched, 0, all, 0, stretched.length);
		for (int i = 0; i < out.size(); i++) System.arraycopy(out.get(i), 0, all, stretched.length + i * HOP, HOP);
		stretched = all;
	}

	/** Кусочек рядом с планом, который лучше всего продолжает уже сыгранное. */
	private int best(int plan, int natural) {
		int best = plan;
		double top = Double.NEGATIVE_INFINITY;
		for (int at = Math.max(0, plan - SEARCH); at <= plan + SEARCH; at += 2) {
			double sum = 0, power = 1;
			for (int i = 0; i < HOP; i += 3) {
				sum += in[at + i] * in[natural + i];
				power += in[at + i] * in[at + i];
			}
			double score = sum / Math.sqrt(power);
			if (score > top) {
				top = score;
				best = at;
			}
		}
		return best;
	}

	private short[] resample() {
		int n = Math.max(0, (int) ((stretched.length - 2 - read) / factor));
		short[] out = new short[n];
		for (int i = 0; i < n; i++, read += factor) {
			int k = (int) read;
			double t = read - k;
			out[i] = (short) Math.clamp(Math.round(stretched[k] * (1 - t) + stretched[k + 1] * t), Short.MIN_VALUE, Short.MAX_VALUE);
		}
		int drop = (int) read;
		stretched = java.util.Arrays.copyOfRange(stretched, Math.min(drop, stretched.length), stretched.length);
		read -= drop;
		return out;
	}
}
