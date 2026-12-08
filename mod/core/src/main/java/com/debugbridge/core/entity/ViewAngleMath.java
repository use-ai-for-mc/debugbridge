package com.debugbridge.core.entity;

public final class ViewAngleMath {
    private ViewAngleMath() {}

    /**
     * Returns angle in degrees [0.0, 180.0] (rounded to 0.1 deg) between the player's
     * look vector and the vector from the player's eye position to the target center.
     */
    public static double angleFromCrosshairDeg(
            double lookX, double lookY, double lookZ, double dx, double dy, double dz) {
        double lookLen = Math.sqrt(lookX * lookX + lookY * lookY + lookZ * lookZ);
        double targetLen = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (lookLen < 1.0e-9 || targetLen < 1.0e-9) {
            return 0.0;
        }
        double cos = (lookX * dx + lookY * dy + lookZ * dz) / (lookLen * targetLen);
        double clamped = Math.max(-1.0, Math.min(1.0, cos));
        return Math.round(Math.toDegrees(Math.acos(clamped)) * 10.0) / 10.0;
    }
}
