package com.debugbridge.fabric12111.mixin;

import com.debugbridge.core.lifecycle.AbstractDebugBridgeMod;
import com.debugbridge.fabric12111.DebugBridgeMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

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
                if (mc.gui != null && mc.gui.getChat() != null) {
                    mc.gui.getChat().addRecentChat(AbstractDebugBridgeMod.sanitizeRecentChatEntry(trimmed));
                }
            }
            ci.cancel();
        }
    }
}
