package com.sirdank.skgfx;

/**
 * The world's up in eye space. Every object's modelview is camera x object and most objects are only
 * turned about the vertical, so the direction their z axes agree on is up. Fed by the game's
 * rotation calls (majority vote); render thread only.
 */
final class SkGfxUp {
    private static final double SAME = 0.9995;

    private double x, y, z;
    private int lead, seen, agreed;
    private double[] direction;

    /** {@code glRotatef} on a fresh matrix: only the third column of the rotation matters. */
    void rotated(double degrees, double ax, double ay, double az) {
        double n = Math.sqrt(ax * ax + ay * ay + az * az);
        if (!(n > 1e-9)) return;
        ax /= n;
        ay /= n;
        az /= n;
        double c = Math.cos(Math.toRadians(degrees)), s = Math.sin(Math.toRadians(degrees)), k = 1 - c;
        double ux = ax * az * k + ay * s, uy = ay * az * k - ax * s, uz = az * az * k + c;
        seen++;
        boolean same = ux * x + uy * y + uz * z > SAME;
        if (same) {
            lead++;
            agreed++;
        } else if (lead == 0) {
            x = ux;
            y = uy;
            z = uz;
            lead = agreed = 1;
        } else {
            lead--;
        }
    }

    void finishFrame() {
        // Seen from above, never from below: anything else is a stray vote.
        if (agreed >= 6 && agreed * 3 >= seen && y > 0 && z > -0.2) direction = new double[] {x, y, z};
        lead = seen = agreed = 0;
    }

    /** Of the last frame that agreed on one; null before that. */
    double[] direction() {
        return direction;
    }
}
