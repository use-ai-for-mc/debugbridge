package com.debugbridge.fabric12111.mixin;

import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(AbstractContainerScreen.class)
public interface AbstractContainerScreenAccessor {
    @Accessor("leftPos")
    int debugbridge$getLeftPos();

    @Accessor("topPos")
    int debugbridge$getTopPos();

    @Accessor("imageWidth")
    int debugbridge$getImageWidth();

    @Accessor("imageHeight")
    int debugbridge$getImageHeight();

    @Accessor("hoveredSlot")
    Slot debugbridge$getHoveredSlot();
}
