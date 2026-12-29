package dev.iskorka.shared.ai;

import com.google.gson.JsonObject;
import dev.iskorka.Options;

/** Цены из настроек и счёт по полям usage. Всё в долларах; в настройках — за миллион токенов. */
public record Prices(double textIn, double textCached, double textOut, double audioIn, double audioCached, double audioOut, double transcribeMinute, Text fast, Text master) {
	/** Цены думающей модели. */
	public record Text(double in, double cached, double cacheWrite, double out) {
		/** usage из ответа Responses API: кэш и запись в кэш — части input_tokens, а не добавка к ним. */
		public double cost(JsonObject usage) {
			JsonObject d = part(usage, "input_tokens_details");
			long in = num(usage, "input_tokens"), hit = num(d, "cached_tokens"), wrote = num(d, "cache_write_tokens");
			return ((in - hit - wrote) * this.in + hit * cached + wrote * cacheWrite + num(usage, "output_tokens") * out) / 1e6;
		}

		/** Самое большое, что может стоить запрос. */
		public double most(long inputTokens, long outputTokens) {
			return (inputTokens * Math.max(in, cacheWrite) + outputTokens * out) / 1e6;
		}
	}

	public static Prices of(Options o) {
		return new Prices(p(o, "voice_text_in"), p(o, "voice_text_cached"), p(o, "voice_text_out"), p(o, "voice_audio_in"), p(o, "voice_audio_cached"), p(o, "voice_audio_out"), p(o, "transcribe_minute"),
			new Text(p(o, "fast_in"), p(o, "fast_cached"), p(o, "fast_cache_write"), p(o, "fast_out")), new Text(p(o, "master_in"), p(o, "master_cached"), p(o, "master_cache_write"), p(o, "master_out")));
	}

	private static double p(Options o, String name) {
		return Double.parseDouble(o.text("price_" + name));
	}

	/** usage из response.done Realtime API. Токены без вида (например, картинки) считаем по цене звука: так расход не занижен. */
	public double voice(JsonObject usage) {
		JsonObject in = part(usage, "input_token_details"), hit = part(in, "cached_tokens_details"), out = part(usage, "output_token_details");
		long cachedText = num(hit, "text_tokens"), cachedAudio = num(hit, "audio_tokens");
		// Кэш есть, а разбивки нет: считаем его самым дорогим.
		cachedAudio += Math.max(0, num(in, "cached_tokens") - cachedText - cachedAudio);
		long text = num(in, "text_tokens"), audio = Math.max(num(in, "audio_tokens"), num(usage, "input_tokens") - text);
		long outText = num(out, "text_tokens"), outAudio = Math.max(num(out, "audio_tokens"), num(usage, "output_tokens") - outText);
		return (Math.max(0, text - cachedText) * textIn + cachedText * textCached + Math.max(0, audio - cachedAudio) * audioIn + cachedAudio * audioCached + outText * textOut + outAudio * audioOut) / 1e6;
	}

	/** Распознавание: по времени, а у моделей с токенами — по отложенному. */
	public double transcription(JsonObject usage, double held) {
		return usage != null && usage.has("seconds") ? usage.get("seconds").getAsDouble() / 60 * transcribeMinute : held;
	}

	/** Верхняя оценка числа токенов: русский текст и числа с запасом. */
	public static long tokens(String text) {
		return (long) (text.length() / 1.5) + 16;
	}

	static JsonObject part(JsonObject o, String k) {
		return o != null && o.get(k) instanceof JsonObject x ? x : new JsonObject();
	}

	static long num(JsonObject o, String k) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsLong() : 0;
	}
}
