package dev.iskorka.world;

import dev.iskorka.Config;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/** Ставит блоки порциями по тикам и запоминает прежние, чтобы их можно было вернуть. */
public final class BlockEditor {
	/** Менять без волны обновлений соседей: иначе полпостройки осыплется, пока она не достроена. */
	private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;

	public record Saved(BlockState before, CompoundTag entity, BlockState after) {}

	private interface Job {
		/** @return true, когда закончено. */
		boolean tick();
	}

	/** Идёт возврат: снимкам других команд эти изменения записывать не нужно, иначе они «вернут» уже убранное. */
	private static boolean restoring;

	static boolean restoring() {
		return restoring;
	}

	private final Deque<Job> jobs = new ArrayDeque<>();
	private static final Layers<ServerLevel> layers = new Layers<>();

	/** Снимок готов: если его клетки потом изменит другая просьба, отмена этой до неё не дотянется. */
	static void remember(ServerLevel level, Map<BlockPos, Saved> saved) {
		layers.add(level, saved);
	}

	public static void forget() {
		layers.clear();
	}

	/** Мир закрывается: начатое доводим до конца, чтобы не сохранить полдома или полотмены. */
	public void finish() {
		while (!jobs.isEmpty()) tick();
	}

	public void tick() {
		Job job = jobs.peek();
		if (job != null && job.tick()) jobs.remove(job);
	}

	/** Большое меняем быстрее, но тик не занимаем дольше 20 мс. */
	private static int rate(int size) {
		return Math.max(Config.BLOCKS_PER_TICK, size / 100);
	}

	private static boolean late(int n, long start) {
		return (n & 63) == 63 && System.nanoTime() - start > 20_000_000;
	}

	public CompletableFuture<Map<BlockPos, Saved>> place(ServerLevel level, Map<BlockPos, BlockState> plan) {
		CompletableFuture<Map<BlockPos, Saved>> result = new CompletableFuture<>();
		Map<BlockPos, Saved> saved = new LinkedHashMap<>();
		List<BlockPos> order = new ArrayList<>(plan.keySet());
		int[] at = {0, 0};
		jobs.add(guard(result, () -> {
			long start = System.nanoTime();
			for (int n = 0; n < rate(order.size()) && !late(n, start); n++) {
				if (at[0] < order.size()) {
					BlockPos pos = order.get(at[0]++);
					BlockState before = level.getBlockState(pos), after = plan.get(pos);
					if (before == after) continue;
					BlockEntity be = level.getBlockEntity(pos);
					CompoundTag tag = be == null ? null : be.saveWithFullMetadata(level.registryAccess());
					// Содержимое сундука не должно высыпаться: оно сохранено для отмены.
					if (be != null) level.removeBlockEntity(pos);
					level.setBlock(pos, after, QUIET, 0);
					saved.put(pos, new Saved(before, tag, after));
				} else if (at[1] < order.size()) {
					// Второй проход: заборы, стёкла и ступени соединяются с соседями.
					BlockPos pos = order.get(at[1]++);
					BlockState now = level.getBlockState(pos);
					BlockState joined = Block.updateFromNeighbourShapes(now, level, pos);
					if (joined != now && !joined.isAir()) {
						level.setBlock(pos, joined, QUIET, 0);
						Saved s = saved.get(pos);
						if (s != null) saved.put(pos, new Saved(s.before, s.entity, joined));
					}
				} else {
					remember(level, saved);
					result.complete(saved);
					return true;
				}
			}
			return false;
		}));
		return result;
	}

	/** Возвращает прежние блоки. Чужую работу не трогает: если хозяин поставил здесь другой блок, он остаётся. */
	public CompletableFuture<String> restore(ServerLevel level, Map<BlockPos, Saved> saved) {
		CompletableFuture<String> result = new CompletableFuture<>();
		List<BlockPos> order = new ArrayList<>(saved.keySet()).reversed();
		List<Map<BlockPos, Saved>> later = new ArrayList<>();
		int[] at = {0, 0};
		jobs.add(guard(result, () -> {
			// Очередь могла дойти не сразу: кто построил поверх, известно только теперь.
			if (at[0] == 0) later.addAll(layers.after(level, saved));
			long start = System.nanoTime();
			for (int n = 0; n < rate(order.size()) && !late(n, start); n++) {
				if (at[0] >= order.size()) {
					layers.remove(saved);
					result.complete("возвращено блоков: " + (order.size() - at[1]) + (at[1] > 0 ? ", оставлено изменённых позже: " + at[1] : ""));
					return true;
				}
				BlockPos pos = order.get(at[0]++);
				Saved s = saved.get(pos);
				BlockState now = level.getBlockState(pos);
				// Поверх уже построили по другой просьбе: мир не трогаем, а той просьбе передаём, что было под нами.
				if (Layers.handOver(later, pos, s) || changedByOwner(s, now)) {
					at[1]++;
					continue;
				}
				if (level.getBlockEntity(pos) != null) level.removeBlockEntity(pos);
				restoring = true;
				try {
					level.setBlock(pos, s.before, QUIET, 0);
				} finally {
					restoring = false;
				}
				if (s.entity != null) {
					BlockEntity be = BlockEntity.loadStatic(pos, s.before, s.entity, level.registryAccess());
					if (be != null) level.setBlockEntity(be);
				}
			}
			return false;
		}));
		return result;
	}

	/** То же для снимка, за которым ещё следят: вода и огонь успевают расползтись, пока блоки возвращаются, поэтому проверяем ещё раз. */
	CompletableFuture<String> restoreLive(ServerLevel level, Map<BlockPos, Saved> live) {
		List<Map<BlockPos, Saved>> later = layers.after(level, live);
		return restore(level, live).thenCompose(text -> sweep(level, live, later, 3).thenApply(x -> text));
	}

	private CompletableFuture<?> sweep(ServerLevel level, Map<BlockPos, Saved> live, List<Map<BlockPos, Saved>> later, int tries) {
		Map<BlockPos, Saved> left = new LinkedHashMap<>();
		live.forEach((p, s) -> {
			BlockState now = level.getBlockState(p);
			if (now != s.before && !changedByOwner(s, now) && later.stream().noneMatch(l -> l.containsKey(p))) left.put(p, s);
		});
		return left.isEmpty() || tries == 0 ? CompletableFuture.completedFuture(null) : restore(level, left).thenCompose(x -> sweep(level, live, later, tries - 1));
	}

	/** После Искорки здесь уже поставили что-то другое: отмена это не трогает. */
	public static boolean changedByOwner(Saved s, BlockState now) {
		return !now.isAir() && now.getBlock() != s.after.getBlock() && now.getFluidState().isEmpty() && !now.is(BlockTags.FIRE) && !withered(s.after, now);
	}

	/** Трава, тропинка и грядка под постройкой сами становятся землёй: хозяин тут ни при чём. */
	private static boolean withered(BlockState after, BlockState now) {
		return now.is(Blocks.DIRT) && (after.is(BlockTags.GRASS_BLOCKS) || after.is(Blocks.DIRT_PATH) || after.is(Blocks.FARMLAND));
	}

	private static Job guard(CompletableFuture<?> result, Job job) {
		return () -> {
			try {
				return job.tick();
			} catch (RuntimeException e) {
				result.completeExceptionally(e);
				return true;
			}
		};
	}
}
