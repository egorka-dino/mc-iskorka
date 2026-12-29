package dev.iskorka.tool;

import static dev.iskorka.tool.Args.bad;
import static dev.iskorka.tool.Args.pos;
import static dev.iskorka.tool.Args.str;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.iskorka.Config;
import dev.iskorka.Options;
import dev.iskorka.world.Shapes;
import dev.iskorka.world.WorldView;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

/** Постройка по списку частей: какие блоки куда встанут. Как их ставить, решает исполнитель. */
public record BuildPlan(String title, BlockPos origin, Map<BlockPos, BlockState> blocks, int skipped) {
	public static final Set<String> FORBIDDEN_BLOCKS = Set.of("command_block", "chain_command_block", "repeating_command_block", "structure_block", "jigsaw", "test_block", "test_instance_block", "end_portal", "nether_portal", "end_gateway");

	/** spare — кого не замуровывать. */
	public static BuildPlan of(Player owner, JsonObject args, Collection<? extends Player> spare) {
		Level level = owner.level();
		BlockPos origin = pos(args, "origin");
		Map<BlockPos, BlockState> plan = new LinkedHashMap<>();
		JsonArray parts = args.getAsJsonArray("parts");
		if (parts == null || parts.isEmpty()) throw bad("нужен непустой список parts");
		int index = 0;
		for (JsonElement e : parts) {
			try {
				addPart(level, origin, e.getAsJsonObject(), plan);
			} catch (Exception ex) {
				throw bad("часть " + index + ": " + ex.getMessage());
			}
			index++;
		}
		int limit = Options.get().whole("max_build_blocks");
		if (plan.size() > limit) throw bad("блоков " + plan.size() + ", предел за одно действие " + limit);
		int skipped = 0;
		for (BlockPos p : List.copyOf(plan.keySet())) {
			near(owner, p);
			if (level.isOutsideBuildHeight(p.getY())) throw bad(WorldView.xyz(p) + " вне высоты мира");
			if (spare.stream().anyMatch(x -> p.equals(x.blockPosition()) || p.equals(x.blockPosition().above())) && !plan.get(p).getCollisionShape(level, p).isEmpty()) {
				plan.remove(p);
				skipped++;
			}
		}
		return new BuildPlan(str(args, "title", "постройка"), origin, plan, skipped);
	}

	public static void near(Player owner, BlockPos p) {
		int dx = Math.abs(p.getX() - owner.getBlockX()), dz = Math.abs(p.getZ() - owner.getBlockZ()), dy = Math.abs(p.getY() - owner.getBlockY());
		if (Math.max(dx, Math.max(dy, dz)) > Config.MAX_DISTANCE) throw bad(WorldView.xyz(p) + " слишком далеко от хозяина, предел " + Config.MAX_DISTANCE + " блоков");
		if (!owner.level().isLoaded(p)) throw bad(WorldView.xyz(p) + " — место не загружено");
	}

	private static void addPart(Level level, BlockPos origin, JsonObject part, Map<BlockPos, BlockState> plan) throws Exception {
		String spec = str(part, "block");
		BlockState state = BlockStateParser.parseForBlock(level.registryAccess().lookupOrThrow(Registries.BLOCK), spec, false).blockState();
		if (FORBIDDEN_BLOCKS.contains(BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath())) throw bad("блок " + spec + " запрещён");
		BlockPos from = pos(part, "from"), to = part.has("to") && !part.get("to").isJsonNull() ? pos(part, "to") : from;
		for (var cell : Shapes.of(str(part, "shape", "box"), from, to, str(part, "axis", "")).entrySet()) {
			BlockPos p = origin.offset(cell.getKey());
			BlockState s = state;
			Direction facing = cell.getValue();
			if (facing != null && s.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) s = s.setValue(BlockStateProperties.HORIZONTAL_FACING, facing);
			plan.remove(p);
			plan.put(p, s);
			// Двери, кровати и высокие растения состоят из двух половин — вторую ставим сами.
			if (s.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) && s.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER)
				plan.put(p.above(), s.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER));
			if (s.hasProperty(BlockStateProperties.BED_PART) && s.getValue(BlockStateProperties.BED_PART) == BedPart.FOOT)
				plan.put(p.relative(s.getValue(BlockStateProperties.HORIZONTAL_FACING)), s.setValue(BlockStateProperties.BED_PART, BedPart.HEAD));
			if (plan.size() > Options.get().whole("max_build_blocks") * 2) throw bad("слишком много блоков, предел " + Options.get().whole("max_build_blocks"));
		}
	}
}
