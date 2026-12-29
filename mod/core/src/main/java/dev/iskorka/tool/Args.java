package dev.iskorka.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;

/** Разбор параметров, которые прислала модель. */
public final class Args {
	private Args() {}

	public static CompletableFuture<String> done(String text) {
		return CompletableFuture.completedFuture(text);
	}

	public static IllegalArgumentException bad(String why) {
		return new IllegalArgumentException(why);
	}

	public static String str(JsonObject o, String k) {
		if (!o.has(k) || o.get(k).isJsonNull()) throw bad("нет параметра " + k);
		return o.get(k).getAsString();
	}

	public static String str(JsonObject o, String k, String def) {
		return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : def;
	}

	public static int num(JsonObject o, String k, int def) {
		return o.has(k) && !o.get(k).isJsonNull() ? (int) Math.floor(o.get(k).getAsDouble()) : def;
	}

	public static boolean flag(JsonObject o, String k) {
		return o.has(k) && !o.get(k).isJsonNull() && o.get(k).getAsBoolean();
	}

	public static BlockPos pos(JsonObject o, String k) {
		if (!(o.get(k) instanceof JsonArray a) || a.size() != 3) throw bad(k + " — это [x,y,z]");
		return BlockPos.containing(a.get(0).getAsDouble(), a.get(1).getAsDouble(), a.get(2).getAsDouble());
	}
}
