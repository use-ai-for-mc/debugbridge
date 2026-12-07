package com.debugbridge.core.protocol.dto;

/**
 * Wire shape for a visible or interactive widget inside {@link ScreenInspectDto#widgets}.
 */
public final class ScreenWidgetDto {
    public String type;
    public int x;
    public int y;
    public int width;
    public int height;
    public String message;
    public Boolean active;
    public Boolean visible;
    public Boolean focused;
}
