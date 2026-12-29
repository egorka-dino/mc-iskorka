package dev.iskorka.mixin;

import dev.iskorka.world.Burn;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.FireBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Пока Искорка жжёт постройку, огонь, сбежавший за её границы, гаснет раньше, чем подожжёт что-то ещё. */
@Mixin(FireBlock.class)
public abstract class FireBlockMixin implements Burn.Flammable {
	@Invoker("canBurn")
	@Override
	public abstract boolean iskorka$canBurn(BlockState state);

	@Inject(method = "tick", at = @At("HEAD"), cancellable = true)
	private void iskorka$contain(BlockState state, ServerLevel level, BlockPos pos, RandomSource random, CallbackInfo ci) {
		if (!Burn.escaped(level, pos)) return;
		level.removeBlock(pos, false);
		ci.cancel();
	}
}
