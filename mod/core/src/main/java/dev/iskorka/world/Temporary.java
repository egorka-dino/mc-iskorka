package dev.iskorka.world;

import dev.iskorka.Config;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

/** Скорость времени и удержанные чанки: действуют недолго и сами возвращаются к норме. */
public final class Temporary {
	private final MinecraftServer server;
	private final Consumer<String> tell;
	private final Map<ServerLevel, LongSet> held = new HashMap<>();
	private long tickUntil;
	private long chunksUntil;

	public Temporary(MinecraftServer server, Consumer<String> tell) {
		this.server = server;
		this.tell = tell;
	}

	public void tick() {
		long now = System.nanoTime();
		if (tickUntil != 0 && now > tickUntil && !normal()) {
			normalTicks();
			tell.accept("Время снова идёт как обычно.");
		}
		if (chunksUntil != 0 && now > chunksUntil) releaseChunks();
	}

	private boolean normal() {
		return !server.tickRateManager().isFrozen() && server.tickRateManager().tickrate() == 20f;
	}

	/** После команды tick: завести таймер, если скорость теперь необычная. */
	public void ticksChanged() {
		tickUntil = normal() ? 0 : System.nanoTime() + Config.TEMPORARY_SECONDS * 1_000_000_000L;
	}

	public void normalTicks() {
		tickUntil = 0;
		var t = server.tickRateManager();
		if (t.isSprinting()) t.stopSprinting(server.createCommandSourceStack().withSuppressedOutput());
		t.setTickRate(20f);
		t.setFrozen(false);
	}

	/** @return null, если лишнего не удержали, иначе причина: всё новое уже отпущено. */
	public String chunksChanged(ServerLevel level, LongSet before) {
		LongSet mine = held.computeIfAbsent(level, l -> new LongOpenHashSet());
		LongSet now = level.getForceLoadedChunks();
		mine.retainAll(now);
		LongSet fresh = new LongOpenHashSet(now);
		fresh.removeAll(before);
		if (held.values().stream().mapToInt(LongSet::size).sum() + fresh.size() > Config.MAX_FORCED_CHUNKS) {
			for (long c : fresh) level.setChunkForced(ChunkPos.getX(c), ChunkPos.getZ(c), false);
			return "удерживать можно не больше " + Config.MAX_FORCED_CHUNKS + " чанков сразу";
		}
		mine.addAll(fresh);
		chunksUntil = System.nanoTime() + Config.TEMPORARY_SECONDS * 1_000_000_000L;
		return null;
	}

	public void releaseChunks() {
		chunksUntil = 0;
		held.forEach((level, chunks) -> {
			for (long c : chunks) level.setChunkForced(ChunkPos.getX(c), ChunkPos.getZ(c), false);
		});
		held.clear();
	}

	public void stop() {
		normalTicks();
		releaseChunks();
	}
}
