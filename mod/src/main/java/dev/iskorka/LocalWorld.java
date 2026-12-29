package dev.iskorka;

import com.google.gson.JsonObject;
import dev.iskorka.tool.WorldTools;
import dev.iskorka.world.UndoLog;
import dev.iskorka.world.WorldBackup;
import dev.iskorka.world.WorldView;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/** Исполнитель для мира, чей сервер работает в нашем процессе: одиночная игра или отдельный сервер прототипа. Только серверный поток. */
public final class LocalWorld {
	/** Метка, с которой прототип сохранял Allay в мир. Теперь Allay живёт только на клиенте, а остатки надо убирать. */
	private static final String OLD_TAG = "iskorka";
	private static LocalWorld current;
	private static WorldBackup preparing;

	private final MinecraftServer server;
	private final WorldRuntime runtime;
	private final WorldSession<ServerPlayer> session;

	private LocalWorld(MinecraftServer server, Function<MinecraftServer, ServerPlayer> whoIsOwner, Path bridgeFile, WorldBackup backup) {
		this.server = server;
		Supplier<ServerPlayer> owner = () -> whoIsOwner.apply(server);
		Consumer<String> tell = text -> {
			ServerPlayer p = owner.get();
			if (p != null) p.sendSystemMessage(Talk.says(text));
		};
		UndoLog undo = new UndoLog();
		runtime = new WorldRuntime(server, backup, p -> undo, tell, new WorldTools.Style(List::of, (p, at) -> true, "хозяин найдёт её в меню Искорки", false));
		session = new WorldSession<>(bridgeFile, runtime.tools, owner, p -> WorldView.describe(p, 6), server, new WorldSession.Abilities("world", List.copyOf(runtime.tools.names()), List.of()), undo);
	}

	/** Копия перед первым включением, пока Искорки в мире ещё нет. */
	public static CompletableFuture<String> firstCopy(WorldBackup backup) {
		preparing = backup;
		return backup.first();
	}

	public static void start(MinecraftServer server, Function<MinecraftServer, ServerPlayer> owner, Path bridgeFile, WorldBackup backup) {
		stop();
		current = new LocalWorld(server, owner, bridgeFile, backup);
		List<Entity> old = new ArrayList<>();
		for (var level : server.getAllLevels()) for (Entity e : level.getAllEntities()) if (isOld(e)) old.add(e);
		old.forEach(Entity::discard);
		IskorkaMod.LOG.info("Искорка готова в мире {}", server.getWorldData().getLevelName());
	}

	/** Выключение или закрытие мира. Начатое доводится до конца: половин дома и копий в сохранении не остаётся. */
	public static void stop() {
		if (preparing != null) preparing.settle();
		preparing = null;
		LocalWorld w = current;
		if (w == null) return;
		w.session.stop();
		w.runtime.stop();
		current = null;
	}

	static void tick() {
		if (current != null) current.runtime.tick();
	}

	static void loaded(Entity e) {
		if (current != null && isOld(e)) current.server.execute(e::discard);
	}

	private static boolean isOld(Entity e) {
		return e.entityTags().contains(OLD_TAG);
	}

	/** Прямой вызов инструмента для сквозных проверок. */
	public static CompletableFuture<String> test(String name, JsonObject args, String request) {
		return current == null ? CompletableFuture.failedFuture(new IllegalStateException("Искорка здесь выключена")) : current.session.run(name, args, request);
	}
}
