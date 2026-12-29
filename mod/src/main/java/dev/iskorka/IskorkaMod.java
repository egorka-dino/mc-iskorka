package dev.iskorka;

import dev.iskorka.world.WorldBackup;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;

/** Подписка на события сервера. Сама по себе ничего не включает: мир одиночной игры включает хозяин из клиента. */
public final class IskorkaMod implements ModInitializer {
	public static final Logger LOG = IskorkaCore.LOG;

	@Override
	public void onInitialize() {
		if (FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT || Config.PROTOTYPE_BRIDGE != null) Options.use("/config-schema.json");
		ServerLifecycleEvents.SERVER_STOPPING.register(s -> LocalWorld.stop());
		ServerTickEvents.END_SERVER_TICK.register(s -> LocalWorld.tick());
		ServerEntityEvents.ENTITY_LOAD.register((e, level) -> LocalWorld.loaded(e));
		if (FabricLoader.getInstance().getEnvironmentType() != EnvType.SERVER) return;
		if (Config.PROTOTYPE_BRIDGE == null) {
			LOG.warn("Личная Искорка на отдельном сервере ничего не делает: сюда ставится «Общая Искорка», iskorka-server");
			return;
		}
		ServerLifecycleEvents.SERVER_STARTED.register(s -> LocalWorld.start(s, x -> x.getPlayerList().getPlayerByName(Config.PROTOTYPE_OWNER), Config.PROTOTYPE_BRIDGE,
			new WorldBackup(s, WorldBackup.world(s).getParent().resolveSibling("backups"))));
	}
}
