package dev.iskorka.client;

import dev.iskorka.world.WorldBackup;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;

/** Где сейчас хозяин. От этого зависит, кто выполняет дела, и чьё разрешение нужно. */
public record Place(Kind kind, String key, String title) {
	public enum Kind {
		/** Свой мир: сервер в этом же процессе. */
		WORLD,
		/** Чужой сервер без нашего мода. */
		SERVER,
		/** Отдельный сервер прототипа из start.command: мост и исполнитель уже запущены снаружи. */
		PROTOTYPE,
		/** Адрес неизвестен (например, Realms), поэтому и запомнить разрешение не к чему. */
		UNKNOWN
	}

	static Place current(Minecraft mc) {
		if (dev.iskorka.Config.PROTOTYPE_BRIDGE != null) return new Place(Kind.PROTOTYPE, "", "мир прототипа");
		if (mc.getSingleplayerServer() != null) {
			Path world = WorldBackup.world(mc.getSingleplayerServer());
			return new Place(Kind.WORLD, world.getFileName().toString(), "мир «" + mc.getSingleplayerServer().getWorldData().getLevelName() + "»");
		}
		String address = ServerSpot.address();
		return address == null ? new Place(Kind.UNKNOWN, "", "это место") : new Place(Kind.SERVER, address, "сервер " + address);
	}
}
