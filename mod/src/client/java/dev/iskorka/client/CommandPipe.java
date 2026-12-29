package dev.iskorka.client;

import dev.iskorka.Config;
import dev.iskorka.tool.Feedback;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.minecraft.ChatFormatting;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.game.ServerboundCommandSuggestionPacket;
import net.minecraft.server.permissions.Permissions;

/**
 * Команды чужому серверу от имени хозяина: в разумном темпе, с ответом для модели. Когда команда выполнена, видно по метке:
 * сервер отвечает на запрос автодополнения строго после команд, посланных раньше. Меток две: блоки сервер
 * рассылает в конце тика, поэтому вторая приходит уже после них. Только поток клиента.
 */
public final class CommandPipe {
	public static final int FIRST_FENCE = 1_900_000_000;
	/** Больше ответов модели не нужно: дальше они только прячутся из чата. */
	private static final int MAX_LINES = 10;
	private static CommandPipe current;

	/** failed — среди ответов есть ошибка; silent — сервер вместо ответа игры прислал что-то своё. */
	public record Answer(List<String> lines, boolean failed, boolean silent) {}

	private static final class Batch {
		final List<String> commands;
		final CompletableFuture<Answer> done = new CompletableFuture<>();
		final List<String> lines = new ArrayList<>();
		boolean failed, silent;
		int next, fences, firstId;
		long askedAt, movedAt = System.nanoTime();

		Batch(List<String> commands) {
			this.commands = commands;
		}
	}

	private final ClientPacketListener connection;
	private final Deque<Batch> queue = new ArrayDeque<>();
	private int fence = FIRST_FENCE;
	private String probe = "/~";
	private double tokens = Config.REMOTE_BURST;

	CommandPipe(ClientPacketListener connection) {
		this.connection = connection;
		current = this;
	}

	/** Paper не отвечает, когда подсказать нечего, поэтому метка спрашивает начало имени команды, которая у хозяина точно есть. */
	void probe(Set<String> commands) {
		probe = commands.stream().filter(c -> c.length() > 2 && c.indexOf(':') < 0).min(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder())).map(c -> "/" + c.substring(0, c.length() - 1)).orElse("/~");
	}

	/** Сколько тиков займёт столько команд: оператора за частые команды не выгоняют, остальных — да. */
	static int ticks(LocalPlayer player, int commands) {
		return isOperator(player) ? commands / Config.REMOTE_OP_COMMANDS_PER_TICK : Math.max(0, commands - Config.REMOTE_BURST) * Config.REMOTE_TICKS_PER_COMMAND;
	}

	private static boolean isOperator(LocalPlayer player) {
		return player.permissions().hasPermission(Permissions.COMMANDS_MODERATOR);
	}

	CompletableFuture<Answer> send(List<String> commands) {
		Batch b = new Batch(List.copyOf(commands));
		queue.add(b);
		return b.done;
	}

	void tick(LocalPlayer player) {
		tokens = isOperator(player) ? Config.REMOTE_OP_COMMANDS_PER_TICK : Math.min(Config.REMOTE_BURST, tokens + 1.0 / Config.REMOTE_TICKS_PER_COMMAND);
		Batch b = queue.peek();
		if (b == null) return;
		long now = System.nanoTime();
		while (b.next < b.commands.size() && tokens >= 1) {
			// Не sendUnattendedCommand: та спрашивает подтверждение на каждую команду. Подписываемых сообщений среди команд нет, их не пропускает проверка.
			connection.sendCommand(b.commands.get(b.next++));
			tokens--;
			b.movedAt = now;
		}
		if (b.next < b.commands.size()) return;
		if (now - b.movedAt > Config.REMOTE_ANSWER_SECONDS * 1_000_000_000L) {
			queue.remove(b);
			// Подсказки на сервере могут быть отключены: ответы на сами команды тогда всё равно пришли.
			if (b.lines.size() >= Math.min(MAX_LINES, b.commands.size())) b.done.complete(new Answer(b.lines, b.failed, b.silent));
			else b.done.completeExceptionally(new IllegalStateException("сервер не ответил за " + Config.REMOTE_ANSWER_SECONDS + " с, результат неизвестен. Что успеет появиться, вернёт undo"));
		} else if (b.fences == 0) ask(b, now, true);
		// Сервер отвечает только на последний запрос: подсказки, пока хозяин печатает, могли вытеснить наш.
		else if (now - b.askedAt > 2_000_000_000L) ask(b, now, false);
	}

	private void ask(Batch b, long now, boolean fresh) {
		int id = fence++;
		if (fresh) {
			b.fences++;
			b.firstId = id;
		}
		b.askedAt = now;
		connection.send(new ServerboundCommandSuggestionPacket(id, probe));
	}

	public static void answered(int id) {
		if (current == null) return;
		Batch b = current.queue.peek();
		if (b == null || b.fences == 0 || id < b.firstId) return;
		b.movedAt = System.nanoTime();
		if (b.fences == 1) current.ask(b, b.movedAt, true);
		else {
			current.queue.remove(b);
			b.done.complete(new Answer(b.lines, b.failed, b.silent));
		}
	}

	/** @return true — это ответ на нашу команду, в чате его показывать не нужно. */
	boolean systemMessage(Component message) {
		Batch b = queue.peek();
		if (b == null || b.next == 0) return false;
		boolean red = message.getStyle().getColor() != null && message.getStyle().getColor().equals(TextColor.fromLegacyFormat(ChatFormatting.RED));
		if (!fromCommand(message)) {
			// Слова плагина или другого игрока модели не отдаём, хозяин увидит их в чате сам.
			if (red) b.silent = true;
			return false;
		}
		b.failed |= red;
		if (b.lines.size() < MAX_LINES) b.lines.add(Feedback.render(message));
		return true;
	}

	private static boolean fromCommand(Component c) {
		if (c.getContents() instanceof TranslatableContents t) {
			String k = t.getKey();
			return k.startsWith("commands.") || k.startsWith("command.") || k.startsWith("argument.") || k.startsWith("arguments.") || k.startsWith("parsing.") || k.startsWith("permissions.");
		}
		return c.getSiblings().stream().anyMatch(CommandPipe::fromCommand);
	}

	void stop() {
		if (current == this) current = null;
		for (Batch b : List.copyOf(queue)) b.done.completeExceptionally(new IllegalStateException("связь с сервером прервалась"));
		queue.clear();
	}
}
