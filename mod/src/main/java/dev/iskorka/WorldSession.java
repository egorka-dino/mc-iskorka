package dev.iskorka;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import dev.iskorka.net.BridgeLink;
import dev.iskorka.tool.ToolRegistry;
import dev.iskorka.world.UndoLog;
import dev.iskorka.world.WorldView;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;

/**
 * Связь моста с тем, кто выполняет дела: получает вызовы инструментов, запускает их в потоке игры и отдаёт ответ.
 * Кто выполняет — свой сервер или команды на чужом — здесь не важно.
 */
public final class WorldSession<P extends Player> {
	/** mode: world — свой мир, commands — чужой сервер с правами, view — чужой без прав, только смотреть. */
	public record Abilities(String mode, Collection<String> tools, Collection<String> commands) {}

	/** Где хозяин и на что смотрит, точно и для программы: по этим числам мост записывает места в память. */
	private record Spot(String dim, List<Integer> at, List<Integer> look, float yaw) {}

	private static final Gson GSON = new Gson();
	private final ToolRegistry<P> tools;
	private final Supplier<P> owner;
	private final Function<P, String> view;
	private final UndoLog undo;
	private final BridgeLink link;
	private volatile Abilities abilities;

	public WorldSession(Path bridgeFile, ToolRegistry<P> tools, Supplier<P> owner, Function<P, String> view, Executor thread, Abilities abilities, UndoLog undo) {
		this.undo = undo;
		this.tools = tools;
		this.owner = owner;
		this.view = view;
		this.abilities = abilities;
		link = new BridgeLink("server", bridgeFile, m -> thread.execute(() -> handle(m)), pcm -> { }, up -> {
			if (up) tellAbilities();
		});
		link.start();
	}

	public void setAbilities(Abilities now) {
		if (now.equals(abilities)) return;
		abilities = now;
		tellAbilities();
	}

	public Abilities abilities() {
		return abilities;
	}

	private void tellAbilities() {
		JsonObject o = GSON.toJsonTree(abilities).getAsJsonObject();
		o.addProperty("type", "abilities");
		link.send(o);
	}

	private Spot spot() {
		P p = owner.get();
		if (p == null) return null;
		BlockPos look = WorldView.lookedAt(p, 48);
		return new Spot(p.level().dimension().identifier().toString(), xyz(p.blockPosition()), look == null ? null : xyz(look), p.getYRot());
	}

	private static List<Integer> xyz(BlockPos p) {
		return List.of(p.getX(), p.getY(), p.getZ());
	}

	private void handle(JsonObject m) {
		// До самого дела: ответ приходит уже не в потоке игры, да и хозяин к тому времени мог уйти.
		Spot spot = spot();
		switch (m.get("type").getAsString()) {
			case "tool" -> run(m.get("name").getAsString(), m.getAsJsonObject("args"), m.get("request").getAsString()).whenComplete((text, error) -> reply(m, error == null, error == null ? text : reason(error), spot));
			case "context" -> {
				P p = owner.get();
				reply(m, p != null, p == null ? "хозяина нет в мире" : view.apply(p), spot);
			}
			default -> IskorkaMod.LOG.debug("Не для исполнителя: {}", m.get("type"));
		}
	}

	/** Вызывать из потока игры. */
	public CompletableFuture<String> run(String name, JsonObject args, String request) {
		long t0 = System.nanoTime();
		CompletableFuture<String> run = abilities.tools.contains(name) ? tools.run(name, owner.get(), args, request)
			: CompletableFuture.failedFuture(new IllegalArgumentException("здесь инструмента " + name + " нет"));
		return run.whenComplete((text, error) -> {
			String out = error == null ? text : reason(error);
			IskorkaMod.LOG.info("Инструмент {} {} за {} мс: {}", name, error == null ? "ok" : "ОТКАЗ", (System.nanoTime() - t0) / 1_000_000, out.lines().limit(3).toList());
			if (error != null && !(root(error) instanceof IllegalArgumentException) && !(root(error) instanceof IllegalStateException)) IskorkaMod.LOG.warn("Подробности отказа", error);
		});
	}

	private static Throwable root(Throwable e) {
		while (e instanceof CompletionException && e.getCause() != null) e = e.getCause();
		return e;
	}

	public static String reason(Throwable error) {
		Throwable e = root(error);
		return e.getMessage() == null ? e.toString() : e.getMessage();
	}

	private void reply(JsonObject to, boolean ok, String text, Spot spot) {
		JsonObject o = new JsonObject();
		o.addProperty("type", "result");
		o.add("id", to.get("id"));
		o.addProperty("ok", ok);
		o.addProperty("text", text);
		if (spot != null) o.add("place", GSON.toJsonTree(spot));
		if (to.has("name") && to.get("name").getAsString().equals("undo") && undo.takeUndone() instanceof UndoLog.Undone u) {
			o.addProperty("undone", u.request());
			o.addProperty("whole", u.whole());
		}
		link.send(o);
	}

	public void stop() {
		link.stop();
	}
}
