package dev.iskorka.client;

import dev.iskorka.Config;
import dev.iskorka.world.BlockEditor.Saved;
import dev.iskorka.world.Recorder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/** Снимок для отмены на чужом сервере: какие блоки изменились на глазах у клиента, пока шла команда. Содержимого сундуков клиент не видит. */
public final class BlockWatch {
	private static final int TRAIL_MARGIN = 40;
	private static final List<BlockWatch> all = new ArrayList<>();

	/** Блоки, которые сейчас возвращает отмена: в снимки других команд они не идут, иначе те «вернут» уже убранное. */
	private static Set<BlockPos> restoring = Set.of();

	private final ClientLevel level;
	private final Predicate<BlockPos> region;
	private final boolean destroyedOnly;
	private final Map<BlockPos, Saved> changed = new LinkedHashMap<>();
	private BoundingBox trail;
	private long trailUntil;

	/** region — где ждём изменений; чужие постройки в других местах не запоминаем. */
	BlockWatch(ClientLevel level, Predicate<BlockPos> region) {
		this(level, region, false);
	}

	/** destroyedOnly — долгое наблюдение за опасными мобами: только исчезнувшие блоки, чтобы не записать на их счёт чужую стройку рядом. */
	BlockWatch(ClientLevel level, Predicate<BlockPos> region, boolean destroyedOnly) {
		this.level = level;
		this.region = region;
		this.destroyedOnly = destroyedOnly;
		all.add(this);
	}

	public static void changing(ClientLevel level, BlockPos pos, BlockState next) {
		for (int i = 0; i < all.size(); i++) if (all.get(i).level == level) all.get(i).record(pos, next);
	}

	private void record(BlockPos pos, BlockState next) {
		BlockState old = level.getBlockState(pos);
		if (old == next || changed.size() >= Config.MAX_RECORDED_BLOCKS && !changed.containsKey(pos)) return;
		Saved known = changed.get(pos);
		if (known == null && restoring.contains(pos)) return;
		if (known == null && destroyedOnly && !next.isAir()) return;
		if (trail == null ? !region.test(pos) : !trail.isInside(pos) || !Recorder.spreads(old) && !Recorder.spreads(next)) return;
		changed.put(pos.immutable(), new Saved(known == null ? old : known.before(), null, next));
	}

	/** Команда закончилась; дальше следим только за растекающейся водой и осыпающимся песком. */
	BlockWatch close() {
		changed.values().removeIf(s -> s.before() == s.after());
		if (changed.isEmpty()) all.remove(this);
		else {
			trail = BoundingBox.encapsulatingPositions(changed.keySet()).orElseThrow().inflatedBy(TRAIL_MARGIN);
			trailUntil = System.nanoTime() + Config.TRAIL_SECONDS * 1_000_000_000L;
		}
		return this;
	}

	/** Сервер не ответил вовремя, а команды ещё могут выполниться: ждём их последствий там же. */
	BlockWatch late() {
		trailUntil = System.nanoTime() + Config.TRAIL_SECONDS * 1_000_000_000L;
		return this;
	}

	void forget() {
		all.remove(this);
	}

	static void tick() {
		if (!all.isEmpty()) all.removeIf(w -> w.trailUntil != 0 && System.nanoTime() > w.trailUntil);
	}

	static void restoring(Set<BlockPos> cells) {
		restoring = Set.copyOf(cells);
	}

	static void forgetAll() {
		restoring = Set.of();
		all.clear();
	}

	Map<BlockPos, Saved> changed() {
		return changed;
	}

	ClientLevel level() {
		return level;
	}

	int size() {
		return changed.size();
	}
}
