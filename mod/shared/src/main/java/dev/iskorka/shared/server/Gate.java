package dev.iskorka.shared.server;

/** Сколько можно за раз и в секунду. Лишнее отбрасывается, а не копится. */
final class Gate {
	private final double burst, perSecond;
	private double left;
	private long at = System.nanoTime();

	Gate(double burst, double perSecond) {
		this.burst = burst;
		this.perSecond = perSecond;
		left = burst;
	}

	boolean pass() {
		return pass(System.nanoTime());
	}

	boolean pass(long now) {
		left = Math.min(burst, left + (now - at) / 1e9 * perSecond);
		at = now;
		if (left < 1) return false;
		left--;
		return true;
	}
}
