package dev.iskorka.world;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.datafixers.util.Either;
import com.mojang.datafixers.util.Pair;
import java.util.concurrent.CompletableFuture;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.Structure;

/**
 * Команда locate с теми же пределами, что в игре, но без рывка: редкий биом ищется до нескольких секунд,
 * поэтому его ищем в фоне (генератор мира и сам считает биомы в рабочих потоках). Структуры и точки
 * интереса читают чанки, их ищем в серверном потоке: по замерам это доли секунды.
 */
public final class Locator {
	private static final int BIOME_RADIUS = 6400;
	private static final int STRUCTURE_RADIUS = 100;
	private static final int POI_RADIUS = 256;
	private static final String[] COMPASS = {"юг", "юго-запад", "запад", "северо-запад", "север", "северо-восток", "восток", "юго-восток"};
	private static final String[] SIDES = {"прямо по взгляду хозяина", "впереди справа", "справа от хозяина", "сзади справа", "за спиной хозяина", "сзади слева", "слева от хозяина", "впереди слева"};

	private Locator() {}

	public static boolean isLocate(String command) {
		return command.strip().split("\\s+")[0].equals("locate");
	}

	/** Строку уже проверил CommandGuard. Вызывается в серверном потоке. */
	public static CompletableFuture<String> run(ServerPlayer owner, String command, ParseContext context) throws CommandSyntaxException {
		String[] words = command.strip().split("\\s+");
		String what = words[2];
		ServerLevel level = owner.level();
		BlockPos from = owner.blockPosition();
		float yaw = owner.getYRot();
		switch (words[1]) {
			case "biome" -> {
				var wanted = parse(Registries.BIOME, what, context);
				var source = level.getChunkSource().getGenerator().getBiomeSource();
				if (source.possibleBiomes().stream().noneMatch(wanted)) return done(never(what));
				var random = level.getChunkSource().randomState();
				return CompletableFuture.supplyAsync(() -> {
					Pair<BlockPos, Holder<Biome>> hit = source.findClosestBiome3d(from, BIOME_RADIUS, 32, 64, wanted, random, level);
					return hit == null ? missing(what, "в " + BIOME_RADIUS + " блоках вокруг") : found(hit.getSecond().getRegisteredName(), from, yaw, hit.getFirst(), true);
				}, Util.backgroundExecutor());
			}
			case "structure" -> {
				Either<Holder.Reference<Structure>, HolderSet.Named<Structure>> either = parse(Registries.STRUCTURE, what, context).unwrap();
				HolderSet<Structure> wanted = either.map(HolderSet::direct, named -> named);
				var state = level.getChunkSource().getGeneratorState();
				if (wanted.stream().allMatch(s -> state.getPlacementsForStructure(s).isEmpty())) return done(never(what));
				Pair<BlockPos, Holder<Structure>> hit = level.getChunkSource().getGenerator().findNearestMapStructure(level, wanted, from, STRUCTURE_RADIUS, false);
				return done(hit == null ? missing(what, "в пределах поиска") : found(hit.getSecond().getRegisteredName(), from, yaw, hit.getFirst(), false));
			}
			case "poi" -> {
				var wanted = parse(Registries.POINT_OF_INTEREST_TYPE, what, context);
				return done(level.getPoiManager().findClosestWithType(wanted, from, POI_RADIUS, PoiManager.Occupancy.ANY)
					.map(hit -> found(hit.getFirst().getRegisteredName(), from, yaw, hit.getSecond(), true))
					.orElseGet(() -> missing(what, "в " + POI_RADIUS + " блоках вокруг, среди уже открытых мест")));
			}
			default -> throw new IllegalArgumentException("locate ищет biome, structure или poi");
		}
	}

	private static <T> ResourceOrTagArgument.Result<T> parse(ResourceKey<? extends Registry<T>> registry, String what, ParseContext context) throws CommandSyntaxException {
		return ResourceOrTagArgument.resourceOrTag(registry).parse(new StringReader(what), context).cast(registry)
			.orElseThrow(() -> new IllegalArgumentException("не знаю, что такое " + what));
	}

	private static CompletableFuture<String> done(String text) {
		return CompletableFuture.completedFuture(text);
	}

	private static String never(String what) {
		return "не найдено: " + what + " в этом измерении не бывает";
	}

	private static String missing(String what, String where) {
		return "не найдено: " + what + " нет " + where;
	}

	public static String found(String name, BlockPos from, float yaw, BlockPos at, boolean exactY) {
		int dx = at.getX() - from.getX(), dz = at.getZ() - from.getZ();
		int distance = (int) Math.round(Math.hypot(dx, dz));
		String place = "найдено: " + name + ", координаты [" + at.getX() + "," + (exactY ? at.getY() : "?") + "," + at.getZ() + "], ";
		if (distance < 16) return place + "совсем рядом с хозяином, " + distance + " блоков";
		// Как yaw в игре: 0 — юг, 90 — запад.
		double to = Math.toDegrees(Math.atan2(-dx, dz));
		return place + distance + " блоков, направление " + COMPASS[eighth(to)] + " (" + SIDES[eighth(to - yaw)] + ")";
	}

	private static int eighth(double degrees) {
		return Math.floorMod(Math.round(Mth.wrapDegrees(degrees) / 45), 8);
	}
}
