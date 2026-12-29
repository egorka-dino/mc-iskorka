package dev.iskorka.shared.memory;

import com.google.gson.JsonObject;
import dev.iskorka.IskorkaCore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Долгая память всех игроков в этом мире. Чья она, решает UUID соединения: ни слова, ни модель, ни права оператора другой открыть не
 * могут, потому что чужого UUID сюда никто не передаёт. Всё, что касается диска, идёт по порядку в одном своём потоке: игровой его не ждёт.
 */
public final class Memories {
	public static final Set<String> TOOLS = Set.of("remember", "recall", "forget");
	/** Так начинается ответ инструмента, когда решать должен игрок: ничего не сделано, но и не сорвалось. */
	public static final String ASKS = "ВОПРОС ИГРОКУ: ";

	/** forgot — что-то забыто, начатый разговор надо очистить; used — ответ построен на памяти; warning — что сказать игроку про её поломку. */
	public record End(boolean forgot, boolean used, String warning) {
		public static final End NOTHING = new End(false, false, "");
	}

	private static final class Shelf {
		final Diary diary;
		boolean left;

		Shelf(Memory memory) {
			diary = new Diary(memory);
		}
	}

	private final ExecutorService thread = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("iskorka-memory").factory());
	private final Map<UUID, Shelf> shelves = new HashMap<>();
	private final Quota quota;
	private final LongSupplier clock;
	private final String world;
	/** Папка памяти этого мира; null — диск недоступен, помним до перезапуска. */
	private Path dir;
	private boolean toldFull;
	private volatile String problem = "";

	/** root — папка памяти сервера, world — папка мира. */
	public Memories(Path root, Path world, long perPlayer, long perServer) {
		this(root, world, perPlayer, perServer, () -> System.currentTimeMillis() / 1000);
	}

	Memories(Path root, Path world, long perPlayer, long perServer, LongSupplier clock) {
		quota = new Quota(perPlayer, perServer);
		this.clock = clock;
		this.world = world.getFileName().toString();
		run(() -> {
			try {
				Files.createDirectories(root);
				Memory.own(root, true);
				quota.scan(root);
				dir = WorldMark.folder(world, root);
			} catch (IOException | RuntimeException e) {
				problem = "долгая память недоступна, всё запоминается только до перезапуска";
				IskorkaCore.LOG.error("Искорка: {}: {}", problem, e.toString());
			}
		});
	}

	/** null — всё в порядке, иначе слова для владельца. */
	public String problem() {
		return problem.isEmpty() ? null : problem;
	}

	private <T> CompletableFuture<T> call(Supplier<T> act) {
		try {
			return CompletableFuture.supplyAsync(act, thread);
		} catch (RejectedExecutionException e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	private void run(Runnable act) {
		call(() -> {
			act.run();
			return null;
		}).exceptionally(e -> {
			if (!(e instanceof RejectedExecutionException)) IskorkaCore.LOG.error("Сбой памяти", e);
			return null;
		});
	}

	private Shelf shelf(UUID who, String name) {
		Shelf s = shelves.computeIfAbsent(who, x -> new Shelf(new Memory(dir == null ? null : dir.resolve(who + ".jsonl"), "", quota, clock)));
		if (name != null) {
			s.left = false;
			s.diary.memory.title(name + ", мир " + world);
		}
		return s;
	}

	private void with(UUID who, String name, java.util.function.Consumer<Diary> act) {
		run(() -> {
			act.accept(shelf(who, name).diary);
			afterwards(who);
		});
	}

	/** Вышедших игроков в памяти не держим; кончилось место — говорим владельцу один раз. */
	private void afterwards(UUID who) {
		if (shelves.get(who) instanceof Shelf s && s.left && !s.diary.busy()) shelves.remove(who);
		if (quota.full() && !toldFull) {
			toldFull = true;
			problem = "место для долгой памяти кончилось (memory_total_mb), новое почти не запоминается";
			IskorkaCore.LOG.warn("Искорка: {}", problem);
		} else if (toldFull && !quota.full()) {
			toldFull = false;
			problem = "";
		}
	}

	// ---------- просьбы. Просьбы одного игрока идут по одной.

	/** @return что добавить к просьбе: вопрос, на который игрок ещё не ответил. */
	public CompletableFuture<String> begin(UUID who, String name, String request, String text, Place place) {
		return call(() -> shelf(who, name).diary.begin(request, text, place));
	}

	/** Ответ игры на инструмент; вызывать до того, как начнётся следующее дело, иначе отмена обгонит запись. */
	public void result(UUID who, String request, String tool, JsonObject args, String answer, boolean ok, Place place) {
		with(who, null, d -> d.result(request, tool, args, answer, ok, place));
	}

	/** Просьбу игрока whose отменили — он сам или оператор. */
	public void undone(UUID whose, String request, boolean whole) {
		run(() -> {
			boolean here = shelves.containsKey(whose);
			Shelf s = shelf(whose, null);
			s.left |= !here;
			s.diary.memory.undone(request, whole);
			afterwards(whose);
		});
	}

	public CompletableFuture<String> tool(UUID who, String request, String tool, JsonObject args) {
		return call(() -> shelf(who, null).diary.tool(request, tool, args));
	}

	/** answer null — просьбу бросили на полпути. */
	public CompletableFuture<End> end(UUID who, String request, String answer, boolean ok) {
		return call(() -> {
			End e = shelf(who, null).diary.end(request, answer, ok);
			afterwards(who);
			return e;
		});
	}

	// ---------- разговор голосом

	public void turn(UUID who, String name) {
		with(who, name, Diary::turn);
	}

	public void heard(UUID who, String text, boolean busy) {
		with(who, null, d -> d.heard(text, busy));
	}

	public void said(UUID who, String text, boolean busy) {
		with(who, null, d -> d.said(text, busy));
	}

	public void handedOver(UUID who, String text) {
		with(who, null, d -> d.handedOver(text));
	}

	public void told(UUID who) {
		with(who, null, Diary::told);
	}

	public void flush(UUID who) {
		with(who, null, Diary::flush);
	}

	// ----------

	public void left(UUID who) {
		run(() -> {
			if (!(shelves.get(who) instanceof Shelf s)) return;
			s.diary.flush();
			s.left = true;
			afterwards(who);
		});
	}

	/** Сервер останавливается: всё начатое дописывается. */
	public void stop() {
		run(() -> shelves.values().forEach(s -> s.diary.flush()));
		thread.shutdown();
		try {
			if (!thread.awaitTermination(10, TimeUnit.SECONDS)) IskorkaCore.LOG.error("Искорка: память не успела записаться за 10 с");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
