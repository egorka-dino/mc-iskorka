package dev.iskorka.world;

import dev.iskorka.Config;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * Снимок на время одной команды: прежние блоки и появившиеся существа. Записывается само изменение, а не область
 * из текста команды, поэтому execute и функции проходят тем же путём. Только серверный поток.
 */
public final class Recorder implements AutoCloseable {
	/** Прерывает команду до очередного изменения; уже сделанное возвращает {@link #undo}. */
	public static final class TooMuch extends RuntimeException {
		TooMuch(String why) {
			super(why, null, false, false);
		}
	}

	private record Before(BlockState state, CompoundTag entity) {}

	private static final int TRAIL_MARGIN = 40;
	private static Recorder active;
	/** Идёт шаг растекания или осыпания: вода сначала отдельно убирает цветок или снег и только потом занимает клетку. */
	private static boolean spreading;
	/** Команды, последствия которых ещё расползаются: вода и лава текут, песок осыпается, тропинка под стеной становится землёй. */
	private static final List<Recorder> trails = new ArrayList<>();

	private final boolean strict;
	private final long deadline = System.nanoTime() + Config.MAX_COMMAND_SECONDS * 1_000_000_000L;
	private final Map<ServerLevel, Map<BlockPos, Before>> blocks = new LinkedHashMap<>();
	private final Map<ServerLevel, Map<BlockPos, BlockEditor.Saved>> saved = new LinkedHashMap<>();
	private final Map<ServerLevel, List<UUID>> entities = new LinkedHashMap<>();
	private int count;
	private int calls;
	private TooMuch stopped;
	private boolean overflow;
	private long trailUntil;
	private final Map<ServerLevel, BoundingBox> area = new LinkedHashMap<>();

	/** strict: без полного снимка команда не выполняется. Иначе (place) при переполнении остаётся только копия мира. */
	public Recorder(boolean strict) {
		if (active != null) throw new IllegalStateException("снимок уже идёт");
		this.strict = strict;
		active = this;
	}

	public static void beforeChange(LevelChunk chunk, BlockPos pos, BlockState next) {
		Recorder r = active;
		if (!(chunk.getLevel() instanceof ServerLevel level) || !level.getServer().isSameThread()) return;
		if (r != null) {
			r.record(level, chunk, pos, next);
			return;
		}
		if (Rampage.changed(level, chunk, pos, next)) return;
		for (int i = 0; i < trails.size(); i++) trails.get(i).follow(level, chunk, pos, next);
	}

	public static void appeared(Entity e, ServerLevel level) {
		Recorder r = active;
		if (!level.getServer().isSameThread()) return;
		if (r != null) r.entities.computeIfAbsent(level, l -> new ArrayList<>()).add(e.getUUID());
		else Rampage.appeared(e);
	}

	private void record(ServerLevel level, LevelChunk chunk, BlockPos pos, BlockState next) {
		if (stopped != null) throw stopped;
		if ((++calls & 255) == 0 && System.nanoTime() > deadline) throw stopped = new TooMuch("команда работала дольше " + Config.MAX_COMMAND_SECONDS + " с");
		BlockState old = chunk.getBlockState(pos);
		if (old == next || overflow) return;
		Map<BlockPos, Before> map = blocks.computeIfAbsent(level, l -> new LinkedHashMap<>());
		if (map.containsKey(pos)) return;
		if (count >= Config.MAX_RECORDED_BLOCKS) {
			if (strict) throw stopped = new TooMuch("больше " + Config.MAX_RECORDED_BLOCKS + " блоков за команду: снимок для отмены не помещается");
			overflow = true;
			blocks.clear();
			return;
		}
		BlockEntity be = chunk.getBlockEntities().get(pos);
		map.put(pos.immutable(), new Before(old, be == null ? null : be.saveWithFullMetadata(level.registryAccess())));
		count++;
	}

	private void follow(ServerLevel level, LevelChunk chunk, BlockPos pos, BlockState next) {
		BoundingBox near = area.get(level);
		if (near == null || !near.isInside(pos)) return;
		BlockState old = chunk.getBlockState(pos);
		if (old == next || !spreading && !spreads(old) && !spreads(next)) return;
		Map<BlockPos, BlockEditor.Saved> map = saved.get(level);
		BlockEditor.Saved known = map.get(pos);
		if (known == null && (BlockEditor.restoring() || map.size() >= Config.MAX_RECORDED_BLOCKS)) return;
		BlockEntity be = known == null ? chunk.getBlockEntities().get(pos) : null;
		map.put(pos.immutable(), known == null ? new BlockEditor.Saved(old, be == null ? null : be.saveWithFullMetadata(level.registryAccess()), next) : new BlockEditor.Saved(known.before(), known.entity(), next));
	}

	public static void spreading(boolean on, LevelAccessor level) {
		if (level instanceof ServerLevel s && s.getServer().isSameThread()) spreading = on;
	}

	/** Идёт ли сейчас команда Искорки. */
	public static boolean running() {
		return active != null;
	}

	/** Ничего не осталось от закрытого мира. */
	public static void forget() {
		BlockEditor.forget();
		trails.clear();
		spreading = false;
	}

	public static boolean spreads(BlockState s) {
		return !s.getFluidState().isEmpty() || s.is(BlockTags.FIRE) || s.getBlock() instanceof FallingBlock || s.is(Blocks.DIRT_PATH) || s.is(Blocks.FARMLAND);
	}

	public static void tickTrails() {
		if (!trails.isEmpty()) trails.removeIf(r -> System.nanoTime() > r.trailUntil);
	}

	/** Команда закончилась: дальше записывать нечего. */
	@Override
	public void close() {
		if (active != this) return;
		active = null;
		blocks.forEach((level, map) -> {
			Map<BlockPos, BlockEditor.Saved> out = new LinkedHashMap<>();
			map.forEach((pos, b) -> {
				BlockState now = level.getBlockState(pos);
				if (now != b.state || b.entity != null) out.put(pos, new BlockEditor.Saved(b.state, b.entity, now));
			});
			if (out.isEmpty()) return;
			saved.put(level, out);
			BlockEditor.remember(level, out);
			area.put(level, BoundingBox.encapsulatingPositions(out.keySet()).orElseThrow().inflatedBy(TRAIL_MARGIN));
		});
		blocks.clear();
		if (saved.isEmpty()) return;
		trailUntil = System.nanoTime() + Config.TRAIL_SECONDS * 1_000_000_000L;
		trails.add(this);
		if (trails.size() > 8) trails.removeFirst();
	}

	public String stopped() {
		return stopped == null ? null : stopped.getMessage();
	}

	public boolean overflow() {
		return overflow;
	}

	public int blockCount() {
		return saved.values().stream().mapToInt(Map::size).sum();
	}

	public int entityCount() {
		return entities.values().stream().mapToInt(List::size).sum();
	}

	public List<Entity> appearedEntities() {
		List<Entity> out = new ArrayList<>();
		entities.forEach((level, ids) -> ids.forEach(id -> {
			if (level.getEntity(id) instanceof Entity e) out.add(e);
		}));
		return out;
	}

	public boolean isEmpty() {
		return saved.isEmpty() && entities.isEmpty();
	}

	public CompletableFuture<String> undo(BlockEditor editor) {
		int gone = 0;
		for (var e : entities.entrySet()) for (UUID id : e.getValue()) if (e.getKey().getEntity(id) instanceof Entity x) {
			x.discard();
			gone++;
		}
		String note = gone == 0 ? "" : "убрано существ и предметов: " + gone;
		CompletableFuture<String> chain = CompletableFuture.completedFuture(note);
		for (var e : saved.entrySet()) chain = chain.thenCompose(text -> editor.restoreLive(e.getKey(), e.getValue()).thenApply(t -> text.isEmpty() ? t : text + ", " + t));
		return chain.whenComplete((x, error) -> trails.remove(this));
	}
}
