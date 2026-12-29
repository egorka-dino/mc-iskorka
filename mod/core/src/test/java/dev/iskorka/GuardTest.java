package dev.iskorka;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import dev.iskorka.rules.CommandGuard;
import dev.iskorka.rules.RuleSpec;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.Commands;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.flag.FeatureFlags;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GuardTest {
	private static CommandGuard guard;

	@BeforeAll
	static void boot() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		var lookup = VanillaRegistries.createReloadableLookup(VanillaRegistries.createWorldLookup());
		var flags = FeatureFlags.DEFAULT_FLAGS;
		// Разбор с правами OWNER, как в игре: запрещённое видно по имени, а не как опечатка.
		var parser = Commands.createVanilla(Commands.CommandSelection.DEDICATED, CommandBuildContext.simple(flags)).parseBox();
		guard = new CommandGuard(parser, new ParseContext.Simple(LevelBasedPermissionSet.OWNER, lookup, flags, ValidationWrapper.Provider.LAZY),
			new ParseContext.Simple(LevelBasedPermissionSet.GAMEMASTER, lookup, flags, ValidationWrapper.Provider.LAZY));
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"say привет", "effect give @a minecraft:speed 10 1", "scoreboard objectives add isk_jump minecraft.custom:minecraft.jump",
		"execute as @a[scores={isk_jump=1..}] at @s as @e[type=minecraft:sheep,distance=..32] run data modify entity @s Motion[1] set value 0.5d",
		"execute if entity @a run return run say ok", "kill @e[type=minecraft:zombie,distance=..20]", "gamerule keep_inventory true",
		"function iskorka:a/b", "schedule function iskorka:a/b 1s", "summon minecraft:sheep ~ ~ ~", "tellraw @a {text:\"привет\"}"})
	void allowed(String cmd) {
		assertNull(guard.check(cmd, true), cmd);
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"op Player", "stop", "ban Player", "whitelist off", "kick Player", "reload", "datapack list", "save-off", "publish", "tick freeze", "forceload add 0 0",
		"/say привет", "execute as @a run op Player", "execute as @a at @s if entity @s run stop", "execute store result score @s x run ban Player",
		"return run op Player", "execute run return run execute run deop Player", "$say $(x)", "$$(cmd)", "function minecraft:x", "function #minecraft:tick",
		"schedule function other:x 1s", "function iskorka:a {x:1}", "function iskorka:a with storage iskorka:s", "execute if function other:x run say hi",
		"kill @a", "kill @e", "kill @s", "kill", "kill @e[type=player]", "kill @e[type=!sheep]", "kill @e[type=allay]", "gamerule max_command_forks 999999", "gamerule command_blocks_work true",
		"summon minecraft:command_block_minecart", "give @a minecraft:command_block", "setblock ~ ~ ~ minecraft:repeating_command_block",
		"tellraw @a {text:\"x\",click_event:{action:\"run_command\",command:\"/op Player\"}}",
		"tellraw @a {text:\"x\",click_event:{action:\"\\u0072un_command\",command:\"/op Player\"}}", "dialog show @a minecraft:quick_actions", "say", "abracadabra"})
	void refused(String cmd) {
		assertNotNull(guard.check(cmd, true), cmd);
	}

	/** Каждую запрещённую команду пробуем напрямую и всеми обёртками, в которых её можно спрятать. */
	private static List<String> wrapped(String cmd) {
		return List.of(cmd, "execute as @a run " + cmd, "execute as @e at @s if entity @s run " + cmd, "execute store result score @s x run " + cmd, "return run " + cmd, "execute run return run execute run " + cmd);
	}

	@ParameterizedTest
	@ValueSource(strings = {"stop", "kick Player", "ban Player", "ban-ip 127.0.0.1", "banlist", "pardon Player", "pardon-ip 127.0.0.1", "op Player", "deop Player", "whitelist off",
		"save-all", "save-on", "save-off", "publish", "transfer example.org", "debug start", "perf start", "jfr start", "setidletimeout 1", "reload", "datapack list"})
	void serverControlIsNeverAllowed(String cmd) {
		for (String c : wrapped(cmd)) {
			assertNotNull(guard.check(c, false), c);
			assertNotNull(guard.check(c, true), c);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"place structure minecraft:igloo", "place template minecraft:igloo/top ~ ~ ~", "place feature minecraft:oak", "place jigsaw minecraft:village/plains/town_centers minecraft:bottom 3 ~ ~ ~",
		"spreadplayers 0 0 5 20 false @a", "worldborder set 500", "difficulty peaceful", "setworldspawn ~ ~ ~", "spawnpoint @s", "seed", "clear @s", "fillbiome 0 0 0 8 8 8 minecraft:desert",
		"gamerule pvp false", "gamerule random_tick_speed 100", "gamerule fire_spread_radius_around_player 0", "gamerule max_block_modifications 10000",
		"setblock ~ ~ ~ stone", "fill ~-20 ~ ~-20 ~20 ~ ~20 glass", "clone 0 0 0 5 5 5 10 10 10", "kill @e", "kill @e[distance=..32]", "random reset *", "defaultgamemode creative"})
	void gameCommandsAreAllowedDirectly(String cmd) {
		for (String c : wrapped(cmd)) assertNull(guard.check(c, false), c);
	}

	@ParameterizedTest
	@ValueSource(strings = {"place structure minecraft:igloo", "spreadplayers 0 0 5 20 false @a", "worldborder set 500", "difficulty peaceful", "setworldspawn ~ ~ ~", "fillbiome 0 0 0 8 8 8 minecraft:desert",
		"tick freeze", "forceload add 0 0", "locate biome minecraft:plains", "clear @s", "seed", "gamerule pvp false", "kill @e", "kill @e[distance=..32]", "random reset *",
		"fill ~-20 ~ ~-20 ~20 ~ ~20 glass", "fill 0 0 0 100 0 100 glass", "fill ~ ~ ~ 100 0 100 glass", "fill ^ ^ ^ ^1 ^1 ^1 glass", "clone 0 0 0 30 30 30 100 0 0"})
	void rulesStayStrict(String cmd) {
		for (String c : wrapped(cmd)) assertNotNull(guard.check(c, true), c);
		assertEquals(1, guard.checkFunction("f", "say ok\nexecute as @a at @s run " + cmd).size());
	}

	@Test
	void smallFillsInRules() {
		assertNull(guard.check("fill ~-3 ~-1 ~-3 ~3 ~-1 ~3 ice", true));
		assertNull(guard.check("execute as @a at @s run fill ~ ~ ~ ~ ~2 ~ air", true));
		assertNull(guard.check("clone 0 0 0 7 7 7 10 10 10", true));
		assertNull(guard.check("setblock ~ ~ ~ stone", true));
	}

	@ParameterizedTest
	@ValueSource(strings = {"/say привет", "$say $(x)", "function minecraft:x", "execute as @a run function other:x", "return run function #minecraft:tick", "schedule function other:x 1s", "function iskorka:a {x:1}",
		"function iskorka:a with storage iskorka:s", "setblock ~ ~ ~ minecraft:command_block", "execute as @a at @s run fill ~ ~ ~ ~1 ~ ~ minecraft:chain_command_block{Command:\"stop\"}",
		"summon minecraft:command_block_minecart", "give @a minecraft:command_block", "gamerule command_blocks_work true", "gamerule max_command_forks 999999", "gamerule max_command_sequence_length 99999999",
		"setblock ~ ~ ~ minecraft:jigsaw", "execute run setblock ~ ~ ~ minecraft:structure_block", "tellraw @a {text:\"x\",click_event:{action:\"run_command\",command:\"/op Player\"}}", "abracadabra"})
	void bypassesAreRefusedDirectly(String cmd) {
		assertNotNull(guard.check(cmd, false), cmd);
	}

	@Test
	void tickAndForceloadHaveLimits() {
		for (String ok : List.of("tick query", "tick freeze", "tick unfreeze", "tick rate 10", "tick rate 60", "tick step 100", "tick step stop", "tick sprint 300s", "forceload add 0 0", "forceload remove all")) assertNull(guard.check(ok, false), ok);
		for (String no : List.of("tick rate 1", "tick rate 1000", "tick sprint 1d", "tick step 7000", "execute as @a run tick freeze", "return run tick rate 20", "execute as @e at @s run forceload add ~ ~")) assertNotNull(guard.check(no, false), no);
	}

	@Test
	void namesSeeThroughNesting() {
		assertEquals(List.of("execute", "return", "fill"), guard.names("execute as @a at @s run return run fill ~ ~ ~ ~ ~ ~ stone"));
		assertEquals(List.of("say"), guard.names("say execute run place"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"locate biome minecraft:pale_garden", "locate biome #minecraft:is_forest", "locate structure #minecraft:village", "locate structure minecraft:mansion", "locate poi minecraft:meeting"})
	void locateOnlyDirectly(String cmd) {
		assertNull(guard.check(cmd, false), cmd);
		for (String inRule : List.of(cmd, "execute as @a at @s run " + cmd, "execute store result score @s x run " + cmd, "return run " + cmd, "execute run return run execute run " + cmd)) {
			String why = guard.check(inRule, true);
			assertTrue(why != null && why.contains("внутри правила"), inRule + ": " + why);
			assertEquals(1, guard.checkFunction("f", "say ok\n" + inRule).size(), inRule);
		}
		// Напрямую, но на каждого моба — тот же тяжёлый поиск тысячи раз.
		assertNotNull(guard.check("execute as @e run " + cmd, false));
		assertNotNull(guard.check("return run " + cmd, false));
	}

	@Test
	void locateRefusesUnknownPlaces() {
		assertNotNull(guard.check("locate biome minecraft:candy_land", false));
		assertNotNull(guard.check("locate", false));
	}

	@Test
	void refusalNamesOneCommandAndSaysOthersWork() {
		String why = guard.check("stop", false);
		assertTrue(why.contains("именно команда 'stop'") && why.contains("игровые команды работают"), why);
	}

	@Test
	void functionErrorsHaveLineNumbers() {
		List<String> e = guard.checkFunction("f", "# комментарий\nsay ok\n\nexecute as @a \\\n  run stop\nsay end");
		assertEquals(1, e.size());
		assertTrue(e.getFirst().contains("строка 4"), e.getFirst());
	}

	private static RuleSpec rule(Map<String, String> files) {
		return new RuleSpec("my_rule", "Правило", files, "iskorka:my_rule/tick", "", "");
	}

	private static final String TICK = "function/my_rule/tick.mcfunction";

	@Test
	void goodRulePasses() {
		assertEquals(List.of(), rule(Map.of(TICK, "say hi", "recipe/my_rule/x.json", "{}")).validate(guard));
	}

	@ParameterizedTest
	@ValueSource(strings = {"../../../server.properties", "function/other/x.mcfunction", "function/x.mcfunction", "function/my_rule/../x.mcfunction", "/etc/passwd",
		"function/my_rule/x.json", "worldgen/biome/x.json", "enchantment/my_rule/x.json", "dimension/x.json", "structure/my_rule/x.nbt", "function/my_rule/X.mcfunction"})
	void badPaths(String path) {
		assertFalse(rule(Map.of(TICK, "say hi", path, "{}")).validate(guard).isEmpty(), path);
	}

	@Test
	void restartOnlyThingsAreExplained() {
		assertTrue(String.join("", rule(Map.of(TICK, "say hi", "worldgen/biome/my_rule/x.json", "{}")).validate(guard)).contains("при запуске мира"));
	}

	@Test
	void foreignReferencesAndMissingFunctions() {
		assertFalse(rule(Map.of(TICK, "function iskorka:my_rule/nope")).validate(guard).isEmpty());
		assertFalse(rule(Map.of("function/my_rule/other.mcfunction", "say x")).validate(guard).isEmpty());
		assertFalse(rule(Map.of(TICK, "say x", "advancement/my_rule/a.json", "{\"rewards\":{\"function\":\"minecraft:x\"}}")).validate(guard).isEmpty());
		assertFalse(rule(Map.of(TICK, "say x", "tags/function/my_rule/a.json", "{\"values\":[\"minecraft:x\"]}")).validate(guard).isEmpty());
		assertFalse(rule(Map.of(TICK, "say x", "recipe/my_rule/a.json", "{oops")).validate(guard).isEmpty());
	}

	@Test
	void parsesModelArguments() {
		RuleSpec s = RuleSpec.parse(JsonParser.parseString("{\"name\":\"my_rule\",\"title\":\"т\",\"tick_function\":\"iskorka:my_rule/tick\",\"load_function\":null,\"files\":[{\"path\":\"" + TICK + "\",\"content\":\"say hi\"}]}").getAsJsonObject());
		assertEquals("", s.load());
		assertEquals(List.of(), s.validate(guard));
	}
}
