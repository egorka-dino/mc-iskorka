package dev.iskorka.shared.memory;

import dev.iskorka.world.WorldView;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;

/** Где игрок был и куда смотрел. Только из игры: моделью эти числа не придумываются. look — null, если в небо или далеко. */
public record Place(Spot at, Spot look, float yaw) {
	/** Точка мира. y бывает неизвестен: поиск деревни высоты не называет. */
	public record Spot(String dim, int x, Integer y, int z) {
		double far(Spot other) {
			return Math.hypot(x - other.x, z - other.z);
		}

		boolean near(Spot other, int blocks) {
			return other != null && dim.equals(other.dim) && far(other) <= blocks;
		}
	}

	/** Вызывать из серверного потока. */
	public static Place of(Player p) {
		String dim = p.level().dimension().identifier().toString();
		return new Place(spot(dim, p.blockPosition()), spot(dim, WorldView.lookedAt(p, 48)), p.getYRot());
	}

	private static Spot spot(String dim, BlockPos p) {
		return p == null ? null : new Spot(dim, p.getX(), p.getY(), p.getZ());
	}
}
