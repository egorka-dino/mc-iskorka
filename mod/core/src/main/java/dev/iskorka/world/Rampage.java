package dev.iskorka.world;

import dev.iskorka.Config;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * Следы визера, вардена и дракона одной просьбы. Всё, что изменилось или появилось, пока игра обрабатывала самого моба
 * или его снаряд, — его работа: блоки запоминаются, снаряды и выпавшие предметы берутся на учёт. Только серверный поток.
 */
public final class Rampage {
	private static final int TRAIL_MARGIN = 40;
	private static final int ANGER = 150;
	private static final List<Rampage> all = new ArrayList<>();
	/** Отменённые мобы из незагруженных мест: исчезнут, как только место загрузится. */
	private static final Set<UUID> banished = new HashSet<>();
	private static Rampage ticking;

	private final MinecraftServer server;
	private final String request;
	private final Map<ServerLevel, Map<BlockPos, BlockEditor.Saved>> blocks = new LinkedHashMap<>();
	private final Map<ServerLevel, BoundingBox> area = new LinkedHashMap<>();
	private final Set<UUID> mobs = new LinkedHashSet<>();
	private final Set<UUID> things = new HashSet<>();
	private long calmSince;
	private int count;
	private int victims;
	private boolean overflow;

	private Rampage(MinecraftServer server, String request) {
		this.server = server;
		this.request = request;
	}

	public static boolean isDangerous(EntityType<?> type) {
		return type == EntityTypes.WITHER || type == EntityTypes.WARDEN || type == EntityTypes.ENDER_DRAGON;
	}

	/** @return следы этой просьбы или null, если опасных мобов она ещё не призывала. */
	public static Rampage of(String request) {
		return all.stream().filter(r -> r.request.equals(request)).findFirst().orElse(null);
	}

	public static Rampage start(MinecraftServer server, String request) {
		Rampage r = new Rampage(server, request);
		all.add(r);
		return r;
	}

	/** Моб из этой просьбы, который ещё жив и загружен. */
	public Mob opponent() {
		return mobs.stream().map(this::find).filter(e -> e instanceof Mob m && m.isAlive()).map(e -> (Mob) e).findFirst().orElse(null);
	}

	/** Новичок и уже призванные в той же просьбе сразу замечают друг друга. */
	public void add(Mob mob) {
		for (UUID id : mobs) if (find(id) instanceof Mob other && other.isAlive() && other.getType() != mob.getType()) {
			provoke(mob, other);
			provoke(other, mob);
		}
		mobs.add(mob.getUUID());
	}

	private static void provoke(Mob who, LivingEntity at) {
		who.setTarget(at);
		if (who instanceof Warden w) {
			w.increaseAngerAt(at, ANGER, false);
			w.setAttackTarget(at);
		}
	}

	private Entity find(UUID id) {
		for (ServerLevel l : server.getAllLevels()) if (l.getEntity(id) instanceof Entity e) return e;
		return null;
	}

	// ---------- события игры

	public static void enter(Entity e) {
		if (all.isEmpty()) return;
		for (Rampage r : all) if (r.mobs.contains(e.getUUID()) || r.things.contains(e.getUUID())) {
			ticking = r;
			return;
		}
	}

	public static void leave() {
		ticking = null;
	}

	/** @return true — изменение сделал опасный моб, и оно записано. */
	static boolean changed(ServerLevel level, LevelChunk chunk, BlockPos pos, BlockState next) {
		if (ticking != null) {
			ticking.record(level, chunk, pos, next);
			return true;
		}
		for (Rampage r : all) if (r.area.get(level) instanceof BoundingBox near && near.isInside(pos)) {
			BlockState old = chunk.getBlockState(pos);
			if (old != next && (Recorder.spreads(old) || Recorder.spreads(next))) r.record(level, chunk, pos, next);
		}
		return false;
	}

	private void record(ServerLevel level, LevelChunk chunk, BlockPos pos, BlockState next) {
		BlockState old = chunk.getBlockState(pos);
		if (old == next) return;
		Map<BlockPos, BlockEditor.Saved> map = blocks.computeIfAbsent(level, l -> {
			Map<BlockPos, BlockEditor.Saved> fresh = new LinkedHashMap<>();
			BlockEditor.remember(l, fresh);
			return fresh;
		});
		BlockEditor.Saved known = map.get(pos);
		if (known != null) {
			map.put(pos.immutable(), new BlockEditor.Saved(known.before(), known.entity(), next));
			return;
		}
		if (BlockEditor.restoring()) return;
		if (count >= Config.MAX_RECORDED_BLOCKS) {
			overflow = true;
			return;
		}
		count++;
		BlockEntity be = chunk.getBlockEntities().get(pos);
		CompoundTag tag = be == null ? null : be.saveWithFullMetadata(level.registryAccess());
		map.put(pos.immutable(), new BlockEditor.Saved(old, tag, next));
		BoundingBox near = new BoundingBox(pos).inflatedBy(TRAIL_MARGIN);
		area.merge(level, near, (a, b) -> a.isInside(pos) && a.isInside(pos.offset(8, 8, 8)) && a.isInside(pos.offset(-8, -8, -8)) ? a : BoundingBox.encapsulating(a, b));
	}

	static void appeared(Entity e) {
		if (ticking != null) ticking.things.add(e.getUUID());
		else if (!banished.isEmpty() && banished.remove(e.getUUID())) e.level().getServer().execute(e::discard);
	}

	public static void gone(Entity e) {
		if (all.isEmpty() || e.getRemovalReason() == null || !e.getRemovalReason().shouldDestroy()) return;
		for (Rampage r : all) {
			r.things.remove(e.getUUID());
			if (r.mobs.remove(e.getUUID()) && r.mobs.isEmpty()) r.calmSince = System.nanoTime();
		}
	}

	public static void died(LivingEntity victim) {
		if (ticking != null && !ticking.mobs.contains(victim.getUUID()) && !ticking.things.contains(victim.getUUID())) ticking.victims++;
	}

	/** Все мобы погибли и снаряды успокоились: дальше следить не за чем, но запись для отмены остаётся. */
	public static void tickAll() {
		if (!all.isEmpty()) all.removeIf(r -> r.mobs.isEmpty() && r.calmSince != 0 && System.nanoTime() - r.calmSince > Config.TRAIL_SECONDS * 1_000_000_000L);
	}

	public static void forgetAll() {
		all.clear();
		banished.clear();
		ticking = null;
	}

	// ---------- отмена

	public CompletableFuture<String> undo(BlockEditor editor) {
		int removed = 0, far = 0;
		for (Set<UUID> ids : List.of(mobs, things)) for (UUID id : List.copyOf(ids)) {
			if (find(id) instanceof Entity e) {
				e.discard();
				removed++;
			} else {
				banished.add(id);
				if (ids == mobs) far++;
			}
		}
		StringBuilder note = new StringBuilder("убрано мобов, снарядов и выпавших предметов: " + removed);
		if (far > 0) note.append(", ещё ").append(far).append(" далеко и исчезнет, когда то место загрузится");
		if (victims > 0) note.append(". НЕ вернуть погибших от них существ: ").append(victims);
		if (overflow) note.append(". Разрушений больше ").append(Config.MAX_RECORDED_BLOCKS).append(" блоков, остальное вернёт только копия мира");
		CompletableFuture<String> chain = CompletableFuture.completedFuture(note.toString());
		for (var e : blocks.entrySet()) chain = chain.thenCompose(text -> editor.restoreLive(e.getKey(), e.getValue()).thenApply(t -> text + ", " + t));
		return chain.whenComplete((x, error) -> all.remove(this));
	}
}
