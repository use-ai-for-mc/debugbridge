package com.debugbridge.fabric261;

import com.debugbridge.core.protocol.dto.ItemStackDto;
import com.debugbridge.core.protocol.dto.ScreenInspectDto;
import com.debugbridge.core.protocol.dto.ScreenWidgetDto;
import com.debugbridge.core.protocol.dto.SlotDto;
import com.debugbridge.core.screen.ScreenInspectProvider;
import com.debugbridge.fabric261.mixin.AbstractContainerScreenAccessor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

public class Minecraft261ScreenInspectProvider implements ScreenInspectProvider {

    private static final int MAX_WIDGET_DEPTH = 5;
    private static final int MAX_WIDGETS = 250;

    @Override
    public ScreenInspectDto inspectCurrentScreen() throws Exception {
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) {
            return collectCurrentScreen(mc);
        }

        CompletableFuture<ScreenInspectDto> future = new CompletableFuture<>();
        mc.execute(() -> {
            try {
                future.complete(collectCurrentScreen(mc));
            } catch (Exception e) {
                future.completeExceptionally(e);
            }
        });
        return future.get(2, TimeUnit.SECONDS);
    }

    private ScreenInspectDto collectCurrentScreen(Minecraft mc) {
        ScreenInspectDto dto = new ScreenInspectDto();
        Screen screen = mc.screen;
        if (screen == null) {
            dto.open = false;
            return dto;
        }
        dto.open = true;
        dto.type = screen.getClass().getName();
        dto.title = screen.getTitle().getString();
        dto.width = screen.width;
        dto.height = screen.height;
        if (mc.getWindow() != null) {
            dto.guiScale = (int) mc.getWindow().getGuiScale();
            if (mc.mouseHandler != null
                    && mc.getWindow().getScreenWidth() > 0
                    && mc.getWindow().getScreenHeight() > 0) {
                dto.mouseX = (int) (mc.mouseHandler.xpos()
                        * (double) screen.width
                        / (double) mc.getWindow().getScreenWidth());
                dto.mouseY = (int) (mc.mouseHandler.ypos()
                        * (double) screen.height
                        / (double) mc.getWindow().getScreenHeight());
            }
        }

        List<ScreenWidgetDto> widgets = new ArrayList<>();
        Set<GuiEventListener> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        collectWidgets(screen.children(), widgets, visited, 0);
        if (!widgets.isEmpty()) {
            dto.widgets = widgets;
        }

        if (screen instanceof AbstractContainerScreen<?> cs) {
            AbstractContainerMenu menu = cs.getMenu();
            AbstractContainerScreenAccessor acc = (AbstractContainerScreenAccessor) cs;
            int leftPos = acc.debugbridge$getLeftPos();
            int topPos = acc.debugbridge$getTopPos();
            Slot hovered = acc.debugbridge$getHoveredSlot();
            dto.menuClass = menu.getClass().getName();
            dto.leftPos = leftPos;
            dto.topPos = topPos;
            dto.imageWidth = acc.debugbridge$getImageWidth();
            dto.imageHeight = acc.debugbridge$getImageHeight();
            int slotCount = menu.getItems().size();
            List<SlotDto> slots = new ArrayList<>(slotCount);
            for (int i = 0; i < slotCount; i++) {
                Slot slot = menu.getSlot(i);
                if (hovered != null && slot == hovered) {
                    dto.hoveredSlot = i;
                }
                SlotDto s = new SlotDto();
                s.idx = i;
                s.containerSlot = slot.getContainerSlot();
                s.x = leftPos + slot.x;
                s.y = topPos + slot.y;
                s.active = slot.isActive();
                s.container = slot.container.getClass().getName();
                ItemStack stack = slot.getItem();
                if (!stack.isEmpty()) {
                    ItemStackDto item = new ItemStackDto();
                    item.itemId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
                    item.count = stack.getCount();
                    if (stack.isDamageableItem()) {
                        item.damage = stack.getDamageValue();
                        item.maxDamage = stack.getMaxDamage();
                    }
                    if (stack.has(DataComponents.CUSTOM_NAME)) {
                        item.name = stack.getHoverName().getString();
                    }
                    s.item = item;
                }
                slots.add(s);
            }
            dto.slots = slots;
        }
        return dto;
    }

    private static void collectWidgets(
            List<? extends GuiEventListener> children,
            List<ScreenWidgetDto> out,
            Set<GuiEventListener> visited,
            int depth) {
        if (children == null || depth > MAX_WIDGET_DEPTH || out.size() >= MAX_WIDGETS) {
            return;
        }
        for (GuiEventListener child : children) {
            if (child == null || !visited.add(child)) {
                continue;
            }
            if (child instanceof AbstractWidget w) {
                ScreenWidgetDto wd = new ScreenWidgetDto();
                wd.type = w.getClass().getName();
                wd.x = w.getX();
                wd.y = w.getY();
                wd.width = w.getWidth();
                wd.height = w.getHeight();
                wd.message = w.getMessage() != null ? w.getMessage().getString() : "";
                wd.active = w.active;
                wd.visible = w.visible;
                wd.focused = w.isFocused();
                out.add(wd);
                if (out.size() >= MAX_WIDGETS) {
                    return;
                }
            }
            if (child instanceof ContainerEventHandler container && depth < MAX_WIDGET_DEPTH) {
                collectWidgets(container.children(), out, visited, depth + 1);
                if (out.size() >= MAX_WIDGETS) {
                    return;
                }
            }
        }
    }
}
