package dev.iskorka.shared.ai;

import com.google.gson.JsonObject;
import dev.iskorka.IskorkaCore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Только для проверок (-Diskorka.usageLog=файл): какой usage прислала OpenAI. По нему счёт мода пересчитывают отдельно. Слов и ников здесь нет. */
public final class UsageLog {
	private static final String FILE = System.getProperty("iskorka.usageLog");

	private UsageLog() {}

	public static synchronized void note(String model, JsonObject usage) {
		if (FILE == null) return;
		JsonObject o = new JsonObject();
		o.addProperty("model", model);
		o.add("usage", usage);
		try {
			Files.writeString(Path.of(FILE), o + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException e) {
			IskorkaCore.LOG.warn("usage не записан: {}", e.toString());
		}
	}
}
