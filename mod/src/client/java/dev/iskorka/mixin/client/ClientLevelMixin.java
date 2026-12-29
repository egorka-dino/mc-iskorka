package dev.iskorka.mixin.client;

import dev.iskorka.client.BlockWatch;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Сервер прислал новый блок: прежний ещё виден, его и запоминаем для отмены. */
@Mixin(ClientLevel.class)
abstract class ClientLevelMixin {
	@Inject(method = "setServerVerifiedBlockState", at = @At("HEAD"))
	private void iskorka$watch(BlockPos pos, BlockState state, int flags, CallbackInfo ci) {
		BlockWatch.changing((ClientLevel) (Object) this, pos, state);
	}
}
