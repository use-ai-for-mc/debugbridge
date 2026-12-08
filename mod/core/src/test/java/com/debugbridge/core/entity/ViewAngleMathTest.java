package com.debugbridge.core.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ViewAngleMathTest {

    @Test
    void computesExpectedAnglesFromCrosshair() {
        assertEquals(0.0, ViewAngleMath.angleFromCrosshairDeg(0, 0, 1, 0, 0, 5));
        assertEquals(90.0, ViewAngleMath.angleFromCrosshairDeg(0, 0, 1, 5, 0, 0));
        assertEquals(180.0, ViewAngleMath.angleFromCrosshairDeg(0, 0, 1, 0, 0, -5));

        double rad575 = Math.toRadians(57.5);
        assertEquals(57.5, ViewAngleMath.angleFromCrosshairDeg(0, 0, 1, Math.sin(rad575), 0, Math.cos(rad575)));

        double rad136 = Math.toRadians(136.0);
        assertEquals(136.0, ViewAngleMath.angleFromCrosshairDeg(0, 0, 1, Math.sin(rad136), 0, Math.cos(rad136)));
    }

    @Test
    void handlesZeroLengthVectorsSafely() {
        assertEquals(0.0, ViewAngleMath.angleFromCrosshairDeg(0, 0, 0, 1, 2, 3));
        assertEquals(0.0, ViewAngleMath.angleFromCrosshairDeg(0, 0, 1, 0, 0, 0));
    }
}
