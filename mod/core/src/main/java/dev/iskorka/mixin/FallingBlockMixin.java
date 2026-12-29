package dev.iskorka.mixin;

import dev.iskorka.world.Recorder;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** То, что стояло на осыпавшемся песке, попадает в снимок для отмены. */
@Mixin(FallingBlock.class)
abstract class FallingBlockMixin {
	@Inject(method = "tick", at = @At("HEAD"))
	private void iskorka$start(BlockState state, ServerLevel level, BlockPos pos, RandomSource random, CallbackInfo ci) {
		Recorder.spreading(true, level);
	}

	@Inject(method = "tick", at = @At("RETURN"))
	private void iskorka$end(BlockState state, ServerLevel level, BlockPos pos, RandomSource random, CallbackInfo ci) {
		Recorder.spreading(false, level);
	}
}
