package com.sirdank.skgfx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

public class SkGfxPacerTest {
    @Test
    public void aMenuThatRunsFastDoesNotLockGenerationOutOfASlowerZone() {
        SkGfxPacer pacer = new SkGfxPacer();
        for (int i = 0; i < 60; i++) assertTrue(pacer.frameTime(5_000_000L), "menu frame " + i);
        assertEquals(5_000_000.0, pacer.interval(), 1.0);
        // Entering the zone: a steady 20 ms. The first frames look like hitches against a 5 ms
        // interval...
        for (int i = 0; i < SkGfxPacer.REGIME_FRAMES; i++) assertFalse(pacer.frameTime(20_000_000L), "hitch " + i);
        // ...then the new rhythm is the interval and generation can follow it again.
        assertEquals(20_000_000.0, pacer.interval(), 1.0);
        assertTrue(pacer.frameTime(20_000_000L));
        assertTrue(pacer.frameTime(21_000_000L));
    }

    @Test
    public void aSingleHitchStillDoesNotChangeTheInterval() {
        SkGfxPacer pacer = new SkGfxPacer();
        for (int i = 0; i < 30; i++) pacer.frameTime(8_000_000L);
        assertFalse(pacer.frameTime(60_000_000L));
        assertFalse(pacer.frameTime(250_000_000L), "longer than a hitch is never a new rhythm");
        assertEquals(8_000_000.0, pacer.interval(), 1.0);
        assertTrue(pacer.frameTime(8_000_000L));
        // Hitches interrupted by a normal frame do not add up to a new rhythm either.
        for (int round = 0; round < 10; round++) {
            pacer.frameTime(30_000_000L);
            pacer.frameTime(30_000_000L);
            assertTrue(pacer.frameTime(8_000_000L));
        }
        assertEquals(8_000_000.0, pacer.interval(), 100_000.0);
    }

    @Test
    public void everyRealFrameIsShownWhateverTheMultiplier() {
        for (double m : new double[] {1.2, 1.35, 1.5, 1.9, 2.0, 2.7, 3.0, 3.4, 4.0}) {
            SkGfxPacer pacer = new SkGfxPacer();
            int shown = 0, frames = 1000;
            for (int i = 0; i < frames; i++) {
                double[] phases = pacer.phases(m);
                assertEquals(1.0, phases[phases.length - 1], 0.0, "ends with the real frame at " + m);
                assertTrue(phases.length <= Math.ceil(m), "at " + m);
                shown += phases.length;
            }
            assertEquals(m, (double) shown / frames, 0.01, "average at " + m);
        }
    }

    @Test
    public void adaptiveModeStopsAtThreeGeneratedFramesPerRealOne() {
        int most = SkGfxPacer.MAX_ADAPTIVE;
        assertEquals(4.0, SkGfxPacer.multiplier(120.0 / 16, most, most, true), 0.0);
        assertEquals(3.0, SkGfxPacer.multiplier(120.0 / 41, most, most, true), 0.0, "near a whole one: even");
        assertEquals(1.5, SkGfxPacer.multiplier(120.0 / 80, most, most, true), 1e-9);
        assertEquals(0.0, SkGfxPacer.multiplier(120.0 / 110, most, most, true), 0.0, "nothing worth adding");
        assertEquals(2.0, SkGfxPacer.multiplier(120.0 / 30, most, 2, true), 0.0, "held back");
        assertEquals(0.0, SkGfxPacer.multiplier(120.0 / 30, most, 1, true), 0.0, "stopped");
        assertEquals(1.1, SkGfxPacer.multiplier(1.1, 6, 6, false), 1e-9, "a fixed one is taken as asked");
    }

    private interface Game {
        /** Milliseconds a frame takes with this many frames shown per real one. */
        double frame(int burst, int index);
    }

    /** The frames shown per real one at the end, and in {@code shares[0]} the share of frames that had generation. */
    private static int play(SkGfxPacer.Governor governor, Game game, int wanted, int frames, double[] shares) {
        int generated = 0;
        for (int i = 0; i < frames; i++) {
            int burst = Math.min(wanted, governor.limit());
            if (burst > 1) generated++;
            governor.frame((long) (game.frame(burst, i) * 1e6), burst > 1 ? burst : 0);
        }
        if (shares != null) shares[0] = (double) generated / frames;
        return Math.min(wanted, governor.limit());
    }

    @Test
    public void generationThatCostsNothingKeepsGoing() {
        double[] share = new double[1];
        int burst = play(new SkGfxPacer.Governor(), (n, i) -> 25 + (i % 5) * 0.4, 3, 4000, share);
        assertEquals(3, burst);
        assertTrue(share[0] > 0.98, "one measurement at the start: " + share[0]);
    }

    @Test
    public void generationThatCostsRealFramesIsCutBackOrStopped() {
        SkGfxPacer.Governor governor = new SkGfxPacer.Governor();
        // Waiting in the swap of a game that never sleeps: every frame shown makes the frame longer.
        double[] share = new double[1];
        play(governor, (n, i) -> 10 * n, 4, 20_000, share);
        assertTrue(share[0] < 0.05, "stopped, and seldom tried again: " + share[0]);
        // One extra frame fits, two do not.
        assertEquals(2, play(new SkGfxPacer.Governor(), (n, i) -> n > 2 ? 28 : 25.5, 3, 300, null));
    }

    @Test
    public void framesThatOnlyBecomeUnevenStopGenerationToo() {
        SkGfxPacer.Governor governor = new SkGfxPacer.Governor();
        // A full GPU: the same average, but the driver lets frames through in bunches.
        double[] share = new double[1];
        play(governor, (n, i) -> n > 1 ? (i % 5 == 0 ? 63 : 3) : 15, 2, 4000, share);
        assertTrue(share[0] < 0.05, "share " + share[0]);
    }

    @Test
    public void aHeavierSceneIsNotBlamedOnGeneration() {
        SkGfxPacer.Governor governor = new SkGfxPacer.Governor();
        assertEquals(3, play(governor, (n, i) -> 20, 3, 500, null));
        double[] share = new double[1];
        assertEquals(3, play(governor, (n, i) -> 30, 3, 500, share));
        assertEquals(30e6, governor.base(), 1e5);
        assertTrue(share[0] > 0.9, "one measurement: " + share[0]);
        // More than twice as heavy looks uneven against the old scene, not against the new one.
        assertEquals(3, play(governor, (n, i) -> 70, 3, 500, null));
        // And back: the lighter scene is the new measure.
        play(governor, (n, i) -> 20, 3, 500, null);
        assertEquals(20e6, governor.base(), 1e5);
    }

    /** Waits in the swap between three frames, in a game capped at 25 ms: {average ms, share generated} of the last. */
    private static double[] waiting(double work, int frames) {
        SkGfxPacer pacer = new SkGfxPacer();
        double sum = 0;
        int generated = 0;
        for (int i = 0; i < frames; i++) {
            int burst = Math.min(3, pacer.limit());
            double waits = burst > 1 ? (burst - 1) * pacer.spacing(burst) / 1e6 : 0;
            double ms = Math.max(25, work + waits);
            pacer.frameTime((long) (ms * 1e6));
            pacer.govern((long) (ms * 1e6), burst > 1 ? burst : 0, true);
            if (i < frames / 2) continue;
            sum += ms;
            if (burst == 3) generated++;
        }
        return new double[] {sum / (frames - frames / 2), generated / (frames - frames / 2.0)};
    }

    @Test
    public void waitsShrinkToFitACappedGameInsteadOfCostingItFrames() {
        for (double work : new double[] {4, 8.3, 9, 11}) {
            double[] result = waiting(work, 2000);
            assertTrue(result[0] < 25.6, work + " ms of work: " + result[0]);
            assertTrue(result[1] > 0.95, work + " ms of work, generated " + result[1]);
        }
        double[] busy = waiting(25, 4000);
        assertTrue(busy[0] < 25.6 && busy[1] < 0.05, "a game with no time to spare: " + busy[0] + ", " + busy[1]);
    }

    @Test
    public void aFewHitchesDoNotStopGeneration() {
        assertEquals(3, play(new SkGfxPacer.Governor(), (n, i) -> i % 40 == 0 ? 60 : 20, 3, 2000, null));
    }

    /** Plays a game whose frames take {@code work} ms and at least {@code cap} ms, with every frame late. */
    private static SkGfxPacer hold(double work, double cap, int frames) {
        SkGfxPacer pacer = new SkGfxPacer();
        java.util.Random random = new java.util.Random(1);
        long held = 0;
        for (int i = 0; i < frames; i++) {
            long dt = (long) (Math.max(cap, work + held / 1e6 + random.nextGaussian()) * 1e6);
            pacer.frameTime(dt);
            pacer.learnHold(dt, held);
            pacer.presented(0, false, false);
            held = i % 32 == 31 ? 0 : pacer.hold();
        }
        return pacer;
    }

    @Test
    public void onlyAGameThatSleepsIsHeld() {
        long sleeping = hold(8, 25, 600).hold();
        assertTrue(sleeping > 12_000_000L, "a game with 17 ms to spare: " + sleeping);
        int heldLong = 0;
        for (int frames = 600; frames < 1600; frames += 25)
            if (hold(25, 0, frames).hold() > 0) heldLong++;
        assertTrue(heldLong <= 8, "a game that never sleeps is only tried now and then: " + heldLong + " of 40");
    }

    @Test
    public void spinMarginFollowsTheTimerButStaysBounded() {
        // Precise timers still spin a little; a macOS-like 3 ms overshoot spins a bit more than that.
        assertEquals(1_000_000L, SkGfxPacer.spinMargin(0));
        long mac = SkGfxPacer.spinMargin(3_000_000L);
        assertTrue(mac > 3_000_000L && mac < 5_000_000L, "macOS-like: " + mac);
        // A Windows-like 15.6 ms timer period would mean spinning the whole wait: capped so it can
        // still sleep a long wait.
        assertEquals(12_000_000L, SkGfxPacer.spinMargin(15_600_000L));
        assertTrue(SkGfxPacer.spinMargin(5_000_000L) > SkGfxPacer.spinMargin(2_000_000L));
    }

    @Test
    public void propertyValuesThatAreNotFiniteNumbersAreIgnored() {
        assertEquals(2.0, SkGfxPacer.finiteOr(null, 2.0));
        assertEquals(2.0, SkGfxPacer.finiteOr("NaN", 2.0));
        assertEquals(2.0, SkGfxPacer.finiteOr("Infinity", 2.0));
        assertEquals(2.0, SkGfxPacer.finiteOr("-Infinity", 2.0));
        assertEquals(2.0, SkGfxPacer.finiteOr("fast", 2.0));
        assertEquals(1.5, SkGfxPacer.finiteOr(" 1.5 ", 2.0));
    }

    @Test
    public void aWindowedGameUsesTheRefreshRateOfTheMonitorItIsOn() {
        int[][] monitors = {{0, 0, 1920, 1080}, {1920, 0, 2560, 1440}};
        assertEquals(0, SkGfxPacer.bestMonitor(100, 100, 1280, 720, monitors));
        assertEquals(1, SkGfxPacer.bestMonitor(2000, 50, 1280, 720, monitors));
        // Straddling the two: the one with more of the window.
        assertEquals(1, SkGfxPacer.bestMonitor(1500, 0, 1280, 720, monitors));
        assertEquals(0, SkGfxPacer.bestMonitor(800, 0, 1280, 720, monitors));
        // Left of the first monitor (negative coordinates) or nowhere: none, the caller falls back to
        // the primary.
        assertEquals(-1, SkGfxPacer.bestMonitor(-5000, 0, 800, 600, monitors));
        assertEquals(
                0,
                SkGfxPacer.bestMonitor(-700, 0, 800, 600, new int[][] {{-1920, 0, 1920, 1080}, {0, 0, 1920, 1080}}),
                "a monitor to the left of the origin is found too");
        assertEquals(-1, SkGfxPacer.bestMonitor(0, 0, 0, 0, monitors), "an empty window overlaps nothing");
    }
}
