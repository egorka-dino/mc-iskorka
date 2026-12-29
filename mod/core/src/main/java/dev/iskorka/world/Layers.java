package dev.iskorka.world;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;

/**
 * Порядок снимков разных просьб. Один игрок построил, другой достроил поверх: отмена первого не должна сломать работу второго,
 * а отмена второго потом не должна вернуть уже отменённое первым. Снимки держит журнал отмены; забытые им пропадают и отсюда.
 */
final class Layers<L> {
	private record Layer<L>(L level, WeakReference<Map<BlockPos, BlockEditor.Saved>> saved) {}

	private final List<Layer<L>> all = new ArrayList<>();

	void add(L level, Map<BlockPos, BlockEditor.Saved> saved) {
		all.removeIf(l -> l.saved.get() == null || l.saved.get() == saved);
		all.add(new Layer<>(level, new WeakReference<>(saved)));
	}

	/** Снимки, сделанные позже этого в том же измерении, ближайший первым. */
	List<Map<BlockPos, BlockEditor.Saved>> after(L level, Map<BlockPos, BlockEditor.Saved> saved) {
		List<Map<BlockPos, BlockEditor.Saved>> out = new ArrayList<>();
		boolean seen = false;
		for (Layer<L> l : all) {
			Map<BlockPos, BlockEditor.Saved> m = l.saved.get();
			if (m == saved) seen = true;
			else if (seen && m != null && l.level == level) out.add(m);
		}
		return out;
	}

	/** Снимок отменён: его клетки больше никого не касаются. */
	void remove(Map<BlockPos, BlockEditor.Saved> saved) {
		all.removeIf(l -> l.saved.get() == saved);
	}

	void clear() {
		all.clear();
	}

	/** @return true, если клетку позже занял другой снимок: теперь он вернёт то, что было до нас. */
	static boolean handOver(List<Map<BlockPos, BlockEditor.Saved>> later, BlockPos pos, BlockEditor.Saved ours) {
		for (Map<BlockPos, BlockEditor.Saved> l : later) {
			BlockEditor.Saved next = l.get(pos);
			if (next == null) continue;
			l.put(pos, new BlockEditor.Saved(ours.before(), ours.entity(), next.after()));
			return true;
		}
		return false;
	}
}
