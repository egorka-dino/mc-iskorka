package dev.iskorka;

import dev.iskorka.world.Rampage;
import dev.iskorka.world.Recorder;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Общее ядро: слежение за блоками и существами, нужное отмене. Пока Искорка нигде не включена, события ни к чему не приводят. */
public final class IskorkaCore implements ModInitializer {
	public static final Logger LOG = LoggerFactory.getLogger("iskorka");

	@Override
	public void onInitialize() {
		ServerEntityEvents.ENTITY_LOAD.register(Recorder::appeared);
		ServerEntityEvents.ENTITY_UNLOAD.register((e, level) -> Rampage.gone(e));
		ServerLivingEntityEvents.AFTER_DEATH.register((victim, source) -> Rampage.died(victim));
	}
}
