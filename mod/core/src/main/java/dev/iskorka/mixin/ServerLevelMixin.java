package dev.iskorka.mixin;

import dev.iskorka.world.Rampage;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Чей сейчас ход: всё, что меняется в ход визера, вардена, дракона или их снаряда, записывается для отмены. */
@Mixin(ServerLevel.class)
abstract class ServerLevelMixin {
	@Inject(method = "tickNonPassenger", at = @At("HEAD"))
	private void iskorka$enter(Entity entity, CallbackInfo ci) {
		Rampage.enter(entity);
	}

	@Inject(method = "tickNonPassenger", at = @At("RETURN"))
	private void iskorka$leave(Entity entity, CallbackInfo ci) {
		Rampage.leave();
	}
}
