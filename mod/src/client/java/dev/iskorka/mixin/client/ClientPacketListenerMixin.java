package dev.iskorka.mixin.client;

import dev.iskorka.client.CommandPipe;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundCommandSuggestionsPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Ответы на наши метки «команда закончилась» не должны попасть в подсказки, которые хозяин видит в чате. */
@Mixin(ClientPacketListener.class)
abstract class ClientPacketListenerMixin {
	@Inject(method = "handleCommandSuggestions", at = @At("HEAD"), cancellable = true)
	private void iskorka$fence(ClientboundCommandSuggestionsPacket packet, CallbackInfo ci) {
		if (packet.id() < CommandPipe.FIRST_FENCE) return;
		Minecraft.getInstance().execute(() -> CommandPipe.answered(packet.id()));
		ci.cancel();
	}
}
