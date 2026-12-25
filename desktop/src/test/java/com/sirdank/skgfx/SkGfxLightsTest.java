package com.sirdank.skgfx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SkGfxLightsTest {
    private static final double FRAME = 1 / 60.0;

    private static SkGfxLights.Light lamp(double x) {
        return new SkGfxLights.Light((float) x, 0f, -10f, 1f, 1f, 1f, 5f);
    }

    private static float at(List<SkGfxLights.Light> shown, double x) {
        for (SkGfxLights.Light l : shown) if (Math.abs(l.x - x) < 0.01) return l.r;
        return 0f;
    }

    @Test
    void lampsAreAtFullStrengthFromTheStartAndAfterAGap() {
        SkGfxLights.Fader fader = new SkGfxLights.Fader(6);
        assertEquals(1f, at(fader.next(List.of(lamp(0)), Double.MAX_VALUE), 0));
        assertEquals(1f, at(fader.next(List.of(lamp(8)), 2), 8));
    }

    @Test
    void aLampComesAndGoesGraduallyAndMovesWithTheCamera() {
        SkGfxLights.Fader fader = new SkGfxLights.Fader(6);
        fader.next(List.of(lamp(0)), Double.MAX_VALUE);
        float last = 0f;
        for (int i = 1; i <= 30; i++) {
            float now = at(fader.next(List.of(lamp(i * 0.1), lamp(6 + i * 0.1)), FRAME), 6 + i * 0.1);
            assertTrue(now >= last && now - last < 0.1f, "step " + (now - last));
            last = now;
        }
        assertEquals(1f, last);
        for (int i = 31; i <= 60; i++) {
            List<SkGfxLights.Light> shown = fader.next(List.of(lamp(i * 0.1)), FRAME);
            assertEquals(1f, at(shown, i * 0.1));
            float now = at(shown, 6 + i * 0.1);
            assertTrue(now <= last && last - now < 0.1f, "step " + (last - now));
            last = now;
        }
        assertEquals(0f, last);
    }

    @Test
    void neverMoreThanThereIsRoomForAndTheNearestWinInTheEnd() {
        SkGfxLights.Fader fader = new SkGfxLights.Fader(2);
        fader.next(List.of(lamp(10), lamp(20)), Double.MAX_VALUE);
        List<SkGfxLights.Light> lamps = new ArrayList<>(List.of(lamp(10), lamp(20), lamp(0), lamp(3)));
        List<SkGfxLights.Light> shown = List.of();
        for (int i = 0; i < 60; i++) {
            shown = fader.next(lamps, FRAME);
            assertTrue(shown.size() <= 2);
        }
        assertEquals(1f, at(shown, 0));
        assertEquals(1f, at(shown, 3));
    }
}
