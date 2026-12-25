package com.sirdank.skgfx;

import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.lwjgl.opengl.GL11;

/**
 * The lights the world was drawn with, collected from the game's {@code glLightfv} calls: it sets
 * them again for every group of objects, colour first and then the position under an identity
 * matrix, i.e. already in eye space. Render thread only.
 */
final class SkGfxLights {
    /** {@code reach} is where a lamp has faded out, 0 for a distant light; {@code uses} counts settings. */
    static final class Light {
        final float x, y, z, r, g, b, reach;
        int uses = 1;

        Light(float x, float y, float z, float r, float g, float b, float reach) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.r = r;
            this.g = g;
            this.b = b;
            this.reach = reach;
        }

        float brightness() {
            return 0.2126f * r + 0.7152f * g + 0.0722f * b;
        }
    }

    /**
     * The few lamps the shader has room for, faded in and out as they come, go or lose their place. The game gives a
     * lamp no name and its position moves with the camera, so one is followed by looking for it near where it was.
     */
    static final class Fader {
        private static final double FADE_SECONDS = 0.35, GAP_SECONDS = 0.5;

        /** World units: how far a lamp moves on screen between frames, and by how much a newcomer must be nearer. */
        private static final double NEAR = 1.5, HOLD = 1.5;

        private static final class Followed {
            Light light;
            double weight;
            boolean here;

            /** From the middle of the view, where the camera follows the knight. */
            double rank() {
                double middle = Math.hypot(Math.hypot(light.x, light.y), light.z + 10) - light.reach;
                return weight > 0 ? middle - HOLD : middle;
            }
        }

        private final int room;
        private final List<Followed> all = new ArrayList<>();

        Fader(int room) {
            this.room = room;
        }

        /** After a gap (or at the start) there is nothing on screen to fade from. */
        List<Light> next(List<Light> lamps, double seconds) {
            boolean fresh = !(seconds < GAP_SECONDS);
            if (fresh) all.clear();
            follow(lamps);
            all.sort(Comparator.comparingDouble(Followed::rank));
            double step = fresh ? 1 : seconds / FADE_SECONDS;
            int places = room, used = 0;
            for (Followed f : all) if (f.weight > 0) used++;
            for (Followed f : all) {
                boolean wanted = f.here && places > 0;
                if (wanted) places--;
                if (!wanted) f.weight = Math.max(0, f.weight - step);
                else if (f.weight > 0 || used++ < room) f.weight = Math.min(1, f.weight + step);
            }
            all.removeIf(f -> !f.here && f.weight <= 0);
            List<Light> shown = new ArrayList<>();
            for (Followed f : all) {
                if (f.weight <= 0) continue;
                Light l = f.light;
                float w = (float) (f.weight * f.weight * (3 - 2 * f.weight));
                shown.add(new Light(l.x, l.y, l.z, l.r * w, l.g * w, l.b * w, l.reach));
            }
            return shown;
        }

        private void follow(List<Light> lamps) {
            List<Light> left = new ArrayList<>(lamps);
            left.removeIf(l -> l.brightness() < 0.02f || l.z > l.reach);
            float mx = 0, my = 0, mz = 0;
            int matched = 0;
            for (Followed f : all) {
                Light was = f.light, best = null;
                double nearest = NEAR;
                for (Light l : left) {
                    double d = Math.hypot(Math.hypot(l.x - was.x, l.y - was.y), l.z - was.z);
                    if (!(d < nearest)) continue;
                    nearest = d;
                    best = l;
                }
                f.here = best != null;
                if (best == null) continue;
                left.remove(best);
                f.light = best;
                mx += best.x - was.x;
                my += best.y - was.y;
                mz += best.z - was.z;
                matched++;
            }
            for (Followed f : all) {
                if (f.here || matched == 0) continue;
                Light l = f.light; // gone: it stays where it was in the world, as far as the others tell
                f.light = new Light(l.x + mx / matched, l.y + my / matched, l.z + mz / matched, l.r, l.g, l.b, l.reach);
            }
            for (Light l : left) {
                Followed f = new Followed();
                f.light = l;
                f.here = true;
                all.add(f);
            }
        }
    }

    private static final int MOST = 64;

    private static final class Slot {
        final float[] color = new float[3], position = new float[4], falloff = {1f, 0f, 0f};
        boolean on, known, waiting, usedNow;
    }

    private final Slot[] slots = new Slot[8];
    private final List<Light> current = new ArrayList<>();
    private boolean waiting;

    SkGfxLights() {
        for (int i = 0; i < slots.length; i++) slots[i] = new Slot();
    }

    void set(int light, int name, FloatBuffer v) {
        int i = light - GL11.GL_LIGHT0, p = v.position();
        if (i < 0 || i >= slots.length || v.remaining() < 4) return;
        Slot s = slots[i];
        if (name == GL11.GL_DIFFUSE) {
            for (int k = 0; k < 3; k++) s.color[k] = v.get(p + k);
        } else if (name == GL11.GL_POSITION) {
            for (int k = 0; k < 4; k++) s.position[k] = v.get(p + k);
            s.known = true;
        } else {
            return;
        }
        s.waiting = waiting = true;
    }

    void falloff(int light, int name, float value) {
        int i = light - GL11.GL_LIGHT0, k = name - GL11.GL_CONSTANT_ATTENUATION;
        if (i >= 0 && i < slots.length && k >= 0 && k < 3) slots[i].falloff[k] = value;
    }

    void enabled(int cap, boolean on) {
        int i = cap - GL11.GL_LIGHT0;
        if (i >= 0 && i < slots.length) slots[i].on = on;
    }

    /** Before a world draw: a light counts once something is drawn with it, when all of it has been set. */
    void drawn() {
        if (!waiting) return;
        waiting = false;
        for (Slot s : slots) {
            if (!s.waiting) continue;
            if (s.on) add(s);
            else waiting = true;
        }
    }

    private void add(Slot s) {
        s.waiting = false;
        s.usedNow = true;
        if (!s.known) return;
        float x = s.position[0], y = s.position[1], z = s.position[2], w = s.position[3];
        float[] c = s.color;
        boolean lamp = w != 0f;
        if (lamp) {
            x /= w;
            y /= w;
            z /= w;
        }
        if (!Float.isFinite(x + y + z + c[0] + c[1] + c[2])) return;
        if (x == 0f && y == 0f && z == 0f) return; // not placed yet
        for (Light l : current) {
            if (l.reach > 0f == lamp && l.x == x && l.y == y && l.z == z && l.r == c[0] && l.g == c[1] && l.b == c[2]) {
                l.uses++;
                return;
            }
        }
        if (current.size() < MOST) current.add(new Light(x, y, z, c[0], c[1], c[2], lamp ? reach(s.falloff) : 0f));
    }

    /** Where GL's own falloff leaves a tenth; a lamp without falloff gets a room's worth. */
    private static float reach(float[] falloff) {
        float linear = falloff[1], square = falloff[2], over = falloff[0] - 10f, found = 5f;
        if (square > 1e-5f) found = (-linear + (float) Math.sqrt(linear * linear - 4f * square * over)) / (2f * square);
        else if (linear > 1e-5f) found = -over / linear;
        return Float.isFinite(found) ? Math.max(1f, Math.min(12f, found)) : 5f;
    }

    /** The lights since the last call, with those the game left set from before. */
    List<Light> take() {
        for (Slot s : slots) if (s.on && !s.usedNow && !s.waiting) add(s);
        for (Slot s : slots) s.usedNow = false;
        List<Light> all = List.copyOf(current);
        current.clear();
        return all;
    }

    /** At the end of a frame: what is still waiting was set for the HUD's own 3D pictures. */
    void finishFrame() {
        for (Slot s : slots) {
            if (s.waiting) s.known = false;
            s.waiting = false;
            s.usedNow = false;
        }
        waiting = false;
        current.clear();
    }
}
