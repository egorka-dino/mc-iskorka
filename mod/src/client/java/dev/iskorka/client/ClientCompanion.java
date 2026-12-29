package dev.iskorka.client;

import com.mojang.math.Transformation;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Brightness;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.allay.Allay;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

/** Сам Allay. Живёт только на клиенте хозяина: сервер и другие игроки о нём не знают, в сохранение мира он не попадает. */
final class ClientCompanion {
	/** Номера, которых сервер не выдаёт: иначе наш Allay подменил бы чужую сущность. */
	private static final int ALLAY_ID = -1_907_001, LABEL_ID = -1_907_002;
	private static final int SUBTITLE_TICKS = 140;

	/** Сквозь него можно бить, ставить и толкаться: серверу незачем получать удары по тому, чего у него нет. */
	static final class Spirit extends Allay {
		Spirit(ClientLevel level) {
			super(EntityTypes.ALLAY, level);
		}

		@Override
		public boolean isPickable() {
			return false;
		}

		@Override
		public boolean isPushable() {
			return false;
		}
	}

	private Spirit allay;
	private Display.TextDisplay label;
	private String subtitle = "";
	private int subtitleLeft;
	private Vec3 focus;
	private long ticks;

	Vec3 position() {
		return allay == null || allay.isRemoved() ? null : allay.position();
	}

	/** Во время стройки Искорка летит к месту работ, если оно недалеко. */
	void setFocus(BlockPos pos) {
		focus = pos == null ? null : Vec3.atCenterOf(pos).add(0, 2, 0);
	}

	void say(String text) {
		subtitle = text.length() > 160 ? "…" + text.substring(text.length() - 160) : text;
		subtitleLeft = SUBTITLE_TICKS;
	}

	void tick(LocalPlayer owner, String stateLine) {
		ticks++;
		if (!(owner.level() instanceof ClientLevel level) || !owner.isAlive()) return;
		if (allay == null || allay.isRemoved() || allay.level() != level) spawn(level, owner);
		Vec3 target = target(owner);
		Vec3 pos = allay.position();
		double far = pos.distanceTo(target);
		Vec3 next = far > 24 ? target : pos.add(target.subtract(pos).scale(far > 6 ? 0.25 : 0.12));
		allay.setDeltaMovement(Vec3.ZERO);
		allay.setPos(next);
		Vec3 look = owner.getEyePosition().subtract(next);
		float yaw = (float) (Mth.atan2(look.z, look.x) * 180 / Math.PI) - 90f;
		allay.setYRot(yaw);
		allay.setYBodyRot(yaw);
		allay.setYHeadRot(yaw);
		label.setPos(next.add(0, allay.getBbHeight() + 0.2, 0));
		if (subtitleLeft > 0) subtitleLeft--;
		if (ticks % 2 == 0) label.setText(Component.literal(subtitleLeft > 0 ? subtitle : stateLine));
	}

	private Vec3 target(LocalPlayer owner) {
		if (focus != null && focus.distanceTo(owner.position()) < 28) return focus.add(Math.cos(ticks * 0.08) * 2, 0, Math.sin(ticks * 0.08) * 2);
		double yaw = Math.toRadians(owner.getYRot() + 30);
		double bob = Math.sin(ticks * 0.1) * 0.12;
		Vec3 t = owner.position().add(-Math.sin(yaw) * 3.8, 1.2 + bob, Math.cos(yaw) * 3.8);
		// В стену не залетаем: прячемся над головой хозяина.
		return owner.level().getBlockState(BlockPos.containing(t)).isAir() ? t : owner.position().add(0, 2.3 + bob, 0);
	}

	private void spawn(ClientLevel level, LocalPlayer owner) {
		discard();
		allay = new Spirit(level);
		allay.setId(ALLAY_ID);
		allay.setNoAi(true);
		allay.setNoGravity(true);
		allay.setSilent(true);
		allay.snapTo(target(owner));
		level.addEntity(allay);
		label = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
		label.setId(LABEL_ID);
		label.setBillboardConstraints(Display.BillboardConstraints.CENTER);
		label.setBrightnessOverride(new Brightness(15, 15)); // читается и ночью
		label.setTransformation(new Transformation(new Vector3f(0, 0.15f, 0), null, new Vector3f(0.45f), null));
		label.snapTo(allay.position());
		level.addEntity(label);
	}

	void discard() {
		if (label != null) label.discard();
		if (allay != null) allay.discard();
		label = null;
		allay = null;
		focus = null;
		subtitleLeft = 0;
	}
}
