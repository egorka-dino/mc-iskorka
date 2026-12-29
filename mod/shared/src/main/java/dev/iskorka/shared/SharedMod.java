package dev.iskorka.shared;

import dev.iskorka.Options;
import dev.iskorka.shared.net.Wire;
import dev.iskorka.shared.server.SharedServer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;

/** Один jar на две роли: на отдельном сервере он и есть Искорка, у игрока — микрофон, звук и подсказки. */
public final class SharedMod implements ModInitializer {
	@Override
	public void onInitialize() {
		Wire.register();
		if (FabricLoader.getInstance().getEnvironmentType() != EnvType.SERVER) return;
		Options.use("/config-schema-server.json");
		SharedServer.register();
	}
}
