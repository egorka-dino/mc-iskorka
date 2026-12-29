package dev.iskorka.mixin;

import dev.iskorka.world.Recorder;
import java.util.Collection;
import java.util.List;
import net.minecraft.server.commands.KillCommand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** kill Искорки не задевает игроков, каким бы путём и с каким бы отбором она его ни вызвала. Команду самого хозяина не меняем. */
@Mixin(KillCommand.class)
abstract class KillCommandMixin {
	@ModifyVariable(method = "kill", at = @At("HEAD"), argsOnly = true)
	private static Collection<? extends Entity> iskorka$spare(Collection<? extends Entity> victims) {
		if (!Recorder.running()) return victims;
		List<Entity> left = new java.util.ArrayList<>(victims);
		left.removeIf(e -> e instanceof Player);
		return left;
	}
}
