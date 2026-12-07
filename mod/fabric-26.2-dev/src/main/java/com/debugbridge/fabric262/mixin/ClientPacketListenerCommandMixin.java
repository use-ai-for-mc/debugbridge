package com.debugbridge.fabric262.mixin;

import com.debugbridge.core.command.DebugBridgeBrigadierCommands;
import com.debugbridge.fabric262.DebugBridgeMod;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Registers the {@code /debugbridge} Brigadier command tree into the client's
 * {@link ClientPacketListener} command dispatcher (for proper syntax coloring and
 * Tab completion) and intercepts any programmatic/click-event command execution.
 */
@Mixin(ClientPacketListener.class)
public class ClientPacketListenerCommandMixin {
    @Inject(method = "<init>", at = @At("TAIL"))
    private void debugbridge$onInit(CallbackInfo ci) {
        DebugBridgeBrigadierCommands.register(
                ((ClientPacketListener) (Object) this).getCommands(), DebugBridgeMod::getInstance);
    }

    @Inject(method = "handleCommands", at = @At("TAIL"))
    private void debugbridge$onHandleCommands(ClientboundCommandsPacket packet, CallbackInfo ci) {
        DebugBridgeBrigadierCommands.register(
                ((ClientPacketListener) (Object) this).getCommands(), DebugBridgeMod::getInstance);
    }

    @Inject(method = "sendCommand", at = @At("HEAD"), cancellable = true)
    private void debugbridge$onSendCommand(String command, CallbackInfo ci) {
        if (DebugBridgeMod.handleLocalSlashCommand(command)) {
            ci.cancel();
        }
    }

    @Inject(method = "sendUnattendedCommand", at = @At("HEAD"), cancellable = true)
    private void debugbridge$onSendUnattendedCommand(String command, Screen screen, CallbackInfo ci) {
        if (DebugBridgeMod.handleLocalSlashCommand(command)) {
            ci.cancel();
        }
    }
}
