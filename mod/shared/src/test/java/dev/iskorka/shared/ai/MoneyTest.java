package dev.iskorka.shared.ai;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import com.google.gson.JsonObject;
import dev.iskorka.Options;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MoneyTest {
	private static final UUID A = new UUID(1, 1), B = new UUID(2, 2);
	@TempDir Path dir;
	private LocalDate day = LocalDate.of(2026, 12, 29);

	private Ledger ledger(double all, double one) {
		return new Ledger(dir.resolve("spend.json"), all, one, () -> day);
	}

	private static JsonObject json(String s) {
		return JsonParser.parseString(s).getAsJsonObject();
	}

	@Test
	void realPriceReplacesTheHeldOne() {
		Ledger l = ledger(1, 0.5);
		Ledger.Hold h = l.hold(A, 0.4);
		assertEquals(0.4, l.spent(), 1e-9);
		assertThrows(Ledger.Empty.class, () -> l.hold(A, 0.2));
		h.settle(0.01);
		h.settle(0.3);
		h.keep();
		assertEquals(0.01, l.spent(A), 1e-9);
	}

	@Test
	void playerLimitDoesNotTouchOthersAndServerLimitDoes() {
		Ledger l = ledger(1, 0.6);
		l.hold(A, 0.6).keep();
		assertTrue(assertThrows(Ledger.Empty.class, () -> l.check(A, 0.01)).mine);
		l.hold(B, 0.4).keep();
		assertFalse(assertThrows(Ledger.Empty.class, () -> l.check(new UUID(3, 3), 0.01)).mine);
	}

	@Test
	void countSurvivesRestartEvenInTheMiddleOfARequest() {
		ledger(1, 1).hold(A, 0.25);
		assertEquals(0.25, ledger(1, 1).spent(A), 1e-9);
	}

	@Test
	void newDayStartsFromZeroButClockSetBackDoesNot() {
		Ledger l = ledger(1, 1);
		Ledger.Hold old = l.hold(A, 0.5);
		day = day.minusDays(3);
		assertEquals(0.5, l.spent(), 1e-9);
		day = day.plusDays(4);
		assertEquals(0, l.spent(), 1e-9);
		old.settle(0.1);
		assertEquals(0, l.spent(), 1e-9);
	}

	@Test
	void brokenFileMeansNoSpending() throws Exception {
		for (String junk : new String[] {"", "{", "[]", "{\"day\":\"когда-то\",\"total\":0,\"players\":{}}", "{\"day\":\"2026-12-29\",\"total\":-5,\"players\":{}}"}) {
			Files.writeString(dir.resolve("spend.json"), junk);
			Ledger l = ledger(1, 1);
			assertNotNull(l.problem(), junk);
			assertThrows(Ledger.Empty.class, () -> l.hold(A, 0.001), junk);
		}
	}

	@Test
	void parallelRequestsNeverPassTheLimit() throws Exception {
		Ledger l = ledger(0.5, 0.5);
		AtomicInteger ok = new AtomicInteger();
		try (var pool = Executors.newFixedThreadPool(8)) {
			for (int i = 0; i < 100; i++) pool.submit(() -> {
				try {
					l.hold(A, 0.1).keep();
					ok.incrementAndGet();
				} catch (Ledger.Empty e) {
					// Предел.
				}
			});
		}
		assertEquals(5, ok.get());
		assertEquals(0.5, l.spent(), 1e-9);
	}

	private Prices prices() {
		Options.use("/config-schema-server.json");
		return Prices.of(Options.load(dir.resolve("none.yaml")));
	}

	@Test
	void voicePriceFollowsTheUsage() {
		// Пример полей из docs/guides/realtime-costs.
		double usd = prices().voice(json("""
			{"total_tokens":253,"input_tokens":132,"output_tokens":121,
			 "input_token_details":{"text_tokens":119,"audio_tokens":13,"image_tokens":0,"cached_tokens":64,"cached_tokens_details":{"text_tokens":64,"audio_tokens":0,"image_tokens":0}},
			 "output_token_details":{"text_tokens":30,"audio_tokens":91}}"""));
		assertEquals((55 * 0.6 + 64 * 0.06 + 13 * 10 + 30 * 2.4 + 91 * 20) / 1e6, usd, 1e-12);
	}

	@Test
	void unknownTokensAreNotFree() {
		assertEquals((100 * 10 + 50 * 20) / 1e6, prices().voice(json("{\"input_tokens\":100,\"output_tokens\":50}")), 1e-12);
	}

	@Test
	void textPriceCountsCache() {
		JsonObject u = json("{\"input_tokens\":1000,\"input_tokens_details\":{\"cached_tokens\":600,\"cache_write_tokens\":300},\"output_tokens\":200,\"output_tokens_details\":{\"reasoning_tokens\":150},\"total_tokens\":1200}");
		assertEquals((100 * 1 + 600 * 0.05 + 300 * 1.25 + 200 * 5) / 1e6, prices().fast().cost(u), 1e-12);
		assertEquals((100 * 2 + 600 * 0.1 + 300 * 2.5 + 200 * 10) / 1e6, prices().master().cost(u), 1e-12);
	}

	@Test
	void transcriptionIsPaidByTime() {
		assertEquals(0.0045, prices().transcription(json("{\"type\":\"duration\",\"seconds\":60}"), 1), 1e-12);
		assertEquals(1, prices().transcription(null, 1));
	}
}
