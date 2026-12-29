package dev.iskorka;

import java.nio.file.Path;

/** Настройки запуска и все пределы безопасности в одном месте. */
public final class Config {
	public static final boolean TEST = Boolean.getBoolean("iskorka.test");
	/** Запуск прототипа через start.command: мост уже поднят снаружи, а сервер отдельный и свой. В обычной игре null. */
	public static final Path PROTOTYPE_BRIDGE = System.getProperty("iskorka.bridge") == null ? null : Path.of(System.getProperty("iskorka.bridge"));
	public static final String PROTOTYPE_OWNER = System.getProperty("iskorka.owner", "Player");

	public static final int MAX_DISTANCE = 64;
	/** Поиск структур видит на десятки тысяч блоков, перенос должен доставать туда же. */
	public static final int MAX_TRAVEL = 150_000;
	public static final int MAX_SEARCHES = 3;
	/** Предел расстояния до границ найденной постройки и её объёма вместе с запасом. */
	public static final int MAX_STRUCTURE_DISTANCE = 128;
	public static final int MAX_STRUCTURE_VOLUME = 8_000_000;
	/** Снимок одной команды: больше — команда прерывается и возвращается. */
	public static final int MAX_RECORDED_BLOCKS = 150_000;
	public static final int MAX_COMMAND_SECONDS = 10;
	/** Сколько следить за растёкшейся водой и осыпавшимся песком после команды. */
	public static final int TRAIL_SECONDS = 120;
	public static final int MAX_RULE_FILL = 512;
	/** tick и forceload действуют столько и сами возвращаются к норме. */
	public static final int TEMPORARY_SECONDS = 180;
	public static final int MAX_FORCED_CHUNKS = 16;
	public static final int BACKUP_EVERY_SECONDS = 300;
	public static final int MAX_BACKUPS = 5;
	public static final int BLOCKS_PER_TICK = 200;
	public static final int MAX_MOBS_PER_ACTION = 12;
	public static final int MAX_MOBS_TOTAL = 60;
	public static final int MAX_COMMANDS = 20;
	public static final int MAX_FILL_BY_COMMAND = 32_768;
	public static final int MAX_COMMAND_SEQUENCE = 10_000;
	public static final int MAX_COMMAND_FORKS = 2_000;
	public static final int MAX_RULES = 12;
	public static final int MAX_RULE_FILES = 16;
	public static final int MAX_RULE_CHARS = 40_000;
	public static final int MAX_FUNCTION_LINES = 200;
	public static final int UNDO_DEPTH = 30;

	/**
	 * Темп команд на чужом сервере. Ванильный сервер выгоняет за спам обычного игрока, если тот шлёт заметно больше одной
	 * команды в секунду, а оператора не ограничивает.
	 */
	public static final int REMOTE_TICKS_PER_COMMAND = 21;
	public static final int REMOTE_BURST = 5;
	public static final int REMOTE_OP_COMMANDS_PER_TICK = 1;
	/** Дольше полутора минут одно дело тянуть незачем. */
	public static final int REMOTE_MAX_TICKS = 1800;
	public static final int REMOTE_ANSWER_SECONDS = 12;

	private Config() {}
}
