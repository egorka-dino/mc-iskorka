package dev.iskorka.client;

import java.util.Locale;
import net.minecraft.client.multiplayer.resolver.ServerAddress;

/** Настоящий адрес, к которому подключается игра, в том числе после переброса сервером. По нему запоминаются разрешения и согласия. */
public final class ServerSpot {
	private static String address;
	/** Мод «Общая Искорка» на этом сервере отвечает: личной Искорке здесь подсказывать про себя незачем, клавиша V у них одна. */
	private static boolean shared;

	/** Личная Искорка здесь включена: клавиша V говорит с ней, а не с общей. */
	private static boolean personal;

	private ServerSpot() {}

	public static void setPersonal(boolean on) {
		personal = on;
	}

	public static boolean personal() {
		return personal;
	}

	public static void connecting(ServerAddress to) {
		address = to.getHost().toLowerCase(Locale.ROOT) + ":" + to.getPort();
		shared = false;
	}

	public static void left() {
		address = null;
		shared = false;
	}

	/** null — адрес неизвестен, например Realms. */
	public static String address() {
		return address;
	}

	public static void setShared(boolean here) {
		shared = here;
	}

	public static boolean shared() {
		return shared;
	}
}
