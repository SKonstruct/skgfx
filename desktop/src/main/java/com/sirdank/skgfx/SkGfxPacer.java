package com.sirdank.skgfx;

import java.util.concurrent.locks.LockSupport;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWVidMode;

/**
 * Frame timing for frame generation: measures the game's frame interval, decides per frame which
 * phases to show and when each is due, and how long the swap may hold the game for that (see {@link
 * #hold}). Also the -Dskgfx.stats baseline. Render thread only.
 */
final class SkGfxPacer {
    private static final long HITCH_NANOS = 100_000_000L;
    private static final long SLOW_FRAME_NANOS = 40_000_000L;

    /** Presenting costs the game no time then, so generating pays off for longer. */
    private static final long SLOW_FRAME_ASYNC_NANOS = 66_000_000L;

    /**
     * Below this many frames per real frame, adaptive generation would swap nearly every real frame
     * for a generated one to gain a few.
     */
    private static final double MIN_ADAPTIVE = 1.2;

    /** Cap on the gap between frames of one burst, whatever the interval says. */
    private static final long MAX_SPACING_NANOS = 14_000_000L;

    private static final double MAX_MULTIPLIER = 6.0;

    /** Adaptive mode stops at three generated frames per real one: further apart they are guesses. */
    static final int MAX_ADAPTIVE = 4;

    /** Fixed mode: frames per real frame (1.1 to 3 usual, up to 6 by property). */
    static final double MULTIPLIER = clamp(doubleProperty("skgfx.fg.multiplier", 2.0), 1.1, MAX_MULTIPLIER);

    /** Adaptive mode (default): target frame rate, 0 meaning the screen's refresh rate. */
    static final boolean ADAPTIVE = System.getProperty("skgfx.fg.multiplier") == null;

    static final int TARGET = (int) Math.max(0, doubleProperty("skgfx.fg.target", 0));

    private static double doubleProperty(String key, double fallback) {
        return finiteOr(System.getProperty(key), fallback);
    }

    static double finiteOr(String value, double fallback) {
        if (value == null) return fallback;
        try {
            double parsed = Double.parseDouble(value.trim());
            return Double.isFinite(parsed) ? parsed : fallback; // "NaN" parses, and would slip past every clamp
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static final long REPORT_NANOS = 5_000_000_000L;

    /** Measurement knob: skip the waits between frames. */
    static final boolean NO_WAIT = Boolean.getBoolean("skgfx.fg.nowait");

    static final boolean SWAP_INTERVAL_0 = Boolean.parseBoolean(System.getProperty("skgfx.fg.swapinterval0", "true"));
    private static final String[] SEGMENTS = {"draw", "swap1", "store", "wait", "draw2", "swap", "after"};

    private long lastFrame, lastSwap, reportStart, segStart, hookStart, lastEnd;
    private final double[] segSum = new double[SEGMENTS.length];
    private double hookSum, outsideSum;
    private double interval;

    private final Governor governor = new Governor();

    /** The most frames shown for the last real one; 0 without generation. */
    private int burst;

    private final SkGfxSchedule schedule = new SkGfxSchedule();
    private long spacing;
    private int refreshRate, framesSinceRefresh = 1_000_000;
    private int frames, generated, skippedRate, skippedHitch;
    private int swaps, presents;
    private double sum, sumSq, min = Double.MAX_VALUE, max;

    /**
     * Call at the top of the swap hook. True when the frame interval is known and steady and twice
     * the game fps fits the display refresh.
     */
    boolean beginFrame(long window) {
        long now = System.nanoTime();
        boolean ok = false;
        hookStart = segStart = now;
        if (lastEnd != 0) outsideSum += now - lastEnd;
        if (lastFrame != 0) {
            ok = frameTime(now - lastFrame);
            if (ok) learnHold(now - lastFrame);
            if (now - lastFrame <= HITCH_NANOS) govern(now - lastFrame, burst, !SkGfxHook.asyncPresent());
        }
        burst = 0;
        lastFrame = now;
        frames++;
        counterFrames++;
        if (reportStart == 0) reportStart = now;
        if (++framesSinceRefresh > 300) {
            framesSinceRefresh = 0;
            refreshRate = refreshRate(window);
        }
        // Below ~25 fps generating makes things worse and a wait costs real frame rate: stop until the
        // game recovers
        // (its interval drops back by itself without our waits).
        if (ok && interval > (SkGfxHook.asyncPresent() ? SLOW_FRAME_ASYNC_NANOS : SLOW_FRAME_NANOS)) {
            skippedRate++;
            ok = false;
        }
        return ok;
    }

    /** Long-but-not-hitch frames in a row before they become the interval. */
    static final int REGIME_FRAMES = 5;

    private int regimeFrames;

    /**
     * True when the frame fits the learned interval. One long frame is a hitch and skipped; several
     * in a row are the game changing speed, so the new rhythm is adopted or every frame would look
     * like a hitch and generation stay off.
     */
    boolean frameTime(long dt) {
        boolean tooLong = dt > HITCH_NANOS;
        if (tooLong || (interval > 0 && dt > 2 * interval)) {
            skippedHitch++;
            regimeFrames = tooLong ? 0 : regimeFrames + 1;
            if (regimeFrames >= REGIME_FRAMES) {
                interval = dt;
                regimeFrames = 0;
            }
            return false;
        }
        regimeFrames = 0;
        interval = interval == 0 ? dt : interval * 0.9 + dt * 0.1;
        return true;
    }

    /**
     * Keeps generation from costing real frames. What it costs is only visible against the game
     * without it, so a few frames without it are measured first, and again whenever frames get longer
     * or uneven with it: the scene may have become heavier, or generation is to blame (CPU time for
     * each frame presented, a full GPU, a driver that then queues frames in bunches). Then fewer
     * frames are generated, down to none, and more tried again after a pause that doubles.
     */
    static final class Governor {
        static final int OFF_FRAMES = 24, ON_FRAMES = 48;

        /** Frames that still feel the change before them. */
        static final int SETTLE_FRAMES = 8;

        /** The same after uneven ones: a driver works off what it queued. */
        private static final int RECOVER_FRAMES = 24;

        /** How much longer real frames may get. */
        static final double TOLERANCE = 1.05;

        /** Frames twice as long as usual among {@link #ON_FRAMES}: a stray hitch or two is not ours. */
        private static final int MAX_LONG = 4;

        static final long PAUSE_NANOS = 10_000_000_000L, MAX_PAUSE_NANOS = 120_000_000_000L;

        private static final int MOST = ADAPTIVE ? MAX_ADAPTIVE : (int) Math.ceil(MULTIPLIER);

        private final double[] on = new double[ON_FRAMES], off = new double[OFF_FRAMES];
        private int onCount, offCount, settle = SETTLE_FRAMES, idle;
        private double base;
        private boolean measuring = true;
        private int allowed = MOST, used;
        private long sinceMeasured, sinceChange, pause = PAUSE_NANOS / 2; // doubled by the first failure

        /** The most frames to show per real frame now; 1 for no generation. */
        int limit() {
            return measuring ? 1 : allowed;
        }

        /** Nanoseconds; 0 before the first measurement. */
        double base() {
            return base;
        }

        /** {@code burst}: the most frames shown per real one lately, 0 without generation. */
        void frame(long dt, int burst) {
            sinceChange += dt;
            sinceMeasured += dt;
            idle = burst > 0 ? 0 : idle + 1;
            if (burst > 0) used = burst;
            if (measuring || idle > SETTLE_FRAMES) without(dt);
            else with(dt);
            if (!measuring && allowed < MOST && sinceChange >= pause) {
                allowed++;
                sinceChange = 0;
                onCount = 0;
            }
        }

        private void without(long dt) {
            if (settle > 0) {
                settle--;
                return;
            }
            off[offCount++] = dt;
            if (offCount < OFF_FRAMES) return;
            offCount = 0;
            base = mean(off, OFF_FRAMES);
            if (!measuring) {
                onCount = 0;
                return;
            }
            measuring = false;
            sinceMeasured = 0;
            if (onCount == 0) return;
            double longer = mean(on, onCount) - base, budget = base * (TOLERANCE - 1);
            boolean uneven = longFrames(on, onCount, base) > MAX_LONG;
            // Uneven without generation too: a loading screen, not a verdict.
            if (longFrames(off, OFF_FRAMES, base) <= 1 && (uneven || longer > budget)) {
                int least = Math.min(allowed, used) - 1;
                // Each frame shown costs about the same: straight to what fits, or trying costs more.
                allowed = uneven ? 1 : Math.max(1, Math.min(least, 1 + (int) (budget * least / longer)));
                // Trying again shows: much worse where it makes frames uneven than where it costs a few.
                if (sinceChange < MAX_PAUSE_NANOS) pause = Math.min(pause * (uneven ? 4 : 2), MAX_PAUSE_NANOS);
                else pause = PAUSE_NANOS;
                sinceChange = 0;
            }
            onCount = 0;
        }

        private void with(long dt) {
            on[onCount++] = dt;
            boolean uneven = longFrames(on, onCount, base) > MAX_LONG;
            if (!uneven && onCount < ON_FRAMES) return;
            double mean = mean(on, onCount);
            if (uneven || mean > base * TOLERANCE) {
                measure(uneven ? RECOVER_FRAMES : SETTLE_FRAMES); // the window is kept for the comparison
            } else {
                base = Math.min(base, mean);
                onCount = 0;
            }
        }

        private void measure(int settle) {
            measuring = true;
            this.settle = settle;
            offCount = 0;
        }

        /** Seldom: it interrupts generation. */
        void measureAgain() {
            if (measuring || sinceMeasured < PAUSE_NANOS) return;
            onCount = 0;
            measure(SETTLE_FRAMES);
        }

        private static int longFrames(double[] times, int count, double base) {
            int longer = 0;
            for (int i = 0; i < count; i++) if (times[i] > 2 * base) longer++;
            return longer;
        }

        /** Without the longest one in {@link #OFF_FRAMES}. */
        private static double mean(double[] times, int count) {
            double[] sorted = java.util.Arrays.copyOf(times, count);
            java.util.Arrays.sort(sorted);
            int kept = count - count / OFF_FRAMES;
            double sum = 0;
            for (int i = 0; i < kept; i++) sum += sorted[i];
            return sum / kept;
        }
    }

    /** The refresh rate is looked up again next frame. */
    void windowChanged() {
        framesSinceRefresh = 1_000_000;
    }

    /** Nanoseconds; 0 before the first steady frame. */
    double interval() {
        return interval;
    }

    void segment(int index) {
        long now = System.nanoTime();
        segSum[index] += now - segStart;
        segStart = now;
    }

    void endFrame() {
        lastEnd = System.nanoTime();
        hookSum += lastEnd - hookStart;
    }

    void swapped() {
        long now = System.nanoTime();
        counterPresents++;
        presents++;
        if (lastSwap != 0) {
            double ms = (now - lastSwap) / 1e6;
            sum += ms;
            sumSq += ms * ms;
            min = Math.min(min, ms);
            max = Math.max(max, ms);
            swaps++;
        }
        lastSwap = now;
        if (reportStart != 0 && now - reportStart >= REPORT_NANOS) {
            if (SkGfxHook.STATS) report(now);
            else clearReport(now);
        }
    }

    /**
     * Last observed sleep overshoot: ~3 ms on macOS, up to the timer period (often 15.6 ms) on
     * Windows. The wait sleeps only what it can afford to overshoot and spins the rest.
     */
    private long parkOvershoot = -1;

    /** Measured on first use: a wait that never happens costs nothing at start-up. */
    private long overshoot() {
        if (parkOvershoot < 0) parkOvershoot = calibrate();
        return parkOvershoot;
    }

    static long spinMargin(long overshoot) {
        return Math.max(1_000_000L, Math.min(12_000_000L, overshoot + overshoot / 4 + 500_000L));
    }

    /** So the first generated frames are not late on coarse timers. */
    private static long calibrate() {
        long worst = 0;
        for (int i = 0; i < 3; i++) {
            long start = System.nanoTime();
            LockSupport.parkNanos(1_000_000L);
            worst = Math.max(worst, System.nanoTime() - start - 1_000_000L);
        }
        return Math.min(worst, 30_000_000L);
    }

    /**
     * Weights of the current frame in (0, 1], the last always 1.0, the real frame: it is never left
     * out for a generated one. Empty when generation is not wanted or possible.
     */
    double[] plan(boolean allowed) {
        if (!allowed || interval <= 0) return stop();
        double m = multiplier(1e9 / interval, refreshRate, governor.limit());
        if (m == 0) return stop();
        burst = (int) Math.ceil(m);
        spacing = spacing(burst);
        lead = 1.0 / burst;
        return phases(m);
    }

    /**
     * Waiting in the swap ({@link #waitSpacing}) makes the interval longer, so the spacing comes from
     * the game's interval without generation, or the waits would feed on themselves.
     */
    long spacing(int burst) {
        return Math.min(MAX_SPACING_NANOS, (long) (waitScale * governor.base() / burst));
    }

    /** What part of the spacing the game has time for. */
    private double waitScale = 1.0;

    private static final double MIN_WAIT_SCALE = 0.5;

    /**
     * Shorter waits before the governor would take frames away. When that does not help, the scene
     * became a little heavier: measured again.
     */
    void learnWait() {
        if (interval <= governor.base() * 1.02) waitScale = Math.min(1.0, waitScale * 1.004);
        else if (waitScale > MIN_WAIT_SCALE) waitScale = Math.max(MIN_WAIT_SCALE, waitScale * 0.98);
        else governor.measureAgain();
    }

    /** A real frame that took {@code dt}, and was followed by up to {@code burst} frames. */
    void govern(long dt, int burst, boolean waits) {
        governor.frame(dt, burst);
        if (burst > 1 && waits) learnWait();
    }

    int limit() {
        return governor.limit();
    }

    private double[] stop() {
        owed = 0;
        return NONE;
    }

    /** Frames to show per real frame, 0 for no generation. */
    private static double multiplier(double fps, int refreshRate, int limit) {
        return ADAPTIVE
                ? multiplier(
                        (TARGET > 0 ? TARGET : refreshRate > 0 ? refreshRate : 60) / fps, MAX_ADAPTIVE, limit, true)
                : multiplier(
                        refreshRate > 0 ? Math.min(MULTIPLIER, refreshRate / fps) : MULTIPLIER,
                        MAX_MULTIPLIER,
                        limit,
                        false);
    }

    static double multiplier(double wanted, double most, int limit, boolean adaptive) {
        double m = Math.min(wanted, Math.min(most, limit));
        // Measuring noise must not cost a whole multiplier its even rhythm.
        double whole = Math.rint(m);
        if (whole >= 2 && Math.abs(m - whole) < 0.04 * whole) m = whole;
        return m < (adaptive ? MIN_ADAPTIVE : 1.05) ? 0 : m;
    }

    /** What a fractional multiplier still has to show: 1.5 gives one and two frames in turn. */
    private double owed;

    double[] phases(double m) {
        if (m == Math.rint(m)) owed = 0;
        owed += m;
        int count = (int) Math.floor(owed + 1e-9);
        owed -= count;
        schedule.reset();
        return schedule.outputs(count);
    }

    /**
     * How far (in frame intervals) the picture runs ahead of its phase: as far as the first frame of
     * the longest burst allows, and the same for every frame, or the motion would stutter.
     */
    private double lead;

    /** When the frame at this phase belongs on the screen: equal steps in phase, equal steps in time. */
    long due(double phase) {
        return lastFrame + (long) (Math.max(0, phase - lead) * interval);
    }

    /**
     * How long after its swap the game may be held to present on time. Frames are presented from the
     * game's own GL calls ({@link SkGfxHook#pump}), which costs it nothing; but a game that sleeps to
     * cap its frame rate makes none while it sleeps, and there waiting here is free. So the hold grows
     * while frames come late and shrinks as soon as it makes frames longer.
     */
    private long hold, held;

    private double freeInterval;
    private int late, holdPause, holdPauseLength = 120, sinceProbe;

    /** Over the held frames since the last decision: the time held, and how much longer they were. */
    private double heldSum, extraSum;

    private int heldFrames;

    /** How often a frame is not held, to see what the game does by itself. */
    private static final int PROBE_FRAMES = 32;

    /** Held frames that decide together: a single one says little, frame times vary by more than the hold. */
    private static final int HOLD_FRAMES = 12;

    /** A game that sleeps absorbs the hold, any other gets longer by all of it. */
    private static final double HOLD_COST = 0.25;

    private void learnHold(long dt) {
        learnHold(dt, held);
        held = 0;
    }

    void learnHold(long dt, long held) {
        if (held > 0) {
            heldSum += held;
            extraSum += dt - freeInterval;
            heldFrames++;
        } else {
            double weight = freeInterval == 0 ? 1 : hold > 0 ? 0.3 : 0.2; // probes are few
            freeInterval += (dt - freeInterval) * weight;
        }
        if (holdPause > 0) holdPause--;
        boolean decide = heldFrames >= HOLD_FRAMES;
        if (decide && extraSum > heldSum * HOLD_COST) {
            // A game that sleeps has some slack: keep what fits it. One that never sleeps ends at none.
            hold -= (long) Math.max(interval / 8, hold / 3.0);
            if (hold < interval / 16) hold = 0;
            holdPause = holdPauseLength;
            holdPauseLength = Math.min(holdPauseLength * 2, 7200);
        } else if (late > 0 && holdPause == 0 && freeInterval > 0 && (decide || heldFrames == 0)) {
            hold = Math.min(hold + (long) (interval / 8), (long) interval);
        }
        if (decide || hold == 0) {
            heldSum = extraSum = 0;
            heldFrames = 0;
        }
        if (heldFrames == 0) late = 0;
        sinceProbe++;
    }

    long hold() {
        return hold;
    }

    /** The latest moment to wait for at this swap; before {@code now} for none. */
    long holdLimit() {
        if (hold == 0 || NO_WAIT) return 0;
        if (sinceProbe >= PROBE_FRAMES) {
            sinceProbe = 0;
            return 0;
        }
        return lastFrame + hold;
    }

    void waitUntilDue(long due) {
        long start = System.nanoTime();
        waitUntil(due);
        held += Math.max(0, System.nanoTime() - start);
    }

    /** A queued frame reached the screen, or ({@code shown} false) never did. */
    void presented(long due, boolean shown, boolean real) {
        long off = System.nanoTime() - due;
        if (off > Math.max(1_500_000L, spacing / 4) || !shown) late++;
        offSum += Math.abs(off);
        offCount++;
        if (!shown) dropped++;
        if (!shown && real) droppedReal++;
    }

    private double offSum;
    private int offCount, dropped, droppedReal;

    private static final double[] NONE = new double[0];

    void waitSpacing() {
        if (NO_WAIT) return;
        waitUntil(lastSwap + spacing);
    }

    private void waitUntil(long target) {
        // Forgotten here too: once the margin exceeds the frame spacing, nothing below sleeps.
        if (parkOvershoot > 0) parkOvershoot -= parkOvershoot / 64;
        long left;
        while ((left = target - System.nanoTime()) > 0) {
            // An interrupted park returns at once and would turn the wait into a busy loop.
            if (Thread.currentThread().isInterrupted()) return;
            long margin = spinMargin(overshoot());
            if (left > margin + 500_000L) {
                long request = left - margin;
                long start = System.nanoTime();
                LockSupport.parkNanos(request);
                // Remember the worst recent overshoot.
                parkOvershoot = Math.max(parkOvershoot, System.nanoTime() - start - request);
            } else {
                Thread.onSpinWait();
            }
        }
    }

    /** Test aid: index 0 = generated frame, 1 = real frame. */
    void gpu(int index, double ms) {
        gpuSum[index] += ms;
        gpuCount[index]++;
    }

    private final double[] gpuSum = new double[2];
    private final int[] gpuCount = new int[2];

    void generatedFrame() {
        generated++;
        counterGenerated++;
    }

    // On-screen counter: game fps and, with frame generation, shown fps, over half-second windows.
    private long counterStart;
    private int counterFrames, counterGenerated, counterPresents;
    private String counterText = "";

    /** "FPS 55/110" (game/shown), or "FPS 55" without generated frames. */
    String counterText() {
        long now = System.nanoTime();
        if (counterStart == 0) counterStart = now;
        long elapsed = now - counterStart;
        if (elapsed >= 500_000_000L && counterFrames > 0) {
            double seconds = elapsed / 1e9;
            long real = Math.round(counterFrames / seconds);
            long shown = Math.round(counterPresents / seconds);
            counterText = counterGenerated > 0 ? "FPS " + real + "/" + shown : "FPS " + real;
            counterStart = now;
            counterFrames = counterGenerated = counterPresents = 0;
        }
        return counterText;
    }

    /** The pacer also runs just for the on-screen counter. */
    private void clearReport(long now) {
        java.util.Arrays.fill(segSum, 0);
        java.util.Arrays.fill(gpuSum, 0);
        java.util.Arrays.fill(gpuCount, 0);
        hookSum = outsideSum = 0;
        reportStart = now;
        offSum = offCount = dropped = droppedReal = 0;
        frames = generated = skippedRate = skippedHitch = swaps = presents = 0;
        sum = sumSq = max = 0;
        min = Double.MAX_VALUE;
    }

    private void report(long now) {
        double seconds = (now - reportStart) / 1e9;
        double mean = swaps > 0 ? sum / swaps : 0;
        double sd = swaps > 0 ? Math.sqrt(Math.max(0, sumSq / swaps - mean * mean)) : 0;
        System.err.printf(
                "[skgfx] stats: game %.1f fps, shown %.1f fps (generated %d, skipped: rate %d hitch %d), "
                        + "swap interval ms avg %.2f min %.2f max %.2f sd %.2f, display %d Hz%n",
                frames / seconds,
                presents / seconds,
                generated,
                skippedRate,
                skippedHitch,
                mean,
                swaps > 0 ? min : 0,
                max,
                sd,
                refreshRate);
        System.err.printf(
                "[skgfx] sleep overshoot %.2f ms, spin margin %.2f ms, at most %d per real frame, %s%n",
                overshoot() / 1e6,
                spinMargin(overshoot()) / 1e6,
                governor.limit(),
                ADAPTIVE
                        ? "adaptive target " + (TARGET > 0 ? TARGET : refreshRate) + " fps"
                        : "fixed " + MULTIPLIER + "x");
        if (offCount > 0) {
            System.err.printf(
                    "[skgfx] presented between swaps: %d, %.2f ms off on average, dropped %d (real %d), hold %.2f ms%n",
                    offCount - dropped, offSum / offCount / 1e6, dropped, droppedReal, hold / 1e6);
        }
        StringBuilder sb = new StringBuilder("[skgfx] per game frame ms: outside hook ")
                .append(String.format("%.2f", outsideSum / frames / 1e6))
                .append(", in hook ")
                .append(String.format("%.2f", hookSum / frames / 1e6))
                .append(" (");
        for (int i = 0; i < SEGMENTS.length; i++) {
            sb.append(i > 0 ? ", " : "")
                    .append(SEGMENTS[i])
                    .append(' ')
                    .append(String.format("%.2f", segSum[i] / frames / 1e6));
        }
        System.err.println(sb.append(')'));
        if (gpuCount[0] + gpuCount[1] > 0) {
            System.err.printf(
                    "[skgfx] gpu ms (own passes, with glFinish): generated frame %.2f, real frame %.2f%n",
                    gpuCount[0] > 0 ? gpuSum[0] / gpuCount[0] : 0, gpuCount[1] > 0 ? gpuSum[1] / gpuCount[1] : 0);
        }
        clearReport(now);
    }

    /**
     * The fullscreen monitor, else (windowed, where GLFW reports none) the one the window overlaps
     * most, else the primary: a window on a second display runs at that display's refresh rate.
     */
    private static long monitorOf(long window) {
        long monitor = GLFW.glfwGetWindowMonitor(window);
        if (monitor != 0) return monitor;
        org.lwjgl.PointerBuffer monitors = GLFW.glfwGetMonitors();
        if (monitors != null && monitors.remaining() > 1) {
            int[] x = {0}, y = {0}, w = {0}, h = {0};
            GLFW.glfwGetWindowPos(window, x, y);
            GLFW.glfwGetWindowSize(window, w, h);
            int[][] rects = new int[monitors.remaining()][];
            for (int i = 0; i < rects.length; i++) {
                long other = monitors.get(monitors.position() + i);
                int[] mx = {0}, my = {0};
                GLFW.glfwGetMonitorPos(other, mx, my);
                GLFWVidMode mode = GLFW.glfwGetVideoMode(other);
                rects[i] = new int[] {mx[0], my[0], mode == null ? 0 : mode.width(), mode == null ? 0 : mode.height()};
            }
            int best = bestMonitor(x[0], y[0], w[0], h[0], rects);
            if (best >= 0) return monitors.get(monitors.position() + best);
        }
        return GLFW.glfwGetPrimaryMonitor();
    }

    /** -1 for none. */
    static int bestMonitor(int wx, int wy, int ww, int wh, int[][] monitors) {
        int best = -1;
        long bestArea = 0;
        for (int i = 0; i < monitors.length; i++) {
            long overlapX =
                    Math.min((long) wx + ww, (long) monitors[i][0] + monitors[i][2]) - Math.max(wx, monitors[i][0]);
            long overlapY =
                    Math.min((long) wy + wh, (long) monitors[i][1] + monitors[i][3]) - Math.max(wy, monitors[i][1]);
            if (overlapX <= 0 || overlapY <= 0) continue;
            if (overlapX * overlapY > bestArea) {
                bestArea = overlapX * overlapY;
                best = i;
            }
        }
        return best;
    }

    private static int refreshRate(long window) {
        try {
            long monitor = monitorOf(window);
            GLFWVidMode mode = monitor == 0 ? null : GLFW.glfwGetVideoMode(monitor);
            return mode == null ? 0 : mode.refreshRate();
        } catch (Throwable t) {
            return 0;
        }
    }
}
