package dev.iskorka.shared.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import org.slf4j.LoggerFactory;

/** На каких серверах игрок согласился отдавать голос. Ключ — адрес и метка сервера: другой сервер на том же адресе согласия не наследует. */
final class Consents {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private final Path file;
	private final Set<String> servers = new TreeSet<>();

	Consents(Path file) {
		this.file = file;
		try {
			if (Files.exists(file)) servers.addAll(java.util.List.of(GSON.fromJson(Files.readString(file), String[].class)));
		} catch (IOException | RuntimeException e) {
			// Испорченный файл — не повод включать микрофон без спроса.
			servers.clear();
		}
	}

	boolean given(String server) {
		return servers.contains(server);
	}

	void set(String server, boolean on) {
		if (on ? !servers.add(server) : !servers.remove(server)) return;
		try {
			Files.createDirectories(file.getParent());
			Files.writeString(file, GSON.toJson(servers));
		} catch (IOException e) {
			// До выхода из игры решение действует, потом спросим снова.
			LoggerFactory.getLogger("iskorka-server").warn("Согласие не записано: {}", e.toString());
		}
	}
}
