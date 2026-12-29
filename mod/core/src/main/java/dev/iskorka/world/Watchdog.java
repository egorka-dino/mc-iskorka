package dev.iskorka.world;

import dev.iskorka.rules.RulePacks;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;

/** Сторож: если включённые правила тормозят мир или плодят сущности, выключает их сам. */
public final class Watchdog {
	private static final int CHECK_TICKS = 40;
	private static final int MAX_ENTITIES_GROWTH = 400;
	private final RulePacks rules;
	private final Consumer<String> tell;
	private int slow;
	private int baseline = -1;
	private boolean acting;

	public Watchdog(RulePacks rules, Consumer<String> tell) {
		this.rules = rules;
		this.tell = tell;
	}

	public void tick(MinecraftServer server) {
		if (server.getTickCount() % CHECK_TICKS != 0 || acting) return;
		int entities = 0;
		for (var level : server.getAllLevels()) for (Entity ignored : level.getAllEntities()) entities++;
		List<RulePacks.Rule> on = rules.list().stream().filter(RulePacks.Rule::enabled).toList();
		if (on.isEmpty()) {
			baseline = entities;
			slow = 0;
			return;
		}
		if (baseline < 0) baseline = entities;
		slow = server.getAverageTickTimeNanos() > 100_000_000L ? slow + 1 : 0;
		String why = slow >= 3 ? "мир тормозил" : entities > baseline + MAX_ENTITIES_GROWTH ? "развелось слишком много сущностей" : null;
		if (why == null) return;
		acting = true;
		disableAll(on, 0, () -> {
			acting = false;
			slow = 0;
			baseline = -1;
			tell.accept("Я выключила свои правила: " + why + ".");
		});
	}

	private void disableAll(List<RulePacks.Rule> on, int i, Runnable end) {
		if (i == on.size()) end.run();
		else rules.setEnabled(on.get(i).name(), false).whenComplete((x, e) -> disableAll(on, i + 1, end));
	}
}
