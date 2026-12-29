package dev.iskorka.tool;

import com.google.gson.JsonObject;
import dev.iskorka.world.UndoLog;
import java.util.concurrent.CompletableFuture;

/**
 * Действие Искорки. P — кем его выполняют: ServerPlayer, когда сервер в нашем процессе (WorldRuntime),
 * или LocalPlayer, когда сервер чужой и доступны только команды (RemoteWorld).
 * Точка расширения: новое умение — новый Tool в ToolRegistry и его описание в bridge/iskorka/tools.json.
 * Выполнение кода от модели, если оно появится, подключается здесь же отдельным Tool со своей песочницей.
 */
@FunctionalInterface
public interface Tool<P> {
	/** foreignText — вызвать, если в ответе есть текст, который мог написать кто угодно: табличка, книга, данные сущности. */
	record Call<P>(P owner, JsonObject args, String request, UndoLog.Entry undo, Runnable foreignText) {}

	/** Вызывается в потоке игры. Текст результата или сообщение ошибки уходит модели. */
	CompletableFuture<String> run(Call<P> call) throws Exception;
}
