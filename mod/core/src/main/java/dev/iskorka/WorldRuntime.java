package dev.iskorka;

import dev.iskorka.rules.RulePacks;
import dev.iskorka.tool.ToolRegistry;
import dev.iskorka.tool.WorldTools;
import dev.iskorka.world.BlockEditor;
import dev.iskorka.world.Burn;
import dev.iskorka.world.Rampage;
import dev.iskorka.world.Recorder;
import dev.iskorka.world.Temporary;
import dev.iskorka.world.UndoLog;
import dev.iskorka.world.Watchdog;
import dev.iskorka.world.WorldBackup;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Всё, что меняет мир, когда сервер работает в нашем процессе. Чьи это просьбы и откуда они пришли, здесь не важно. Только серверный поток. */
public final class WorldRuntime {
	private final MinecraftServer server;
	private final BlockEditor editor = new BlockEditor();
	private final RulePacks rules;
	private final WorldBackup backup;
	private final Temporary temporary;
	private final Watchdog watchdog;
	public final ToolRegistry<ServerPlayer> tools;

	/**
	 * @param undo  журнал отмены того, кто просит
	 * @param tell  объявления не в ответ на просьбу
	 * @param style чем отличается это место: кого беречь, что запрещено, где искать копии
	 */
	public WorldRuntime(MinecraftServer server, WorldBackup backup, Function<ServerPlayer, UndoLog> undo, Consumer<String> tell, WorldTools.Style style) {
		this.server = server;
		this.backup = backup;
		rules = new RulePacks(server, backup);
		temporary = new Temporary(server, tell);
		watchdog = new Watchdog(rules, tell);
		tools = new ToolRegistry<>(undo);
		new WorldTools(server, editor, rules, undo, backup, temporary, style).register(tools);
	}

	public void tick() {
		editor.tick();
		Burn.tickCurrent();
		Recorder.tickTrails();
		Rampage.tickAll();
		temporary.tick();
		watchdog.tick(server);
	}

	/** Мир закрывается. Начатое доводится до конца: половин дома и копий в сохранении не остаётся. */
	public void stop() {
		Burn.stopCurrent();
		editor.finish();
		backup.settle();
		rules.settle();
		temporary.stop();
		Recorder.forget();
		Rampage.forgetAll();
	}
}
