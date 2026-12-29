package dev.iskorka.world;

import dev.iskorka.Config;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.AABB;

/**
 * Управляемый пожар: сначала снимок всего объёма постройки, потом дома догорают за {@link #BURN_TICKS},
 * а сбежавший огонь гаснет. В конце всё тушится и остаётся только разница со снимком — её и возвращает отмена.
 */
public final class Burn {
	public interface Flammable {
		boolean iskorka$canBurn(BlockState state);
	}

	private enum Phase { SNAPSHOT, FIRE, DIFF, DONE }

	private record Cell(BlockPos pos, double when) {}

	private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
	private static final int BURN_TICKS = 500;
	private static final int GLOW_TICKS = 100;
	/** Снимок и гарантия «дальше не горит»: огонь живёт в SPREAD блоках от домов, а его соседи — всё ещё внутри MARGIN. */
	private static final int MARGIN = 8;
	private static final int SPREAD = 1;
	private static final int GUARD = 24;
	private static final int CELLS_PER_TICK = 120_000;

	private static Burn current;

	private final ServerLevel level;
	private final BoundingBox zone;
	private final BoundingBox guard;
	private final List<BoundingBox> houses;
	private final List<Structures.Part> parts;
	private final BlockState[] before;
	private final Map<BlockPos, CompoundTag> entities = new HashMap<>();
	private final Map<BlockPos, BlockEditor.Saved> changed = new LinkedHashMap<>();
	private final CompletableFuture<Integer> started = new CompletableFuture<>();
	private final CompletableFuture<Map<BlockPos, BlockEditor.Saved>> finished = new CompletableFuture<>();
	private final List<Cell> cells = new ArrayList<>();
	private Phase phase = Phase.SNAPSHOT;
	private int cursor;
	private int burnt;
	private int ticks;

	private Burn(Structures.Site site, List<Structures.Part> parts) {
		level = site.level();
		this.parts = parts;
		houses = parts.stream().map(p -> p.box().inflatedBy(SPREAD)).toList();
		BoundingBox all = BoundingBox.encapsulatingBoxes(parts.stream().map(Structures.Part::box).toList()).orElseThrow().inflatedBy(MARGIN);
		zone = new BoundingBox(all.minX(), Math.max(level.getMinY(), all.minY()), all.minZ(), all.maxX(), Math.min(level.getMaxY(), all.maxY()), all.maxZ());
		guard = zone.inflatedBy(GUARD);
		long volume = (long) zone.getXSpan() * zone.getYSpan() * zone.getZSpan();
		if (volume > Config.MAX_STRUCTURE_VOLUME) throw new IllegalArgumentException("постройка слишком большая: снимок для отмены не поместится, поэтому не поджигаю");
		before = new BlockState[(int) volume];
	}

	/** Поджечь. Будущее готово, когда снимок снят и огонь пошёл; значение — сколько блоков сгорит. */
	public static Burn start(Structures.Site site, List<Structures.Part> parts) {
		if (current != null) throw new IllegalArgumentException("предыдущий пожар ещё не догорел, подожди немного");
		return current = new Burn(site, parts);
	}

	public CompletableFuture<Integer> started() {
		return started;
	}

	public static void tickCurrent() {
		Burn b = current;
		if (b == null) return;
		try {
			b.tick();
		} catch (RuntimeException e) {
			b.started.completeExceptionally(e);
			b.finished.completeExceptionally(e);
			b.phase = Phase.DONE;
		}
		if (b.phase == Phase.DONE) current = null;
	}

	/** Остановка сервера: мир не должен сохраниться горящим. */
	public static void stopCurrent() {
		if (current == null) return;
		current.stop();
		while (current != null) tickCurrent();
	}

	/** Огонь рядом с пожаром, но не у домов: такой надо погасить. */
	public static boolean escaped(ServerLevel level, BlockPos pos) {
		Burn b = current;
		return b != null && b.level == level && b.phase != Phase.SNAPSHOT && b.guard.isInside(pos) && b.houses.stream().noneMatch(h -> h.isInside(pos));
	}

	public CompletableFuture<String> undo(BlockEditor editor) {
		stop();
		return finished.thenCompose(map -> editor.restore(level, map)).thenApply(t -> "огонь погашен, " + t);
	}

	private void stop() {
		if (phase == Phase.SNAPSHOT) {
			phase = Phase.DONE;
			started.completeExceptionally(new IllegalStateException("пожар отменён"));
			finished.complete(changed);
		} else if (phase == Phase.FIRE) {
			phase = Phase.DIFF;
			cursor = 0;
		}
	}

	private void tick() {
		if (ticks++ % 100 == 0) zone.intersectingChunks().forEach(c -> level.getChunkSource().addTicketWithRadius(TicketType.PORTAL, c, 0));
		switch (phase) {
			case SNAPSHOT -> {
				int end = Math.min(before.length, cursor + CELLS_PER_TICK);
				BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
				for (; cursor < end; cursor++) before[cursor] = level.getBlockState(at(cursor, p));
				if (cursor == before.length) ignite();
			}
			case FIRE -> fire();
			case DIFF -> diff();
			case DONE -> { }
		}
	}

	private BlockPos.MutableBlockPos at(int i, BlockPos.MutableBlockPos p) {
		int xs = zone.getXSpan(), zs = zone.getZSpan();
		return p.set(zone.minX() + i % xs, zone.minY() + i / (xs * zs), zone.minZ() + i / xs % zs);
	}

	private static boolean burns(BlockState s) {
		return ((Flammable) Blocks.FIRE).iskorka$canBurn(s) || s.is(BlockTags.WOODEN_DOORS) || s.is(BlockTags.WOODEN_TRAPDOORS) || s.is(BlockTags.WOODEN_PRESSURE_PLATES) || s.is(BlockTags.BEDS);
	}

	private void ignite() {
		zone.intersectingChunks().forEach(c -> level.getChunk(c.x(), c.z()).getBlockEntities().forEach((pos, be) -> {
			if (zone.isInside(pos)) entities.put(pos.immutable(), be.saveWithFullMetadata(level.registryAccess()));
		}));
		RandomSource random = level.getRandom();
		for (Structures.Part part : parts) {
			List<BlockPos> wood = new ArrayList<>();
			Structures.cells(List.of(part), p -> {
				if (burns(level.getBlockState(p))) wood.add(p);
			});
			if (wood.isEmpty()) continue;
			// Каждый дом загорается в своём месте, и огонь расходится оттуда волной.
			BlockPos spark = wood.get(random.nextInt(wood.size()));
			double far = Math.max(1, wood.stream().mapToDouble(w -> Math.sqrt(w.distSqr(spark))).max().orElse(1));
			for (BlockPos w : wood) cells.add(new Cell(w, Math.sqrt(w.distSqr(spark)) / far * 0.75 + random.nextDouble() * 0.25));
			for (int i = 0; i < 8; i++) {
				BlockPos up = wood.get(random.nextInt(wood.size())).above();
				if (level.getBlockState(up).isAir()) level.setBlock(up, BaseFireBlock.getState(level, up), QUIET, 0);
			}
		}
		if (cells.isEmpty()) {
			phase = Phase.DONE;
			finished.complete(changed);
			started.completeExceptionally(new IllegalArgumentException("гореть нечему: постройка каменная. Можно убрать её (remove) или перекрасить"));
			return;
		}
		cells.sort(Comparator.comparingDouble(Cell::when));
		// Жителей и зверей отмена не воскресит, поэтому огонь их не берёт.
		for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, AABB.of(guard)))
			e.addEffect(new MobEffectInstance(MobEffects.FIRE_RESISTANCE, BURN_TICKS + GLOW_TICKS + 200, 0, false, false));
		phase = Phase.FIRE;
		ticks = 1;
		started.complete(cells.size());
	}

	private void fire() {
		double now = (double) ticks / BURN_TICKS;
		while (burnt < cells.size() && cells.get(burnt).when <= now) {
			BlockPos p = cells.get(burnt++).pos;
			BlockState s = level.getBlockState(p);
			if (!burns(s)) continue;
			if (level.getBlockEntity(p) != null) level.removeBlockEntity(p);
			boolean flame = level.getRandom().nextInt(3) == 0 && (burns(level.getBlockState(p.below())) || level.getBlockState(p.below()).isFaceSturdy(level, p.below(), Direction.UP));
			level.setBlock(p, flame ? BaseFireBlock.getState(level, p) : Blocks.AIR.defaultBlockState(), QUIET, 0);
		}
		if (ticks > BURN_TICKS + GLOW_TICKS) stop();
	}

	private void diff() {
		int end = Math.min(before.length, cursor + CELLS_PER_TICK);
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
		for (; cursor < end; cursor++) {
			BlockState now = level.getBlockState(at(cursor, p)), was = before[cursor];
			if (now == was) continue;
			if (now.is(BlockTags.FIRE)) {
				now = Blocks.AIR.defaultBlockState();
				level.setBlock(p, now, QUIET, 0);
			}
			if (now != was) changed.put(p.immutable(), new BlockEditor.Saved(was, entities.get(p), now));
		}
		if (cursor < before.length) return;
		phase = Phase.DONE;
		BlockEditor.remember(level, changed);
		finished.complete(changed);
	}
}
