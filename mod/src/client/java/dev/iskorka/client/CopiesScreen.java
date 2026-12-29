package dev.iskorka.client;

import dev.iskorka.world.WorldBackup;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.FrameLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;
import org.slf4j.LoggerFactory;

/** Копия возвращается отдельным миром: нынешний остаётся нетронутым, и выбирать между ними можно спокойно. */
final class CopiesScreen extends Screen {
	/** Больше на экран не помещается; остальные лежат в папке. */
	private static final int SHOWN = 6;
	private final Screen back;
	private final Path dir;
	private final String world;
	private String text;
	private boolean busy;

	CopiesScreen(Screen back, Path dir, String world) {
		super(Component.literal("Копии мира"));
		this.back = back;
		this.dir = dir;
		this.world = world;
		text = WorldBackup.list(dir).isEmpty() ? "Копий этого мира пока нет." : "Выбери копию. Она появится в списке одиночных миров рядом с нынешним миром, сам он не изменится.";
	}

	@Override
	protected void init() {
		LinearLayout all = LinearLayout.vertical().spacing(8);
		all.defaultCellSetting().alignHorizontallyCenter();
		all.addChild(new MultiLineTextWidget(Component.literal(text), font).setMaxWidth(Math.min(360, width - 40)).setCentered(true));
		LinearLayout buttons = all.addChild(LinearLayout.vertical().spacing(4));
		List<String> names = WorldBackup.list(dir);
		// Копию до первого включения показываем всегда, даже если свежих много.
		List<String> shown = names.size() <= SHOWN ? names : java.util.stream.Stream.concat(names.stream().limit(SHOWN - 1), names.stream().skip(SHOWN - 1).filter(WorldBackup::isFirst).limit(1)).toList();
		for (String name : shown) buttons.addChild(Button.builder(Component.literal(title(name)), b -> restore(name)).width(240).build()).active = !busy;
		buttons.addChild(Button.builder(Component.literal("Назад"), b -> onClose()).width(240).build());
		all.arrangeElements();
		FrameLayout.centerInRectangle(all, getRectangle());
		all.visitWidgets(this::addRenderableWidget);
	}

	private static String title(String name) {
		String[] when = WorldBackup.time(name).split("_");
		return when[0].substring(8) + "." + when[0].substring(5, 7) + " в " + when[1].substring(0, 5).replace('-', ':') + (WorldBackup.isFirst(name) ? ", до включения Искорки" : "");
	}

	private void restore(String name) {
		busy = true;
		text = "Возвращаю…";
		rebuildWidgets();
		Path saves = minecraft.getLevelSource().getBaseDir();
		CompletableFuture.supplyAsync(() -> {
			try {
				String folder = world + "-" + WorldBackup.time(name);
				for (int i = 2; Files.exists(saves.resolve(folder)); i++) folder = world + "-" + WorldBackup.time(name) + "-" + i;
				WorldBackup.clone(dir.resolve(name), saves.resolve(folder));
				try (var access = minecraft.getLevelSource().createAccess(folder)) {
					access.renameLevel(world + ", копия " + title(name));
				}
				return folder;
			} catch (Exception e) {
				throw new IllegalStateException(e);
			}
		}, Util.ioPool()).whenComplete((folder, e) -> minecraft.execute(() -> {
			busy = false;
			if (e != null) LoggerFactory.getLogger("iskorka-client").error("Копия не возвращена", e);
			text = e == null ? "Готово. Выйди в главное меню и открой «" + world + ", копия " + title(name) + "»." : "Не вышло вернуть копию. Она цела и лежит в папке " + dir.resolve(name);
			if (minecraft.gui.screen() == this) rebuildWidgets();
		}));
	}

	@Override
	public void onClose() {
		minecraft.gui.setScreen(back);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
