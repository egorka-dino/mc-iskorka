package dev.iskorka.client;

import dev.iskorka.Options;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.layouts.FrameLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Включить или выключить Искорку именно здесь: в этом мире или на этом сервере. Игра под этим экраном не останавливается. */
final class IskorkaScreen extends Screen {
	private final IskorkaClient iskorka;
	private String shown = "";

	IskorkaScreen(IskorkaClient iskorka) {
		super(Component.literal("Искорка"));
		this.iskorka = iskorka;
	}

	@Override
	protected void init() {
		shown = body();
		LinearLayout all = LinearLayout.vertical().spacing(8);
		all.defaultCellSetting().alignHorizontallyCenter();
		all.addChild(new StringWidget(Component.literal("Искорка: " + (iskorka.place() == null ? "" : iskorka.place().title())), font));
		all.addChild(new MultiLineTextWidget(Component.literal(shown), font).setMaxWidth(Math.min(360, width - 40)).setCentered(true));
		LinearLayout buttons = all.addChild(LinearLayout.vertical().spacing(4));
		if (iskorka.on()) button(buttons, "Выключить здесь", () -> {
			iskorka.disable();
			rebuildWidgets();
		});
		else if (Options.get().flag("enabled") && iskorka.place() != null && iskorka.place().kind() != Place.Kind.UNKNOWN) button(buttons, "Включить здесь", () -> {
			iskorka.enable();
			rebuildWidgets();
		}).active = !iskorka.busy();
		if (iskorka.copiesHere() != null) button(buttons, "Копии этого мира", () -> minecraft.gui.setScreen(new CopiesScreen(this, iskorka.copiesHere(), iskorka.place().key())));
		button(buttons, "Закрыть", this::onClose);
		all.arrangeElements();
		FrameLayout.centerInRectangle(all, getRectangle());
		all.visitWidgets(this::addRenderableWidget);
	}

	private static Button button(LinearLayout to, String text, Runnable action) {
		return to.addChild(Button.builder(Component.literal(text), b -> action.run()).width(200).build());
	}

	private String body() {
		if (!iskorka.problem().isEmpty()) return iskorka.problem();
		if (!iskorka.progress().isEmpty()) return iskorka.progress() + "\n\nЭтот экран можно закрыть: подготовка продолжится.";
		if (iskorka.place() == null) return "";
		if (iskorka.on() && iskorka.state().equals("offline")) return "Просыпаюсь…";
		if (!Options.get().flag("enabled")) return "Искорка выключена в файле config/iskorka.yaml (enabled: false).";
		String talk = "Зажми " + iskorka.talkKey() + " и говори или напиши в чат «Искорка, …». Её слышишь и видишь только ты.";
		return switch (iskorka.place().kind()) {
			case UNKNOWN -> "Адрес этого места неизвестен, поэтому Искорку здесь включить нельзя.";
			case PROTOTYPE -> talk;
			case WORLD -> iskorka.on() ? "Включена в этом мире. " + talk : "Здесь выключена.\n\nПеред первым включением я сделаю копию мира. " + first();
			case SERVER -> !iskorka.on() ? "Здесь выключена.\n\nНа сервере Искорка действует от твоего имени и только теми командами, которые тебе разрешены. Содержимое сундуков отмена там не вернёт, о таком она спросит заранее. "
				+ "Спроси владельца сервера, не против ли он. " + first()
				: "Включена на этом сервере. " + talk + "\n\n" + ("view".equals(iskorka.mode()) ? "Прав менять мир у тебя здесь нет, поэтому она только разговаривает и подсказывает." : "Она может менять мир твоими командами.");
		};
	}

	private static String first() {
		return "Речь и просьбы уходят в ChatGPT через твою подписку Codex. В первый раз скачается около 100 МБ, это минута-две.";
	}

	@Override
	public void tick() {
		if (!shown.equals(body())) rebuildWidgets();
	}

	/** Иначе одиночный мир замрёт и копия не сделается. */
	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
