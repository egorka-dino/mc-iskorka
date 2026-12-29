package dev.iskorka.world;

import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Безопасная точка на поверхности рядом с целью: твёрдая земля под ногами, свободно над головой, без лавы и колючек. */
public final class Landing {
	private static final int RADIUS = 16;
	private static final Set<Block> DANGER = Set.of(Blocks.LAVA, Blocks.MAGMA_BLOCK, Blocks.CACTUS, Blocks.CAMPFIRE, Blocks.SOUL_CAMPFIRE, Blocks.FIRE, Blocks.SOUL_FIRE,
		Blocks.POWDER_SNOW, Blocks.SWEET_BERRY_BUSH, Blocks.WITHER_ROSE, Blocks.POINTED_DRIPSTONE, Blocks.COBWEB, Blocks.LAVA_CAULDRON,
		Blocks.NETHER_PORTAL, Blocks.END_PORTAL, Blocks.END_GATEWAY);

	/** water — суши рядом нет, хозяин окажется на поверхности воды. */
	public record Spot(BlockPos feet, boolean water) {}

	private Landing() {}

	/** Далёкие чанки создаются в фоне, мир при этом не замирает. Билет держит их ещё секунду после загрузки. */
	public static CompletableFuture<?> load(ServerLevel level, BlockPos to) {
		return level.getChunkSource().addTicketAndLoadWithRadius(TicketType.PLAYER_SPAWN, new ChunkPos(to.getX() >> 4, to.getZ() >> 4), 2);
	}

	/** @return null, если безопасного места нет. */
	public static Spot find(ServerLevel level, BlockPos to) {
		Spot best = null;
		int bestTier = Integer.MAX_VALUE;
		var columns = BlockPos.betweenClosedStream(-RADIUS, 0, -RADIUS, RADIUS, 0, RADIUS).map(BlockPos::immutable).sorted(Comparator.comparingDouble(p -> p.distSqr(BlockPos.ZERO))).toList();
		for (BlockPos d : columns) {
			int x = to.getX() + d.getX(), z = to.getZ() + d.getZ(), y = floor(level, x, z);
			BlockPos feet = new BlockPos(x, y + 1, z);
			if (y <= level.getMinY() || !free(level, feet) || !free(level, feet.above())) continue;
			BlockState ground = level.getBlockState(feet.below());
			int tier;
			if (ground.getFluidState().is(FluidTags.WATER)) tier = 2;
			else if (DANGER.contains(ground.getBlock()) || !ground.getFluidState().isEmpty() || !ground.isFaceSturdy(level, feet.below(), Direction.UP)) continue;
			else tier = flat(level, x, y, z) ? 0 : 1;
			if (tier < bestTier) {
				best = new Spot(feet, tier == 2);
				bestTier = tier;
			}
			if (tier == 0) break;
		}
		return best;
	}

	/** Ровно вокруг: не крыша, не край обрыва и не берег лавы. */
	private static boolean flat(ServerLevel level, int x, int y, int z) {
		return Stream.of(Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST).allMatch(d -> {
			int nx = x + d.getStepX() * 2, nz = z + d.getStepZ() * 2, ny = floor(level, nx, nz);
			BlockState s = level.getBlockState(new BlockPos(nx, ny, nz));
			return Math.abs(ny - y) <= 1 && s.getFluidState().isEmpty() && !DANGER.contains(s.getBlock());
		});
	}

	private static boolean free(ServerLevel level, BlockPos p) {
		BlockState s = level.getBlockState(p);
		return s.getCollisionShape(level, p).isEmpty() && s.getFluidState().isEmpty() && !DANGER.contains(s.getBlock());
	}

	private static int floor(ServerLevel level, int x, int z) {
		if (!level.dimensionType().hasCeiling()) return WorldView.ground(level, x, z);
		// В Незере «поверхность» — это крыша из бедрока, поэтому ищем открытое место под ней.
		int air = 0;
		for (int y = 118; y > level.getMinY(); y--) {
			BlockState s = level.getBlockState(new BlockPos(x, y, z));
			if (s.isAir()) air++;
			else if (air >= 3) return y;
			else air = 0;
		}
		return level.getMinY();
	}
}
