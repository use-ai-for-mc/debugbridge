package com.debugbridge.fabric119.mixin;

import com.debugbridge.fabric119.DebugBridgeMod;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LocalPlayer.class)
public class LocalPlayerCommandMixin {
    @Inject(method = "command(Ljava/lang/String;)V", at = @At("HEAD"), cancellable = true)
    private void debugbridge$onCommand(String command, CallbackInfo ci) {
        if (DebugBridgeMod.handleLocalSlashCommand(command)) {
            ci.cancel();
        }
    }

    @Inject(
            method = "command(Ljava/lang/String;Lnet/minecraft/network/chat/Component;)V",
            at = @At("HEAD"),
            cancellable = true)
    private void debugbridge$onCommandPreview(String command, Component preview, CallbackInfo ci) {
        if (DebugBridgeMod.handleLocalSlashCommand(command)) {
            ci.cancel();
        }
    }
}
