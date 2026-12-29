package dev.iskorka.client;

import static dev.iskorka.tool.Args.bad;
import static dev.iskorka.tool.Args.done;
import static dev.iskorka.tool.Args.flag;
import static dev.iskorka.tool.Args.num;
import static dev.iskorka.tool.Args.pos;
import static dev.iskorka.tool.Args.str;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.StringReader;
import dev.iskorka.Config;
import dev.iskorka.WorldSession;
import dev.iskorka.rules.CommandGuard;
import dev.iskorka.tool.Boxes;
import dev.iskorka.tool.BuildPlan;
import dev.iskorka.tool.Feedback;
import dev.iskorka.tool.Tool;
import dev.iskorka.tool.ToolRegistry;
import dev.iskorka.tool.WorldTools;
import dev.iskorka.world.BlockEditor.Saved;
import dev.iskorka.world.BlockEditor;
import dev.iskorka.world.Locator;
import dev.iskorka.world.Rampage;
import dev.iskorka.world.UndoLog;
import dev.iskorka.world.WorldView;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.Commands;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.SuggestionBox;
import net.minecraft.commands.arguments.ValidationWrapper;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.commands.arguments.item.ItemParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.util.Util;
import net.minecraft.world.Container;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.attributes.DefaultAttributes;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.Vec3;

/**
 * Исполнитель для чужого сервера, где нашего мода нет: только команды от имени хозяина и только те, что сервер ему разрешил.
 * Команды проходят ту же проверку, что в своём мире. Без прав остаются осмотр и разговор. Только поток клиента.
 */
final class RemoteWorld {
	/** Общий чат сервера и то, что на чужом сервере не вернуть к норме самим. */
	private static final Set<String> FORBIDDEN = Set.of("say", "me", "msg", "tell", "w", "teammsg", "tm", "tellraw", "function", "schedule", "tick", "forceload");
	/** Последствия этих команд отмена не вернёт: сначала согласие хозяина. */
	private static final Set<String> LASTING = Set.of("kill", "clear", "fillbiome", "damage", "difficulty", "worldborder", "gamerule", "setworldspawn", "spawnpoint", "defaultgamemode");
	private static final Set<String> REGIONS = Set.of("setblock", "fill", "clone");
	private static final Set<String> CHANGES_BLOCKS = Set.of("setblock", "fill", "clone", "place");
	private static final Pattern SUMMONED = Pattern.compile("\\bsummon\\s+(\\S+)");
	private static final Pattern FOUND = Pattern.compile("\\[(-?\\d+), (~|-?\\d+), (-?\\d+)]");
	private static final int LOOK_FOR_CHESTS = 48;
	/** Полный набор реестров игры: клиенту сервер не присылает, например, список построек. Строится долго, поэтому в фоне. */
	private static CompletableFuture<HolderLookup.Provider> vanilla;

	private final Minecraft mc = Minecraft.getInstance();
	private final ClientPacketListener connection;
	private final CommandPipe pipe;
	private final UndoLog undo = new UndoLog();
	private final ToolRegistry<LocalPlayer> tools = new ToolRegistry<>(p -> undo);
	private final WorldSession<LocalPlayer> session;
	private SuggestionBox tree;
	private Set<String> commands = Set.of();
	private CommandGuard guard;
	private int summoned;
	private int requestNo;
	private int warnedAt = -9;
	private int agreedAt = -9;
	/** Просьба, в которой призваны опасные мобы, и место первого из них. */
	private String fight;
	private Vec3 fightAt;

	RemoteWorld(ClientPacketListener connection, Path bridgeFile) {
		this.connection = connection;
		pipe = new CommandPipe(connection);
		if (vanilla == null) vanilla = CompletableFuture.supplyAsync(() -> VanillaRegistries.createReloadableLookup(VanillaRegistries.createWorldLookup()), Util.backgroundExecutor());
		tools.add("look_around", c -> done(describe(c.owner(), Math.clamp(num(c.args(), "radius", 8), 3, 24))));
		tools.add("read_text", c -> {
			c.foreignText().run();
			return done(Feedback.read(c.owner()));
		});
		tools.add("build", this::build);
		tools.add("summon", this::summon);
		tools.add("give", this::give);
		tools.add("set_world", this::setWorld);
		tools.add("effect", this::effect);
		tools.add("move_player", this::move);
		tools.add("run_commands", this::runCommands);
		tools.add("confirm_loss", this::confirm);
		tools.add("undo", c -> undo.undoLast());
		readTree();
		session = new WorldSession<>(bridgeFile, tools, () -> mc.player, p -> {
			requestNo++;
			return describe(p, 6);
		}, mc, abilities(), undo);
	}

	void tick() {
		if (mc.player == null) return;
		if (readTree()) session.setAbilities(abilities());
		pipe.tick(mc.player);
	}

	void stop() {
		session.stop();
		pipe.stop();
		BlockWatch.forgetAll();
	}

	boolean systemMessage(Component message) {
		return pipe.systemMessage(message);
	}

	WorldSession<LocalPlayer> session() {
		return session;
	}

	// ---------- права

	/** Права видны по дереву команд, которое сервер прислал именно этому игроку. */
	private boolean readTree() {
		SuggestionBox now = connection.commandSuggestions();
		if (now == tree) return false;
		tree = now;
		JsonObject root = now.dumpReport().getAsJsonObject();
		commands = root.has("children") ? Set.copyOf(root.getAsJsonObject("children").keySet()) : Set.of();
		pipe.probe(commands);
		return true;
	}

	private boolean can(String... names) {
		for (String n : names) if (!commands.contains(n) && !commands.contains("minecraft:" + n)) return false;
		return true;
	}

	private WorldSession.Abilities abilities() {
		Set<String> able = new LinkedHashSet<>(List.of("look_around", "read_text"));
		if (can("fill", "setblock")) able.add("build");
		if (can("summon", "kill", "tag", "execute")) able.add("summon");
		if (can("give", "clear")) able.add("give");
		if (can("time") || can("weather")) able.add("set_world");
		if (can("effect")) able.add("effect");
		if (can("tp")) able.add("move_player");
		Set<String> game = new TreeSet<>();
		for (String n : commands) {
			String bare = n.replace("minecraft:", "");
			if (GAME_COMMANDS.contains(bare)) game.add(bare);
		}
		if (!game.isEmpty()) able.add("run_commands");
		if (able.size() == 2) return new WorldSession.Abilities("view", List.copyOf(able), List.of());
		able.addAll(List.of("confirm_loss", "undo"));
		return new WorldSession.Abilities("commands", List.copyOf(able), List.copyOf(game));
	}

	/** Команды, ради которых стоит давать модели run_commands. По ним же отличаем права от их отсутствия: list и help есть у всех. */
	private static final Set<String> GAME_COMMANDS = Set.of("setblock", "fill", "clone", "place", "fillbiome", "kill", "locate", "gamemode", "gamerule", "difficulty", "worldborder", "spreadplayers",
		"time", "weather", "give", "clear", "effect", "enchant", "experience", "attribute", "summon", "data", "item", "loot", "particle", "playsound", "stopsound", "title", "bossbar", "ride", "rotate",
		"tp", "teleport", "damage", "execute", "scoreboard", "tag", "team", "advancement", "recipe", "spawnpoint", "setworldspawn", "seed");

	/** Плагины подменяют команды под теми же именами; если сервер отдаёт и ванильную, берём её. */
	private String wire(String line) {
		String name = line.split("\\s+", 2)[0];
		return commands.contains("minecraft:" + name) ? "minecraft:" + line : line;
	}

	private CompletableFuture<CommandPipe.Answer> send(List<String> lines) {
		return pipe.send(lines.stream().map(this::wire).toList());
	}

	// ---------- осмотр

	private String describe(LocalPlayer p, int radius) {
		// Без прав Искорка не должна видеть больше хозяина: мобы за стеной — уже нечестная подсказка.
		boolean rights = !session.abilities().mode().equals("view");
		return WorldView.describe(p, radius, e -> !(e instanceof ClientCompanion.Spirit) && (rights || p.hasLineOfSight(e)));
	}

	// ---------- согласие и отмена

	/** Потери, которые отмена не вернёт, называем до действия. Согласие годится, только если хозяин ответил следующей же просьбой. */
	private void warn(Set<String> losses) {
		if (losses.isEmpty() || agreedAt == requestNo) return;
		warnedAt = requestNo;
		throw new IllegalStateException("НУЖНО СОГЛАСИЕ, пока ничего не сделано. Отмена потом не вернёт: " + String.join("; ", losses)
			+ ". Скажи это хозяину, спроси, делать ли, и закончи ответ. Согласится — вызови confirm_loss и повтори действие");
	}

	private CompletableFuture<String> confirm(Tool.Call<LocalPlayer> c) {
		if (warnedAt == requestNo) throw new IllegalStateException("хозяин ещё не ответил: сначала спроси его");
		if (warnedAt != requestNo - 1) throw new IllegalStateException("хозяина ещё не предупреждали: вызови само действие, оно скажет, что пропадёт");
		agreedAt = requestNo;
		return done("Готово: согласие записано на эту просьбу, теперь повтори действие");
	}

	/** Что пропадёт насовсем, если изменить эти блоки. */
	private Set<String> losses(Iterable<BlockPos> cells) {
		ClientLevel level = mc.level;
		int chests = 0, signs = 0, unseen = 0;
		for (BlockPos p : cells) {
			if (!level.isLoaded(p)) unseen++;
			else if (level.getBlockEntity(p) instanceof BlockEntity be) {
				if (be instanceof Container) chests++;
				if (be instanceof SignBlockEntity) signs++;
			}
		}
		Set<String> out = new LinkedHashSet<>();
		if (chests > 0) out.add("содержимое сундуков, печей и бочек (" + chests + " шт.)");
		if (signs > 0) out.add("надписи на табличках (" + signs + " шт.)");
		if (unseen > 0) out.add("незагруженное место, которого хозяин сейчас не видит (" + unseen + " блоков)");
		return out;
	}

	private CompletableFuture<String> restore(ClientLevel level, Map<BlockPos, Saved> saved) {
		if (mc.level != level) throw new UndoLog.NotNow("хозяин сейчас в другом мире, вернуть блоки можно только рядом с ними");
		if (saved.keySet().stream().anyMatch(p -> !level.isLoaded(p))) throw new UndoLog.NotNow("часть этого места отсюда не видно: подойди ближе и попроси ещё раз");
		Map<BlockPos, BlockState> todo = new LinkedHashMap<>();
		int[] kept = {0};
		saved.forEach((p, s) -> {
			BlockState now = level.getBlockState(p);
			if (BlockEditor.changedByOwner(s, now)) kept[0]++;
			else if (now != s.before()) todo.put(p, s.before());
		});
		BlockWatch.restoring(saved.keySet());
		return send(fills(Boxes.of(todo), true)).thenCompose(a -> {
			// Пока шли команды, вода могла растечься дальше: ещё один проход по тому, что накопилось в снимке.
			Map<BlockPos, BlockState> left = new LinkedHashMap<>();
			saved.forEach((p, s) -> {
				if (level.getBlockState(p) != s.before() && !BlockEditor.changedByOwner(s, level.getBlockState(p))) left.put(p, s.before());
			});
			return left.isEmpty() ? CompletableFuture.completedFuture(a) : send(fills(Boxes.of(left), true));
		}).whenComplete((a, e) -> BlockWatch.restoring(Set.of())).thenApply(a -> {
			long back = todo.entrySet().stream().filter(e -> level.getBlockState(e.getKey()) == e.getValue()).count();
			return "возвращено блоков: " + back + " из " + todo.size() + (kept[0] > 0 ? ", оставлено изменённых другими: " + kept[0] : "");
		});
	}

	private static List<String> fills(List<Boxes.Box<BlockState>> boxes, boolean strict) {
		String end = strict ? " strict" : "";
		return boxes.stream().map(b -> {
			String state = BlockStateParser.serialize(b.what());
			return b.from().equals(b.to()) ? "setblock " + at(b.from()) + " " + state + end : "fill " + at(b.from()) + " " + at(b.to()) + " " + state + end;
		}).toList();
	}

	private static String at(BlockPos p) {
		return p.getX() + " " + p.getY() + " " + p.getZ();
	}

	// ---------- постройка

	private CompletableFuture<String> build(Tool.Call<LocalPlayer> c) {
		ClientLevel level = mc.level;
		BuildPlan plan = BuildPlan.of(c.owner(), c.args(), List.of(c.owner()));
		Map<BlockPos, BlockState> solid = new LinkedHashMap<>(), hung = new LinkedHashMap<>();
		plan.blocks().forEach((p, s) -> {
			if (level.getBlockState(p) != s) (s.isAir() || s.isCollisionShapeFullBlock(level, p) ? solid : hung).put(p, s);
		});
		warn(losses(solid.keySet()));
		warn(losses(hung.keySet()));
		// Двери, факелы и лестницы держатся за стены, поэтому после них.
		List<String> lines = new ArrayList<>(fills(Boxes.of(solid), false));
		lines.addAll(fills(Boxes.of(hung), false));
		int ticks = CommandPipe.ticks(c.owner(), lines.size());
		if (ticks > Config.REMOTE_MAX_TICKS) throw bad("для этого нужно " + lines.size() + " команд, это слишком долго (" + ticks / 20 + " с): сделай проще, крупными одинаковыми частями");
		BlockWatch watch = new BlockWatch(level, plan.blocks()::containsKey);
		return send(lines).whenComplete((a, e) -> finish(c, watch, plan.title(), e)).thenApply(a -> {
			long missing = plan.blocks().entrySet().stream().filter(e -> level.getBlockState(e.getKey()).getBlock() != e.getValue().getBlock()).count();
			if (watch.size() == 0 && missing > 0) throw bad("сервер ничего не поставил" + answer(a));
			return "Готово: «" + plan.title() + "», изменено блоков: " + watch.size() + (missing > 0 ? "; сервер не поставил " + missing + answer(a) : "") + (plan.skipped() > 0 ? "; пропущено " + plan.skipped() + " на месте хозяина" : "");
		});
	}

	/** Отмену записываем и тогда, когда сервер не ответил: сделанное к этому времени не должно остаться неучтённым. */
	private void finish(Tool.Call<LocalPlayer> c, BlockWatch watch, String what, Throwable error) {
		if (error == null) watch.close();
		else watch.late();
		if (watch.size() > 0 || error != null) c.undo().add(what + (error == null ? " (блоков " + watch.size() + ")" : " (сервер не ответил)"), () -> restore(watch.level(), watch.changed()));
	}

	private static String answer(CommandPipe.Answer a) {
		String text = String.join("; ", a.lines());
		if (a.silent()) text += (text.isEmpty() ? "" : "; ") + "сервер ответил по-своему, хозяин видит это в чате";
		return text.isEmpty() ? "" : ": " + text;
	}

	/** Одна строка с понятным итогом. Отказ сервера — ошибка для модели. */
	private CompletableFuture<String> one(String line) {
		return send(List.of(line)).thenApply(a -> {
			if (a.failed()) throw bad("сервер отказал" + answer(a));
			return answer(a);
		});
	}

	// ---------- мобы, предметы, эффекты, время, перенос

	private static EntityType<?> living(String id) {
		EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getOptional(Identifier.parse(id)).orElseThrow(() -> bad("нет моба " + id));
		return DefaultAttributes.hasSupplier(type) ? type : null;
	}

	private CompletableFuture<String> summon(Tool.Call<LocalPlayer> c) {
		Identifier id = Identifier.parse(str(c.args(), "mob"));
		if (WorldTools.FORBIDDEN_MOBS.contains(id.getPath())) throw bad(id + " призывать нельзя");
		EntityType<?> type = living(id.toString());
		if (type == null) throw bad(id + " — не моб");
		int count = num(c.args(), "count", 1);
		if (count < 1 || count > Config.MAX_MOBS_PER_ACTION) throw bad("мобов за раз можно от 1 до " + Config.MAX_MOBS_PER_ACTION);
		if (summoned + count > Config.MAX_MOBS_TOTAL) throw bad("я призвала здесь уже " + summoned + " мобов, предел " + Config.MAX_MOBS_TOTAL);
		BlockPos look = WorldView.lookedAt(c.owner(), 24);
		BlockPos at = c.args().has("pos") && !c.args().get("pos").isJsonNull() ? pos(c.args(), "pos") : look != null ? look.above() : c.owner().blockPosition().relative(c.owner().getDirection(), 3);
		boolean dangerous = Rampage.isDangerous(type);
		if (mc.level.getDifficulty() == Difficulty.PEACEFUL && !type.isAllowedInPeaceful()) throw bad(id + " в мирной сложности сразу исчезнет");
		if (dangerous) {
			warn(Set.of("погибших от этих мобов существ, содержимое разрушенных сундуков, рамки и картины, разрушения вдали от хозяина. Копии чужого мира у меня нет"));
			at = WorldTools.arena(c.owner(), at, c.request().equals(fight) ? fightAt : null);
			fight = c.request();
			fightAt = Vec3.atBottomCenterOf(at);
			if (type == EntityTypes.ENDER_DRAGON) at = at.above(12);
		}
		BuildPlan.near(c.owner(), at);
		String tag = "iskorka_" + Long.toString(System.nanoTime(), 36);
		String name = str(c.args(), "name", "").replaceAll("[\"'\\\\{}\\[\\]\\p{Cntrl}]", "").strip();
		String data = "{PersistenceRequired:1b" + (name.isEmpty() ? "" : ",CustomName:\"" + name + "\"") + (flag(c.args(), "baby") ? ",Age:-24000,IsBaby:1b" : "") + "}";
		List<String> lines = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			BlockPos p = count == 1 ? at : at.offset(c.owner().getRandom().nextInt(5) - 2, 0, c.owner().getRandom().nextInt(5) - 2);
			while (!mc.level.getBlockState(p).getCollisionShape(mc.level, p).isEmpty() && p.getY() < at.getY() + 8) p = p.above();
			String spot = (p.getX() + 0.5) + " " + p.getY() + " " + (p.getZ() + 0.5);
			// Без данных в самой summon: с ними игра не готовит моба, и скелет выходит без лука, а варден сразу закапывается.
			lines.add("summon " + id + " " + spot);
			lines.add("execute positioned " + spot + " run tag @e[type=" + id + ",tag=!" + tag + ",distance=..4,sort=nearest,limit=1] add " + tag);
		}
		if (can("data")) lines.add("execute as @e[tag=" + tag + "] run data merge entity @s " + data);
		check(lines);
		String what = id.getPath() + "×" + count;
		BlockPos place = at;
		ClientLevel level = mc.level;
		BlockWatch damage = dangerous ? new BlockWatch(level, p -> p.closerThan(place, Config.MAX_DISTANCE), true) : null;
		return send(lines).whenComplete((a, e) -> {
			if (e == null && (a.failed() || a.lines().isEmpty() && a.silent())) {
				if (damage != null) damage.forget();
				throw bad("сервер не призвал мобов" + answer(a));
			}
			summoned += count;
			boolean[] counted = {false};
			c.undo().add("призыв " + what, () -> {
				if (!counted[0]) summoned -= count;
				counted[0] = true;
				List<String> back = new ArrayList<>();
				// Убрать, а не убить: без мяса и шерсти на земле.
				if (can("data")) back.add("execute as @e[tag=" + tag + "] run data merge entity @s {DeathLootTable:\"minecraft:empty\"}");
				back.add("kill @e[tag=" + tag + "]");
				if (damage == null) return send(back).thenApply(x -> "мобы убраны" + answer(x));
				return send(back).thenCompose(x -> restore(level, damage.changed())).thenApply(x -> {
					damage.forget();
					return "мобы убраны, " + x;
				});
			});
		}).thenApply(a -> "Готово: призваны " + what + " у " + WorldView.xyz(place));
	}

	private CompletableFuture<String> give(Tool.Call<LocalPlayer> c) throws Exception {
		String spec = str(c.args(), "item");
		if (spec.contains("command_block") || spec.contains("run_command") || spec.contains("\\")) throw bad("такой предмет запрещён");
		int count = num(c.args(), "count", 1);
		if (count < 1 || count > 640) throw bad("предметов можно от 1 до 640");
		new ItemParser(connection.registryAccess()).parse(new StringReader(spec)).createItemStack(1);
		String line = "give @s " + spec + " " + count;
		check(List.of(line));
		return one(line).thenApply(a -> {
			c.undo().add("выдача " + spec + "×" + count, () -> one("clear @s " + spec + " " + count).thenApply(x -> "предметы забраны" + x));
			return "Готово: выдано " + spec + "×" + count;
		});
	}

	private CompletableFuture<String> effect(Tool.Call<LocalPlayer> c) {
		Identifier id = Identifier.parse(str(c.args(), "effect"));
		if (!BuiltInRegistries.MOB_EFFECT.containsKey(id)) throw bad("нет эффекта " + id);
		int seconds = Math.clamp(num(c.args(), "seconds", 60), 1, 1200), level = Math.clamp(num(c.args(), "level", 1), 1, 10);
		return one("effect give @s " + id + " " + seconds + " " + (level - 1)).thenApply(a -> {
			c.undo().add("эффект " + id.getPath(), () -> one("effect clear @s " + id).thenApply(x -> "эффект снят"));
			return "Готово: эффект " + id.getPath() + " уровня " + level + " на " + seconds + " с";
		});
	}

	private CompletableFuture<String> setWorld(Tool.Call<LocalPlayer> c) {
		String time = str(c.args(), "time", ""), weather = str(c.args(), "weather", "");
		if (time.isEmpty() && weather.isEmpty()) throw bad("укажи time или weather");
		if (!time.isEmpty() && !can("time") || !weather.isEmpty() && !can("weather")) throw bad("на этом сервере у хозяина нет такой команды");
		CompletableFuture<?> chain = done("");
		List<String> did = new ArrayList<>();
		if (!time.isEmpty()) {
			long old = mc.level.getOverworldClockTime(), next = old - Math.floorMod(old, 24000L) + WorldTools.dayTick(time);
			chain = chain.thenCompose(x -> one("time set " + (next < old ? next + 24000 : next))).thenAccept(x -> {
				c.undo().add("время: " + time, () -> one("time set " + old).thenApply(y -> "время возвращено"));
				did.add("время " + time);
			});
		}
		if (!weather.isEmpty()) {
			if (!Set.of("clear", "rain", "thunder").contains(weather)) throw bad("weather: clear, rain, thunder");
			String was = mc.level.isThundering() ? "thunder" : mc.level.isRaining() ? "rain" : "clear";
			chain = chain.thenCompose(x -> one("weather " + weather)).thenAccept(x -> {
				c.undo().add("погода: " + weather, () -> one("weather " + was).thenApply(y -> "погода возвращена"));
				did.add("погода " + weather);
			});
		}
		return chain.thenApply(x -> "Готово: " + String.join(", ", did));
	}

	private CompletableFuture<String> move(Tool.Call<LocalPlayer> c) {
		LocalPlayer p = c.owner();
		BlockPos to = pos(c.args(), "to");
		int far = Math.max(Math.abs(to.getX() - p.getBlockX()), Math.abs(to.getZ() - p.getBlockZ()));
		if (far > Config.MAX_TRAVEL || !p.level().getWorldBorder().isWithinBounds(to)) throw bad("так далеко не переношу, предел " + Config.MAX_TRAVEL + " блоков");
		String back = String.format(Locale.ROOT, "tp @s %.2f %.2f %.2f %.1f %.1f", p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot());
		ClientLevel from = mc.level;
		String line;
		if (far > Config.MAX_DISTANCE || flag(c.args(), "surface")) {
			// Незагруженного места клиент не видит, безопасную точку на поверхности умеет найти сам сервер.
			if (!can("spreadplayers")) throw bad("далеко безопасно перенести нельзя: на этом сервере у хозяина нет команды spreadplayers");
			line = "spreadplayers " + to.getX() + " " + to.getZ() + " 0 16 " + (p.level().dimensionType().hasCeiling() ? "under 118 " : "") + "false @s";
		} else {
			while ((!from.getBlockState(to).getCollisionShape(from, to).isEmpty() || !from.getBlockState(to.above()).getCollisionShape(from, to.above()).isEmpty()) && !from.isOutsideBuildHeight(to.getY() + 1)) to = to.above();
			line = "tp @s " + (to.getX() + 0.5) + " " + to.getY() + " " + (to.getZ() + 0.5);
		}
		return one(line).thenApply(a -> {
			c.undo().add("перенос", () -> {
				if (mc.level.dimension() != from.dimension()) throw new UndoLog.NotNow("хозяин уже в другом измерении");
				return one(back).thenApply(x -> "хозяин возвращён");
			});
			return "Готово: хозяин теперь в " + WorldView.xyz(mc.player.blockPosition());
		});
	}

	// ---------- команды

	private CommandGuard guard() {
		if (guard != null) return guard;
		HolderLookup.Provider known = vanilla.join(), sent = connection.registryAccess();
		HolderGetter.Provider both = new HolderGetter.Provider() {
			@Override
			public <T> Optional<? extends HolderGetter<T>> lookup(ResourceKey<? extends Registry<? extends T>> key) {
				Optional<? extends HolderGetter<T>> a = sent.lookup(key);
				return a.isPresent() ? a : known.lookup(key);
			}
		};
		var flags = connection.enabledFeatures();
		var parser = Commands.createVanilla(Commands.CommandSelection.DEDICATED, CommandBuildContext.simple(flags)).parseBox();
		return guard = new CommandGuard(parser, new ParseContext.Simple(LevelBasedPermissionSet.OWNER, both, flags, ValidationWrapper.Provider.LAZY),
			new ParseContext.Simple(LevelBasedPermissionSet.GAMEMASTER, both, flags, ValidationWrapper.Provider.LAZY));
	}

	/** Наши собственные команды с параметрами модели проходят ту же проверку. */
	private void check(List<String> lines) {
		for (String l : lines) if (guard().check(l, false) instanceof String problem) throw bad(problem);
	}

	private String problem(String line) {
		String common = guard().check(line, false);
		if (common != null) return common;
		List<String> names = guard.names(line);
		for (String n : names) {
			if (FORBIDDEN.contains(n)) return "'" + n + "' на чужом сервере нельзя: в общий чат я не пишу, а функции, ход времени и удержание чанков там не мои";
			if (!can(n)) return "у хозяина на этом сервере нет команды '" + n + "'";
		}
		if (names.contains("kill") && !CommandGuard.killSparesPlayers(line)) return "kill здесь должен сам исключать игроков: добавь в отбор type=!player или вид моба";
		Matcher m = SUMMONED.matcher(line);
		if (names.contains("summon") && m.find() && living(m.group(1)) != null) return "мобов призывай инструментом summon, тогда их можно убрать отменой";
		return null;
	}

	/** Область, которую изменит команда, и та же команда с точными координатами: хозяин мог сдвинуться. */
	private record Region(String line, BoundingBox box) {}

	private Region region(String line, String name) {
		List<CommandGuard.Arg> args = guard.args(line);
		Map<String, BlockPos> at = new LinkedHashMap<>();
		StringBuilder exact = new StringBuilder(line);
		for (CommandGuard.Arg a : args.reversed()) {
			if (!Set.of("pos", "from", "to", "begin", "end", "destination").contains(a.name()) || a.text().split("\\s+").length != 3) continue;
			BlockPos p = absolute(a.text());
			at.put(a.name(), p);
			exact.replace(a.range().getStart(), a.range().getEnd(), at(p));
		}
		if (args.stream().anyMatch(a -> Set.of("sourceDimension", "targetDimension").contains(a.name()))) throw bad("clone между измерениями здесь нельзя: другое измерение не видно");
		BoundingBox box = switch (name) {
			case "setblock" -> BoundingBox.fromCorners(at.get("pos"), at.get("pos"));
			case "fill" -> BoundingBox.fromCorners(at.get("from"), at.get("to"));
			default -> {
				BoundingBox source = BoundingBox.fromCorners(at.get("begin"), at.get("end"));
				BlockPos d = at.get("destination");
				BoundingBox target = BoundingBox.fromCorners(d, d.offset(source.getXSpan() - 1, source.getYSpan() - 1, source.getZSpan() - 1));
				yield args.stream().anyMatch(a -> a.name().equals("move")) ? BoundingBox.encapsulating(source, target) : target;
			}
		};
		if ((long) box.getXSpan() * box.getYSpan() * box.getZSpan() > 4L * Config.MAX_FILL_BY_COMMAND) throw bad("слишком большая область: " + line + ". Раздели на части до " + Config.MAX_FILL_BY_COMMAND + " блоков");
		return new Region(exact.toString(), box);
	}

	private BlockPos absolute(String text) {
		String[] c = text.strip().split("\\s+");
		LocalPlayer p = mc.player;
		double[] me = {p.getX(), p.getY(), p.getZ()}, out = new double[3];
		for (int i = 0; i < 3; i++) {
			if (c[i].startsWith("^")) throw bad("координаты через '^' здесь нельзя: не видно, что изменится. Напиши числами или через '~'");
			String n = c[i].replace("~", "");
			out[i] = (c[i].startsWith("~") ? me[i] : 0) + (n.isEmpty() ? 0 : Double.parseDouble(n));
		}
		return BlockPos.containing(out[0], out[1], out[2]);
	}

	private static Iterable<BlockPos> cells(BoundingBox b) {
		return BlockPos.betweenClosed(b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ());
	}

	private record Line(String text, List<String> names, Region region) {}

	private CompletableFuture<String> runCommands(Tool.Call<LocalPlayer> c) {
		JsonArray list = c.args().getAsJsonArray("commands");
		if (list == null || list.isEmpty() || list.size() > Config.MAX_COMMANDS) throw bad("нужно от 1 до " + Config.MAX_COMMANDS + " команд");
		List<String> errors = new ArrayList<>();
		for (JsonElement e : list) if (problem(e.getAsString().strip()) instanceof String why) errors.add(e.getAsString() + " → " + why);
		if (!errors.isEmpty()) throw bad("ничего не выполнено:\n" + String.join("\n", errors));
		List<Line> lines = new ArrayList<>();
		Set<String> losses = new LinkedHashSet<>();
		for (JsonElement e : list) {
			String text = e.getAsString().strip();
			List<String> names = guard.names(text);
			Region region = names.size() == 1 && REGIONS.contains(names.getFirst()) ? region(text, names.getFirst()) : null;
			lines.add(new Line(region == null ? text : region.line, names, region));
			if (region != null) losses.addAll(losses(cells(region.box)));
			else if (names.stream().anyMatch(CHANGES_BLOCKS::contains)) {
				BlockPos me = mc.player.blockPosition();
				Set<String> near = losses(chestsAround(me));
				if (!near.isEmpty()) losses.add("если команда заденет соседние постройки: " + String.join(", ", near));
			}
			boolean reads = WorldTools.asks(text);
			if (!reads) for (String n : names) if (LASTING.contains(n)) losses.add("последствия команды " + n);
			if (!reads && names.stream().anyMatch(Set.of("data", "item", "loot")::contains)) losses.add("прежние данные и предметы после " + names.getLast());
		}
		if (lines.stream().filter(l -> Locator.isLocate(l.text)).count() > Config.MAX_SEARCHES) throw bad("за раз не больше " + Config.MAX_SEARCHES + " поисков locate");
		warn(losses);
		CompletableFuture<StringBuilder> chain = CompletableFuture.completedFuture(new StringBuilder());
		for (Line line : lines) chain = chain.thenCompose(out -> runOne(c, line).thenApply(a -> out.append(line.text).append(" → ").append(a).append('\n')));
		return chain.thenApply(StringBuilder::toString);
	}

	private Iterable<BlockPos> chestsAround(BlockPos me) {
		List<BlockPos> out = new ArrayList<>();
		int r = LOOK_FOR_CHESTS >> 4;
		for (int x = -r; x <= r; x++) for (int z = -r; z <= r; z++) {
			var chunk = mc.level.getChunkSource().getChunkNow((me.getX() >> 4) + x, (me.getZ() >> 4) + z);
			if (chunk != null) out.addAll(chunk.getBlockEntities().keySet());
		}
		return out;
	}

	private CompletableFuture<String> runOne(Tool.Call<LocalPlayer> c, Line line) {
		boolean blocks = line.names.stream().anyMatch(CHANGES_BLOCKS::contains);
		Predicate<BlockPos> where = line.region == null ? p -> true : line.region.box::isInside;
		BlockWatch watch = blocks ? new BlockWatch(mc.level, where) : null;
		BlockPos from = mc.player.blockPosition();
		float yaw = mc.player.getYRot();
		return send(List.of(line.text)).whenComplete((a, e) -> {
			if (watch != null) finish(c, watch, "команда " + line.names.getLast(), e);
		}).thenApply(a -> {
			String text = String.join("; ", a.lines());
			if (Feedback.hasForeignText(text)) {
				c.foreignText().run();
				text = Feedback.quote(text);
			}
			if (Locator.isLocate(line.text)) return found(line.text, text, from, yaw);
			if (text.isEmpty()) text = a.silent() ? "сервер ответил по-своему, хозяин видит это в чате" : "сервер ничего не ответил";
			if (a.failed()) text = "НЕ выполнено: " + text;
			if (watch != null && watch.size() > 0) {
				text += " [изменилось видимых блоков: " + watch.size() + ", их вернёт undo" + (line.names.contains("place") ? "; существ из постройки — нет" : "") + "]";
			}
			if (!a.failed() && !WorldTools.asks(line.text) && line.names.stream().anyMatch(n -> !WorldTools.HARMLESS.contains(n) && !CHANGES_BLOCKS.contains(n))) c.undo().addIrreversible("команда " + line.names.getLast());
			return text;
		});
	}

	private static String found(String command, String answer, BlockPos from, float yaw) {
		Matcher m = FOUND.matcher(answer);
		if (!m.find()) return "не найдено: " + answer;
		boolean exact = !m.group(2).equals("~");
		return Locator.found(command.strip().split("\\s+")[2], from, yaw, new BlockPos(Integer.parseInt(m.group(1)), exact ? Integer.parseInt(m.group(2)) : 0, Integer.parseInt(m.group(3))), exact);
	}
}
