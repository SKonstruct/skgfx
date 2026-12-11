package com.sirdank.skgfx;

/**
 * Frames to show per real frame, for any multiplier. Time is in real-frame intervals (previous
 * frame at 0, the new one at 1); outputs sit on a grid {@code 1/m} apart, each a mix of the two
 * frames weighted by its position (1.0 is the real frame). 2x gives 0.5, 1.0; 3x gives 1/3, 2/3,
 * 1.0; 1.5x alternates one and two outputs. The grid carries over, so the average is exactly {@code
 * m}.
 */
final class SkGfxSchedule {
    private double next = -1;

    void reset() {
        next = -1;
    }

    /** */
    double[] outputs(double m) {
        // Not a multiplier (NaN, below 1, infinite: a step of 0 never ends the interval): no frames.
        if (!Double.isFinite(m) || m < 1.0) {
            reset();
            return new double[0];
        }
        double step = 1.0 / m;
        if (next <= 0) next = step;
        if (next > step) next = step; // the spacing dropped (the multiplier rose): do not wait out the old, longer one
        double[] phases = new double[(int) Math.ceil(m) + 1];
        int count = 0;
        while (next <= 1.0 + 1e-9 && count < phases.length) {
            phases[count++] = 1.0 - next < 1e-6 ? 1.0 : next;
            next += step;
        }
        next -= 1.0;
        if (next <= 1e-9) next = step;
        return java.util.Arrays.copyOf(phases, count);
    }
}
