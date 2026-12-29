package dev.iskorka.shared.server;

import static org.junit.jupiter.api.Assertions.*;

import dev.iskorka.Options;
import dev.iskorka.shared.ai.Role;
import dev.iskorka.shared.net.Wire;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GuardsTest {
	@Test
	void promiseWithoutTheCallIsNoticedAndSmallTalkIsNot() {
		for (String s : new String[] {"", "Сейчас вспомню!", "Сейчас я запомню, что нужно проверить.", "Уже делаю.", "Секунду, я проверю, что получается.", "Хорошо, сейчас построю!", "Готово!", "Да, запомнила!", "Не помню.", "Ой, секундочку!"}) assertTrue(VoiceLine.promised(s), s);
		for (String s : new String[] {"Привет! Чем займёмся?", "Привет! Я Искорка, у меня всё искрится!", "Точно забыть всё?", "Не знаю.", "Пожалуйста!", "Я люблю летать над морем.", "Какая хорошая собака!",
			"Сейчас расскажу: жила-была грозовая тучка, она летала над морем и дружила с китами."}) assertFalse(VoiceLine.promised(s), s);
	}

	private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-00000000000a");
	@TempDir Path dir;

	@BeforeAll
	static void schema() {
		Options.use("/config-schema-server.json");
	}

	private Options options(String yaml) throws Exception {
		Files.writeString(dir.resolve("s.yaml"), yaml);
		return Options.load(dir.resolve("s.yaml"));
	}

	@Test
	void byDefaultEveryoneMayDoEverything() throws Exception {
		Roles r = Roles.of(options(""));
		assertEquals(Role.COMMANDS, r.of(ID, "Luna", false));
		assertEquals(Role.COMMANDS, r.of(ID, "Luna", true));
		assertFalse(Role.TALK.may("build") || Role.TALK.may("undo") || Role.TALK.may("run_commands") || Role.BUILD.may("run_commands") || Role.BUILD.may("rule_write") || Role.OFF.may("look_around"));
		assertTrue(Role.BUILD.may("build") && Role.BUILD.may("undo") && Role.COMMANDS.may("run_commands"));
	}

	@Test
	void unknownToolIsForbiddenBelowCommands() {
		assertFalse(Role.TALK.may("something_new") || Role.BUILD.may("something_new"));
	}

	@Test
	void writtenRoleStaysAndAMistakeNeverOpensEverything() throws Exception {
		assertEquals(Role.TALK, Roles.of(options("role_default: talk\n")).of(ID, "Luna", false));
		for (String line : new String[] {"tlak", "Commands!", "\"talk", "'build", "\"talk\" build"}) assertEquals(Role.TALK, Roles.of(options("role_default: " + line + "\n")).everyone(), line);
		assertEquals(Role.TALK, Roles.of(options("  role_default: off\n")).everyone());
		assertEquals(0, Double.parseDouble(options("daily_limit_usd: \"0.5\n").text("daily_limit_usd")));
		// Вместо файла папка: прочитать нельзя.
		Files.createDirectory(dir.resolve("d.yaml"));
		assertEquals(Role.TALK, Roles.of(Options.load(dir.resolve("d.yaml"))).everyone());
	}

	@Test
	void listsAddRightsByNameAndId() throws Exception {
		Roles r = Roles.of(options("role_default: talk\nbuilders: \"luna, Oblako\"\ncommanders: \"" + ID + "\"\n"));
		assertEquals(Role.BUILD, r.of(new UUID(5, 5), "LUNA", false));
		assertEquals(Role.COMMANDS, r.of(ID, "Someone", false));
		assertEquals(Role.TALK, r.of(new UUID(5, 5), "Luna2", false));
	}

	@Test
	void badValuesAreSafeAndKeyIsNotShown() throws Exception {
		Options o = options("role_default: everything\ndaily_limit_usd: много\nenabled: угу\nopenai_api_key: \"sk-секрет\"\nmax_dialogs: 1000000\n");
		assertEquals(Role.TALK, Roles.of(o).everyone());
		assertEquals(0, Double.parseDouble(o.text("daily_limit_usd")));
		assertFalse(o.flag("enabled"));
		assertTrue(o.whole("max_dialogs") <= 20);
		assertTrue(o.warnings().size() >= 5, o.warnings().toString());
		assertFalse(o.warnings().toString().contains("секрет"));
	}

	@Test
	void templateExplainsButKeepsKeyEmpty() throws Exception {
		Options o = Options.load(dir.resolve("new.yaml"));
		String text = Files.readString(dir.resolve("new.yaml"));
		assertTrue(o.warnings().isEmpty(), o.warnings().toString());
		assertEquals("", o.text("openai_api_key"));
		assertTrue(text.contains("openai_api_key") && text.contains("ISKORKA_OPENAI_API_KEY"));
		assertTrue(Options.load(dir.resolve("new.yaml")).warnings().isEmpty());
	}

	@Test
	void fileWithKeyIsClosedEvenIfWrittenByHand() throws Exception {
		org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
		options("openai_api_key: abc\n");
		assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("s.yaml"))));
	}

	@Test
	void gateLetsABurstAndThenARate() throws Exception {
		Gate g = new Gate(5, 20);
		int ok = 0;
		for (int i = 0; i < 100; i++) if (g.pass()) ok++;
		assertTrue(ok >= 5 && ok <= 7, "" + ok);
		Thread.sleep(120);
		assertTrue(g.pass() && g.pass());
	}

	@Test
	void junkIsNotAMessage() {
		assertNull(Wire.read(new byte[] {Wire.HELLO, 0}, in -> in.readInt()));
		assertNull(Wire.read(new byte[] {Wire.RELEASE}, in -> in.readBoolean()));
		Random r = new Random(2);
		for (int i = 0; i < 5000; i++) {
			byte[] b = new byte[r.nextInt(60)];
			r.nextBytes(b);
			Wire.read(b, in -> in.readUTF());
		}
		assertEquals("привет", Wire.read(Wire.write(Wire.STATE, o -> o.writeUTF("привет")), in -> in.readUTF()));
	}
}
