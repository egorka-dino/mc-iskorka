package dev.iskorka.shared.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.iskorka.Config;
import dev.iskorka.client.MicRecorder;
import dev.iskorka.client.ServerSpot;
import dev.iskorka.client.VoicePlayer;
import dev.iskorka.shared.audio.Adpcm;
import dev.iskorka.shared.net.Wire;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/** Тот же мод у игрока: микрофон, пока зажата клавиша, голос Искорки и подсказки. Думает и меняет мир только сервер. */
public final class SharedClient implements ClientModInitializer {
	private static final int TAP_MILLIS = 250;
	private static final int BLUE = 0xC0204060;

	private static SharedClient instance;

	private final Minecraft mc = Minecraft.getInstance();
	private final MicRecorder mic = new MicRecorder();
	private final Consents consents = new Consents(FabricLoader.getInstance().getGameDir().resolve("iskorka/voice-consents.json"));
	private KeyMapping talk, consentKey;
	private VoicePlayer voice;

	/** Метка сервера с Общей Искоркой; null — её здесь нет или у неё другая версия. */
	private String server;
	private Object connection;
	private int longest;
	private boolean held;
	private String state = "idle", heard = "", notice = "";
	private long noticeUntil;
	private int phrase, hushed, speaker = -1;
	private Vec3 from;

	/** Состояние для сквозных проверок. */
	private int soundBytes;

	@Override
	public void onInitializeClient() {
		instance = this;
		KeyMapping.Category keys = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("iskorka-server", "main"));
		talk = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.iskorka-server.talk", InputConstants.KEY_V, keys));
		consentKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.iskorka-server.consent", InputConstants.UNKNOWN.getValue(), keys));
		voice = new VoicePlayer(Adpcm.RATE, () -> { });
		ClientPlayNetworking.registerGlobalReceiver(Wire.Down.TYPE, (payload, context) -> packet(payload.data()));
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> {
			if (handler == connection) left();
		}));
		ClientTickEvents.END_CLIENT_TICK.register(x -> tick());
		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("iskorka-server", "status"), this::draw);
	}

	private void left() {
		mic.stop();
		voice.stop();
		server = null;
		state = "idle";
		heard = "";
		noticeUntil = 0;
		held = false;
		phrase = hushed = 0;
		speaker = -1;
		from = null;
	}

	// ---------- сервер

	private void packet(byte[] data) {
		if (data.length == 0) return;
		switch (data[0]) {
			case Wire.WELCOME -> {
				Integer version = Wire.read(data, DataInputStream::readInt);
				if (version == null) return;
				left();
				connection = mc.getConnection();
				ServerSpot.setShared(true);
				if (version != Wire.PROTOCOL) {
					hello(false);
					notice("На сервере другая версия мода «Общая Искорка», поэтому голос здесь не работает. Возьми файл мода у владельца сервера.");
					return;
				}
				Object[] w = Wire.read(data, in -> {
					in.readInt();
					return new Object[] {in.readUTF(), in.readInt(), in.readFloat()};
				});
				if (w == null) return;
				server = (ServerSpot.address() == null ? "" : ServerSpot.address() + " ") + w[0];
				longest = Math.clamp((Integer) w[1], 1, 60);
				voice.reach((Float) w[2]);
				hello(consents.given(server));
			}
			case Wire.STATE -> {
				String s = Wire.read(data, in -> in.readUTF());
				if (s != null) state = s;
			}
			case Wire.HEARD -> {
				String s = Wire.read(data, in -> in.readUTF());
				if (s != null) heard = s;
			}
			case Wire.NOTICE -> {
				String s = Wire.read(data, in -> in.readUTF());
				if (s != null) notice(s);
			}
			case Wire.HUSH -> {
				Integer id = Wire.read(data, DataInputStream::readInt);
				if (id == null) return;
				hushed = Math.max(hushed, id);
				if (id == phrase) voice.stop();
			}
			case Wire.VOICE -> Wire.read(data, in -> {
				sound(in);
				return true;
			});
			default -> { }
		}
	}

	private void sound(DataInputStream in) throws IOException {
		int id = in.readInt(), entity = in.readInt();
		Vec3 at = new Vec3(in.readDouble(), in.readDouble(), in.readDouble());
		short[] pcm = Adpcm.decode(in.readAllBytes());
		// Игрок уже говорит сам: Искорка в микрофон попасть не должна.
		if (pcm == null || id <= hushed || mic.active() && id == phrase) return;
		phrase = id;
		speaker = entity;
		from = at;
		soundBytes += pcm.length * 2;
		voice.add(Adpcm.bytes(pcm));
	}

	private static void send(byte[] data) {
		if (ClientPlayNetworking.canSend(Wire.Up.TYPE)) ClientPlayNetworking.send(new Wire.Up(data));
	}

	private void hello(boolean consent) {
		send(Wire.write(Wire.HELLO, o -> {
			o.writeInt(Wire.PROTOCOL);
			o.writeBoolean(consent);
		}));
	}

	// ---------- игрок

	private void tick() {
		if (mc.player == null || mc.level == null || server == null) return;
		if (from != null) {
			Entity e = speaker < 0 ? null : mc.level.getEntity(speaker);
			voice.update(e == null ? from : e.position().add(0, 0.4, 0), mc.options.getFinalSoundSourceVolume(SoundSource.VOICE));
		}
		if (state.equals("idle") && !mic.active() && !heard.isEmpty()) heard = "";
		while (consentKey.consumeClick()) if (mc.gui.screen() == null) askConsent();
		boolean down = talk.isDown() && mc.gui.screen() == null;
		// Личная Искорка включена и здесь: клавиша у неё, двоим сразу голос не отдаём.
		if (down && !held && !Config.TEST && !ServerSpot.personal()) press(null);
		if (!down && held && !Config.TEST) mic.stop();
		held = down;
	}

	private void askConsent() {
		String to = server, address = ServerSpot.address();
		mc.gui.setScreen(new ConsentScreen(address == null ? "этой игры" : address, key(), yes -> {
			if (!to.equals(server)) return;
			consents.set(to, yes);
			hello(yes);
			notice(yes ? "Готово! Зажми " + key() + ", скажи что-нибудь и отпусти." : "Микрофон не включается. Пиши в чат: «Искорка, …»");
		}));
	}

	private void press(Path file) {
		if (!consents.given(server)) {
			askConsent();
			return;
		}
		if (mic.active()) return;
		voice.stop();
		hushed = Math.max(hushed, phrase);
		heard = "";
		String to = server;
		send(Wire.write(Wire.PRESS, o -> { }));
		Packer packer = new Packer();
		java.util.function.Consumer<MicRecorder.Take> end = take -> mc.execute(() -> released(to, take, packer));
		if (file == null) mic.start(packer::add, end);
		else mic.startFile(file, packer::add, end);
		// Прошлая запись ещё закрывается: сервер не должен ждать звука, которого не будет.
		if (!mic.active()) send(Wire.write(Wire.RELEASE, o -> o.writeBoolean(false)));
	}

	private void released(String to, MicRecorder.Take take, Packer packer) {
		if (!to.equals(server)) return;
		boolean good = take.error() == null && take.millis() >= TAP_MILLIS && take.peak() > 0;
		if (good) packer.finish();
		send(Wire.write(Wire.RELEASE, o -> o.writeBoolean(good)));
		if (take.error() != null) notice("Микрофон: " + take.error());
		else if (take.millis() >= TAP_MILLIS && take.peak() == 0) notice("Микрофон отдаёт тишину. Разреши его в настройках системы для программы, из которой запущена игра, или пиши в чат: «Искорка, …»");
	}

	/** 48 кГц кусками по 20 мс → 24 кГц ADPCM кусками по 40 мс. Живёт в потоке записи. */
	private final class Packer {
		private final Adpcm.Halver halver = new Adpcm.Halver();
		private final Adpcm.Encoder encoder = new Adpcm.Encoder();
		private final short[] chunk = new short[Adpcm.SAMPLES];
		private int filled, sent;

		void add(byte[] pcm) {
			for (short s : halver.halve(Adpcm.shorts(pcm))) {
				chunk[filled++] = s;
				if (filled == chunk.length) flush();
			}
		}

		void finish() {
			if (filled == 0) return;
			java.util.Arrays.fill(chunk, filled, chunk.length, (short) 0);
			flush();
		}

		private void flush() {
			filled = 0;
			byte[] data = encoder.encode(chunk);
			mc.execute(() -> send(Wire.write(Wire.SOUND, o -> o.write(data))));
			// Сервер всё равно остановит длинную реплику; микрофон держать дольше незачем.
			if (++sent * 40 >= longest * 1000) mic.stop();
		}
	}

	// ---------- что видно

	private String key() {
		return talk.getTranslatedKeyMessage().getString().toUpperCase(Locale.ROOT);
	}

	private void notice(String text) {
		notice = text;
		noticeUntil = System.currentTimeMillis() + 9000;
	}

	private void draw(GuiGraphicsExtractor g) {
		if (mc.player == null || mc.gui.screen() instanceof ConsentScreen) return;
		if (server != null && !ServerSpot.personal()) {
			String label;
			int color;
			switch (mic.active() ? "listening" : state) {
				case "listening" -> { label = "● слушает тебя"; color = 0xFFFF6B6B; }
				case "waiting" -> { label = "● ты в очереди"; color = 0xFFCCCCCC; }
				case "thinking" -> { label = "● думает"; color = 0xFFFFD166; }
				case "building" -> { label = "● строит"; color = 0xFFFFA94D; }
				case "speaking" -> { label = "● говорит с тобой"; color = 0xFF63E6FF; }
				default -> { label = consents.given(server) ? "Искорка: зажми " + key() : "Искорка: чат или " + key() + " для голоса"; color = 0xFFB8E8FF; }
			}
			line(g, label, 6, color);
			if (!heard.isEmpty()) line(g, "Ты: " + (heard.length() > 60 ? "…" + heard.substring(heard.length() - 60) : heard), 19, 0xFFFFFFFF);
		}
		if (System.currentTimeMillis() < noticeUntil) {
			int w = g.guiWidth(), width = Math.min(320, w - 20), x = (w - width) / 2, y = 34;
			Component c = Component.literal(notice);
			g.fill(x, y, x + width, y + mc.font.split(c, width - 8).size() * 9 + 8, BLUE);
			g.textWithWordWrap(mc.font, c, x + 4, y + 4, width - 8, 0xFFFFFFFF);
		}
	}

	private void line(GuiGraphicsExtractor g, String text, int y, int color) {
		g.fill(4, y - 2, 12 + mc.font.width(text), y + 10, 0x90000000);
		g.text(mc.font, text, 8, y, color);
	}

	// ---------- сквозные проверки, только с ISKORKA_TEST=true

	/** Сказать фразу из файла вместо микрофона. */
	public static void testTalk(Path wav) {
		if (Config.TEST && instance.server != null) instance.press(wav);
	}

	public static void testRelease() {
		if (Config.TEST) instance.mic.stop();
	}

	public static String testState() {
		SharedClient c = instance;
		return "server=" + (c.server != null) + " consent=" + (c.server != null && c.consents.given(c.server)) + " state=" + (c.mic.active() ? "listening" : c.state) + " heard=" + c.heard + " sound=" + c.soundBytes + " notice=" + (System.currentTimeMillis() < c.noticeUntil ? c.notice : "");
	}
}
