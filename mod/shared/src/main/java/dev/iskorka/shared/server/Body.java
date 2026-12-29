package dev.iskorka.shared.server;

import com.mojang.math.Transformation;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Brightness;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.UpdateInterval;
import net.minecraft.world.entity.animal.allay.Allay;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

/**
 * Allay, которого видят все, и надпись над ним. В самом мире его нет: игрокам рассылаются только обычные пакеты о сущности. Поэтому
 * его не убить, не подманить и не сохранить вместе с миром, а клиенту без мода он виден как любой другой Allay. Только серверный поток.
 */
final class Body {
	private static final double SEEN_FROM = 64;

	/** Что сейчас делает Искорка: возле кого быть и что написать. Меняет Hub из своего потока. */
	record Pose(UUID near, String label, BlockPos work) {}

	/** Где она на самом деле; читает Hub, когда раздаёт звук. */
	record Place(ServerLevel level, Vec3 at, int id) {}

	private final class Shown implements ServerEntity.Synchronizer {
		final Entity entity;
		final ServerEntity sync;

		Shown(Entity entity) {
			this.entity = entity;
			sync = new ServerEntity(level, entity, UpdateInterval.periodic(2), false, this);
		}

		@Override
		public void sendToTrackingPlayers(Packet<? super ClientGamePacketListener> packet) {
			for (ServerPlayer p : viewers) p.connection.send(packet);
		}

		@Override
		public void sendToTrackingPlayersAndSelf(Packet<? super ClientGamePacketListener> packet) {
			sendToTrackingPlayers(packet);
		}

		@Override
		public void sendToTrackingPlayersFiltered(Packet<? super ClientGamePacketListener> packet, Predicate<ServerPlayer> who) {
			for (ServerPlayer p : viewers) if (who.test(p)) p.connection.send(packet);
		}
	}

	private final MinecraftServer server;
	private final Set<ServerPlayer> viewers = new HashSet<>();
	private ServerLevel level;
	private Shown allay, label;
	private String text = "";
	private long ticks;
	volatile Place place;

	Body(MinecraftServer server) {
		this.server = server;
	}

	void tick(Pose pose) {
		ticks++;
		ServerPlayer owner = pose.near == null ? null : server.getPlayerList().getPlayer(pose.near);
		if (owner == null) {
			hide();
			return;
		}
		if (!owner.isAlive()) return;
		if (level != owner.level()) {
			hide();
			level = owner.level();
			appear(owner);
		}
		Vec3 target = target(owner, pose.work), pos = allay.entity.position();
		double far = pos.distanceTo(target);
		Vec3 next = far > 24 ? target : pos.add(target.subtract(pos).scale(far > 6 ? 0.25 : 0.12));
		Vec3 look = owner.getEyePosition().subtract(next);
		float yaw = (float) (Mth.atan2(look.z, look.x) * 180 / Math.PI) - 90f;
		allay.entity.setPos(next);
		allay.entity.setYRot(yaw);
		allay.entity.setYHeadRot(yaw);
		label.entity.setPos(next.add(0, allay.entity.getBbHeight() + 0.2, 0));
		if (!pose.label.equals(text) && ticks % 2 == 0) ((Display.TextDisplay) label.entity).setText(Component.literal(text = pose.label));
		watch();
		allay.sync.sendChanges();
		label.sync.sendChanges();
		place = new Place(level, next, allay.entity.getId());
	}

	private Vec3 target(ServerPlayer owner, BlockPos work) {
		if (work != null && Vec3.atCenterOf(work).distanceTo(owner.position()) < 28) return Vec3.atCenterOf(work).add(Math.cos(ticks * 0.08) * 2, 2, Math.sin(ticks * 0.08) * 2);
		double yaw = Math.toRadians(owner.getYRot() + 30), bob = Math.sin(ticks * 0.1) * 0.12;
		Vec3 t = owner.position().add(-Math.sin(yaw) * 3.8, 1.2 + bob, Math.cos(yaw) * 3.8);
		// В стену не залетаем: прячемся над головой.
		return level.getBlockState(BlockPos.containing(t)).isAir() ? t : owner.position().add(0, 2.3 + bob, 0);
	}

	private void appear(ServerPlayer owner) {
		Allay a = new Allay(EntityTypes.ALLAY, level);
		a.setNoAi(true);
		a.setNoGravity(true);
		a.setSilent(true);
		a.snapTo(target(owner, null));
		Display.TextDisplay d = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
		d.setBillboardConstraints(Display.BillboardConstraints.CENTER);
		d.setBrightnessOverride(new Brightness(15, 15));
		d.setTransformation(new Transformation(new Vector3f(0, 0.15f, 0), null, new Vector3f(0.6f), null));
		d.setPosRotInterpolationDuration(3);
		d.setText(Component.literal(text));
		d.snapTo(a.position());
		allay = new Shown(a);
		label = new Shown(d);
	}

	/** Кто подошёл — начинает видеть, кто отошёл или вышел — перестаёт. */
	private void watch() {
		Vec3 at = allay.entity.position();
		viewers.removeIf(p -> {
			if (!p.isRemoved() && p.level() == level && p.position().distanceTo(at) < SEEN_FROM + 8) return false;
			if (!p.hasDisconnected()) {
				allay.sync.removePairing(p);
				label.sync.removePairing(p);
			}
			return true;
		});
		for (ServerPlayer p : level.players()) if (!viewers.contains(p) && p.position().distanceTo(at) < SEEN_FROM) {
			allay.sync.addPairing(p);
			label.sync.addPairing(p);
			viewers.add(p);
		}
	}

	void hide() {
		if (level == null) return;
		for (ServerPlayer p : viewers) if (!p.hasDisconnected()) {
			allay.sync.removePairing(p);
			label.sync.removePairing(p);
		}
		viewers.clear();
		level = null;
		place = null;
	}
}
