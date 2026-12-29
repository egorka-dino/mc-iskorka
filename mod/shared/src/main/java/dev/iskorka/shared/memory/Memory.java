package dev.iskorka.shared.memory;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.iskorka.IskorkaCore;
import dev.iskorka.shared.memory.Place.Spot;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Долгая память одного игрока в одном мире: его записи, выполненные просьбы и разговоры. Один файл, в строке одна запись, формат тот же,
 * что у личной Искорки. Файл всегда переписывается целиком через временный, поэтому обрыв оставляет прежний; строка, которую не
 * прочитать, откладывается рядом и остальным не мешает. Поиск идёт здесь же, без модели. Только поток памяти.
 */
final class Memory {
	private static final int FORMAT = 1;
	/** Больше номеров сами не раздадим: такой бывает только в испорченном файле. */
	private static final int LAST = 1_000_000_000;
	static final int MAX_TEXT = 300;
	/** Записи игрока сами не вытесняются: место кончилось — скажем. */
	static final int NOTES = 200;
	/** Постройки, прочие просьбы, разговоры: уходят самые старые. */
	private static final Map<String, Integer> KEEP = Map.of("thing", 500, "ask", 300, "talk", 300);
	/** Столько сделанного помнит одна просьба: команд в ней бывают сотни. */
	private static final int DEEDS = 20;
	static final int SHOW = 8;
	/** Постройка ближе этого к записи — о том же месте. */
	private static final int NEAR = 32;
	/** Больше такой файл не бывает: это уже не память, и читать его незачем. */
	private static final long LARGEST = 32L << 20;
	private static final Map<String, String> WORLDS = Map.of("minecraft:overworld", "обычный мир", "minecraft:the_nether", "Незер", "minecraft:the_end", "Край");
	private static final String[] COMPASS = {"юг", "юго-запад", "запад", "северо-запад", "север", "северо-восток", "восток", "юго-восток"};
	private static final String[] SIDES = {"прямо по взгляду игрока", "впереди справа", "справа от игрока", "сзади справа", "за спиной игрока", "сзади слева", "слева от игрока", "впереди слева"};
	private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

	/** Что сделала Искорка. thing — то, что осталось в мире и чего будут искать. */
	record Deed(String what, boolean thing, Spot at) {}

	static final class Rec {
		int id;
		long time;
		/** note — запись по просьбе игрока, ask — просьба, talk — разговор. */
		String kind, text, answer = "", request = "";
		boolean ok = true;
		final List<Deed> did = new ArrayList<>();
		/** all или part; null — не отменяли. */
		String undone;
		Spot at;
		private Set<String> all, own;

		/** own — только слова самого игрока и названия, без ответа Искорки. */
		private Set<String> words(boolean own) {
			if (own ? this.own != null : all != null) return own ? this.own : all;
			StringBuilder s = new StringBuilder(text);
			for (Deed d : did) s.append(' ').append(d.what);
			if (!own) s.append(' ').append(answer);
			Set<String> found = Words.stems(s.toString());
			if (own) this.own = found;
			else all = found;
			return found;
		}

		private void changed() {
			all = own = null;
		}

		String shelf() {
			return kind.equals("ask") && !"all".equals(undone) && did.stream().anyMatch(Deed::thing) ? "thing" : kind;
		}

		private boolean isNote() {
			return kind.equals("note");
		}
	}

	record Found(List<Rec> records, boolean exact, int more) {}

	/** groups — о чём речь: записи и постройки каждая сама по себе, упоминания в прочем одно целое; exact — точно ли это оно. */
	record Match(List<List<Rec>> groups, boolean exact) {}

	private record Signature(Object key, long time, long size) {}

	private final Quota quota;
	private final LongSupplier clock;
	/** null — на диск нельзя: помним только до перезапуска. */
	private Path file;
	private String title;
	private List<Rec> records = new ArrayList<>();
	private int next = 1;
	private Signature seen;
	/** Что сказать игроку, один раз. */
	private String warning = "";

	/** clock — секунды с 1970 года. */
	Memory(Path file, String title, Quota quota, LongSupplier clock) {
		this.file = file;
		this.title = title;
		this.quota = quota;
		this.clock = clock;
		if (file != null) guard(this::load);
	}

	List<Rec> records() {
		return records;
	}

	boolean onDisk() {
		return file != null;
	}

	void title(String title) {
		this.title = title;
	}

	String takeWarning() {
		String w = warning;
		warning = "";
		return w;
	}

	// ---------- файл

	private interface Act {
		void run() throws IOException;
	}

	/** Память не повод ронять сервер: если с диском беда, помним до перезапуска и говорим об этом. */
	private void guard(Act act) {
		try {
			act.run();
		} catch (IOException e) {
			onlyNow("Моя долгая память на диске сейчас недоступна, поэтому запоминаю только до перезапуска сервера.", e.toString());
		}
	}

	private void onlyNow(String forPlayer, String forOwner) {
		IskorkaCore.LOG.error("Память {} недоступна, до перезапуска новое на диск не пишется: {}", file.getFileName(), forOwner);
		warning = forPlayer;
		file = null;
	}

	private Path sibling(String end) {
		String name = file.getFileName().toString();
		return file.resolveSibling(name.substring(0, name.length() - ".jsonl".length()) + end);
	}

	private Signature signature() throws IOException {
		try {
			BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class);
			return new Signature(a.fileKey(), a.lastModifiedTime().toMillis(), a.size());
		} catch (NoSuchFileException e) {
			return null;
		}
	}

	private void load() throws IOException {
		seen = signature();
		records = new ArrayList<>();
		if (seen == null) {
			quota.set(file, 0);
			return;
		}
		if (seen.size > LARGEST) throw new IOException("файл слишком большой, " + (seen.size >> 20) + " МБ");
		byte[] data = Files.readAllBytes(file);
		quota.set(file, data.length);
		List<byte[]> broken = new ArrayList<>();
		Set<Integer> ids = new HashSet<>();
		int from = 0;
		for (int i = 0; i <= data.length; i++) {
			if (i < data.length && data[i] != '\n') continue;
			byte[] raw = java.util.Arrays.copyOfRange(data, from, i);
			from = i + 1;
			try {
				String line = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
				if (line.isBlank()) continue;
				JsonObject o = JsonParser.parseString(line).getAsJsonObject();
				if (o.has("iskorka_memory")) {
					if (o.get("iskorka_memory").getAsInt() > FORMAT) {
						records.clear();
						onlyNow("Моя память записана более новой Искоркой. Я её не трогаю и запоминаю только до перезапуска сервера.", "файл от более новой версии мода");
						return;
					}
					next = Math.max(next, number(o, "next"));
					if (title.isEmpty() && o.has("title")) title = o.get("title").getAsString();
					continue;
				}
				Rec r = read(o);
				if (!ids.add(r.id)) throw new IllegalArgumentException("повтор номера");
				records.add(r);
				next = Math.max(next, r.id + 1);
			} catch (CharacterCodingException | RuntimeException | StackOverflowError e) {
				broken.add(raw);
			}
		}
		if (broken.isEmpty()) return;
		// Сначала испорченное ложится рядом и только потом файл переписывается без него: ничего не пропадает молча.
		Path aside = sibling(".broken");
		try (FileChannel out = FileChannel.open(aside, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
			own(aside, false);
			for (byte[] raw : broken) {
				write(out, raw);
				write(out, new byte[] {'\n'});
			}
			out.force(true);
			quota.set(aside, out.size());
		}
		IskorkaCore.LOG.error("В памяти {} не прочитано строк: {}, отложены в {}", file.getFileName(), broken.size(), aside.getFileName());
		warning = "Часть моей памяти о тебе испортилась: не прочиталось записей " + broken.size() + ", остальное цело. Испорченное отложено в файл рядом, его может посмотреть владелец сервера.";
		save(lines());
	}

	private static void write(FileChannel out, byte[] data) throws IOException {
		ByteBuffer b = ByteBuffer.wrap(data);
		while (b.hasRemaining()) out.write(b);
	}

	/** Чужие слова читает только тот, под кем работает сервер. На Windows права другие, там остаётся как есть. */
	static void own(Path p, boolean folder) {
		try {
			if (Files.getFileStore(p).supportsFileAttributeView("posix")) Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(folder ? "rwx------" : "rw-------"));
		} catch (IOException e) {
			// Файл всё равно лежит в папке сервера, рядом с миром и журналом чата.
		}
	}

	static void replace(Path tmp, Path file) throws IOException {
		try {
			Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private List<byte[]> lines() {
		List<byte[]> out = new ArrayList<>(records.size());
		for (Rec r : records) out.add(line(r));
		return out;
	}

	private static byte[] line(Rec r) {
		return (GSON.toJson(json(r)) + "\n").getBytes(StandardCharsets.UTF_8);
	}

	private void save(List<byte[]> lines) throws IOException {
		JsonObject head = new JsonObject();
		head.addProperty("iskorka_memory", FORMAT);
		head.addProperty("title", title);
		head.addProperty("next", next);
		Path tmp = sibling(".tmp");
		Files.deleteIfExists(tmp);
		long size;
		try (FileChannel out = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
			own(tmp, false);
			java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
			all.writeBytes((GSON.toJson(head) + "\n").getBytes(StandardCharsets.UTF_8));
			lines.forEach(all::writeBytes);
			write(out, all.toByteArray());
			out.force(true);
			size = out.size();
		}
		replace(tmp, file);
		quota.set(file, size);
		seen = signature();
	}

	/** Владелец сервера мог поправить или удалить файл, пока сервер работает. */
	private void fresh() {
		if (file == null) return;
		guard(() -> {
			if (!java.util.Objects.equals(signature(), seen)) load();
		});
	}

	/** Записать изменения. Сначала уходит лишнее по числу, потом по размеру; записи игрока не уходят никогда. */
	private void store() {
		for (var e : KEEP.entrySet()) {
			List<Rec> kind = records.stream().filter(r -> r.shelf().equals(e.getKey())).toList();
			if (kind.size() > e.getValue()) records.removeAll(kind.subList(0, kind.size() - e.getValue()));
		}
		List<byte[]> lines = lines();
		long size = HEAD + lines.stream().mapToLong(l -> l.length).sum(), room = quota.room(file);
		for (boolean things : new boolean[] {false, true}) for (int i = 0; i < records.size() && size > room; ) {
			Rec r = records.get(i);
			if (r.isNote() || r.shelf().equals("thing") != things) {
				i++;
				continue;
			}
			size -= lines.remove(i).length;
			records.remove(i);
		}
		// Места нет даже на первую запись: пустой файл не заводим.
		if (file != null && (seen != null || !records.isEmpty())) guard(() -> save(lines));
	}

	/** Столько места занимает первая строка с названием, с запасом. */
	private static final int HEAD = 400;

	private Rec add(String kind, String text) {
		Rec r = new Rec();
		r.id = next++;
		r.time = clock.getAsLong();
		r.kind = kind;
		r.text = clip(text, MAX_TEXT);
		records.add(r);
		return r;
	}

	// ---------- что запоминаем

	/** Запись по просьбе игрока. null — место для записей кончилось. */
	Rec note(String text, Spot at) {
		fresh();
		String clean = clip(text, MAX_TEXT);
		Set<String> words = Words.stems(clean);
		List<Rec> notes = records.stream().filter(Rec::isNote).toList();
		Rec same = notes.stream().filter(r -> Words.stems(r.text).equals(words) && (!words.isEmpty() || r.text.equals(clean)) && (at == null ? r.at == null : at.near(r.at, 16))).findFirst().orElse(null);
		if (same != null) records.remove(same);
		else if (notes.size() >= NOTES) return null;
		Rec r = add("note", clean);
		r.at = at;
		if (HEAD + records.stream().filter(Rec::isNote).mapToLong(x -> line(x).length).sum() > quota.room(file)) {
			records.remove(r);
			if (same != null) records.add(same);
			return null;
		}
		store();
		return r;
	}

	/** Просьба целиком. Дополняется по ходу дела: сделанное не должно забыться, даже если сервер упадёт до ответа. */
	void ask(String request, String text, String answer, boolean ok, List<Deed> did) {
		fresh();
		Rec r = byRequest(request);
		if (r == null) {
			r = add("ask", "");
			r.request = request;
		}
		if (!did.isEmpty() && r.undone != null) {
			// Сама отменила и сделала заново.
			r.did.clear();
			r.undone = null;
		}
		r.did.addAll(did);
		while (r.did.size() > DEEDS) r.did.removeFirst();
		r.text = clip(text, MAX_TEXT);
		r.answer = clip(answer, MAX_TEXT);
		r.ok = ok;
		r.changed();
		store();
	}

	private Rec byRequest(String request) {
		for (int i = records.size() - 1; i >= 0; i--) if (records.get(i).request.equals(request)) return records.get(i);
		return null;
	}

	void undone(String request, boolean whole) {
		fresh();
		Rec r = byRequest(request);
		if (r == null) return;
		r.undone = whole ? "all" : "part";
		// «Домик готов!» больше неправда.
		r.answer = "";
		r.changed();
		store();
	}

	void talk(String said, String reply) {
		fresh();
		add("talk", said).answer = clip(reply, MAX_TEXT);
		store();
	}

	// ---------- вспомнить

	/** oldest и newest — сколько дней назад, считая по календарю сервера; null — всё равно. */
	Found find(String query, Integer oldest, Integer newest) {
		fresh();
		LocalDate today = day(clock.getAsLong());
		List<Rec> pool = new ArrayList<>(records.stream().filter(r -> {
			long ago = ChronoUnit.DAYS.between(day(r.time), today);
			return (oldest == null || ago <= oldest) && (newest == null || ago >= newest);
		}).toList());
		List<String> words = List.copyOf(Words.stems(query));
		if (words.isEmpty()) {
			Comparator<Rec> late = Comparator.<Rec>comparingLong(r -> r.time).thenComparingInt(r -> r.id).reversed();
			// «Что я просил вчера» по порядку; «что ты помнишь» — сначала записи игрока.
			pool.sort(oldest != null || newest != null ? late : Comparator.<Rec, Boolean>comparing(r -> !r.isNote()).thenComparing(late));
			return new Found(List.copyOf(pool.subList(0, Math.min(pool.size(), SHOW * 2))), true, Math.max(0, pool.size() - SHOW * 2));
		}
		double[][] match = pool.stream().map(r -> likeness(words, r)).toArray(double[][]::new);
		double[] rare = new double[words.size()];
		boolean exact = false;
		for (int w = 0; w < rare.length; w++) {
			int have = 0;
			for (double[] q : match) if (q[w] >= Words.SMALL) have++;
			exact |= have > 0;
			rare[w] = Math.log(1 + pool.size() / (1.0 + have));
		}
		record Rated(double score, Rec r) {}
		List<Rated> rated = new ArrayList<>();
		for (int i = 0; i < match.length; i++) {
			double score = 0;
			for (int w = 0; w < rare.length; w++) if (match[i][w] >= Words.SMALL || !exact && match[i][w] >= Words.LIKE) score += rare[w] * match[i][w];
			Rec r = pool.get(i);
			if (score > 0) rated.add(new Rated(score * (r.isNote() ? 1.5 : r.shelf().equals("thing") ? 1.2 : 1), r));
		}
		rated.sort(Comparator.comparingDouble(Rated::score).thenComparingInt(x -> x.r.id).reversed());
		List<Rec> good = rated.stream().filter(x -> x.score >= rated.getFirst().score * 0.3).map(Rated::r).toList();
		return new Found(good.subList(0, Math.min(good.size(), SHOW)), exact, Math.max(0, good.size() - SHOW));
	}

	private static double[] likeness(List<String> words, Rec r) {
		return words.stream().mapToDouble(w -> Words.best(w, r.words(false))).toArray();
	}

	private static LocalDate day(long time) {
		return when(time).toLocalDate();
	}

	private static ZonedDateTime when(long time) {
		return Instant.ofEpochSecond(time).atZone(ZoneId.systemDefault());
	}

	// ---------- забыть

	Match matching(String query) {
		fresh();
		List<String> words = List.copyOf(Words.stems(query));
		if (words.isEmpty()) return new Match(List.of(), false);
		List<Rec> whole = new ArrayList<>(), loose = new ArrayList<>();
		for (Rec r : records) {
			double[] q = likeness(words, r);
			if (java.util.Arrays.stream(q).min().orElse(0) >= Words.SMALL) whole.add(r);
			if (java.util.Arrays.stream(q).max().orElse(0) >= Words.LIKE) loose.add(r);
		}
		List<List<Rec>> subjects = subjects(whole);
		if (!subjects.isEmpty()) return new Match(subjects, true);
		if (!whole.isEmpty()) return new Match(List.of(whole), true);
		subjects = subjects(loose);
		return new Match(subjects.isEmpty() ? loose.stream().map(List::of).toList() : subjects, false);
	}

	/** Каждая запись и каждая постройка — отдельный предмет, но постройка у записи о том же месте идёт вместе с ней. */
	private static List<List<Rec>> subjects(List<Rec> found) {
		List<List<Rec>> notes = new ArrayList<>(), alone = new ArrayList<>();
		for (Rec r : found) if (r.isNote()) notes.add(new ArrayList<>(List.of(r)));
		for (Rec r : found) if (r.shelf().equals("thing"))
			notes.stream().filter(n -> r.did.stream().anyMatch(d -> d.at != null && d.at.near(n.getFirst().at, NEAR))).findFirst().ifPresentOrElse(n -> n.add(r), () -> alone.add(List.of(r)));
		notes.addAll(alone);
		return notes;
	}

	/** Удаляет записи и всё, где о том же говорится вскользь. Другие записи и постройки остаются. */
	List<Rec> forget(Set<Integer> ids, String query) {
		fresh();
		List<Rec> gone = records.stream().filter(r -> ids.contains(r.id)).toList();
		if (gone.isEmpty()) return gone;
		Set<String> words = Words.stems(query);
		List<Set<String>> themes = gone.stream().map(r -> r.words(true)).filter(t -> t.size() >= 2).toList();
		records.removeIf(r -> gone.contains(r) || (r.shelf().equals("ask") || r.shelf().equals("talk")) && mentions(r, words, themes));
		store();
		return gone;
	}

	private static boolean mentions(Rec r, Set<String> words, List<Set<String>> themes) {
		Set<String> have = r.words(false);
		if (!words.isEmpty() && words.stream().allMatch(w -> Words.best(w, have) >= Words.SMALL)) return true;
		return themes.stream().anyMatch(t -> t.stream().filter(w -> Words.best(w, have) >= Words.SMALL).count() >= Math.max(2, t.size() * 0.6));
	}

	void forgetAll() {
		fresh();
		records.clear();
		store();
		if (file != null) guard(() -> {
			Path aside = sibling(".broken");
			Files.deleteIfExists(aside);
			quota.set(aside, 0);
		});
	}

	// ---------- словами для модели

	/** Одна запись. here — где игрок сейчас: сторону и расстояние считаем здесь, а не просим модель. */
	String tell(Rec r, Place here) {
		String head = switch (r.kind) {
			case "note" -> "запись по просьбе игрока";
			case "ask" -> "просьба игрока";
			default -> "разговор";
		} + ", " + tellTime(r.time) + ": ";
		if (r.isNote()) return head + "«" + r.text + "»" + (r.at == null ? "" : ". Место: " + where(r.at, here));
		if (r.kind.equals("talk")) return head + "игрок сказал «" + r.text + "»" + (r.answer.isEmpty() ? "" : ", ты ответила «" + r.answer + "»");
		StringBuilder s = new StringBuilder(head).append(r.text.isEmpty() ? "без слов" : "«" + r.text + "»");
		if ("all".equals(r.undone)) return s.append(". Потом это ОТМЕНЕНО: в мире этого больше нет").toString();
		if (!r.answer.isEmpty()) s.append(", ты ответила «").append(r.answer).append('»');
		if (!r.did.isEmpty()) s.append(". Сделано: ").append(String.join("; ", r.did.subList(Math.max(0, r.did.size() - 6), r.did.size()).stream().map(d -> d.what + (d.at == null ? "" : " — " + where(d.at, here))).toList()));
		else if (!r.ok) s.append(". Не вышло");
		return s.append(r.undone == null ? "" : ". Потом отменено, но НЕ ВСЁ: часть могла остаться").toString();
	}

	private String tellTime(long time) {
		long ago = ChronoUnit.DAYS.between(day(time), day(clock.getAsLong()));
		return WHEN.format(when(time)) + (ago == 0 ? " (сегодня)" : ago == 1 ? " (вчера)" : ago > 1 ? " (" + ago + " дн. назад)" : "");
	}

	private static String where(Spot at, Place here) {
		String s = "[" + at.x() + "," + (at.y() == null ? "?" : at.y()) + "," + at.z() + "], " + WORLDS.getOrDefault(at.dim(), at.dim());
		if (here == null) return s;
		if (!here.at().dim().equals(at.dim())) return s + ", игрок сейчас в другом измерении";
		long far = Math.round(at.far(here.at()));
		if (far < 16) return s + ", совсем рядом с игроком, " + far + " блоков";
		// Как yaw в игре: 0 — юг, 90 — запад.
		double to = Math.toDegrees(Math.atan2(here.at().x() - at.x(), at.z() - here.at().z()));
		return s + ", " + far + " блоков, направление " + COMPASS[eighth(to)] + " (" + SIDES[eighth(to - here.yaw())] + ")";
	}

	private static int eighth(double degrees) {
		return Math.floorMod((int) Math.floor(degrees / 45 + 0.5), 8);
	}

	/** Одна строка без управляющих знаков и кавычек, которыми текст отделён от наших слов. */
	static String clip(String text, int size) {
		String s = text.replaceAll("[\\s\\p{Cntrl}\\u00a0\\u2028\\u2029§«»]+", " ").strip();
		if (s.length() <= size) return s;
		int end = Character.isHighSurrogate(s.charAt(size - 2)) ? size - 2 : size - 1;
		return s.substring(0, end) + "…";
	}

	// ---------- запись ↔ строка файла

	private static JsonObject json(Rec r) {
		JsonObject o = new JsonObject();
		o.addProperty("id", r.id);
		o.addProperty("t", r.time);
		o.addProperty("kind", r.kind);
		if (r.kind.equals("ask")) o.addProperty("request", r.request);
		o.addProperty("text", r.text);
		if (!r.isNote()) o.addProperty("answer", r.answer);
		if (r.kind.equals("ask")) {
			o.addProperty("ok", r.ok);
			JsonArray did = new JsonArray();
			for (Deed d : r.did) {
				JsonObject x = new JsonObject();
				x.addProperty("what", d.what);
				x.addProperty("thing", d.thing);
				put(x, d.at);
				did.add(x);
			}
			o.add("did", did);
			if (r.undone != null) o.addProperty("undone", r.undone);
		}
		put(o, r.at);
		return o;
	}

	private static void put(JsonObject o, Spot s) {
		if (s == null) return;
		JsonArray at = new JsonArray();
		at.add(s.x());
		at.add(s.y() == null ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(s.y()));
		at.add(s.z());
		o.add("at", at);
		o.addProperty("dim", s.dim());
	}

	/** Файл могли поправить руками или испортить: берём только то, что понимаем. */
	private static Rec read(JsonObject o) {
		Rec r = new Rec();
		r.id = number(o, "id");
		double t = o.getAsJsonPrimitive("t").getAsDouble();
		if (!(t >= 0 && t < 1e11)) throw new IllegalArgumentException("время");
		r.time = (long) t;
		r.kind = text(o, "kind");
		if (!Set.of("note", "ask", "talk").contains(r.kind)) throw new IllegalArgumentException("вид");
		r.text = clip(text(o, "text"), MAX_TEXT);
		r.at = spot(o);
		if (!r.isNote()) r.answer = clip(text(o, "answer"), MAX_TEXT);
		if (r.kind.equals("ask")) {
			r.request = text(o, "request");
			r.ok = o.getAsJsonPrimitive("ok").getAsBoolean();
			for (JsonElement e : o.getAsJsonArray("did")) {
				JsonObject d = e.getAsJsonObject();
				r.did.add(new Deed(clip(text(d, "what"), MAX_TEXT), d.has("thing") && d.get("thing").getAsBoolean(), spot(d)));
			}
			if (o.has("undone")) r.undone = text(o, "undone").equals("all") ? "all" : "part";
		}
		return r;
	}

	private static String text(JsonObject o, String key) {
		if (!o.has(key) || !o.get(key).isJsonPrimitive() || !o.getAsJsonPrimitive(key).isString()) throw new IllegalArgumentException(key);
		return o.get(key).getAsString();
	}

	private static int number(JsonObject o, String key) {
		int n = whole(o.get(key));
		if (n < 0 || n > LAST) throw new IllegalArgumentException("номер");
		return n;
	}

	private static int whole(JsonElement e) {
		if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("не число");
		return e.getAsBigDecimal().intValueExact();
	}

	private static Spot spot(JsonObject o) {
		if (!o.has("at")) return null;
		JsonArray a = o.getAsJsonArray("at");
		if (a.size() != 3) throw new IllegalArgumentException("место");
		return new Spot(text(o, "dim"), whole(a.get(0)), a.get(1).isJsonNull() ? null : (Integer) whole(a.get(1)), whole(a.get(2)));
	}
}
