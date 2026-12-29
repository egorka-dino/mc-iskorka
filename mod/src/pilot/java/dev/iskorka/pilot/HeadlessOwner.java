package dev.iskorka.pilot;

import dev.iskorka.Config;
import dev.iskorka.LocalWorld;
import dev.iskorka.world.WorldBackup;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.entity.FakePlayer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.world.level.levelgen.Heightmap;

/** Проверка без окна: на отдельном сервере хозяин — невидимый игрок, стоящий на земле. В jar Искорки не входит. */
public final class HeadlessOwner implements DedicatedServerModInitializer {
	@Override
	public void onInitializeServer() {
		ServerLifecycleEvents.SERVER_STARTED.register(s -> {
			var level = s.overworld();
			FakePlayer owner = FakePlayer.get(level);
			level.getChunk(6, 6);
			owner.snapTo(100.5, level.getHeight(Heightmap.Types.MOTION_BLOCKING, 100, 100), 100.5, 0, 40);
			LocalWorld.start(s, x -> owner, Config.PROTOTYPE_BRIDGE, new WorldBackup(s, WorldBackup.world(s).resolveSibling("backups")));
		});
	}
}
