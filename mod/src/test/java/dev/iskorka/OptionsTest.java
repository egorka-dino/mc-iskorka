package dev.iskorka;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OptionsTest {
	@BeforeAll
	static void personal() {
		Options.use("/config-schema.json");
	}

	@Test
	void createsCommentedFileAndReadsItBack(@TempDir Path dir) throws Exception {
		Path file = dir.resolve("config/iskorka.yaml");
		Options o = Options.load(file);
		assertEquals(java.util.List.of(), o.warnings());
		assertTrue(Files.readString(file).contains("# Громкость голоса"));
		assertEquals(12_000, o.whole("max_build_blocks"));
		assertEquals("gpt-6.1-terra", o.text("model_fast"));
		String mine = "volume: 0.4 # потише\nenabled: false\ncodex_path: \"/opt/my tools/codex\"\n";
		Files.writeString(file, mine);
		o = Options.load(file);
		assertEquals(java.util.List.of(), o.warnings());
		assertEquals(0.4f, o.number("volume"));
		assertFalse(o.flag("enabled"));
		assertEquals("/opt/my tools/codex", o.text("codex_path"));
		assertEquals(15, o.whole("silence_seconds"));
		assertEquals(mine, Files.readString(file), "файл хозяина не переписываем");
	}

	@ParameterizedTest
	@ValueSource(strings = {"volume: громко", "volume: 9", "silence_seconds: 1.5", "silence_seconds: 1e999999", "max_build_blocks: 99999999", "enabled: да", "model_fast: \"a b; rm\"", "model_fast: \"незакрытая", "чепуха",
		"volume: [1, 2]", "allow_op: true", "  volume: 0.1", "limit_percent: -5"})
	void badValueGivesStandardAndWarning(String line) {
		Options o = Options.parse(line);
		assertEquals(1, o.warnings().size(), o.warnings().toString());
		assertEquals(1f, o.number("volume"));
		assertEquals(15, o.whole("silence_seconds"));
		assertEquals(12_000, o.whole("max_build_blocks"));
		assertTrue(o.flag("enabled"));
	}

	@Test
	void garbageDoesNotThrow(@TempDir Path dir) throws Exception {
		Path file = dir.resolve("iskorka.yaml");
		Files.write(file, new byte[] {(byte) 0xff, 0, 1, 2, ':', '\n', 'x'});
		assertFalse(Options.load(file).warnings().isEmpty());
		Files.delete(file);
		Files.createDirectory(file);
		assertFalse(Options.load(file).warnings().isEmpty());
		assertEquals(95, Options.get().whole("limit_percent"));
		Options.load(dir.resolve("new.yaml"));
	}
}
