package dev.iskorka.mixin;

import dev.iskorka.world.Recorder;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Любая запись блока проходит здесь: fill, clone, place, функция или execute — снимок для отмены один на всех. */
@Mixin(LevelChunk.class)
abstract class LevelChunkMixin {
	@Inject(method = "setBlockState", at = @At("HEAD"))
	private void iskorka$record(BlockPos pos, BlockState state, int flags, CallbackInfoReturnable<BlockState> cir) {
		Recorder.beforeChange((LevelChunk) (Object) this, pos, state);
	}
}
