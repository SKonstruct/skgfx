package com.sirdank.skgfx;

import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;

/**
 * Recovers the camera motion between frames without seeing a view matrix. The game builds each
 * draw's modelview on the CPU as camera x object, so for an unmoved object {@code MV_B x
 * inverse(MV_A)} is the camera's own change. Draws are matched across frames by what they draw; the
 * delta most agree on is the camera motion and movers (characters, particles) are outvoted. Fed by
 * the rewritten matrix, bind and draw calls; render thread only.
 *
 * <p>Matrices are column-major {@code double[16]} like OpenGL's. The game makes thousands of these
 * calls per frame and is limited by its CPU, so nothing is allocated per call.
 */
final class SkGfxCamera {
    static final int MODELVIEW = 0x1700;
    static final int PROJECTION = 0x1701;

    private static final int MIN_PAIRS = 12;
    private static final double MIN_SHARE = 0.25;
    private static final double CLUSTER_TOLERANCE = 2e-3;

    record Estimate(double[] delta, int pairs, int agreeing, double[] projection) {
        boolean valid() {
            return delta != null;
        }
    }

    private int mode = MODELVIEW;
    private final double[] modelview = identity();
    private final double[] operand = new double[16], scratch = new double[16];
    private double[] stack = new double[32 * 16];
    private int depth;
    private int arrayBuffer, elementBuffer, texture;

    /** l, r, b, t, near, far; null while the projection is orthographic. */
    private double[] frustum;

    private double[] frameFrustum;
    private boolean worldDone;

    /** One frame's draws: what each drew (the key) and its modelview. */
    private static final class Draws {
        private long[] keys = new long[512];
        private double[] matrices = new double[512 * 16];
        private boolean[] duplicate = new boolean[512];
        private int count;

        /** Open addressing: draw index + 1, 0 for free; at least twice as many slots as draws. */
        private int[] table = new int[1024];

        void clear() {
            count = 0;
            Arrays.fill(table, 0);
        }

        void add(long key, double[] matrix) {
            int found = find(key);
            if (found >= 0) {
                duplicate[found] = true;
                return;
            }
            if (count == keys.length) grow();
            keys[count] = key;
            duplicate[count] = false;
            System.arraycopy(matrix, 0, matrices, count * 16, 16);
            insert(key, ++count);
        }

        /** -1 for none. */
        int find(long key) {
            int mask = table.length - 1;
            for (int slot = (int) (key ^ key >>> 32) & mask; ; slot = slot + 1 & mask) {
                int entry = table[slot];
                if (entry == 0) return -1;
                if (keys[entry - 1] == key) return entry - 1;
            }
        }

        private void insert(long key, int entry) {
            int mask = table.length - 1;
            int slot = (int) (key ^ key >>> 32) & mask;
            while (table[slot] != 0) slot = slot + 1 & mask;
            table[slot] = entry;
        }

        private void grow() {
            keys = Arrays.copyOf(keys, count * 2);
            matrices = Arrays.copyOf(matrices, count * 2 * 16);
            duplicate = Arrays.copyOf(duplicate, count * 2);
            table = new int[table.length * 2];
            for (int i = 0; i < count; i++) insert(keys[i], i + 1);
        }
    }

    private Draws current = new Draws(), previous = new Draws();
    private double[] deltas = new double[512 * 16];
    private Estimate estimate = new Estimate(null, 0, 0, null);

    Estimate estimate() {
        return estimate;
    }

    void matrixMode(int m) {
        mode = m;
    }

    void loadIdentity() {
        if (mode != MODELVIEW) return;
        Arrays.fill(modelview, 0);
        modelview[0] = modelview[5] = modelview[10] = modelview[15] = 1;
    }

    void translate(double x, double y, double z) {
        if (mode != MODELVIEW) return;
        double[] m = modelview;
        for (int row = 0; row < 4; row++) m[12 + row] += m[row] * x + m[4 + row] * y + m[8 + row] * z;
    }

    void scale(double x, double y, double z) {
        if (mode != MODELVIEW) return;
        for (int row = 0; row < 4; row++) {
            modelview[row] *= x;
            modelview[4 + row] *= y;
            modelview[8 + row] *= z;
        }
    }

    void rotate(double degrees, double x, double y, double z) {
        if (mode != MODELVIEW) return;
        double n = Math.sqrt(x * x + y * y + z * z);
        if (n == 0) return;
        x /= n;
        y /= n;
        z /= n;
        double c = Math.cos(Math.toRadians(degrees)), s = Math.sin(Math.toRadians(degrees)), k = 1 - c;
        double[] r = operand;
        Arrays.fill(r, 0);
        r[0] = x * x * k + c;
        r[1] = y * x * k + z * s;
        r[2] = z * x * k - y * s;
        r[4] = x * y * k - z * s;
        r[5] = y * y * k + c;
        r[6] = z * y * k + x * s;
        r[8] = x * z * k + y * s;
        r[9] = y * z * k - x * s;
        r[10] = z * z * k + c;
        r[15] = 1;
        multiplyOperand();
    }

    void load(FloatBuffer m) {
        if (mode == MODELVIEW) read(m, modelview);
    }

    void multiply(FloatBuffer m) {
        if (mode != MODELVIEW) return;
        read(m, operand);
        multiplyOperand();
    }

    private void multiplyOperand() {
        multiply(modelview, 0, operand, 0, scratch, 0);
        System.arraycopy(scratch, 0, modelview, 0, 16);
    }

    void push() {
        if (mode != MODELVIEW) return;
        if (depth * 16 == stack.length) stack = Arrays.copyOf(stack, stack.length * 2);
        System.arraycopy(modelview, 0, stack, depth++ * 16, 16);
    }

    void pop() {
        if (mode == MODELVIEW && depth > 0) System.arraycopy(stack, --depth * 16, modelview, 0, 16);
    }

    void perspective(double l, double r, double b, double t, double n, double f) {
        // glFrustum rejects these and keeps the old matrix; storing one would divide by zero later.
        if (mode == PROJECTION && validFrustum(l, r, b, t, n, f)) frustum = new double[] {l, r, b, t, n, f};
    }

    static boolean validFrustum(double l, double r, double b, double t, double n, double f) {
        return Double.isFinite(l)
                && Double.isFinite(r)
                && Double.isFinite(b)
                && Double.isFinite(t)
                && Double.isFinite(n)
                && Double.isFinite(f)
                && l != r
                && b != t
                && n > 0
                && f > n;
    }

    void orthographic() {
        if (mode == PROJECTION) frustum = null;
    }

    void bindArray(int id) {
        arrayBuffer = id;
    }

    void bindElement(int id) {
        elementBuffer = id;
    }

    void bindTexture(int id) {
        texture = id;
    }

    void draw(int primitive, int start, int end, int count, int type, long offset) {
        if (worldDone) return;
        if (frameFrustum == null && frustum != null) frameFrustum = frustum;
        long key = 17;
        key = mix(key, arrayBuffer);
        key = mix(key, elementBuffer);
        key = mix(key, texture);
        key = mix(key, primitive);
        key = mix(key, start);
        key = mix(key, end);
        key = mix(key, count);
        key = mix(key, type);
        key = mix(key, offset);
        current.add(key, modelview);
    }

    private static long mix(long key, long v) {
        key = key * 0x9E3779B97F4A7C15L + v + 0x7F4A7C15L;
        return key ^ (key >>> 29);
    }

    void endWorld() {
        worldDone = true;
    }

    void finishFrame() {
        estimate = compute();
        Draws reused = previous;
        previous = current;
        current = reused;
        current.clear();
        frameFrustum = null;
        worldDone = false;
        depth = 0;
    }

    private Estimate compute() {
        int pairs = 0;
        for (int i = 0; i < current.count; i++) {
            if (current.duplicate[i]) continue;
            int before = previous.find(current.keys[i]);
            if (before < 0 || previous.duplicate[before]) continue;
            if (!affineInverse(previous.matrices, before * 16, operand)) continue;
            if (pairs * 16 == deltas.length) deltas = Arrays.copyOf(deltas, deltas.length * 2);
            multiply(current.matrices, i * 16, operand, 0, deltas, pairs * 16);
            if (finite(deltas, pairs * 16)) pairs++; // a NaN matrix would agree with everything (see close)
        }
        return agree(deltas, pairs, frameFrustum);
    }

    static Estimate compute(
            Map<Long, double[]> a,
            Set<Long> aDuplicates,
            Map<Long, double[]> b,
            Set<Long> bDuplicates,
            double[] frustum) {
        SkGfxCamera camera = new SkGfxCamera();
        a.forEach((key, m) -> camera.previous.add(key, m));
        aDuplicates.forEach(key -> camera.previous.add(key, identity()));
        b.forEach((key, m) -> camera.current.add(key, m));
        bDuplicates.forEach(key -> camera.current.add(key, identity()));
        camera.frameFrustum = frustum;
        return camera.compute();
    }

    /** Enough to meet any cluster of {@link #MIN_SHARE}. */
    private static final int CANDIDATES = 64;

    private static Estimate agree(double[] deltas, int pairs, double[] frustum) {
        if (pairs < MIN_PAIRS || frustum == null) return new Estimate(null, pairs, 0, frustum);
        int best = -1, bestCount = 0;
        int step = Math.max(1, pairs / CANDIDATES);
        for (int i = 0; i < pairs && bestCount * 2 <= pairs; i += step) {
            int count = 0;
            for (int k = 0; k < pairs; k++) if (close(deltas, i * 16, k * 16)) count++;
            if (count > bestCount) {
                bestCount = count;
                best = i;
            }
        }
        if (bestCount < MIN_PAIRS || bestCount < MIN_SHARE * pairs) {
            return new Estimate(null, pairs, bestCount, frustum);
        }
        double[] mean = new double[16];
        for (int k = 0; k < pairs; k++) {
            if (!close(deltas, best * 16, k * 16)) continue;
            for (int i = 0; i < 16; i++) mean[i] += deltas[k * 16 + i];
        }
        for (int i = 0; i < 16; i++) mean[i] /= bestCount;
        return new Estimate(mean, pairs, bestCount, frustum);
    }

    private static boolean close(double[] m, int x, int y) {
        // A NaN difference must be "not close": every ordered comparison with NaN is false.
        for (int i = 0; i < 16; i++) if (!(Math.abs(m[x + i] - m[y + i]) <= CLUSTER_TOLERANCE)) return false;
        return true;
    }

    private static boolean finite(double[] m, int at) {
        for (int i = 0; i < 16; i++) if (!Double.isFinite(m[at + i])) return false;
        return true;
    }

    static double[] identity() {
        return new double[] {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    }

    static double[] translation(double x, double y, double z) {
        double[] t = identity();
        t[12] = x;
        t[13] = y;
        t[14] = z;
        return t;
    }

    private static void read(FloatBuffer m, double[] out) {
        int p = m.position();
        for (int i = 0; i < 16; i++) out[i] = m.get(p + i);
    }

    static double[] multiply(double[] a, double[] b) {
        double[] r = new double[16];
        multiply(a, 0, b, 0, r, 0);
        return r;
    }

    /** {@code r} must not overlap the factors. */
    private static void multiply(double[] a, int ao, double[] b, int bo, double[] r, int ro) {
        for (int col = 0; col < 16; col += 4) {
            double x = b[bo + col], y = b[bo + col + 1], z = b[bo + col + 2], w = b[bo + col + 3];
            for (int row = 0; row < 4; row++) {
                r[ro + col + row] = a[ao + row] * x + a[ao + 4 + row] * y + a[ao + 8 + row] * z + a[ao + 12 + row] * w;
            }
        }
    }

    /** Null when singular. */
    static double[] affineInverse(double[] m) {
        double[] r = new double[16];
        return affineInverse(m, 0, r) ? r : null;
    }

    private static boolean affineInverse(double[] m, int o, double[] r) {
        double a = m[o], b = m[o + 4], c = m[o + 8], d = m[o + 1], e = m[o + 5], f = m[o + 9];
        double g = m[o + 2], h = m[o + 6], i = m[o + 10];
        double det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g);
        if (!(Math.abs(det) >= 1e-12)) return false; // also rejects NaN
        r[3] = r[7] = r[11] = 0;
        r[15] = 1;
        r[0] = (e * i - f * h) / det;
        r[4] = -(b * i - c * h) / det;
        r[8] = (b * f - c * e) / det;
        r[1] = -(d * i - f * g) / det;
        r[5] = (a * i - c * g) / det;
        r[9] = -(a * f - c * d) / det;
        r[2] = (d * h - e * g) / det;
        r[6] = -(a * h - b * g) / det;
        r[10] = (a * e - b * d) / det;
        double tx = m[o + 12], ty = m[o + 13], tz = m[o + 14];
        r[12] = -(r[0] * tx + r[4] * ty + r[8] * tz);
        r[13] = -(r[1] * tx + r[5] * ty + r[9] * tz);
        r[14] = -(r[2] * tx + r[6] * ty + r[10] * tz);
        return true;
    }

    /**
     * The camera {@code s} of the way along its motion ({@code delta} to the power {@code s}), so
     * {@code step(d, s) x step(d, 1 - s) = d}. Null when {@code delta} is not near rigid (scale,
     * shear, reflection) or turns half a turn: no in-between pose is trusted.
     */
    static double[] step(double[] delta, double s) {
        // Orthonormal (NaN must fail every test).
        double[] r = delta;
        for (int c = 0; c < 3; c++) {
            for (int k = c; k < 3; k++) {
                double dot = r[c * 4] * r[k * 4] + r[c * 4 + 1] * r[k * 4 + 1] + r[c * 4 + 2] * r[k * 4 + 2];
                if (!(Math.abs(dot - (c == k ? 1 : 0)) <= 0.02)) return null;
            }
        }
        // A rotation, not a reflection (an orthonormal matrix can have determinant -1).
        double det = r[0] * (r[5] * r[10] - r[9] * r[6])
                - r[4] * (r[1] * r[10] - r[9] * r[2])
                + r[8] * (r[1] * r[6] - r[5] * r[2]);
        if (!(det > 0.95)) return null;
        double trace = r[0] + r[5] + r[10];
        double ax = r[6] - r[9], ay = r[8] - r[2], az = r[1] - r[4];
        double n = Math.sqrt(ax * ax + ay * ay + az * az); // 2 sin(angle)
        // atan2 is exact near 0 and half a turn, where acos of a float32-noisy trace is not: 1e-6 noise
        // on the diagonal alone
        // would read as a 1.7e-3 rad turn about a noise axis.
        double angle = Math.atan2(0.5 * n, 0.5 * (trace - 1));
        double tx = delta[12], ty = delta[13], tz = delta[14];
        double[] out = identity();
        if (angle < 1e-5) { // a pure translation (what is left of the rotation is rounding noise)
            out[12] = s * tx;
            out[13] = s * ty;
            out[14] = s * tz;
            return out;
        }
        if (angle > Math.PI - 1e-3) return null; // half a turn: the axis is undefined, not a camera step
        ax /= n;
        ay /= n;
        az /= n;
        double phi = angle * s;
        double sn = Math.sin(phi);
        double halfPhi = Math.sin(phi * 0.5);
        double k = 2 * halfPhi * halfPhi; // 1 - cos(phi), without the cancellation
        double c = 1 - k;
        out[0] = ax * ax * k + c;
        out[1] = ay * ax * k + az * sn;
        out[2] = az * ax * k - ay * sn;
        out[4] = ax * ay * k - az * sn;
        out[5] = ay * ay * k + c;
        out[6] = az * ay * k + ax * sn;
        out[8] = ax * az * k + ay * sn;
        out[9] = ay * az * k - ax * sn;
        out[10] = az * az * k + c;
        // Along the rotation axis the translation grows linearly; across it, the geometric series (1 -
        // e^(i s theta)) /
        // (1 - e^(i theta)) turns and scales the perpendicular part.
        double along = tx * ax + ty * ay + tz * az;
        double px = tx - along * ax, py = ty - along * ay, pz = tz - along * az;
        double sinT = Math.sin(angle);
        double halfAngle = Math.sin(angle * 0.5);
        double oneMinusCosT = 2 * halfAngle * halfAngle;
        double denominator = 2 * oneMinusCosT; // 2 (1 - cos(theta)) = 4 sin^2(theta / 2)
        double cr = (k * oneMinusCosT + sn * sinT) / denominator;
        double ci = (k * sinT - sn * oneMinusCosT) / denominator;
        double qx = ay * pz - az * py, qy = az * px - ax * pz, qz = ax * py - ay * px;
        out[12] = s * along * ax + cr * px + ci * qx;
        out[13] = s * along * ay + cr * py + ci * qy;
        out[14] = s * along * az + cr * pz + ci * qz;
        return out;
    }

    static double[] halfStep(double[] delta) {
        return step(delta, 0.5);
    }
}
