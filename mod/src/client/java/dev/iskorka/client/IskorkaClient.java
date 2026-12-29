package dev.iskorka.client;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import dev.iskorka.Config;
import dev.iskorka.LocalWorld;
import dev.iskorka.Options;
import dev.iskorka.Talk;
import dev.iskorka.net.BridgeLink;
import dev.iskorka.world.WorldBackup;
import java.nio.file.Path;
import java.util.Locale;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Личная Искорка: где она включена, её мост, голос и слова. Всё, что здесь пишется и говорится, видит и слышит только хозяин. */
public final class IskorkaClient implements ClientModInitializer {
	private static final Logger LOG = LoggerFactory.getLogger("iskorka-client");
	/** Короче этого — не речь, а «замолчи». */
	private static final int TAP_MILLIS = 250;

	private final Minecraft mc = Minecraft.getInstance();
	private final MicRecorder mic = new MicRecorder();
	private final ClientCompanion companion = new ClientCompanion();
	private final Places places = Places.load();
	private final Path optionsFile = FabricLoader.getInstance().getConfigDir().resolve("iskorka.yaml");
	private final Overlay overlay = new Overlay(this);
	private KeyMapping talk, menu;
	private VoicePlayer voice;

	/** Соединение, в котором хозяин сейчас; null — в главном меню. */
	private ClientPacketListener connection;
	private Place place;
	private boolean copying;

	/** Всё ниже есть, только пока Искорка включена. */
	private BridgeLink link;
	private BridgeProcess bridge;
	private RemoteWorld remote;

	private boolean held, awaitingReply, paused, hushed;
	private String state = "offline", heard = "", progress = "", problem = "";
	private int testJumps;

	@Override
	public void onInitializeClient() {
		Options.load(optionsFile);
		KeyMapping.Category keys = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("iskorka", "main"));
		talk = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.iskorka.talk", InputConstants.KEY_V, keys));
		menu = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.iskorka.menu", InputConstants.KEY_J, keys));
		voice = new VoicePlayer(MicRecorder.RATE, () -> mc.execute(() -> {
			if (awaitingReply) tell("playback_started");
			awaitingReply = false;
		}));
		ClientTickEvents.END_CLIENT_TICK.register(x -> tick());
		ClientSendMessageEvents.ALLOW_CHAT.register(this::typed);
		ClientReceiveMessageEvents.ALLOW_GAME.register((message, bar) -> bar || remote == null || !remote.systemMessage(message));
		ClientLifecycleEvents.CLIENT_STOPPING.register(x -> {
			BridgeProcess last = bridge;
			stop();
			if (last != null) last.stopAndWait();
		});
		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("iskorka", "status"), overlay::draw);
	}

	// ---------- где мы

	private void tick() {
		ClientPacketListener now = mc.level == null || mc.player == null ? null : mc.getConnection();
		if (now != connection) {
			if (connection != null) left();
			connection = now;
			if (now != null) arrived();
		}
		if (now == null) return;
		while (menu.consumeClick()) if (mc.gui.screen() == null) mc.gui.setScreen(new IskorkaScreen(this));
		ServerSpot.setPersonal(on());
		boolean down = talk.isDown();
		if (down && !held && !Config.TEST && (on() || !ServerSpot.shared())) press(null);
		if (!down && held && !Config.TEST) mic.stop();
		held = down;
		if (!on()) {
			// На сервере с «Общей Искоркой» подсказка «здесь выключена» только запутает.
			if (ServerSpot.shared() && !hushed) overlay.clear();
			hushed = ServerSpot.shared();
			return;
		}
		if (mc.isPaused() != paused) {
			paused = !paused;
			tellPaused();
		}
		if (remote != null) remote.tick();
		BlockWatch.tick();
		if (!paused) companion.tick(mc.player, stateLine());
		voice.update(companion.position() == null ? mc.player.getEyePosition() : companion.position(), mc.options.getFinalSoundSourceVolume(SoundSource.VOICE) * Options.get().number("volume"));
		if (testJumps > 0 && mc.player.onGround()) {
			mc.player.jumpFromGround();
			testJumps--;
		}
	}

	private void arrived() {
		Options options = Options.load(optionsFile);
		place = Place.current(mc);
		boolean allowed = options.flag("enabled") && places.enabled(place, world());
		LOG.info("Хозяин вошёл: {}, Искорка {}", place.title(), allowed ? "включена" : "выключена");
		if (allowed) start();
		else if (options.flag("enabled")) overlay.notice("Искорка здесь выключена. Нажми " + key(menu) + ", чтобы её включить", false);
		if (!options.warnings().isEmpty()) {
			LOG.warn("Настройки: {}", options.warnings());
			overlay.notice("config/iskorka.yaml: " + String.join("; ", options.warnings()), true);
		}
	}

	private void left() {
		stop();
		if (mc.getConnection() == null) ServerSpot.left();
		place = null;
		problem = progress = "";
		copying = false;
		overlay.clear();
	}

	private Path world() {
		IntegratedServer s = mc.getSingleplayerServer();
		return s == null ? null : WorldBackup.world(s);
	}

	private static Path copies(Place place) {
		return FabricLoader.getInstance().getGameDir().toAbsolutePath().normalize().resolve("iskorka/backups").resolve(place.key());
	}

	// ---------- включение

	Place place() {
		return place;
	}

	Path copiesHere() {
		return place != null && place.kind() == Place.Kind.WORLD ? copies(place) : null;
	}

	boolean on() {
		return link != null;
	}

	/** Идёт копирование мира или подготовка моста. */
	boolean busy() {
		return copying;
	}

	void enable() {
		if (on() || copying || place == null || !Options.get().flag("enabled")) return;
		problem = "";
		IntegratedServer server = mc.getSingleplayerServer();
		Place here = place;
		if (here.kind() != Place.Kind.WORLD) {
			places.enable(here, null);
			start();
			return;
		}
		// Сначала копия мира, и только потом первое включение.
		copying = true;
		progress = "Делаю копию мира";
		ClientPacketListener from = connection;
		WorldBackup backup = new WorldBackup(server, copies(here));
		server.execute(() -> LocalWorld.firstCopy(backup).whenComplete((name, error) -> mc.execute(() -> {
			if (connection != from) return;
			copying = false;
			progress = "";
			if (error != null) {
				problem = "Копия мира не получилась, поэтому Искорка не включена. Проверь, есть ли место на диске";
				return;
			}
			try {
				places.enable(here, world());
			} catch (RuntimeException e) {
				LOG.error("Разрешение не записано", e);
				problem = "Не вышло запомнить, что Искорка здесь включена. Проверь место на диске";
				return;
			}
			LOG.info("Включена в мире {}, копия {}", here.key(), name);
			start();
		})));
	}

	void disable() {
		if (place == null) return;
		places.disable(place);
		boolean world = place.kind() == Place.Kind.WORLD;
		stop();
		IntegratedServer server = mc.getSingleplayerServer();
		if (world && server != null) server.execute(LocalWorld::stop);
		problem = progress = "";
		overlay.notice("Искорка выключена", false);
	}

	private void start() {
		overlay.clear();
		Path file = Config.PROTOTYPE_BRIDGE;
		if (place.kind() != Place.Kind.PROTOTYPE) {
			bridge = new BridgeProcess(places.memory(place), place.title(), text -> mc.execute(() -> progress = text), text -> mc.execute(() -> problem = text));
			file = bridge.linkFile();
			bridge.start();
		}
		Path linkFile = file;
		link = new BridgeLink("client", linkFile, m -> mc.execute(() -> handle(m)), voice::add, up -> mc.execute(() -> {
			state = up ? "idle" : "offline";
			if (up) tellPaused();
			else voice.stop();
		}));
		link.start();
		if (place.kind() == Place.Kind.SERVER) remote = new RemoteWorld(connection, linkFile);
		if (place.kind() == Place.Kind.WORLD) {
			IntegratedServer server = mc.getSingleplayerServer();
			WorldBackup backup = new WorldBackup(server, copies(place));
			server.execute(() -> LocalWorld.start(server, s -> s.getPlayerList().getPlayers().stream().filter(p -> s.isSingleplayerOwner(p.nameAndId())).findFirst().orElse(null), linkFile, backup));
		}
	}

	private void stop() {
		mic.stop();
		voice.stop();
		if (link != null) link.stop();
		if (remote != null) remote.stop();
		if (bridge != null) bridge.stop();
		companion.discard();
		link = null;
		remote = null;
		bridge = null;
		state = "offline";
		heard = "";
		awaitingReply = paused = false;
	}

	// ---------- слова хозяина

	/** @return false — сообщение обращено к Искорке, серверу и другим игрокам оно не уходит. */
	private boolean typed(String text) {
		if (!Talk.toIskorka(text) || !on() && ServerSpot.shared()) return true;
		show(Component.literal("<" + mc.getUser().getName() + "> " + text));
		if (!on()) overlay.notice("Искорка здесь выключена, поэтому не слышит. Другим игрокам эта строка не ушла. Включить — " + key(menu), true);
		else if (!link.connected()) overlay.notice(notReady(), true);
		else {
			JsonObject o = message("chat");
			o.addProperty("text", text.strip());
			link.send(o);
		}
		return false;
	}

	private String notReady() {
		if (!problem.isEmpty()) return problem;
		if (!progress.isEmpty()) return "Искорка ещё готовится. " + progress;
		return place.kind() == Place.Kind.PROTOTYPE ? "Мост не отвечает. Проверь окно start.command" : "Искорка ещё просыпается, попробуй через несколько секунд";
	}

	private void press(Path file) {
		if (!on()) {
			overlay.notice("Искорка здесь выключена. Включить — " + key(menu), true);
			return;
		}
		voice.stop();
		if (!link.connected()) {
			overlay.notice(notReady(), true);
			return;
		}
		if (mic.active()) return;
		heard = "";
		awaitingReply = false;
		tell("ptt_start");
		BridgeLink to = link;
		if (file == null) mic.start(to::sendAudio, take -> mc.execute(() -> released(take)));
		else mic.startFile(file, to::sendAudio, take -> mc.execute(() -> released(take)));
	}

	private void released(MicRecorder.Take take) {
		if (!on()) return;
		String trouble = take.error() != null ? "error" : take.millis() < TAP_MILLIS ? "tap" : take.peak() == 0 ? "silent" : "";
		JsonObject o = message("ptt_end");
		o.addProperty("millis", take.millis());
		o.addProperty("peak", take.peak());
		o.addProperty("problem", trouble);
		awaitingReply = trouble.isEmpty();
		link.send(o);
		LOG.info("Запись: {} мс, пик {}, {}", take.millis(), take.peak(), trouble.isEmpty() ? "отправлена" : trouble);
		if (trouble.equals("silent")) overlay.notice("Микрофон отдаёт тишину. Открой Системные настройки → Конфиденциальность и безопасность → Микрофон, включи его для «" + launcher()
			+ "» и перезапусти игру. Если программы в списке нет, пиши в чат: «Искорка, …»", true);
		if (trouble.equals("error")) overlay.notice("Микрофон: " + take.error(), true);
	}

	/** macOS даёт микрофон не игре, а программе, которая её запустила. */
	private static String launcher() {
		String name = "программы, из которой запущена игра";
		for (ProcessHandle p = ProcessHandle.current(); p != null; p = p.parent().orElse(null)) {
			String path = p.info().command().orElse("");
			int app = path.indexOf(".app/");
			if (app > 0) name = path.substring(path.lastIndexOf('/', app) + 1, app);
		}
		return name;
	}

	// ---------- мост

	private static JsonObject message(String type) {
		JsonObject o = new JsonObject();
		o.addProperty("type", type);
		return o;
	}

	private void tell(String type) {
		if (link != null) link.send(message(type));
	}

	/** Мир на паузе ничего не делает, поэтому и ждать его ответа в это время мост не должен считать долгим. */
	private void tellPaused() {
		if (link == null) return;
		JsonObject o = message("paused");
		o.addProperty("on", paused);
		link.send(o);
	}

	private void handle(JsonObject m) {
		if (!on()) return;
		switch (m.get("type").getAsString()) {
			case "state" -> state = m.get("state").getAsString();
			case "heard" -> heard = m.get("text").getAsString();
			case "notice" -> overlay.notice(m.get("text").getAsString(), true);
			case "problem" -> problem = m.get("text").getAsString();
			case "subtitle" -> companion.say(m.get("text").getAsString());
			case "chat" -> {
				String text = m.get("text").getAsString();
				show(Talk.says(text));
				LOG.info("<Искорка> {}", text);
			}
			case "focus" -> companion.setFocus(m.has("pos") ? dev.iskorka.tool.Args.pos(m, "pos") : null);
			case "stop_audio" -> voice.stop();
			default -> {
				if (Config.TEST) test(m);
			}
		}
	}

	private void show(Component text) {
		mc.gui.hud.getChat().addClientSystemMessage(text);
	}

	/** Управление для сквозных проверок; доступно только при запуске с ISKORKA_TEST=true. */
	private void test(JsonObject m) {
		if (mc.player == null) return;
		switch (m.get("type").getAsString()) {
			case "test_ptt" -> press(Path.of(m.get("wav").getAsString()));
			case "test_jump" -> testJumps = m.get("times").getAsInt();
			case "test_chat" -> mc.player.connection.sendChat(m.get("text").getAsString());
			case "test_look" -> {
				mc.player.setYRot(m.get("yaw").getAsFloat());
				mc.player.setXRot(m.get("pitch").getAsFloat());
			}
			case "test_screenshot" -> Screenshot.grab(mc.gameDirectory, m.get("name").getAsString(), mc.gameRenderer.mainRenderTarget(), 1, c -> LOG.info("Снимок {}", c.getString()));
			default -> LOG.warn("Неизвестное сообщение: {}", m);
		}
	}

	// ---------- что показать

	static String key(KeyMapping k) {
		return k.getTranslatedKeyMessage().getString().toUpperCase(Locale.ROOT);
	}

	String talkKey() {
		return key(talk);
	}

	String state() {
		return state;
	}

	String heard() {
		return heard;
	}

	String progress() {
		return progress;
	}

	String problem() {
		return problem;
	}

	/** Можно ли здесь менять мир; null — ещё не известно или Искорка выключена. */
	String mode() {
		return remote == null ? null : remote.session().abilities().mode();
	}

	private String stateLine() {
		return switch (state) {
			case "listening" -> "слушаю…";
			case "thinking" -> "думаю…";
			case "building" -> "строю…";
			case "offline" -> "сплю";
			default -> "Искорка";
		};
	}
}
