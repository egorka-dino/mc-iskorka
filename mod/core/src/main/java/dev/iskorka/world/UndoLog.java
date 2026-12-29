package dev.iskorka.world;

import dev.iskorka.Config;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Журнал отмены: одна просьба хозяина — одна запись, внутри неё обратные действия в порядке выполнения. */
public final class UndoLog {
	public static final class Entry {
		public final String request;
		public final List<String> done = new ArrayList<>();
		public final List<String> irreversible = new ArrayList<>();
		private final List<Supplier<CompletableFuture<String>>> inverse = new ArrayList<>();

		Entry(String request) {
			this.request = request;
		}

		public void add(String what, Supplier<CompletableFuture<String>> undo) {
			done.add(what);
			inverse.add(undo);
		}

		public void addIrreversible(String what) {
			irreversible.add(what);
		}
	}

	/** Сейчас отменить нельзя, но можно попробовать позже: запись остаётся в журнале. */
	public static final class NotNow extends IllegalStateException {
		public NotNow(String why) {
			super(why);
		}
	}

	/** Какую просьбу вернула отмена; whole — вернулось всё, без остатка. */
	public record Undone(String request, boolean whole) {}

	private final Deque<Entry> entries = new ArrayDeque<>();
	private Undone undone;

	/** Запись для просьбы: все действия одной просьбы попадают в одну отмену. */
	public Entry forRequest(String request) {
		Entry last = entries.peekLast();
		if (last != null && last.request.equals(request)) return last;
		Entry e = new Entry(request);
		entries.addLast(e);
		while (entries.size() > Config.UNDO_DEPTH) entries.removeFirst();
		return e;
	}

	public int size() {
		return entries.size();
	}

	/** Итог последней отмены, один раз; null — с прошлого раза ничего не отменяли. */
	public Undone takeUndone() {
		Undone u = undone;
		undone = null;
		return u;
	}

	/** Освободить память: самую старую просьбу отменить уже нельзя. */
	public void dropOldest() {
		entries.pollFirst();
	}

	/** Что вернёт следующая отмена, словами; пусто — отменять нечего. */
	public String last() {
		for (var it = entries.descendingIterator(); it.hasNext(); ) {
			Entry e = it.next();
			if (!e.done.isEmpty()) return String.join("; ", e.done);
		}
		return "";
	}

	public CompletableFuture<String> undoLast() {
		Entry e;
		do {
			e = entries.pollLast();
			if (e == null) return CompletableFuture.failedFuture(new IllegalStateException("отменять нечего"));
		} while (e.inverse.isEmpty() && e.irreversible.isEmpty());
		Entry entry = e;
		List<Supplier<CompletableFuture<String>>> later = new ArrayList<>();
		CompletableFuture<List<String>> chain = CompletableFuture.completedFuture(new ArrayList<>());
		for (int i = entry.inverse.size() - 1; i >= 0; i--) {
			Supplier<CompletableFuture<String>> undo = entry.inverse.get(i);
			chain = chain.thenCompose(notes -> attempt(undo).handle((note, error) -> {
				if (error instanceof NotNow || error != null && error.getCause() instanceof NotNow) later.addFirst(undo);
				notes.add(error != null ? "НЕ удалось: " + error.getMessage() : note);
				return notes;
			}));
		}
		return chain.thenApply(notes -> {
			if (!entry.done.isEmpty()) undone = new Undone(entry.request, later.isEmpty() && entry.irreversible.isEmpty() && notes.stream().noneMatch(n -> n.startsWith("НЕ удалось")));
			if (!later.isEmpty()) {
				entry.inverse.clear();
				entry.inverse.addAll(later);
				entries.addLast(entry);
				return "Отменено не всё: " + String.join("; ", notes) + ". Остальное можно отменить позже ещё раз";
			}
			String text = entry.done.isEmpty() ? "Отменять в последней просьбе нечего" : "Отменено: " + String.join("; ", entry.done) + ". " + String.join("; ", notes);
			if (!entry.irreversible.isEmpty()) text += ". Вернуть нельзя: " + String.join("; ", new java.util.LinkedHashSet<>(entry.irreversible));
			return text;
		});
	}

	private static CompletableFuture<String> attempt(Supplier<CompletableFuture<String>> undo) {
		try {
			return undo.get();
		} catch (RuntimeException e) {
			return CompletableFuture.failedFuture(e);
		}
	}
}
