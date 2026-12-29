package dev.iskorka.mixin;

import dev.iskorka.world.Recorder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Смытое водой и сожжённое лавой попадает в снимок для отмены. */
@Mixin(FlowingFluid.class)
abstract class FlowingFluidMixin {
	@Inject(method = "spreadTo", at = @At("HEAD"))
	private void iskorka$start(LevelAccessor level, BlockPos pos, BlockState state, Direction direction, FluidState target, CallbackInfo ci) {
		Recorder.spreading(true, level);
	}

	@Inject(method = "spreadTo", at = @At("RETURN"))
	private void iskorka$end(LevelAccessor level, BlockPos pos, BlockState state, Direction direction, FluidState target, CallbackInfo ci) {
		Recorder.spreading(false, level);
	}
}
