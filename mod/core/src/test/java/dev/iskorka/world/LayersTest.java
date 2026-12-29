package dev.iskorka.world;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class LayersTest {
	private static final BlockPos P = new BlockPos(1, 2, 3);

	@BeforeAll
	static void boot() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
	}

	private static Map<BlockPos, BlockEditor.Saved> snapshot(BlockState before, BlockState after) {
		return new HashMap<>(Map.of(P, new BlockEditor.Saved(before, null, after)));
	}

	@Test
	void undoneBaseIsNotBroughtBackByTheNextPlayer() {
		BlockState air = Blocks.AIR.defaultBlockState(), oak = Blocks.OAK_PLANKS.defaultBlockState(), stone = Blocks.STONE.defaultBlockState();
		Layers<String> layers = new Layers<>();
		var first = snapshot(air, oak);
		var second = snapshot(oak, stone);
		layers.add("мир", first);
		layers.add("мир", second);
		assertEquals(List.of(second), layers.after("мир", first));
		assertEquals(List.of(), layers.after("мир", second), "вторая просьба отменяется как обычно");
		// Отменили первую: блок второго игрока на месте, а его отмена теперь вернёт воздух, а не чужие доски.
		assertTrue(Layers.handOver(layers.after("мир", first), P, first.get(P)));
		assertEquals(air, second.get(P).before());
		assertEquals(stone, second.get(P).after());
		assertFalse(Layers.handOver(layers.after("мир", first), P.above(), first.get(P)));
	}

	@Test
	void otherWorldAndUndoneLayersDoNotCount() {
		BlockState air = Blocks.AIR.defaultBlockState(), oak = Blocks.OAK_PLANKS.defaultBlockState();
		Layers<String> layers = new Layers<>();
		var first = snapshot(air, oak);
		var nether = snapshot(air, oak);
		var second = snapshot(air, oak);
		layers.add("мир", first);
		layers.add("незер", nether);
		layers.add("мир", second);
		assertEquals(1, layers.after("мир", first).size());
		layers.remove(second);
		assertEquals(List.of(), layers.after("мир", first));
	}
}
