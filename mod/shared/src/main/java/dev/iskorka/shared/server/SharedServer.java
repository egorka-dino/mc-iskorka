package dev.iskorka.shared.server;

import com.google.gson.JsonObject;
import dev.iskorka.Config;
import dev.iskorka.IskorkaCore;
import dev.iskorka.Options;
import dev.iskorka.Talk;
import dev.iskorka.shared.ai.ApiKey;
import dev.iskorka.shared.ai.Ledger;
import dev.iskorka.shared.ai.Role;
import dev.iskorka.shared.memory.Memories;
import dev.iskorka.shared.net.Wire;
import dev.iskorka.world.WorldBackup;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.PatternStringArgument;
import net.minecraft.network.chat.ChatType;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Общая Искорка на отдельном сервере: настройки, запуск, остановка и команда /iskorka. */
public final class SharedServer {
	private static final String KEY_ENV = "ISKORKA_OPENAI_API_KEY";
	private static final Pattern NICK = Pattern.compile("\\S{1,32}");
	private static SharedServer current;

	private final Desk desk;
	private final Hub hub;
	/** null — выключена в настройках: файлы не читаются и не пишутся. */
	private final Memories memory;

	private SharedServer(MinecraftServer server, Options options, ApiKey key) throws IOException {
		Path dir = server.getServerDirectory().toAbsolutePath().normalize().resolve("iskorka-server");
		Files.createDirectories(dir);
		Ledger ledger = new Ledger(dir.resolve("spend.json"), Double.parseDouble(options.text("daily_limit_usd")), Double.parseDouble(options.text("player_daily_limit_usd")), LocalDate::now);
		if (ledger.problem() != null) IskorkaCore.LOG.error("Искорка: {}", ledger.problem());
		WorldBackup backup = new WorldBackup(server, dir.resolve("backups"), options.whole("world_copy_max_mb") * 1_048_576L);
		memory = options.flag("long_memory") ? new Memories(dir.resolve("memory"), WorldBackup.world(server), options.whole("memory_player_kb") * 1024L, options.whole("memory_total_mb") * 1_048_576L) : null;
		desk = new Desk(server, Roles.of(options), backup, memory, text -> server.getPlayerList().broadcastSystemMessage(Talk.says(text), false));
		hub = new Hub(server, desk, options, key, ledger, memory, id(dir.resolve("server-id")));
	}

	/** Случайная метка этого сервера: по ней клиент помнит согласие, а OpenAI не узнаёт игроков. */
	private static String id(Path file) throws IOException {
		if (Files.exists(file) && Files.readString(file).strip().matches("[0-9a-f-]{36}")) return Files.readString(file).strip();
		String id = UUID.randomUUID().toString();
		Files.writeString(file, id);
		return id;
	}

	public static void register() {
		ServerLifecycleEvents.SERVER_STARTED.register(SharedServer::start);
		ServerLifecycleEvents.SERVER_STOPPING.register(s -> {
			if (current == null) return;
			current.hub.stop();
			current.desk.stop();
			if (current.memory != null) current.memory.stop();
			current = null;
		});
		ServerTickEvents.END_SERVER_TICK.register(s -> {
			if (current == null) return;
			current.desk.tick();
			current.hub.serverTick();
		});
		ServerPlayConnectionEvents.JOIN.register((handler, sender, s) -> {
			if (current != null) current.hub.joined(handler.player);
		});
		ServerPlayConnectionEvents.DISCONNECT.register((handler, s) -> {
			if (current != null) current.hub.left(handler.player);
		});
		// Только обычный чат: он подписан соединением игрока. /say, /me, /msg и таблички сюда не попадают.
		ServerMessageEvents.CHAT_MESSAGE.register((message, player, type) -> {
			if (current != null && type.chatType().is(ChatType.CHAT) && Talk.toIskorka(message.signedContent())) current.hub.chat(player, message.signedContent().strip());
		});
		ServerPlayNetworking.registerGlobalReceiver(Wire.Up.TYPE, (payload, context) -> {
			if (current != null) current.hub.packet(context.player(), payload.data());
		});
		CommandRegistrationCallback.EVENT.register((dispatcher, access, where) -> dispatcher.register(Commands.literal("iskorka")
			.then(Commands.literal("status").executes(c -> status(c.getSource())))
			.then(Commands.literal("undo").executes(c -> undo(c.getSource(), ""))
				.then(Commands.argument("player", new PatternStringArgument(NICK, Optional.empty()).toBrigadier()).executes(c -> undo(c.getSource(), c.getArgument("player", String.class)))))));
	}

	private static void start(MinecraftServer server) {
		Options options = Options.load(FabricLoader.getInstance().getConfigDir().resolve("iskorka-server.yaml"));
		for (String w : options.warnings()) IskorkaCore.LOG.warn("config/iskorka-server.yaml: {}", w);
		String env = System.getenv(KEY_ENV);
		ApiKey key = new ApiKey(env != null && !env.isBlank() ? env : options.text("openai_api_key"));
		if (!options.flag("enabled")) {
			IskorkaCore.LOG.info("Искорка выключена в config/iskorka-server.yaml");
			return;
		}
		if (key.missing()) {
			IskorkaCore.LOG.warn("Искорка не запущена: нет ключа OpenAI API. Впиши openai_api_key в config/iskorka-server.yaml или задай переменную окружения {} и перезапусти сервер", KEY_ENV);
			return;
		}
		try {
			current = new SharedServer(server, options, key);
			IskorkaCore.LOG.info("Общая Искорка готова: в день на сервер ${}, на игрока ${}", options.text("daily_limit_usd"), options.text("player_daily_limit_usd"));
			if (Roles.of(options).everyone() == Role.COMMANDS) IskorkaCore.LOG.warn("Любой вошедший игрок может менять мир и выполнять команды через Искорку. Если на сервере бывают незнакомые, поставь role_default: talk или build в config/iskorka-server.yaml");
		} catch (IOException | RuntimeException e) {
			IskorkaCore.LOG.error("Искорка не запущена, сервер работает без неё: {}", key.clean(e.toString()));
		}
	}

	private static int status(CommandSourceStack source) {
		if (current == null) return reply(source, "Искорка здесь не запущена.");
		ServerPlayer p = source.getPlayer();
		current.hub.status(p == null ? null : p.getUUID(), p == null || current.desk.operator(p)).thenAcceptAsync(t -> reply(source, t), source.getServer());
		return 1;
	}

	/** Отмена без модели: работает и тогда, когда деньги на сегодня кончились. */
	private static int undo(CommandSourceStack source, String whose) {
		ServerPlayer p = source.getPlayer();
		if (current == null || p == null) return reply(source, "Отменить может только игрок, и только пока Искорка запущена.");
		JsonObject args = new JsonObject();
		if (!whose.isEmpty()) args.addProperty("player", whose);
		current.desk.use(p.getUUID(), "undo", args, "command").thenAcceptAsync(t -> reply(source, t.replaceFirst("^(ОТКАЗ|НЕ ВЫШЛО): ", "Не вышло: ")), source.getServer());
		return 1;
	}

	private static int reply(CommandSourceStack source, String text) {
		source.sendSystemMessage(Talk.says(text));
		return 1;
	}

	/** Прямой вызов инструмента для сквозных проверок. */
	public static CompletableFuture<String> test(UUID who, String tool, JsonObject args, String request) {
		if (!Config.TEST || current == null) return CompletableFuture.failedFuture(new IllegalStateException());
		return current.desk.use(who, tool, args, request);
	}
}
