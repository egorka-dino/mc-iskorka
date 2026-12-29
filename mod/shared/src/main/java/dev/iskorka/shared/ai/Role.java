package dev.iskorka.shared.ai;

import java.util.Set;

/** Что Искорке можно делать по просьбе игрока. Каждая следующая роль умеет всё, что предыдущая. */
public enum Role {
	OFF("ничего", Set.of()),
	TALK("только разговор", Set.of("look_around", "read_text", "find_structure", "rules_list", "remember", "recall", "forget")),
	BUILD("разговор и стройка", Set.of("look_around", "read_text", "find_structure", "rules_list", "remember", "recall", "forget", "build", "undo")),
	COMMANDS("разговор, стройка и команды", Set.of("look_around", "read_text", "find_structure", "rules_list", "remember", "recall", "forget", "build", "undo", "summon", "give", "set_world", "effect", "move_player", "run_commands",
		"structure_edit", "rule_read", "rule_write", "rule_enable", "rule_delete"));

	/** Мир не меняют: очередь дел их не касается. */
	public static final Set<String> LOOKING = Set.of("look_around", "read_text", "find_structure", "rules_list", "rule_read");

	public final String title;
	private final Set<String> tools;

	Role(String title, Set<String> tools) {
		this.title = title;
		this.tools = tools;
	}

	public boolean may(String tool) {
		return tools.contains(tool);
	}

	public static Role of(String name) {
		return valueOf(name.toUpperCase(java.util.Locale.ROOT));
	}
}
