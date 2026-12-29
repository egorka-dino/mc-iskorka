package dev.iskorka.shared.ai;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Счёт расходов за день. Перед каждым запросом откладывается самое большое, что он может стоить; пришёл ответ — остаётся настоящая
 * цена. Поэтому предел не перешагнуть и тогда, когда говорят сразу несколько игроков. Отложенное записано на диск: если сервер упадёт
 * посреди запроса, оно считается потраченным. Не удалось прочитать или записать счёт — денег не тратим.
 */
public final class Ledger {
	/** Запас исчерпан; mine — только у этого игрока. */
	public static final class Empty extends RuntimeException {
		public final boolean mine;

		Empty(boolean mine) {
			super(null, null, false, false);
			this.mine = mine;
		}
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	/** Доллары хранятся миллиардными долями: сложение целых не накапливает ошибку. */
	private static final class Book {
		String day = "";
		long total;
		Map<String, Long> players = new TreeMap<>();
	}

	public final class Hold {
		private final String player, day;
		private final long most;
		private boolean settled;

		private Hold(String player, String day, long most) {
			this.player = player;
			this.day = day;
			this.most = most;
		}

		/** Настоящая цена. Второй вызов ничего не меняет. */
		public void settle(double usd) {
			change(Math.round(usd * 1e9));
		}

		/** Чем кончилось, неизвестно: считаем по самой высокой цене. */
		public void keep() {
			change(most);
		}

		private void change(long real) {
			synchronized (Ledger.this) {
				if (settled) return;
				settled = true;
				// Наступил новый день: вчерашнее его не касается.
				if (book.day.equals(day)) add(player, real - most);
			}
		}
	}

	private final Path file;
	private final long perDay, perPlayer;
	private final Supplier<LocalDate> today;
	private Book book = new Book();
	private String broken;

	public Ledger(Path file, double perDay, double perPlayer, Supplier<LocalDate> today) {
		this.file = file;
		this.perDay = Math.round(perDay * 1e9);
		this.perPlayer = Math.round(perPlayer * 1e9);
		this.today = today;
		try {
			if (Files.exists(file)) {
				Book b = GSON.fromJson(Files.readString(file), Book.class);
				if (b == null || b.players == null || b.total < 0) throw new IOException("пустой или испорченный");
				LocalDate.parse(b.day);
				book = b;
			}
			roll();
			save();
		} catch (IOException | RuntimeException e) {
			broken = "счёт расходов " + file.getFileName() + " не читается или не пишется. Пока так, Искорка денег не тратит. Проверь место на диске; если файл испорчен, удали его";
		}
	}

	/** @throws Empty если столько уже нельзя. */
	public synchronized Hold hold(UUID player, double most) {
		check(player, most);
		long n = Math.round(most * 1e9);
		add(player.toString(), n);
		if (broken != null) throw new Empty(false);
		return new Hold(player.toString(), book.day, n);
	}

	/** Сколько этот игрок ещё может потратить сегодня. */
	public synchronized double left(UUID player) {
		roll();
		return broken != null ? 0 : Math.max(0, Math.min(perDay - book.total, perPlayer - book.players.getOrDefault(player.toString(), 0L))) / 1e9;
	}

	/** Есть ли смысл начинать: @throws Empty, если на самую скромную просьбу уже не хватит. */
	public synchronized void check(UUID player, double least) {
		roll();
		long n = Math.round(least * 1e9);
		if (broken != null || book.total + n > perDay) throw new Empty(false);
		if (book.players.getOrDefault(player.toString(), 0L) + n > perPlayer) throw new Empty(true);
	}

	public synchronized double spent() {
		roll();
		return book.total / 1e9;
	}

	public synchronized double spent(UUID player) {
		roll();
		return book.players.getOrDefault(player.toString(), 0L) / 1e9;
	}

	/** null — всё в порядке, иначе слова для владельца. */
	public synchronized String problem() {
		return broken;
	}

	private void add(String player, long n) {
		book.total += n;
		book.players.merge(player, n, Long::sum);
		try {
			save();
		} catch (IOException e) {
			broken = "счёт расходов не записывается: проверь место на диске и права. До перезапуска Искорка денег не тратит";
		}
	}

	/** Новый день — новый счёт. Часы, переведённые назад, его не обнуляют. */
	private void roll() {
		LocalDate now = today.get();
		if (!book.day.isEmpty() && !LocalDate.parse(book.day).isBefore(now)) return;
		book = new Book();
		book.day = now.toString();
	}

	private void save() throws IOException {
		Files.createDirectories(file.toAbsolutePath().getParent());
		Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
		Files.writeString(tmp, GSON.toJson(book));
		try {
			Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
		}
	}
}
