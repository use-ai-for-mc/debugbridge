package com.debugbridge.fabric119.mixin;

import com.debugbridge.core.command.DebugBridgeBrigadierCommands;
import com.debugbridge.fabric119.DebugBridgeMod;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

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
}
