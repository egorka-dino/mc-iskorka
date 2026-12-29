package dev.iskorka;

import java.util.Locale;
import java.util.regex.Pattern;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

/** Как к Искорке обращаются в чате и как она там отвечает. */
public final class Talk {
	private static final Pattern CALL = Pattern.compile("^искорка(?![\\p{L}\\d]).*", Pattern.DOTALL);

	private Talk() {}

	public static boolean toIskorka(String chat) {
		return CALL.matcher(chat.strip().toLowerCase(Locale.ROOT)).matches();
	}

	public static Component says(String text) {
		return line("<Искорка> ", text);
	}

	/** Ответ при нескольких игроках: сразу видно, кому он. */
	public static Component says(String to, String text) {
		return line("<Искорка → " + to + "> ", text);
	}

	private static Component line(String who, String text) {
		return Component.literal(who).withStyle(ChatFormatting.AQUA).append(Component.literal(text).withStyle(ChatFormatting.WHITE));
	}
}
