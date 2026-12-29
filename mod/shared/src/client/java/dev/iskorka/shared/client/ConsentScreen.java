package dev.iskorka.shared.client;

import java.util.function.Consumer;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.FrameLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Куда уйдёт голос — до того, как микрофон включится в первый раз. Закрыть экран означает «нет». */
final class ConsentScreen extends Screen {
	private final String text;
	private final Consumer<Boolean> answer;

	ConsentScreen(String server, String key, Consumer<Boolean> answer) {
		super(Component.literal("Говорить с Искоркой голосом?"));
		this.answer = answer;
		text = "Пока ты держишь " + key + ", твой голос уходит на сервер " + server + ", а оттуда в OpenAI: там его превращают в слова и готовят ответ.\n\n"
			+ "Ответ Искорки услышат игроки рядом с тобой. Звук мод не записывает. Слова Искорка может запомнить: они лежат на сервере, прочитать их может его владелец, стереть — ты, если скажешь «забудь всё». Что делает со звуком и словами OpenAI, решают её правила.\n\n"
			+ "Если ты ещё не взрослый, спроси сначала родителей. Без голоса тоже можно: пиши в чат «Искорка, …», эти слова тоже уходят в OpenAI.";
	}

	@Override
	protected void init() {
		LinearLayout all = LinearLayout.vertical().spacing(10);
		all.defaultCellSetting().alignHorizontallyCenter();
		all.addChild(new MultiLineTextWidget(title, font).setCentered(true));
		all.addChild(new MultiLineTextWidget(Component.literal(text), font).setMaxWidth(Math.min(340, width - 40)));
		LinearLayout buttons = all.addChild(LinearLayout.horizontal().spacing(8));
		buttons.addChild(Button.builder(Component.literal("Согласиться"), b -> close(true)).width(130).build());
		buttons.addChild(Button.builder(Component.literal("Не включать"), b -> close(false)).width(130).build());
		all.arrangeElements();
		FrameLayout.centerInRectangle(all, getRectangle());
		all.visitWidgets(this::addRenderableWidget);
	}

	private void close(boolean yes) {
		minecraft.gui.setScreen(null);
		answer.accept(yes);
	}

	@Override
	public void onClose() {
		close(false);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
