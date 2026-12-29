package dev.iskorka.pilot;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.commands.CommandSource;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

/** Руки проверяющего в настоящей игре: читает строки из pilot/in, выполняет их и пишет итог в pilot/out. В jar Искорки не входит. */
public final class Pilot implements ClientModInitializer {
	private final Minecraft mc = Minecraft.getInstance();
	private final Path dir = Path.of("pilot"), in = dir.resolve("in"), out = dir.resolve("out");
	private final Deque<JsonObject> todo = new ArrayDeque<>();
	private int read, held;
	private InputConstants.Key key;

	@Override
	public void onInitializeClient() {
		try {
			Files.createDirectories(dir);
			Files.deleteIfExists(in);
			Files.writeString(out, "");
			Files.writeString(dir.resolve("pid"), Long.toString(ProcessHandle.current().pid()));
			var info = ProcessHandle.current().info();
			List<String> all = new ArrayList<>(List.of(info.command().orElse("java")));
			all.addAll(List.of(info.arguments().orElse(new String[0])));
			Files.writeString(dir.resolve("args"), String.join("\0", all));
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
		ClientTickEvents.END_CLIENT_TICK.register(x -> tick());
	}

	private void tick() {
		if (held > 0 && --held == 0) KeyMapping.set(key, false);
		try {
			if (Files.exists(in)) {
				List<String> lines = Files.readAllLines(in);
				for (; read < lines.size(); read++) todo.add(JsonParser.parseString(lines.get(read)).getAsJsonObject());
			}
		} catch (Exception e) {
			return; // строка дописана не до конца
		}
		JsonObject m = todo.poll();
		if (m == null) return;
		String answer;
		try {
			answer = act(m);
		} catch (Exception e) {
			answer = "ОШИБКА " + e + (e.getCause() == null ? "" : " ← " + e.getCause() + " " + List.of(e.getCause().getStackTrace()).subList(0, 4));
		}
		say(m.get("id").getAsString() + "\t" + answer.replace("\n", " ⏎ "));
	}

	private void say(String line) {
		try {
			Files.writeString(out, line + "\n", StandardOpenOption.APPEND);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private static String str(JsonObject m, String k) {
		return m.get(k).getAsString();
	}

	private List<AbstractWidget> widgets() {
		return mc.gui.screen() == null ? List.of() : mc.gui.screen().children().stream().filter(AbstractWidget.class::isInstance).map(AbstractWidget.class::cast).toList();
	}

	private String act(JsonObject m) throws Exception {
		switch (str(m, "do")) {
			case "state" -> {
				String s = mc.gui.screen() == null ? "нет экрана" : mc.gui.screen().getClass().getSimpleName();
				if (mc.player == null) return "вне мира; " + s;
				return "в мире " + mc.player.blockPosition().toShortString() + "; " + s + "; пауза " + mc.isPaused() + "; " + mc.player.level().dimension().identifier();
			}
			case "create" -> {
				var settings = new LevelSettings(str(m, "name"), GameType.byName(str(m, "mode")), LevelSettings.DifficultySettings.DEFAULT, false, WorldDataConfiguration.DEFAULT);
				mc.createWorldOpenFlows().createFreshLevel(m.has("folder") ? str(m, "folder") : str(m, "name"), settings, new WorldOptions(m.get("seed").getAsLong(), true, false), WorldPresets::createNormalWorldDimensions, new TitleScreen());
			}
			case "open" -> mc.createWorldOpenFlows().openWorld(str(m, "name"), () -> say("-\tмир не открыт"));
			case "connect" -> ConnectScreen.startConnecting(new TitleScreen(), mc, ServerAddress.parseString(str(m, "host")), new ServerData("test", str(m, "host"), ServerData.Type.OTHER), false, null);
			case "key" -> {
				key = InputConstants.getKey("key.keyboard." + str(m, "key"));
				KeyMapping.click(key);
				if (m.has("ticks")) {
					KeyMapping.set(key, true);
					held = m.get("ticks").getAsInt();
				}
			}
			case "press" -> {
				for (AbstractWidget w : widgets()) if (w instanceof Button b && b.getMessage().getString().contains(str(m, "text"))) {
					if (!b.active) return "кнопка неактивна";
					b.onPress(new KeyEvent(InputConstants.KEY_RETURN, 0, 0, false));
					return "нажато: " + b.getMessage().getString();
				}
				return "нет кнопки";
			}
			case "screen" -> {
				return widgets().stream().map(w -> (w instanceof Button ? (w.active ? "[" : "(") + w.getMessage().getString() + "]" : w.getMessage().getString())).toList().toString();
			}
			case "pause" -> mc.pauseGame(false);
			case "close" -> mc.gui.setScreen(null);
			case "chat" -> mc.player.connection.sendChat(str(m, "text"));
			case "command" -> mc.player.connection.sendCommand(str(m, "text"));
			case "look" -> {
				mc.player.setYRot(m.get("yaw").getAsFloat());
				mc.player.setXRot(m.get("pitch").getAsFloat());
			}
			case "shot" -> Screenshot.grab(mc.gameDirectory, str(m, "name"), mc.gameRenderer.mainRenderTarget(), 1, c -> { });
			case "server" -> {
				var server = mc.getSingleplayerServer();
				List<String> lines = new ArrayList<>();
				return server.submit(() -> {
					CommandSource log = new CommandSource() {
						@Override public void sendSystemMessage(Component c) { lines.add(c.getString()); }
						@Override public boolean acceptsSuccess() { return true; }
						@Override public boolean acceptsFailure() { return true; }
						@Override public boolean shouldInformAdmins() { return false; }
					};
					var owner = server.getPlayerList().getPlayers().getFirst();
					server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSource(log).withPosition(owner.position()).withLevel(owner.level()), str(m, "text"));
					return String.join("; ", lines);
				}).get();
			}
			case "lan" -> {
				var server = mc.getSingleplayerServer();
				server.setUsesAuthentication(false);
				server.setPort(m.get("port").getAsInt());
				var scopes = net.minecraft.server.MinecraftServer.MultiplayerScope.values();
				return "" + java.util.Arrays.toString(scopes) + server.publishServer(java.util.Arrays.stream(scopes).filter(x -> x.name().contains(str(m, "scope"))).findFirst().orElseThrow(), m.get("port").getAsInt());
			}
			// «Общая Искорка» у игрока: сказать фразу из файла и узнать, что видно на экране.
			case "talk" -> Class.forName("dev.iskorka.shared.client.SharedClient").getMethod("testTalk", Path.class).invoke(null, Path.of(str(m, "wav")));
			case "hush" -> Class.forName("dev.iskorka.shared.client.SharedClient").getMethod("testRelease").invoke(null);
			case "shared" -> {
				return Class.forName("dev.iskorka.shared.client.SharedClient").getMethod("testState").invoke(null).toString();
			}
			case "raw" -> {
				// Клиент с чужой версией или мусором: байты уходят как есть.
				Class<?> up = Class.forName("dev.iskorka.shared.net.Wire$Up");
				byte[] data = java.util.HexFormat.of().parseHex(str(m, "hex"));
				for (int i = 0; i < (m.has("times") ? m.get("times").getAsInt() : 1); i++)
					net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.send((net.minecraft.network.protocol.common.custom.CustomPacketPayload) up.getConstructor(byte[].class).newInstance((Object) data));
			}
			case "leave" -> mc.disconnectFromWorld(Component.literal("выход")); // как кнопка в меню паузы
			case "quit" -> mc.stop();
			default -> { return "не знаю"; }
		}
		return "ok";
	}
}
