package dev.iskorka.world;

import dev.iskorka.Config;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/** Деревни и другие постройки целиком: границы и части берутся из данных самого мира, а не угадываются по виду. */
public final class Structures {
	private static final int SEARCH_CHUNKS = 8;

	/** ground — высота верхнего ряда земли под частью. */
	public record Part(String name, BoundingBox box, int ground, boolean house) {}

	public record Site(ServerLevel level, String id, BoundingBox box, List<Part> parts) {
		public List<Part> houses() {
			List<Part> houses = parts.stream().filter(Part::house).toList();
			return houses.isEmpty() ? parts : houses;
		}

		public int distance(BlockPos p) {
			int dx = Math.max(0, Math.max(box.minX() - p.getX(), p.getX() - box.maxX())), dz = Math.max(0, Math.max(box.minZ() - p.getZ(), p.getZ() - box.maxZ()));
			return (int) Math.round(Math.hypot(dx, dz));
		}
	}

	/** Что менять: из какого блока в какой. '*' в начале или конце переносит остаток имени: oak_* → birch_*. */
	public record Swap(String from, String to) {
		/** @return имя нового блока или null, если правило не про этот блок. */
		public String apply(String block) {
			String f = bare(from), t = bare(to), rest;
			if (f.endsWith("*") && block.startsWith(f.substring(0, f.length() - 1))) rest = block.substring(f.length() - 1);
			else if (f.startsWith("*") && block.endsWith(f.substring(1))) rest = block.substring(0, block.length() - f.length() + 1);
			else if (f.equals(block)) rest = "";
			else return null;
			return t.replace("*", rest);
		}

		private static String bare(String s) {
			return s.strip().toLowerCase(Locale.ROOT).replace("minecraft:", "");
		}
	}

	private Structures() {}

	/** Постройки рядом, ближайшие первыми. name — часть имени: village, pillager_outpost; пусто — любые. */
	public static List<Site> near(ServerPlayer owner, String name) {
		ServerLevel level = owner.level();
		var registry = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
		String want = name.replace("minecraft:", "").replace("#", "").strip().toLowerCase(Locale.ROOT);
		Set<StructureStart> starts = new LinkedHashSet<>();
		ChunkPos.rangeClosed(owner.chunkPosition(), SEARCH_CHUNKS).forEach(c -> starts.addAll(level.structureManager().startsForStructure(c.x(), c.z(), s -> registry.getKey(s).getPath().contains(want))));
		return starts.stream().map(s -> site(level, registry.getKey(s.getStructure()).toString(), s))
			.sorted(Comparator.comparingInt(s -> s.distance(owner.blockPosition()))).toList();
	}

	public static Site nearest(ServerPlayer owner, String name) {
		List<Site> all = near(owner, name);
		if (all.isEmpty()) throw new IllegalArgumentException("рядом нет постройки «" + name + "»: найди её через locate structure и предложи хозяину перенестись туда");
		Site s = all.getFirst();
		int far = s.distance(owner.blockPosition());
		if (far > Config.MAX_STRUCTURE_DISTANCE) throw new IllegalArgumentException(s.id + " в " + far + " блоках от хозяина, предел " + Config.MAX_STRUCTURE_DISTANCE + ": предложи перенестись ближе");
		if ((long) s.box.getXSpan() * s.box.getYSpan() * s.box.getZSpan() > Config.MAX_STRUCTURE_VOLUME) throw new IllegalArgumentException(s.id + " слишком большая для одного действия");
		return s;
	}

	private static Site site(ServerLevel level, String id, StructureStart start) {
		List<Part> parts = new ArrayList<>();
		for (StructurePiece piece : start.getPieces()) {
			String raw = piece instanceof PoolElementStructurePiece p ? p.getElement().toString() : piece.getClass().getSimpleName();
			int ground = piece.getBoundingBox().minY() + (piece instanceof PoolElementStructurePiece p ? p.getGroundLevelDelta() - 1 : 0);
			parts.add(new Part(raw.replaceAll(".*/|[\\]\\[]", ""), piece.getBoundingBox(), ground, raw.contains("/houses/")));
		}
		return new Site(level, id, start.getBoundingBox(), parts);
	}

	/** Все чанки постройки должны быть на месте раньше, чем мы начнём читать блоки. */
	public static CompletableFuture<?> load(Site s) {
		BlockPos c = s.box.getCenter();
		int radius = Math.min(10, (Math.max(s.box.getXSpan(), s.box.getZSpan()) >> 5) + 1);
		return s.level.getChunkSource().addTicketAndLoadWithRadius(TicketType.PLAYER_SPAWN, new ChunkPos(c.getX() >> 4, c.getZ() >> 4), radius);
	}

	public static String describe(Site s, BlockPos from) {
		Map<String, Integer> kinds = new LinkedHashMap<>(), materials = new HashMap<>();
		boolean houses = s.parts.stream().anyMatch(Part::house);
		for (Part p : s.houses()) {
			kinds.merge(p.name, 1, Integer::sum);
			cells(List.of(p), pos -> {
				BlockState b = s.level.getBlockState(pos);
				if (!natural(b)) materials.merge(path(b), 1, Integer::sum);
			});
		}
		String made = materials.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(14).map(e -> e.getKey() + "×" + e.getValue()).collect(Collectors.joining(", "));
		String list = kinds.entrySet().stream().limit(20).map(e -> e.getKey() + (e.getValue() > 1 ? "×" + e.getValue() : "")).collect(Collectors.joining(", "));
		return s.id + ": границы " + WorldView.xyz(new BlockPos(s.box.minX(), s.box.minY(), s.box.minZ())) + "–" + WorldView.xyz(new BlockPos(s.box.maxX(), s.box.maxY(), s.box.maxZ()))
			+ ", до неё " + s.distance(from) + " блоков, " + (houses ? "домов и дворов " : "частей ") + s.houses().size() + " (" + list + "), материалы: " + made;
	}

	public static void cells(List<Part> parts, Consumer<BlockPos> each) {
		Set<BlockPos> seen = new java.util.HashSet<>();
		for (Part p : parts) BlockPos.betweenClosedStream(p.box).forEach(pos -> {
			BlockPos at = pos.immutable();
			if (seen.add(at)) each.accept(at);
		});
	}

	static String path(BlockState s) {
		return BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
	}

	/** Земля, камень, вода и растения — не постройка. */
	private static boolean natural(BlockState s) {
		return s.isAir() || !s.getFluidState().isEmpty() && s.canBeReplaced() || s.canBeReplaced() || s.is(BlockTags.DIRT) || s.is(BlockTags.GRASS_BLOCKS) || s.is(BlockTags.SAND) || s.is(BlockTags.SUBSTRATE_OVERWORLD)
			|| s.is(BlockTags.BASE_STONE_OVERWORLD) || s.is(BlockTags.LEAVES) || s.is(BlockTags.SNOW) || s.is(BlockTags.ICE) || s.is(BlockTags.FLOWERS);
	}

	/** Убрать: постройка исчезает, на месте пола остаётся земля, а не яма. */
	public static Map<BlockPos, BlockState> removal(Site s, List<Part> parts) {
		Map<BlockPos, BlockState> plan = new LinkedHashMap<>();
		for (Part p : parts) {
			BlockState soil = soil(s.level, p.box);
			cells(List.of(p), pos -> {
				BlockState now = s.level.getBlockState(pos);
				if (natural(now) && !(now.is(Blocks.WATER) && pos.getY() > p.ground)) return;
				plan.put(pos, pos.getY() > p.ground ? Blocks.AIR.defaultBlockState() : pos.getY() == p.ground ? soil : soil.is(BlockTags.SAND) ? soil : Blocks.DIRT.defaultBlockState());
			});
		}
		// Сверху вниз: пока дом разбирают, в воздухе ничего не висит.
		return plan.entrySet().stream().sorted(Comparator.comparingInt(e -> -e.getKey().getY())).collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (a, b) -> a, LinkedHashMap::new));
	}

	private static BlockState soil(ServerLevel level, BoundingBox b) {
		int[][] around = {{b.minX() - 2, b.minZ() - 2}, {b.maxX() + 2, b.minZ() - 2}, {b.minX() - 2, b.maxZ() + 2}, {b.maxX() + 2, b.maxZ() + 2}};
		for (int[] c : around) {
			BlockState s = level.getBlockState(new BlockPos(c[0], WorldView.ground(level, c[0], c[1]), c[1]));
			if (s.is(BlockTags.GRASS_BLOCKS) || s.is(BlockTags.SAND) || s.is(BlockTags.SNOW)) return s.is(BlockTags.SNOW) ? Blocks.SNOW_BLOCK.defaultBlockState() : s.getBlock().defaultBlockState();
		}
		return Blocks.GRASS_BLOCK.defaultBlockState();
	}

	/** Перекрасить: форма, поворот и половины блоков сохраняются. */
	public static Map<BlockPos, BlockState> repaint(Site s, List<Part> parts, List<Swap> swaps, Set<String> allowedNot) {
		Map<BlockPos, BlockState> plan = new LinkedHashMap<>();
		Map<String, Block> cache = new HashMap<>();
		cells(parts, pos -> {
			BlockState now = s.level.getBlockState(pos);
			if (now.isAir()) return;
			String name = path(now);
			Block to = cache.computeIfAbsent(name, n -> {
				for (Swap w : swaps) {
					String next = w.apply(n);
					if (next == null) continue;
					if (allowedNot.contains(next)) throw new IllegalArgumentException("блок " + next + " запрещён");
					Block b = Identifier.tryParse(next) == null ? null : BuiltInRegistries.BLOCK.getOptional(Identifier.parse(next)).orElse(null);
					// oak_* → birch_*: чего нет у нового материала, остаётся прежним. Точное имя обязано существовать.
					if (b != null) return b;
					if (!w.to.contains("*")) throw new IllegalArgumentException("нет блока " + next);
				}
				return now.getBlock();
			});
			if (to != now.getBlock()) plan.put(pos, to.withPropertiesOf(now));
		});
		return plan;
	}
}
