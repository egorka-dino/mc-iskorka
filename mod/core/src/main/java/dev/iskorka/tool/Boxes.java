package dev.iskorka.tool;

import dev.iskorka.Config;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;

/** Одинаковые блоки складываются в коробки: на чужом сервере каждая коробка — одна команда. */
public final class Boxes {
	public record Box<S>(S what, BlockPos from, BlockPos to) {}

	private Boxes() {}

	public static <S> List<Box<S>> of(Map<BlockPos, S> cells) {
		Map<S, List<BlockPos>> byState = new LinkedHashMap<>();
		cells.forEach((p, s) -> byState.computeIfAbsent(s, x -> new ArrayList<>()).add(p));
		List<Box<S>> out = new ArrayList<>();
		byState.forEach((state, list) -> {
			list.sort(Comparator.<BlockPos>comparingInt(BlockPos::getY).thenComparingInt(BlockPos::getZ).thenComparingInt(BlockPos::getX));
			Set<BlockPos> left = new HashSet<>(list);
			for (BlockPos a : list) {
				if (!left.contains(a)) continue;
				int x = a.getX(), y = a.getY(), z = a.getZ();
				while (left.contains(new BlockPos(x + 1, a.getY(), a.getZ()))) x++;
				while (all(left, a, new BlockPos(x, a.getY(), z + 1), new BlockPos(a.getX(), a.getY(), z + 1))) z++;
				while (volume(a, new BlockPos(x, y + 1, z)) <= Config.MAX_FILL_BY_COMMAND && all(left, a, new BlockPos(x, y + 1, z), new BlockPos(a.getX(), y + 1, a.getZ()))) y++;
				BlockPos b = new BlockPos(x, y, z);
				for (BlockPos p : BlockPos.betweenClosed(a, b)) left.remove(p);
				out.add(new Box<>(state, a, b));
			}
		});
		return out;
	}

	private static boolean all(Set<BlockPos> left, BlockPos start, BlockPos to, BlockPos from) {
		if (volume(start, to) > Config.MAX_FILL_BY_COMMAND) return false;
		for (BlockPos p : BlockPos.betweenClosed(from, to)) if (!left.contains(p)) return false;
		return true;
	}

	public static long volume(BlockPos a, BlockPos b) {
		return (Math.abs(a.getX() - b.getX()) + 1L) * (Math.abs(a.getY() - b.getY()) + 1L) * (Math.abs(a.getZ() - b.getZ()) + 1L);
	}
}
