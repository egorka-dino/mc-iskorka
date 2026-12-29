package dev.iskorka.shared.server;

import com.google.gson.JsonObject;
import dev.iskorka.IskorkaCore;
import dev.iskorka.WorldRuntime;
import dev.iskorka.shared.ai.Brain;
import dev.iskorka.shared.ai.Role;
import dev.iskorka.shared.memory.Memories;
import dev.iskorka.shared.memory.Place;
import dev.iskorka.tool.WorldTools;
import dev.iskorka.world.UndoLog;
import dev.iskorka.world.WorldBackup;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * Единственная дверь к миру. Здесь решается, можно ли этому игроку это дело, и дела с миром идут строго по одному.
 * У каждого игрока свой журнал отмены; он переживает выход с сервера, но не перезапуск. Только серверный поток.
 */
final class Desk {
	/** Столько просьб всех игроков помнит отмена: снимки блоков занимают память. */
	private static final int UNDO_TOTAL = 60;
	private static final int LONGEST_SECONDS = 170;

	/** Не ошибка, а нет права. */
	private static final class Denied extends IllegalArgumentException {
		Denied(String why) {
			super(why);
		}
	}

	private record Job(UUID who, String tool, JsonObject args, String request, CompletableFuture<String> done) {}

	private record Journal(String[] name, UndoLog log) {}

	private final MinecraftServer server;
	private final Roles roles;
	private final WorldRuntime world;
	/** null — выключена. */
	private final Memories memory;
	private final Map<UUID, Journal> journals = new LinkedHashMap<>(16, 0.75f, true);
	private final Deque<Job> queue = new ArrayDeque<>();
	private Job running;

	Desk(MinecraftServer server, Roles roles, WorldBackup backup, Memories memory, Consumer<String> tell) {
		this.memory = memory;
		this.server = server;
		this.roles = roles;
		world = new WorldRuntime(server, backup, p -> journal(p).log, tell, new WorldTools.Style(p -> p.level().players(), this::mayTouch, "вернуть её может только владелец сервера", true));
	}

	private Journal journal(ServerPlayer p) {
		Journal j = journals.computeIfAbsent(p.getUUID(), x -> new Journal(new String[1], new UndoLog()));
		j.name[0] = p.getGameProfile().name();
		return j;
	}

	Role role(ServerPlayer p) {
		return roles.of(p.getUUID(), p.getGameProfile().name(), operator(p));
	}

	boolean operator(ServerPlayer p) {
		return server.getPlayerList().isOp(p.nameAndId());
	}

	/** Стройка не обходит защиту спавна и режим приключения. Кому доверены команды, того это не ограничивает: команды и так это могут. */
	private boolean mayTouch(ServerPlayer p, net.minecraft.core.BlockPos at) {
		return role(p) == Role.COMMANDS || p.mayBuild() && !server.isUnderSpawnProtection(p.level(), at, p) && p.level().getWorldBorder().isWithinBounds(at);
	}

	void tick() {
		world.tick();
	}

	void stop() {
		for (Job j : queue) j.done.completeExceptionally(new IllegalStateException("сервер останавливается"));
		queue.clear();
		world.stop();
	}

	/** Выполнить дело по просьбе игрока. Ошибка — тоже ответ, её читает модель: «ОТКАЗ: » — нет права, «НЕ ВЫШЛО: » — остальное. */
	CompletableFuture<String> use(UUID who, String tool, JsonObject args, String request) {
		CompletableFuture<String> done = new CompletableFuture<>();
		Job job = new Job(who, tool, args, request, done);
		if (Role.LOOKING.contains(tool)) start(job);
		else {
			queue.add(job);
			next();
		}
		return done;
	}

	private void next() {
		if (running != null || queue.isEmpty()) return;
		Job job = running = queue.poll();
		start(job).orTimeout(LONGEST_SECONDS, TimeUnit.SECONDS).whenCompleteAsync((x, e) -> {
			running = null;
			next();
		}, server);
	}

	private CompletableFuture<String> start(Job job) {
		long t0 = System.nanoTime();
		// До самого дела: после переноса игрок уже в другом месте.
		Place place = memory != null && server.getPlayerList().getPlayer(job.who) instanceof ServerPlayer p ? Place.of(p) : null;
		CompletableFuture<String> work;
		try {
			// Права смотрим сейчас, а не когда просьба встала в очередь: их могли снять.
			work = perform(job);
		} catch (Exception e) {
			work = CompletableFuture.failedFuture(e);
		}
		return work.handle((text, error) -> {
			Throwable e = error;
			while (e instanceof CompletionException && e.getCause() != null) e = e.getCause();
			boolean expected = e instanceof IllegalArgumentException || e instanceof IllegalStateException;
			// Ни слов игрока, ни параметров в журнале нет намеренно.
			IskorkaCore.LOG.info("{}: {} {} за {} мс", name(job.who), job.tool, e == null ? "готово" : "отказ", (System.nanoTime() - t0) / 1_000_000);
			if (e != null && !expected) IskorkaCore.LOG.warn("Сбой инструмента {}", job.tool, e);
			String out = e == null ? text : (e instanceof Denied ? "ОТКАЗ: " : "НЕ ВЫШЛО: ") + (expected && e.getMessage() != null ? e.getMessage() : "внутренняя ошибка");
			String said = Brain.forPlayer(out);
			// До следующего дела: иначе его отмена обогнала бы запись о том, что сделано.
			if (memory != null) memory.result(job.who, job.request, job.tool, job.args, said, e == null, place);
			job.done.complete(said);
			return out;
		});
	}

	private CompletableFuture<String> perform(Job job) {
		ServerPlayer p = server.getPlayerList().getPlayer(job.who);
		if (p == null) throw new IllegalStateException("игрок вышел с сервера");
		if (!role(p).may(job.tool)) throw new Denied("у игрока нет права на это: ему разрешено — " + role(p).title);
		if (job.tool.equals("undo")) {
			String other = job.args.has("player") && job.args.get("player").isJsonPrimitive() ? job.args.get("player").getAsString().strip() : "";
			if (!other.isEmpty() && !other.equalsIgnoreCase(p.getGameProfile().name())) return undoOther(p, other);
		}
		CompletableFuture<String> run = world.tools.run(job.tool, p, job.args, job.request);
		trim();
		return job.tool.equals("undo") ? undone(job.who, journal(p).log, run) : run;
	}

	private CompletableFuture<String> undoOther(ServerPlayer p, String name) {
		if (!operator(p)) throw new Denied("чужие просьбы отменяет только оператор сервера");
		List<Map.Entry<UUID, Journal>> found = journals.entrySet().stream().filter(j -> j.getValue().name[0].equalsIgnoreCase(name)).toList();
		if (found.size() != 1) throw new IllegalArgumentException("у игрока " + Brain.nick(name) + " отменять нечего");
		UndoLog log = found.getFirst().getValue().log;
		return undone(found.getFirst().getKey(), log, log.undoLast());
	}

	/** Отменённое помечается в памяти того, кто об этом просил, а не того, кто отменил. */
	private CompletableFuture<String> undone(UUID whose, UndoLog log, CompletableFuture<String> run) {
		return run.whenComplete((x, e) -> {
			if (log.takeUndone() instanceof UndoLog.Undone u && memory != null) memory.undone(whose, u.request(), u.whole());
		});
	}

	private void trim() {
		int all = journals.values().stream().mapToInt(j -> j.log.size()).sum();
		while (all-- > UNDO_TOTAL) journals.values().stream().filter(j -> j.log.size() > 0).findFirst().ifPresent(j -> j.log.dropOldest());
	}

	/** Что оператор может отменить за других: ник и последнее дело. */
	List<String> othersDid(UUID except) {
		return journals.entrySet().stream().filter(e -> !e.getKey().equals(except) && !e.getValue().log.last().isEmpty())
			.map(e -> Brain.nick(e.getValue().name[0]) + ": " + e.getValue().log.last()).toList();
	}

	private String name(UUID who) {
		ServerPlayer p = server.getPlayerList().getPlayer(who);
		return p == null ? "вышедший игрок" : p.getGameProfile().name();
	}
}
