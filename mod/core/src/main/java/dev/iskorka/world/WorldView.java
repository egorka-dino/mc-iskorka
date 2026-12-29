package dev.iskorka.world;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/** Обстановка вокруг хозяина в виде короткого текста для модели. Одинакова для своего сервера и для клиента: только виды, координаты и числа, без чужих имён и надписей. */
public final class WorldView {
	private WorldView() {}

	public static BlockPos lookedAt(Player p, double range) {
		HitResult hit = p.pick(range, 1f, false);
		return hit instanceof BlockHitResult b && hit.getType() == HitResult.Type.BLOCK ? b.getBlockPos() : null;
	}

	/** Верхний блок земли: стволы, листва, трава и снег не считаются. */
	public static int ground(Level level, int x, int z) {
		int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1;
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos(x, y, z);
		while (y > level.getMinY()) {
			BlockState b = level.getBlockState(p.setY(y));
			if (!b.isAir() && !b.is(BlockTags.LOGS) && !b.is(BlockTags.LEAVES) && !b.canBeReplaced()) break;
			if (!b.getFluidState().isEmpty()) break;
			y--;
		}
		return y;
	}

	public static String describe(Player p, int radius) {
		return describe(p, radius, e -> true);
	}

	/** visible — каких существ можно упоминать. */
	public static String describe(Player p, int radius, Predicate<LivingEntity> visible) {
		Level level = p.level();
		StringBuilder s = new StringBuilder();
		BlockPos at = p.blockPosition();
		s.append("Хозяин: ").append(p.getName().getString()).append(", стоит в ").append(xyz(at)).append(", смотрит на ").append(facing(p));
		s.append(String.format(Locale.ROOT, " (yaw %.0f, pitch %.0f), режим %s, здоровье %.0f\n", p.getYRot(), p.getXRot(), p.gameMode() == null ? "?" : p.gameMode().getName(), p.getHealth()));
		BlockPos look = lookedAt(p, 48);
		s.append("Взгляд: ").append(look == null ? "в небо или далеко" : block(level.getBlockState(look)) + " в " + xyz(look)).append('\n');
		BlockPos center = look != null && look.closerThan(at, 48) ? look : at;
		s.append("Мир: ").append(level.dimension().identifier()).append(", биом ").append(level.getBiome(at).unwrapKey().map(k -> k.identifier().getPath()).orElse("?"));
		s.append(", ").append(level.isBrightOutside() ? "светло" : "темно").append(", тик времени ").append(level.getOverworldClockTime() % 24000);
		s.append(", погода ").append(level.isThundering() ? "гроза" : level.isRaining() ? "дождь" : "ясно").append('\n');
		s.append("В руке: ").append(item(p.getMainHandItem())).append(". Инвентарь: ").append(inventory(p)).append('\n');
		s.append("Мобы рядом: ").append(mobs(p, 32, visible)).append('\n');
		s.append("Высота земли (y верхнего блока) вокруг ").append(center.getX()).append(",").append(center.getZ()).append(", строки z, столбцы x:\n");
		int step = radius > 10 ? 2 : 1;
		s.append("z\\x");
		for (int x = -radius; x <= radius; x += step) s.append(' ').append(center.getX() + x);
		s.append('\n');
		Map<String, Integer> tops = new TreeMap<>();
		for (int z = -radius; z <= radius; z += step) {
			s.append(center.getZ() + z).append(':');
			for (int x = -radius; x <= radius; x += step) {
				int gx = center.getX() + x, gz = center.getZ() + z, y = ground(level, gx, gz);
				s.append(' ').append(y);
				tops.merge(block(level.getBlockState(new BlockPos(gx, y, gz))), 1, Integer::sum);
			}
			s.append('\n');
		}
		s.append("Верхние блоки: ").append(top(tops, 8));
		return s.toString();
	}

	private static String facing(Player p) {
		return switch (p.getDirection()) {
			case NORTH -> "север (-z)";
			case SOUTH -> "юг (+z)";
			case WEST -> "запад (-x)";
			case EAST -> "восток (+x)";
			default -> p.getDirection().getName();
		};
	}

	public static String xyz(BlockPos p) {
		return "[" + p.getX() + "," + p.getY() + "," + p.getZ() + "]";
	}

	private static String block(BlockState s) {
		return BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
	}

	private static String item(ItemStack s) {
		return s.isEmpty() ? "пусто" : BuiltInRegistries.ITEM.getKey(s.getItem()).getPath() + "×" + s.getCount();
	}

	private static String inventory(Player p) {
		Map<String, Integer> all = new LinkedHashMap<>();
		for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
			ItemStack s = p.getInventory().getItem(i);
			if (!s.isEmpty()) all.merge(BuiltInRegistries.ITEM.getKey(s.getItem()).getPath(), s.getCount(), Integer::sum);
		}
		return all.isEmpty() ? "пусто" : top(all, 20);
	}

	private static String mobs(Player p, double range, Predicate<LivingEntity> visible) {
		List<LivingEntity> near = p.level().getEntitiesOfClass(LivingEntity.class, p.getBoundingBox().inflate(range), e -> e != p && visible.test(e));
		if (near.isEmpty()) return "никого";
		Map<String, List<LivingEntity>> byType = near.stream().collect(Collectors.groupingBy(e -> BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath()));
		return byType.entrySet().stream().sorted(Comparator.comparing(e -> -e.getValue().size())).limit(12).map(e -> {
			Entity closest = e.getValue().stream().min(Comparator.comparingDouble(m -> m.distanceToSqr(p))).orElseThrow();
			return e.getKey() + "×" + e.getValue().size() + " (ближайший " + xyz(closest.blockPosition()) + ")";
		}).collect(Collectors.joining(", "));
	}

	private static String top(Map<String, Integer> m, int n) {
		return m.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(n).map(e -> e.getKey() + "×" + e.getValue()).collect(Collectors.joining(", "));
	}
}
