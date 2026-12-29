package dev.iskorka.world;

import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/** Чистая геометрия частей постройки. Значение карты — ориентация (для скатов крыши) или null. */
public final class Shapes {
	private Shapes() {}

	public static Map<BlockPos, Direction> of(String shape, BlockPos a, BlockPos b, String axis) {
		BlockPos lo = BlockPos.min(a, b), hi = BlockPos.max(a, b);
		int sx = hi.getX() - lo.getX(), sy = hi.getY() - lo.getY(), sz = hi.getZ() - lo.getZ();
		long volume = (sx + 1L) * (sy + 1L) * (sz + 1L);
		if (volume > 200_000) throw new IllegalArgumentException("часть слишком большая: объём " + volume);
		Map<BlockPos, Direction> out = new LinkedHashMap<>();
		if (shape.equals("gable_roof")) {
			gableRoof(out, lo, hi, axis);
			return out;
		}
		for (BlockPos p : BlockPos.betweenClosed(lo, hi)) {
			int x = p.getX() - lo.getX(), y = p.getY() - lo.getY(), z = p.getZ() - lo.getZ();
			boolean edgeX = x == 0 || x == sx, edgeZ = z == 0 || z == sz, edgeY = y == 0 || y == sy;
			boolean in = switch (shape) {
				case "box" -> true;
				case "hollow" -> edgeX || edgeY || edgeZ;
				case "walls" -> edgeX || edgeZ;
				case "sphere" -> ellipsoid(x, sx) + ellipsoid(y, sy) + ellipsoid(z, sz) <= 1.0;
				case "cylinder" -> ellipsoid(x, sx) + ellipsoid(z, sz) <= 1.0;
				default -> throw new IllegalArgumentException("неизвестная форма '" + shape + "'; есть box, hollow, walls, sphere, cylinder, gable_roof");
			};
			if (in) out.put(p.immutable(), null);
		}
		return out;
	}

	private static double ellipsoid(int i, int size) {
		double r = (size + 1) / 2.0, d = i + 0.5 - r;
		return d * d / (r * r);
	}

	/** Двускатная крыша ступеньками; axis — вдоль какой оси идёт конёк. Начинается на высоте lo.y. */
	private static void gableRoof(Map<BlockPos, Direction> out, BlockPos lo, BlockPos hi, String axis) {
		boolean alongX = "x".equals(axis) || (!"z".equals(axis) && hi.getX() - lo.getX() >= hi.getZ() - lo.getZ());
		int width = alongX ? hi.getZ() - lo.getZ() : hi.getX() - lo.getX();
		int from = alongX ? lo.getX() : lo.getZ(), to = alongX ? hi.getX() : hi.getZ();
		for (int i = 0; i * 2 <= width; i++) {
			for (int l = from; l <= to; l++) {
				int y = lo.getY() + i;
				if (alongX) {
					out.put(new BlockPos(l, y, lo.getZ() + i), i * 2 == width ? null : Direction.SOUTH);
					if (i * 2 != width) out.put(new BlockPos(l, y, hi.getZ() - i), Direction.NORTH);
				} else {
					out.put(new BlockPos(lo.getX() + i, y, l), i * 2 == width ? null : Direction.EAST);
					if (i * 2 != width) out.put(new BlockPos(hi.getX() - i, y, l), Direction.WEST);
				}
			}
		}
	}
}
