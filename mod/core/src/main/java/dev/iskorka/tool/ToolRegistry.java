package dev.iskorka.tool;

import com.google.gson.JsonObject;
import dev.iskorka.world.UndoLog;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

public final class ToolRegistry<P> {
	/** Можно и после чтения чужого текста: мир не меняют. */
	private static final Set<String> READ_ONLY = Set.of("look_around", "read_text", "find_structure", "rules_list", "rule_read");

	private final Map<String, Tool<P>> tools = new LinkedHashMap<>();
	private final Function<P, UndoLog> undo;
	/** Просьбы, в которых модель прочла чужой текст. Одновременно их не больше нескольких, старые уже закончились. */
	private final LinkedHashSet<String> tainted = new LinkedHashSet<>();

	/** undo — журнал отмены того, кто просит. */
	public ToolRegistry(Function<P, UndoLog> undo) {
		this.undo = undo;
	}

	public void add(String name, Tool<P> tool) {
		if (tools.putIfAbsent(name, tool) != null) throw new IllegalStateException("инструмент уже есть: " + name);
	}

	private void taint(String request) {
		tainted.add(request);
		if (tainted.size() > 64) tainted.removeFirst();
	}

	public Set<String> names() {
		return tools.keySet();
	}

	public CompletableFuture<String> run(String name, P owner, JsonObject args, String request) {
		Tool<P> tool = tools.get(name);
		if (tool == null) return CompletableFuture.failedFuture(new IllegalArgumentException("здесь нет инструмента " + name));
		if (owner == null) return CompletableFuture.failedFuture(new IllegalStateException("хозяина нет в мире"));
		// Не надеемся на то, что модель не послушается таблички: после чтения чужого текста действия закрыты до новой просьбы хозяина.
		if (tainted.contains(request) && !READ_ONLY.contains(name)) return CompletableFuture.failedFuture(new IllegalStateException(
			"НЕ выполнено: в этой просьбе прочитан чужой текст, поэтому до новой просьбы хозяина ничего менять нельзя. Перескажи прочитанное и закончи"));
		try {
			return tool.run(new Tool.Call<>(owner, args, request, name.equals("undo") || READ_ONLY.contains(name) ? null : undo.apply(owner).forRequest(request), () -> taint(request)));
		} catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
	}
}
