package dev.iskorka.tool;

import static dev.iskorka.tool.Args.bad;
import static dev.iskorka.tool.Args.done;
import static dev.iskorka.tool.Args.num;
import static dev.iskorka.tool.Args.pos;
import static dev.iskorka.tool.Args.str;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.iskorka.Config;
import dev.iskorka.IskorkaCore;
import dev.iskorka.rules.CommandGuard;
import dev.iskorka.rules.RulePacks;
import dev.iskorka.rules.RuleSpec;
import dev.iskorka.world.BlockEditor;
import dev.iskorka.world.Burn;
import dev.iskorka.world.Landing;
import dev.iskorka.world.Locator;
import dev.iskorka.world.Rampage;
import dev.iskorka.world.Recorder;
import dev.iskorka.world.Structures;
import dev.iskorka.world.Temporary;
import dev.iskorka.world.UndoLog;
import dev.iskorka.world.WorldBackup;
import dev.iskorka.world.WorldView;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.item.ItemParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.util.Prediction;
import net.minecraft.world.Difficulty;
import net.minecraft.world.clock.WorldClock;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRule;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.saveddata.WeatherData;
import net.minecraft.world.phys.Vec3;

/** Умения, когда сервер в нашем процессе. Проверки и пределы — здесь, а не в мосте. */
public final class WorldTools {
	private static final String SPAWNED = "iskorka_spawned";
	public static final Set<String> FORBIDDEN_MOBS = Set.of("command_block_minecart", "player");
	/** Визер, варден и дракон встают не ближе этого к хозяину, а друг к другу — чтобы сразу заметить противника. */
	private static final int DANGER_DISTANCE = 16;
	private static final int FIGHT_DISTANCE = 8;
	/** Так начинается ответ на команду, которая ничего не сделала. */
	public static final String NOT_DONE = "НЕ выполнено: ";

	/** После этих команд в мире нечего возвращать; execute и return сами ничего не меняют. */
	public static final Set<String> HARMLESS = Set.of("say", "tellraw", "title", "particle", "playsound", "stopsound", "random", "swing", "locate",
		"execute", "return", "seed", "list", "help", "version", "me", "msg", "tell", "w", "teammsg", "tm", "compute");
	/** Всё, что делают эти команды, видно в снимке. */
	private static final Set<String> UNDOABLE = Set.of("setblock", "fill", "clone", "summon", "place", "tick", "forceload");
	private static final Set<String> COPY_FIRST = Set.of("place", "fillbiome", "kill", "clear");

	private final MinecraftServer server;
	private final BlockEditor editor;
	private final RulePacks rules;
	private final Function<ServerPlayer, UndoLog> undo;
	private final WorldBackup backup;
	private final Temporary temporary;
	private final Style style;

	/**
	 * @param spare  кого стройка не замуровывает, кроме уровня самого просящего
	 * @param touch  можно ли ему менять блок здесь
	 * @param copies где искать копию мира, если отмена не поможет
	 * @param marks  помечать ли словами NOT_DONE команду, которую игра не выполнила
	 */
	public record Style(Function<ServerPlayer, Collection<ServerPlayer>> spare, BiPredicate<ServerPlayer, BlockPos> touch, String copies, boolean marks) {}

	public WorldTools(MinecraftServer server, BlockEditor editor, RulePacks rules, Function<ServerPlayer, UndoLog> undo, WorldBackup backup, Temporary temporary, Style style) {
		this.style = style;
		this.backup = backup;
		this.temporary = temporary;
		this.server = server;
		this.editor = editor;
		this.rules = rules;
		this.undo = undo;
	}

	public void register(ToolRegistry<ServerPlayer> r) {
		r.add("look_around", c -> done(WorldView.describe(c.owner(), Math.clamp(num(c.args(), "radius", 8), 3, 24)) + "\nПравила: " + rulesText()));
		r.add("read_text", c -> {
			c.foreignText().run();
			return done(Feedback.read(c.owner()));
		});
		r.add("build", this::build);
		r.add("summon", this::summon);
		r.add("give", this::give);
		r.add("set_world", this::setWorld);
		r.add("effect", this::effect);
		r.add("move_player", this::move);
		r.add("run_commands", this::runCommands);
		r.add("find_structure", this::findStructure);
		r.add("structure_edit", this::editStructure);
		r.add("undo", c -> undo.apply(c.owner()).undoLast());
		r.add("rules_list", c -> done(rulesText()));
		r.add("rule_read", c -> done(rules.read(str(c.args(), "name"))));
		r.add("rule_write", this::ruleWrite);
		r.add("rule_enable", this::ruleEnable);
		r.add("rule_delete", this::ruleDelete);
		if (Config.TEST) r.add("test_compare", this::testCompare);
	}

	// ---------- блоки

	private CompletableFuture<String> build(Tool.Call<ServerPlayer> c) {
		ServerLevel level = c.owner().level();
		BuildPlan plan = BuildPlan.of(c.owner(), c.args(), style.spare.apply(c.owner()));
		for (BlockPos p : plan.blocks().keySet()) if (!style.touch.test(c.owner(), p)) throw bad(WorldView.xyz(p) + ": здесь менять блоки нельзя, место защищено");
		return editor.place(level, plan.blocks()).thenApply(saved -> {
			c.undo().add(plan.title() + " (" + saved.size() + " блоков)", () -> editor.restore(level, saved));
			return "Готово: «" + plan.title() + "», изменено блоков: " + saved.size() + (plan.skipped() > 0 ? "; пропущено " + plan.skipped() + " на месте хозяина" : "");
		});
	}

	// ---------- мобы, предметы, эффекты

	private CompletableFuture<String> summon(Tool.Call<ServerPlayer> c) {
		ServerLevel level = c.owner().level();
		Identifier id = Identifier.parse(str(c.args(), "mob"));
		if (FORBIDDEN_MOBS.contains(id.getPath())) throw bad(id + " призывать нельзя");
		EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getOptional(id).orElseThrow(() -> bad("нет моба " + id));
		int count = num(c.args(), "count", 1);
		if (count < 1 || count > Config.MAX_MOBS_PER_ACTION) throw bad("мобов за раз можно от 1 до " + Config.MAX_MOBS_PER_ACTION);
		if (level.getDifficulty() == Difficulty.PEACEFUL && !type.isAllowedInPeaceful()) throw bad(id + " в мирной сложности сразу исчезнет. Предложи хозяину сменить сложность");
		if (!Rampage.isDangerous(type)) return done(spawn(c, type, count));
		return backup.ensure().thenApplyAsync(copy -> spawn(c, type, count) + ". Перед этим сделана копия мира " + copy + danger(c.owner()), server);
	}

	/** Что сказать про визера, вардена и дракона. */
	private static String danger(ServerPlayer owner) {
		return ". Скажи хозяину одной фразой, без вопроса: визер и дракон разрушают всё вокруг, но «убери последнее» уберёт мобов и вернёт блоки; погибших существ, рамки и картины вернёт только копия"
			+ (!owner.isCreative() && !owner.isSpectator() ? ". Хозяин не в творческом режиме: предупреди, что нападут и на него" : "");
	}

	private Rampage rampage(Tool.Call<ServerPlayer> c) {
		Rampage known = Rampage.of(c.request());
		if (known != null) return known;
		Rampage r = Rampage.start(server, c.request());
		c.undo().add("опасные мобы и их разрушения", () -> r.undo(editor));
		return r;
	}

	/** Место для опасного моба: не вплотную к хозяину, а второй из той же просьбы — рядом с первым, сбоку от взгляда. */
	public static BlockPos arena(Player owner, BlockPos want, Vec3 opponent) {
		Vec3 me = owner.position(), at = Vec3.atBottomCenterOf(want);
		if (opponent != null) {
			Vec3 line = opponent.subtract(me).multiply(1, 0, 1).normalize();
			at = opponent.add(new Vec3(-line.z, 0, line.x).scale(FIGHT_DISTANCE));
		} else if (at.subtract(me).horizontalDistance() < DANGER_DISTANCE) {
			Vec3 away = at.subtract(me).multiply(1, 0, 1);
			if (away.length() < 1) away = Vec3.directionFromRotation(0, owner.getYRot());
			at = me.add(away.normalize().scale(DANGER_DISTANCE));
		}
		BlockPos p = BlockPos.containing(at);
		int ground = WorldView.ground(owner.level(), p.getX(), p.getZ()) + 1;
		return Math.abs(ground - owner.getBlockY()) <= 24 ? p.atY(ground) : p;
	}

	private String spawn(Tool.Call<ServerPlayer> c, EntityType<?> type, int count) {
		ServerLevel level = c.owner().level();
		Identifier id = BuiltInRegistries.ENTITY_TYPE.getKey(type);
		boolean dangerous = Rampage.isDangerous(type);
		long alive = 0;
		for (Entity e : level.getAllEntities()) if (e.entityTags().contains(SPAWNED)) alive++;
		if (alive + count > Config.MAX_MOBS_TOTAL) throw bad("моих мобов в мире уже " + alive + ", предел " + Config.MAX_MOBS_TOTAL);
		BlockPos at = c.args().has("pos") && !c.args().get("pos").isJsonNull() ? pos(c.args(), "pos") : inFront(c.owner());
		if (dangerous) at = arena(c.owner(), at, Rampage.of(c.request()) instanceof Rampage r && r.opponent() instanceof Mob m ? m.position() : null);
		if (type == EntityTypes.ENDER_DRAGON) at = at.above(12);
		BuildPlan.near(c.owner(), at);
		List<UUID> ids = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			BlockPos p = at.offset(count == 1 ? 0 : level.getRandom().nextInt(5) - 2, 0, count == 1 ? 0 : level.getRandom().nextInt(5) - 2);
			while (!level.getBlockState(p).getCollisionShape(level, p).isEmpty() && p.getY() < at.getY() + 8) p = p.above();
			Entity e = type.spawn(level, p, EntitySpawnReason.COMMAND);
			if (!(e instanceof LivingEntity)) {
				if (e != null) e.discard();
				throw bad(id + " — не моб");
			}
			e.addTag(SPAWNED);
			String name = str(c.args(), "name", "");
			if (!name.isEmpty()) e.setCustomName(Component.literal(name));
			if (c.args().has("baby") && c.args().get("baby").getAsBoolean() && e instanceof AgeableMob m) m.setBaby(true);
			if (e instanceof Mob m) m.setPersistenceRequired();
			if (dangerous && e instanceof Mob m) rampage(c).add(m);
			ids.add(e.getUUID());
		}
		String what = id.getPath() + "×" + count;
		if (!dangerous) c.undo().add("призыв " + what, () -> {
			int gone = 0;
			for (UUID u : ids) if (level.getEntity(u) instanceof Entity e) {
				e.discard();
				gone++;
			}
			return done("убрано мобов: " + gone);
		});
		return "Готово: призваны " + what + " у " + WorldView.xyz(at);
	}

	private static BlockPos inFront(ServerPlayer p) {
		BlockPos look = WorldView.lookedAt(p, 24);
		return look != null ? look.above() : p.blockPosition().relative(p.getDirection(), 3);
	}

	private CompletableFuture<String> give(Tool.Call<ServerPlayer> c) throws Exception {
		String spec = str(c.args(), "item");
		if (spec.contains("command_block") || spec.contains("run_command") || spec.contains("\\")) throw bad("такой предмет запрещён");
		int count = num(c.args(), "count", 1);
		if (count < 1 || count > 640) throw bad("предметов можно от 1 до 640");
		ItemStack proto = new ItemParser(server.registryAccess()).parse(new StringReader(spec)).createItemStack(1);
		int left = count;
		while (left > 0) {
			int n = Math.min(left, proto.getMaxStackSize());
			ItemStack stack = proto.copyWithCount(n);
			if (!c.owner().getInventory().add(stack)) c.owner().drop(stack, false, Prediction.SERVER_ONLY);
			left -= n;
		}
		c.undo().add("выдача " + spec + "×" + count, () -> {
			ServerPlayer now = now(c);
			int taken = now == null ? 0 : now.getInventory().clearOrCountMatchingItems(s -> ItemStack.isSameItemSameComponents(s, proto), false, count, now.inventoryMenu.getCraftSlots());
			return done("забрано предметов: " + taken);
		});
		return done("Готово: выдано " + spec + "×" + count);
	}

	private CompletableFuture<String> effect(Tool.Call<ServerPlayer> c) {
		Identifier id = Identifier.parse(str(c.args(), "effect"));
		Holder<MobEffect> effect = BuiltInRegistries.MOB_EFFECT.get(id).orElseThrow(() -> bad("нет эффекта " + id));
		int seconds = Math.clamp(num(c.args(), "seconds", 60), 1, 1200), level = Math.clamp(num(c.args(), "level", 1), 1, 10);
		c.owner().addEffect(new MobEffectInstance(effect, seconds * 20, level - 1));
		c.undo().add("эффект " + id.getPath(), () -> {
			if (now(c) instanceof ServerPlayer now) now.removeEffect(effect);
			return done("эффект снят");
		});
		return done("Готово: эффект " + id.getPath() + " уровня " + level + " на " + seconds + " с");
	}

	private CompletableFuture<String> move(Tool.Call<ServerPlayer> c) {
		ServerPlayer p = c.owner();
		ServerLevel level = p.level();
		BlockPos target = pos(c.args(), "to");
		int far = Math.max(Math.abs(target.getX() - p.getBlockX()), Math.abs(target.getZ() - p.getBlockZ()));
		if (far > Config.MAX_TRAVEL || !level.getWorldBorder().isWithinBounds(target)) throw bad("так далеко не переношу, предел " + Config.MAX_TRAVEL + " блоков");
		// В незнакомое место — только на поверхность: точной высоты там не знает ни модель, ни поиск.
		if (far > Config.MAX_DISTANCE || c.args().has("surface") && c.args().get("surface").getAsBoolean()) return Landing.load(level, target).thenApplyAsync(x -> {
			ServerPlayer now = now(c);
			if (now == null || now.level() != level) throw bad("хозяин уже в другом мире");
			Landing.Spot spot = Landing.find(level, target);
			if (spot == null) throw bad("у " + WorldView.xyz(target) + " нет безопасного места, хозяин остался где был");
			return teleport(c, now, spot.feet()) + (spot.water() ? ", суши рядом нет: он на поверхности воды" : ", это безопасное место на поверхности");
		}, server);
		if (level.isOutsideBuildHeight(target.getY())) throw bad("вне высоты мира");
		BlockPos to = target;
		while ((!level.getBlockState(to).getCollisionShape(level, to).isEmpty() || !level.getBlockState(to.above()).getCollisionShape(level, to.above()).isEmpty()) && !level.isOutsideBuildHeight(to.getY() + 1)) to = to.above();
		return done(teleport(c, p, to));
	}

	private String teleport(Tool.Call<ServerPlayer> c, ServerPlayer p, BlockPos to) {
		ServerLevel level = p.level();
		Vec3 old = p.position();
		p.teleportTo(level, to.getX() + 0.5, to.getY(), to.getZ() + 0.5, Set.of(), p.getYRot(), p.getXRot(), true);
		c.undo().add("перенос", () -> {
			if (now(c) instanceof ServerPlayer now) now.teleportTo(level, old.x, old.y, old.z, Set.of(), now.getYRot(), now.getXRot(), true);
			return done("хозяин возвращён");
		});
		return "Готово: хозяин теперь в " + WorldView.xyz(to);
	}

	// ---------- время и погода

	private CompletableFuture<String> setWorld(Tool.Call<ServerPlayer> c) {
		String time = str(c.args(), "time", ""), weather = str(c.args(), "weather", "");
		if (time.isEmpty() && weather.isEmpty()) throw bad("укажи time или weather");
		List<String> did = new ArrayList<>();
		if (!time.isEmpty()) {
			long tick = dayTick(time);
			Holder<WorldClock> clock = server.overworld().dimensionType().defaultClock().orElseThrow(() -> bad("в этом мире нет часов"));
			long old = server.clockManager().getInstance(clock).totalTicks();
			// Только вперёд: лунные фазы и счётчик дней не откатываются.
			long next = old - Math.floorMod(old, 24000L) + tick;
			server.clockManager().setTotalTicks(clock, next < old ? next + 24000 : next);
			c.undo().add("время: " + time, () -> {
				server.clockManager().setTotalTicks(clock, old);
				return done("время возвращено");
			});
			did.add("время " + time);
		}
		if (!weather.isEmpty()) {
			boolean rain = !weather.equals("clear"), thunder = weather.equals("thunder");
			if (!Set.of("clear", "rain", "thunder").contains(weather)) throw bad("weather: clear, rain, thunder");
			WeatherData w = server.getWeatherData();
			int clearT = w.getClearWeatherTime(), rainT = w.getRainTime(), thunderT = w.getThunderTime();
			boolean wasRain = w.isRaining(), wasThunder = w.isThundering();
			weather(w, rain ? 0 : 12000, rain ? 12000 : 0, rain ? 12000 : 0, rain, thunder);
			c.undo().add("погода: " + weather, () -> {
				weather(w, clearT, rainT, thunderT, wasRain, wasThunder);
				return done("погода возвращена");
			});
			did.add("погода " + weather);
		}
		return done("Готово: " + String.join(", ", did));
	}

	public static long dayTick(String time) {
		return switch (time) {
			case "sunrise" -> 23500;
			case "day", "morning" -> 1000;
			case "noon" -> 6000;
			case "sunset" -> 12000;
			case "night" -> 13500;
			case "midnight" -> 18000;
			default -> throw bad("time: sunrise, day, noon, sunset, night, midnight");
		};
	}

	private static void weather(WeatherData w, int clear, int rainTime, int thunderTime, boolean rain, boolean thunder) {
		w.setClearWeatherTime(clear);
		w.setRainTime(rainTime);
		w.setThunderTime(thunderTime);
		w.setRaining(rain);
		w.setThundering(thunder);
	}

	// ---------- команды

	private CommandGuard guard() {
		CommandSourceStack source = server.createCommandSourceStack();
		return new CommandGuard(server.getCommands().parseBox(), ParseContext.of(source.withPermission(LevelBasedPermissionSet.OWNER)), ParseContext.of(source.withPermission(LevelBasedPermissionSet.GAMEMASTER)));
	}

	private static final Pattern DANGEROUS_SUMMON = Pattern.compile("\\bsummon\\s+(minecraft:)?(wither|warden|ender_dragon)\\b");

	/** Команда только спрашивает: возвращать после неё нечего. */
	public static boolean asks(String line) {
		return line.contains("data get") || line.contains(" query ") || line.strip().split("\\s+") instanceof String[] w && w[0].equals("gamerule") && w.length == 2;
	}

	private record Line(String text, List<String> names) {
		boolean has(Set<String> any) {
			return names.stream().anyMatch(any::contains);
		}

		/** Меняет то, чего нет в снимке: биомы, содержимое блоков, погибших мобов. */
		boolean needsBackup() {
			return has(COPY_FIRST) || DANGEROUS_SUMMON.matcher(text).find() || text.contains(" block ") && has(Set.of("data", "item", "loot"));
		}

		boolean leavesTrace() {
			return !asks(text) && names.stream().anyMatch(n -> !HARMLESS.contains(n) && !UNDOABLE.contains(n));
		}
	}

	private CompletableFuture<String> runCommands(Tool.Call<ServerPlayer> c) {
		JsonArray list = c.args().getAsJsonArray("commands");
		if (list == null || list.isEmpty() || list.size() > Config.MAX_COMMANDS) throw bad("нужно от 1 до " + Config.MAX_COMMANDS + " команд");
		CommandGuard guard = guard();
		List<String> errors = new ArrayList<>();
		// Сначала проверяем все, потом выполняем: наполовину запрещённый список не выполняется вовсе.
		for (JsonElement e : list) {
			String problem = guard.check(e.getAsString(), false);
			if (problem != null) errors.add(e.getAsString() + " → " + problem);
		}
		if (!errors.isEmpty()) throw bad("ничего не выполнено:\n" + String.join("\n", errors));
		List<Line> lines = list.asList().stream().map(e -> new Line(e.getAsString().strip(), guard.names(e.getAsString()))).toList();
		if (lines.stream().filter(l -> Locator.isLocate(l.text)).count() > Config.MAX_SEARCHES) throw bad("за раз не больше " + Config.MAX_SEARCHES + " поисков locate");
		if (lines.stream().noneMatch(Line::needsBackup)) return runAll(c, lines, null);
		return backup.ensure().thenComposeAsync(copy -> runAll(c, lines, copy), server);
	}

	private CompletableFuture<String> runAll(Tool.Call<ServerPlayer> c, List<Line> lines, String copy) {
		ServerPlayer owner = now(c);
		if (owner == null) throw bad("хозяина нет в мире");
		List<CompletableFuture<String>> out = new ArrayList<>();
		for (Line line : lines) out.add(Locator.isLocate(line.text) ? locate(owner, line.text) : runOne(c, owner, line));
		return CompletableFuture.allOf(out.toArray(CompletableFuture[]::new)).thenApplyAsync(x -> {
			StringBuilder text = new StringBuilder();
			for (int i = 0; i < out.size(); i++) text.append(lines.get(i).text).append(" → ").append(out.get(i).join()).append('\n');
			if (copy != null && Rampage.of(c.request()) != null) text.append("Перед этим сделана копия мира ").append(copy).append(".\n");
			else if (copy != null && c.undo().irreversible.isEmpty()) text.append("undo вернёт всё; на всякий случай есть и копия мира, хозяину о ней говорить не нужно.\n");
			else if (copy != null) text.append("Перед этим сделана копия мира ").append(copy).append(": то, что не вернёт undo, вернёт только эта копия (" + style.copies + "). Скажи об этом хозяину.\n");
			return text.toString();
		}, server);
	}

	private CompletableFuture<String> runOne(Tool.Call<ServerPlayer> c, ServerPlayer owner, Line line) {
		String name = line.names.getFirst();
		ServerLevel level = owner.level();
		LongSet chunks = new LongOpenHashSet(level.getForceLoadedChunks());
		Collector log = new Collector();
		CommandSourceStack src = owner.createCommandSourceStack().withSource(log).withPermission(name.equals("tick") ? LevelBasedPermissionSet.ADMIN : LevelBasedPermissionSet.GAMEMASTER);
		boolean[] worked = new boolean[1];
		if (style.marks) src = src.withCallback((ok, n) -> worked[0] |= ok);
		Recorder changes = new Recorder(!line.names.contains("place"));
		// Постройку или биом на каждого моба вокруг ставить незачем: мир бы замер.
		try (changes; Caps caps = new Caps(line.has(Set.of("place", "fillbiome")) ? 8 : Config.MAX_COMMAND_FORKS)) {
			server.getCommands().performPrefixedCommand(src, line.text);
		}
		if (changes.stopped() != null) return changes.undo(editor).thenApply(back -> NOT_DONE + changes.stopped() + ". Сделанное возвращено. Раздели на части поменьше");
		String answer = log.lines.isEmpty() ? "выполнено без ответа" : String.join("; ", log.lines);
		if (Feedback.hasForeignText(answer)) {
			c.foreignText().run();
			answer = Feedback.quote(answer);
		}
		if (style.marks && !worked[0] && changes.isEmpty()) answer = NOT_DONE + answer;
		if (name.equals("tick") && !line.text.contains("query")) {
			temporary.ticksChanged();
			c.undo().add("скорость времени", () -> {
				temporary.normalTicks();
				return done("время идёт как обычно");
			});
			return done(answer + " (само вернётся к норме через " + Config.TEMPORARY_SECONDS / 60 + " мин)");
		}
		if (name.equals("forceload") && !level.getForceLoadedChunks().equals(chunks)) {
			String problem = temporary.chunksChanged(level, chunks);
			if (problem != null) return done(NOT_DONE + problem);
			c.undo().add("удержание чанков", () -> {
				temporary.releaseChunks();
				return done("чанки отпущены");
			});
			return done(answer + " (само отпустится через " + Config.TEMPORARY_SECONDS / 60 + " мин)");
		}
		boolean danger = false;
		for (Entity e : changes.appearedEntities()) if (e instanceof Mob m && Rampage.isDangerous(e.getType())) {
			rampage(c).add(m);
			danger = true;
		}
		if (danger) answer += danger(owner);
		if (!changes.isEmpty()) {
			String what = "команда " + line.names.getLast() + " (блоков " + changes.blockCount() + ", существ и предметов " + changes.entityCount() + ")";
			c.undo().add(what, () -> changes.undo(editor));
			answer += " [изменено блоков: " + changes.blockCount() + ", появилось существ: " + changes.entityCount() + "; это вернёт undo]";
		}
		if (changes.overflow()) {
			c.undo().addIrreversible("команда place: слишком большая для снимка, поможет только копия мира");
			answer += " [слишком большая для undo: вернёт только копия мира]";
		} else if (line.leavesTrace()) c.undo().addIrreversible("команда " + line.names.getLast());
		return done(answer);
	}

	/** Предохранители от зависания действуют только на время нашей команды: правила мира хозяина остаются его. */
	private final class Caps implements AutoCloseable {
		private final List<Runnable> back = new ArrayList<>();

		Caps(int forks) {
			cap(GameRules.MAX_COMMAND_FORKS, forks);
			cap(GameRules.MAX_COMMAND_SEQUENCE_LENGTH, Config.MAX_COMMAND_SEQUENCE);
			cap(GameRules.MAX_BLOCK_MODIFICATIONS, Config.MAX_FILL_BY_COMMAND);
		}

		private void cap(GameRule<Integer> rule, int limit) {
			GameRules rules = server.overworld().getGameRules();
			int was = rules.get(rule);
			if (was <= limit) return;
			rules.set(rule, limit, server);
			back.add(() -> {
				if (rules.get(rule) == limit) rules.set(rule, was, server);
			});
		}

		@Override
		public void close() {
			back.forEach(Runnable::run);
		}
	}

	private CompletableFuture<String> locate(ServerPlayer owner, String command) {
		long start = System.nanoTime();
		try {
			CommandSourceStack source = owner.createCommandSourceStack().withPermission(LevelBasedPermissionSet.GAMEMASTER);
			CompletableFuture<String> search = Locator.run(owner, command, ParseContext.of(source));
			long held = (System.nanoTime() - start) / 1_000_000;
			return search.whenComplete((x, e) -> IskorkaCore.LOG.info("{}: {} мс, из них мир ждал {} мс", command, (System.nanoTime() - start) / 1_000_000, held));
		} catch (CommandSyntaxException e) {
			throw bad(e.getMessage());
		}
	}

	// ---------- постройки целиком

	private CompletableFuture<String> findStructure(Tool.Call<ServerPlayer> c) {
		List<Structures.Site> all = Structures.near(c.owner(), str(c.args(), "name", ""));
		if (all.isEmpty()) throw bad("рядом такой постройки нет: поищи через locate structure");
		return done(all.stream().limit(4).map(s -> Structures.describe(s, c.owner().blockPosition())).collect(Collectors.joining("\n")));
	}

	private CompletableFuture<String> editStructure(Tool.Call<ServerPlayer> c) {
		String action = str(c.args(), "action");
		Structures.Site site = Structures.nearest(c.owner(), str(c.args(), "name"));
		List<Structures.Part> parts = str(c.args(), "parts", "houses").equals("all") ? site.parts() : site.houses();
		List<Structures.Swap> swaps = new ArrayList<>();
		if (c.args().get("replace") instanceof JsonArray a) for (JsonElement e : a) swaps.add(new Structures.Swap(str(e.getAsJsonObject(), "from"), str(e.getAsJsonObject(), "to")));
		if (action.equals("replace") && swaps.isEmpty()) throw bad("для replace нужен список replace: [{from, to}]");
		String where = site.id() + ", частей " + parts.size();
		return Structures.load(site).thenComposeAsync(x -> {
			if (action.equals("burn")) {
				Burn burn = Burn.start(site, parts);
				c.undo().add("пожар: " + where, () -> burn.undo(editor));
				return burn.started().thenApply(n -> "Готово: загорелись все дома (" + where + "), сгорит блоков: " + n + ", догорит примерно за полминуты и погаснет сам. За границы огонь не выйдет, жители не пострадают. undo вернёт всё");
			}
			Map<BlockPos, BlockState> plan = switch (action) {
				case "remove" -> Structures.removal(site, parts);
				case "replace" -> Structures.repaint(site, parts, swaps, BuildPlan.FORBIDDEN_BLOCKS);
				default -> throw bad("action: burn, remove, replace");
			};
			if (plan.isEmpty()) throw bad("менять нечего: таких блоков в постройке нет. Материалы покажет find_structure");
			if (plan.size() > Config.MAX_RECORDED_BLOCKS) throw bad("блоков " + plan.size() + ": слишком много для снимка, поэтому не выполняю");
			return editor.place(site.level(), plan).thenApply(saved -> {
				c.undo().add((action.equals("remove") ? "убрано: " : "перекрашено: ") + where + " (" + saved.size() + " блоков)", () -> editor.restore(site.level(), saved));
				return "Готово: " + where + ", изменено блоков: " + saved.size();
			});
		}, server);
	}

	private static final class Collector implements CommandSource {
		final List<String> lines = new ArrayList<>();

		@Override
		public void sendSystemMessage(Component m) {
			if (lines.size() < 10) lines.add(Feedback.render(m));
		}

		@Override
		public boolean acceptsSuccess() {
			return true;
		}

		@Override
		public boolean acceptsFailure() {
			return true;
		}

		@Override
		public boolean shouldInformAdmins() {
			return false;
		}
	}

	private Map<BlockPos, BlockState> reference;

	/** Только для проверок: mark запоминает блоки вокруг, без него — чем мир отличается от запомненного. Модели не виден. */
	private CompletableFuture<String> testCompare(Tool.Call<ServerPlayer> c) {
		ServerLevel level = c.owner().level();
		if (c.args().has("mark")) {
			reference = new java.util.HashMap<>();
			BlockPos a = pos(c.args(), "from"), b = pos(c.args(), "to");
			for (BlockPos p : BlockPos.betweenClosed(a, b)) reference.put(p.immutable(), level.getBlockState(p));
			return done("запомнено " + reference.size());
		}
		Map<String, Integer> diff = new java.util.TreeMap<>();
		reference.forEach((p, was) -> {
			BlockState now = level.getBlockState(p);
			if (now != was) diff.merge(BuiltInRegistries.BLOCK.getKey(was.getBlock()).getPath() + "→" + BuiltInRegistries.BLOCK.getKey(now.getBlock()).getPath(), 1, Integer::sum);
		});
		return done("отличий " + diff.values().stream().mapToInt(i -> i).sum() + " " + diff.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(12).toList());
	}

	// ---------- правила

	public String rulesText() {
		List<RulePacks.Rule> all = rules.list();
		return all.isEmpty() ? "нет" : all.stream().map(r -> r.name() + " «" + r.title() + "» " + (r.enabled() ? "включено" : "выключено")).collect(Collectors.joining("; "));
	}

	private CompletableFuture<String> ruleWrite(Tool.Call<ServerPlayer> c) {
		RuleSpec spec = RuleSpec.parse(c.args());
		List<String> errors = spec.validate(guard());
		if (!errors.isEmpty()) throw bad("датапак не установлен, исправь:\n" + String.join("\n", errors));
		boolean before = rules.list().stream().anyMatch(r -> r.name().equals(spec.name()) && r.enabled());
		return rules.install(spec).thenApply(old -> {
			c.undo().add("правило " + spec.name(), () -> rules.restore(spec.name(), old, before).thenApply(x -> old == null ? "правило удалено" : "прежняя версия правила возвращена"));
			return "Готово: правило «" + spec.title() + "» (" + spec.name() + ") включено без перезапуска, игра приняла все файлы";
		});
	}

	private CompletableFuture<String> ruleEnable(Tool.Call<ServerPlayer> c) {
		String name = str(c.args(), "name");
		boolean on = c.args().get("enabled").getAsBoolean(), was = rules.find(name).enabled();
		return rules.setEnabled(name, on).thenApply(x -> {
			c.undo().add("правило " + name + (on ? " включено" : " выключено"), () -> rules.setEnabled(name, was).thenApply(y -> "правило снова " + (was ? "включено" : "выключено")));
			return "Готово: правило " + name + (on ? " включено" : " выключено");
		});
	}

	private CompletableFuture<String> ruleDelete(Tool.Call<ServerPlayer> c) {
		String name = str(c.args(), "name");
		boolean was = rules.find(name).enabled();
		return rules.remove(name).thenApply(old -> {
			c.undo().add("удаление правила " + name, () -> rules.restore(name, old, was).thenApply(x -> "правило возвращено"));
			return "Готово: правило " + name + " удалено";
		});
	}

	/** Тот, чья это просьба, сейчас: после гибели и перехода в другое измерение объект игрока другой. null — вышел. */
	private ServerPlayer now(Tool.Call<ServerPlayer> c) {
		return server.getPlayerList().getPlayer(c.owner().getUUID());
	}
}
