package dev.iskorka.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/** Строка состояния и подсказки поверх игры. */
final class Overlay {
	private static final int NOTICE_MILLIS = 9000;
	private static final int BLUE = 0xC0204060, RED = 0xC0801818;
	private final IskorkaClient owner;
	private String notice = "";
	private boolean alarm;
	private long until;

	Overlay(IskorkaClient owner) {
		this.owner = owner;
	}

	void notice(String text, boolean alarm) {
		notice = text;
		this.alarm = alarm;
		until = System.currentTimeMillis() + NOTICE_MILLIS;
	}

	void clear() {
		until = 0;
	}

	void draw(GuiGraphicsExtractor g) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null || mc.gui.screen() instanceof IskorkaScreen) return;
		// Слева: посередине игра рисует полосы здоровья визера и дракона.
		int w = g.guiWidth(), y = 6;
		if (owner.on() || owner.busy()) {
			String label;
			int color;
			switch (owner.state()) {
				case "listening" -> { label = "● слушает"; color = 0xFFFF6B6B; }
				case "thinking" -> { label = "● думает"; color = 0xFFFFD166; }
				case "building" -> { label = "● строит"; color = 0xFFFFA94D; }
				case "speaking" -> { label = "● говорит"; color = 0xFF63E6FF; }
				case "offline" -> { label = !owner.problem().isEmpty() ? "● Искорка не запустилась" : owner.progress().isEmpty() ? "● Искорка просыпается" : "● " + owner.progress(); color = 0xFFCCCCCC; }
				default -> { label = "Искорка: зажми " + owner.talkKey(); color = 0xFFB8E8FF; }
			}
			line(g, mc, label, y, color);
			y += 13;
			if (!owner.heard().isEmpty() && !owner.state().equals("idle")) {
				line(g, mc, "Ты: " + tail(owner.heard(), 60), y, 0xFFFFFFFF);
				y += 13;
			}
		}
		if (System.currentTimeMillis() < until) box(g, mc, notice, w, alarm ? RED : BLUE);
		else if (!owner.problem().isEmpty()) box(g, mc, owner.problem(), w, RED);
	}

	private static void box(GuiGraphicsExtractor g, Minecraft mc, String text, int w, int color) {
		int width = Math.min(320, w - 20), x = (w - width) / 2, y = 34;
		Component c = Component.literal(text);
		g.fill(x, y, x + width, y + mc.font.split(c, width - 8).size() * 9 + 8, color);
		g.textWithWordWrap(mc.font, c, x + 4, y + 4, width - 8, 0xFFFFFFFF);
	}

	private static void line(GuiGraphicsExtractor g, Minecraft mc, String text, int y, int color) {
		int tw = mc.font.width(text), x = 8;
		g.fill(x - 4, y - 2, x + tw + 4, y + 10, 0x90000000);
		g.text(mc.font, text, x, y, color);
	}

	private static String tail(String s, int n) {
		return s.length() <= n ? s : "…" + s.substring(s.length() - n);
	}
}
