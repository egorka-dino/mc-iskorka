package dev.iskorka.mixin.client;

import dev.iskorka.client.ServerSpot;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.TransferState;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Настоящий адрес подключения: сервер может перебросить игрока на другой, а разрешение Искорке дано только этому. */
@Mixin(ConnectScreen.class)
abstract class ConnectScreenMixin {
	@Inject(method = "startConnecting", at = @At("HEAD"))
	private static void iskorka$address(Screen parent, Minecraft minecraft, ServerAddress address, ServerData data, boolean quickPlay, TransferState transfer, CallbackInfo ci) {
		ServerSpot.connecting(address);
	}
}
