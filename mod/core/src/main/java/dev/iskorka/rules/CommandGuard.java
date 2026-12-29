package dev.iskorka.rules;

import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.RootCommandNode;
import dev.iskorka.Config;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;

/**
 * Проверка команд. Строку разбирает сам Minecraft, поэтому вложенные команды (execute ... run, return run)
 * видны по дереву разбора, а не угадываются по тексту.
 * Напрямую можно все игровые команды, кроме короткого списка; команда уровня администратора, которой в списке нет
 * (например, из новой версии игры), тоже запрещена. В правилах датапака, наоборот, короткий разрешённый список.
 */
public final class CommandGuard {
	/** Разрешено в функциях датапака: они работают каждый тик и без присмотра. */
	private static final Set<String> RULES = Set.of(
		"advancement", "attribute", "bossbar", "damage", "data", "effect", "enchant", "execute", "experience", "xp",
		"function", "gamerule", "give", "item", "kill", "loot", "particle", "playsound", "random", "return", "ride", "rotate",
		"say", "schedule", "scoreboard", "stopsound", "summon", "swing", "tag", "team", "teleport", "tp", "tellraw",
		"time", "title", "weather", "recipe", "gamemode", "setblock", "fill", "clone");
	/** Управление сервером и доступом: никогда. reload и datapack игра числит за уровнем 2, поэтому они названы явно. */
	private static final Set<String> FORBIDDEN = Set.of(
		"stop", "kick", "ban", "ban-ip", "banlist", "pardon", "pardon-ip", "op", "deop", "whitelist", "save-all", "save-on", "save-off",
		"publish", "unpublish", "transfer", "debug", "debugconfig", "perf", "jfr", "setidletimeout", "reload", "datapack", "test", "serverpack");
	/** Одна отдельная строка по просьбе — можно; на каждого моба или в тике — нет. */
	private static final Set<String> ALONE = Set.of("locate", "tick", "forceload");
	private static final Set<String> SAFE_GAMERULES = Set.of(
		"advance_time", "advance_weather", "keep_inventory", "mob_griefing", "fall_damage", "fire_damage", "drowning_damage",
		"freeze_damage", "spawn_mobs", "spawn_monsters", "spawn_phantoms", "mob_drops", "immediate_respawn", "natural_health_regeneration",
		"block_drops", "show_death_messages", "random_tick_speed");
	/** Предохранители от зависания: менять можно, но не выше этого. */
	private static final Map<String, Integer> CAPPED_GAMERULES = Map.of(
		"max_block_modifications", Config.MAX_FILL_BY_COMMAND, "max_command_forks", Config.MAX_COMMAND_FORKS, "max_command_sequence_length", Config.MAX_COMMAND_SEQUENCE);
	/** Обходные пути: текст, блок или предмет, который сам выполнит команду мимо проверки. */
	private static final Pattern SMUGGLE = Pattern.compile("run_command|command_block|structure_block|jigsaw|test_instance|test_block|show_dialog|open_file", Pattern.CASE_INSENSITIVE);
	/** Команда place jigsaw строит обычную постройку и к блоку-головоломке отношения не имеет. */
	private static final Pattern PLACE_JIGSAW = Pattern.compile("\\bplace jigsaw ");
	private static final Pattern TARGETED_KILL = Pattern.compile("@[en]\\[.*\\btype=(?!!)(?!(minecraft:)?(player|allay)\\b)(?!#).*]");

	private static final Pattern NOT_PLAYERS = Pattern.compile("@[en]\\[[^\"']*\\btype=!(minecraft:)?player\\b.*]");
	private static final Pattern KILL = Pattern.compile("(?:^|\\srun\\s+)kill\\b\\s*(@\\w(?:\\[.*?](?=\\s|$))?|\\S*)");

	private final ParseBox parser;
	private final ParseContext context;
	private final ParseContext gamemaster;

	/**
	 * @param context    права разбора: владелец, чтобы видеть и называть запрещённые команды, а не «ошибку разбора»
	 * @param gamemaster права, с которыми команды выполняются: всё, что им не видно, запрещено
	 */
	public CommandGuard(ParseBox parser, ParseContext context, ParseContext gamemaster) {
		this.parser = parser;
		this.context = context;
		this.gamemaster = gamemaster;
	}

	/** Имена всех команд строки по порядку: execute ... run fill → [execute, fill]. Строка уже проверена. */
	public List<String> names(String line) {
		List<String> names = new ArrayList<>();
		try {
			for (ContextChain<CommandSourceStack> c = parser.parse(line.strip(), context).unpack(); c != null; c = c.nextStage()) {
				CommandContext<CommandSourceStack> ctx = c.getTopContext();
				if (ctx.getRootNode() instanceof RootCommandNode && !ctx.getNodes().isEmpty()) names.add(ctx.getNodes().getFirst().getRange().get(ctx.getInput()));
			}
		} catch (CommandSyntaxException e) {
			throw new IllegalArgumentException(e.getMessage());
		}
		return names;
	}

	/** Параметр верхней команды: имя из дерева, где стоит в строке и что написано. */
	public record Arg(String name, StringRange range, String text) {}

	/** Параметры первой команды строки. Строка уже проверена. */
	public List<Arg> args(String line) {
		try {
			String cmd = line.strip();
			return parser.parse(cmd, context).unpack().getTopContext().getNodes().stream().map(n -> new Arg(n.getNode().getName(), n.getRange(), n.getRange().get(cmd))).toList();
		} catch (CommandSyntaxException e) {
			throw new IllegalArgumentException(e.getMessage());
		}
	}

	/** kill на чужом сервере защитить изнутри нельзя, поэтому отбор обязан сам исключать игроков. */
	public static boolean killSparesPlayers(String line) {
		int kills = 0;
		Matcher k = KILL.matcher(line);
		while (k.find()) {
			kills++;
			String target = k.group(1);
			if (!TARGETED_KILL.matcher(target).matches() && !NOT_PLAYERS.matcher(target).matches()) return false;
		}
		return kills > 0;
	}

	/** @return null, если строка разрешена, иначе причина отказа для модели. */
	public String check(String line, boolean insideRule) {
		String cmd = line.strip();
		if (cmd.startsWith("/")) return "команда пишется без '/'";
		if (cmd.startsWith("$")) return "макросы ($) запрещены: их нельзя проверить заранее, напиши команду явно";
		if (cmd.length() > 2000) return "слишком длинная команда";
		// Экранирование вида \u0072un_command иначе спрятало бы слово от проверки.
		if (cmd.contains("\\u") || cmd.contains("\\x") || cmd.contains("\\N") || cmd.contains("\\U")) return "экранирование символов через \\u, \\x, \\N запрещено";
		if (SMUGGLE.matcher(PLACE_JIGSAW.matcher(cmd).replaceAll("place ")).find()) return "запрещено: командные блоки и тексты, запускающие команды";
		// У одиночного мира и клиента таких команд в дереве может не быть вовсе: отказ всё равно должен назвать причину.
		String first = cmd.split("\\s+", 2)[0];
		if (FORBIDDEN.contains(first)) return forbidden(first);
		ContextChain<CommandSourceStack> chain;
		try {
			chain = parser.parse(cmd, context).unpack();
		} catch (CommandSyntaxException e) {
			return "ошибка разбора: " + e.getMessage();
		} catch (RuntimeException e) {
			return "ошибка разбора: " + e;
		}
		for (ContextChain<CommandSourceStack> c = chain; c != null; c = c.nextStage()) {
			String problem = checkStage(c.getTopContext(), insideRule, c == chain);
			if (problem != null) return problem;
		}
		return null;
	}

	private String checkStage(CommandContext<CommandSourceStack> ctx, boolean insideRule, boolean topLevel) {
		List<String> words = new ArrayList<>();
		for (ParsedCommandNode<CommandSourceStack> n : ctx.getNodes()) words.add(n.getRange().get(ctx.getInput()));
		if (words.isEmpty()) return null;
		if (ctx.getRootNode() instanceof RootCommandNode) {
			String problem = insideRule ? checkInRule(ctx, words) : checkDirect(ctx, words, topLevel);
			if (problem != null) return problem;
		}
		for (int i = 0; i + 1 < words.size(); i++) {
			// function X, schedule function X, execute if function X — только свои функции.
			if (words.get(i).equals("function") && ctx.getNodes().get(i).getNode() instanceof com.mojang.brigadier.tree.LiteralCommandNode) {
				String target = words.get(i + 1);
				if (!target.startsWith("iskorka:") && !target.startsWith("#iskorka:")) return "можно вызывать только функции iskorka:, а не " + target;
				if (words.contains("with") || (i + 2 < words.size() && words.get(i + 2).startsWith("{"))) return "вызов функции с аргументами (макрос) запрещён";
			}
		}
		return null;
	}

	private static String forbidden(String name) {
		return "именно команда '" + name + "' Искорке запрещена (она управляет сервером), обходить запрет нельзя; игровые команды работают";
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private String checkDirect(CommandContext<CommandSourceStack> ctx, List<String> words, boolean topLevel) {
		String name = words.getFirst();
		// Права узла проверяем так же, как разборщик: он передаёт сюда ParseContext вместо источника команды.
		if (FORBIDDEN.contains(name)) return forbidden(name);
		if (ALONE.contains(name) && !topLevel) return "'" + name + "' пиши отдельной командой, без execute и return";
		if (name.equals("tick")) return checkTick(ctx, words);
		if (!((CommandNode) ctx.getNodes().getFirst().getNode()).canUse(gamemaster)) return forbidden(name);
		if (name.equals("gamerule") && words.size() > 1) {
			String rule = words.get(1).replace("minecraft:", "").toLowerCase(Locale.ROOT);
			if (rule.equals("command_blocks_work")) return "командные блоки запрещены";
			Integer cap = CAPPED_GAMERULES.get(rule);
			if (cap != null && words.size() > 2 && Long.parseLong(words.get(2)) > cap) return "правило " + rule + " защищает мир от зависания, больше " + cap + " нельзя";
		}
		return null;
	}

	private static String checkTick(CommandContext<CommandSourceStack> ctx, List<String> words) {
		return switch (words.size() > 1 ? words.get(1) : "") {
			case "query", "freeze", "unfreeze" -> null;
			case "rate" -> {
				float rate = ctx.getArgument("rate", Float.class);
				yield rate >= 5 && rate <= 60 ? null : "tick rate можно от 5 до 60, обычная скорость 20";
			}
			case "step", "sprint" -> {
				if (words.contains("stop") || words.size() < 3) yield null;
				yield ctx.getArgument("time", Integer.class) <= 6000 ? null : "tick " + words.get(1) + " можно не дольше 6000 тиков";
			}
			default -> "такой tick не разрешён";
		};
	}

	private static String checkInRule(CommandContext<CommandSourceStack> ctx, List<String> words) {
		String name = words.getFirst();
		if (FORBIDDEN.contains(name)) return forbidden(name);
		if (name.equals("locate")) return "'locate' внутри правила нельзя: поиск тяжёлый и повесит мир. Найди место заранее через run_commands и впиши координаты";
		if (!RULES.contains(name)) return "команда '" + name + "' внутри правила нельзя (напрямую через run_commands другие ограничения). В правилах можно: " + String.join(", ", RULES.stream().sorted().toList());
		return switch (name) {
			case "kill" -> words.size() < 2 || !TARGETED_KILL.matcher(words.get(1)).matches()
				? "kill в правиле разрешён только с явным мобом, например @e[type=minecraft:zombie,distance=..32]" : null;
			case "gamerule" -> words.size() < 2 || !SAFE_GAMERULES.contains(words.get(1).replace("minecraft:", "").toLowerCase(Locale.ROOT))
				? "это правило игры внутри датапака менять нельзя. Можно: " + String.join(", ", SAFE_GAMERULES.stream().sorted().toList()) : null;
			case "random" -> words.contains("reset") ? "random reset в правиле запрещён" : null;
			case "fill" -> checkVolume(arg(ctx, "from"), arg(ctx, "to"));
			case "clone" -> checkVolume(arg(ctx, "begin"), arg(ctx, "end"));
			default -> null;
		};
	}

	private static String arg(CommandContext<CommandSourceStack> ctx, String name) {
		for (ParsedCommandNode<CommandSourceStack> n : ctx.getNodes()) if (n.getNode().getName().equals(name)) return n.getRange().get(ctx.getInput());
		return "";
	}

	/** Объём известен заранее, только если по каждой оси оба угла заданы одинаково: числом или через '~'. */
	private static String checkVolume(String from, String to) {
		String[] a = from.split("\\s+"), b = to.split("\\s+");
		double volume = 1;
		for (int i = 0; i < 3; i++) {
			if (a.length != 3 || b.length != 3 || a[i].startsWith("^") || a[i].startsWith("~") != b[i].startsWith("~") || b[i].startsWith("^"))
				return "в правиле оба угла fill и clone задавай одинаково, числами или через '~': иначе не видно размер";
			volume *= Math.abs(number(a[i]) - number(b[i])) + 1;
		}
		return volume > Config.MAX_RULE_FILL ? "в правиле за раз не больше " + Config.MAX_RULE_FILL + " блоков, здесь " + (long) volume : null;
	}

	private static double number(String coordinate) {
		String n = coordinate.replace("~", "");
		return n.isEmpty() ? 0 : Double.parseDouble(n);
	}

	/** Проверка целой функции: возвращает список «строка N: причина». */
	public List<String> checkFunction(String path, String body) {
		List<String> errors = new ArrayList<>();
		String[] lines = body.split("\\R", -1);
		StringBuilder joined = new StringBuilder();
		int start = 0;
		for (int i = 0; i < lines.length; i++) {
			String line = lines[i].strip();
			if (joined.isEmpty()) start = i + 1;
			// Перенос строки обратной чертой ванильный: склеиваем так же, как игра.
			if (line.endsWith("\\")) {
				joined.append(line, 0, line.length() - 1);
				continue;
			}
			joined.append(line);
			String full = joined.toString();
			joined.setLength(0);
			if (full.isBlank() || full.startsWith("#")) continue;
			String problem = check(full, true);
			if (problem != null) errors.add(path + ", строка " + start + ": " + problem + " → " + full);
		}
		if (!joined.isEmpty()) errors.add(path + ": файл кончается на обратную черту");
		return errors;
	}
}
