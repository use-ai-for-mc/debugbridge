package com.debugbridge.fabric262.mixin;

import com.debugbridge.core.lifecycle.AbstractDebugBridgeMod;
import com.debugbridge.fabric262.DebugBridgeMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts {@code /debugbridge} right at chat input submission so pairing codes
 * are never sent over the network.
 */
@Mixin(ChatScreen.class)
public class ChatScreenCommandMixin {
    @Inject(method = "handleChatInput", at = @At("HEAD"), cancellable = true)
    private void debugbridge$onChatInput(String message, boolean addToRecent, CallbackInfo ci) {
        if (message == null) return;
        String trimmed = message.trim();
        if (!trimmed.startsWith("/")) return;
        if (DebugBridgeMod.handleLocalSlashCommand(trimmed.substring(1))) {
            if (addToRecent) {
                Minecraft mc = Minecraft.getInstance();
                if (mc.gui != null && mc.gui.hud != null && mc.gui.hud.getChat() != null) {
                    mc.gui.hud.getChat().addRecentChat(AbstractDebugBridgeMod.sanitizeRecentChatEntry(trimmed));
                }
            }
            ci.cancel();
        }
    }
}
