package com.sirdank.skgfx;

import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL30;

/**
 * Entry points for the rewritten LWJGL call sites, on the render thread. Any failure permanently
 * disables the pipeline and falls back to the real calls: the game must keep running.
 */
public final class SkGfxHook {
    static final float SCALE = clamp(floatProp("skgfx.scale", 1f), 0.25f, 4f);
    static final float SHARPEN = clamp(floatProp("skgfx.sharpen", 0f), 0f, 1f);
    static final boolean DEBUG_TINT = Boolean.getBoolean("skgfx.debugTint");

    /** skgfx.fx: scene post-processing, see {@link SkGfxFx}; implies the HUD split. */
    static final boolean FX = SkGfxFxSettings.requested();

    static final boolean FRAME_GEN = Boolean.getBoolean("skgfx.fg");

    /**
     * The HUD pass goes into its own full-resolution transparent layer, composited over the scaled
     * scene at present.
     */
    static final boolean HUD_SPLIT = FRAME_GEN || FX || Boolean.getBoolean("skgfx.hudsplit");

    /**
     * Menus draw a 2D background first: ortho counts as the HUD only after this many depth-tested
     * draws.
     */
    private static final int MIN_WORLD_DRAWS = 20;

    /**
     * Frames after the first are presented from the game's own GL calls while it works on its next
     * frame; off, the swap waits between them and the game with it.
     */
    private static volatile boolean asyncPresent = FRAME_GEN
            && SkGfxPacer.SWAP_INTERVAL_0 // a swap that waits for the screen would hold the game mid-frame
            && !"false".equalsIgnoreCase(System.getProperty("skgfx.fg.async"));

    static boolean asyncPresent() {
        return asyncPresent;
    }

    static final boolean STATS = FRAME_GEN || Boolean.getBoolean("skgfx.stats");
    static final boolean COUNTER = !"false".equalsIgnoreCase(System.getProperty("skgfx.counter"));

    /** A failure turns this off for the rest of the run. */
    private static volatile boolean active = SCALE != 1f || SHARPEN > 0f || DEBUG_TINT || FRAME_GEN || FX || HUD_SPLIT;

    private static SkGfxPipeline pipeline;
    private static final SkGfxPacer pacer = STATS || COUNTER ? new SkGfxPacer() : null;

    private static final double[] NO_PHASES = new double[0];
    private static boolean swapIntervalForced;
    private static volatile boolean overlayFailed;
    // Plain direct buffers: clinit runs during agent start-up, before the game's LWJGL is necessarily
    // visible.
    private static final java.nio.IntBuffer sizeWidth = java.nio.ByteBuffer.allocateDirect(4)
            .order(java.nio.ByteOrder.nativeOrder())
            .asIntBuffer();
    private static final java.nio.IntBuffer sizeHeight = java.nio.ByteBuffer.allocateDirect(4)
            .order(java.nio.ByteOrder.nativeOrder())
            .asIntBuffer();

    private static void drawCounterOnWindow(long window, String text) {
        try {
            GLFW.glfwGetFramebufferSize(window, sizeWidth, sizeHeight);
            SkGfxOverlay.draw(text, Math.max(1, sizeWidth.get(0)), Math.max(1, sizeHeight.get(0)), false);
        } catch (Throwable t) {
            overlayFailed(t);
        }
    }

    /** Stays off for the run, not retried per frame. */
    static void overlayFailed(Throwable t) {
        overlayFailed = true;
        System.err.println("[skgfx] counter disabled after error: " + t);
    }

    static boolean overlayFailed() {
        return overlayFailed;
    }

    /** The counter shows green while true. */
    static boolean generating(double[] phases) {
        for (double phase : phases) if (phase < 0.9999) return true;
        return false;
    }

    /** Also called when a resize tears down an open HUD layer. */
    static boolean sceneNeedsRestoring(boolean hudBeforePrepare, boolean hudAfter) {
        return hudBeforePrepare || hudAfter;
    }

    /** A new window means a new GL context. */
    static boolean isNewWindow(long last, long now) {
        return last != 0 && now != 0 && last != now;
    }

    /** Test aid: stalls the pipeline to measure GPU time. */
    private static final boolean GPU_TIME = Boolean.getBoolean("skgfx.gpuTime");

    static boolean gpuTime() {
        return GPU_TIME;
    }

    // Finished frames waiting for their moment: queue[next] to queue[count - 1], due at queueDue.
    private static int queueCount, queueNext;
    private static long[] queueDue = new long[0];
    private static boolean[] queueGenerated = new boolean[0];
    private static long queueWindow;

    /**
     * Presents a queued frame that is due. Called before the game's texture binds and draws: often
     * enough, and never inside a glBegin.
     */
    static void pump() {
        if (queueNext >= queueCount || System.nanoTime() < queueDue[queueNext]) return;
        if (Thread.currentThread() != renderThread) return;
        try {
            // Our quad would be recorded into the game's display list.
            if (GL11.glGetInteger(GL11.GL_LIST_INDEX) != 0) return;
            long now = System.nanoTime();
            while (queueNext + 1 < queueCount && queueDue[queueNext + 1] <= now) dropQueued();
            presentQueued();
        } catch (Throwable t) {
            asyncFailed(t);
        }
    }

    private static void dropQueued() {
        int index = queueNext++;
        pacer.presented(queueDue[index], false, !queueGenerated[index]);
    }

    private static void presentQueued() {
        int index = queueNext++;
        pipeline.present(index, PRESENT_SWAP);
        pacer.swapped();
        pacer.presented(queueDue[index], true, !queueGenerated[index]);
        if (queueGenerated[index]) pacer.generatedFrame();
    }

    private static final Runnable PRESENT_SWAP = () -> GLFW.glfwSwapBuffers(queueWindow);

    private static void clearQueue() {
        queueCount = queueNext = 0;
    }

    /** Generation goes on with waits in the swap. */
    private static void asyncFailed(Throwable t) {
        System.err.println("[skgfx] presenting between swaps stopped after error: " + t);
        asyncPresent = false;
        clearQueue();
    }

    private static void queue(long window, float phase, SkGfxCamera.Estimate camera) {
        if (queueCount == queueDue.length) {
            queueDue = java.util.Arrays.copyOf(queueDue, queueCount + 2);
            queueGenerated = java.util.Arrays.copyOf(queueGenerated, queueCount + 2);
        }
        boolean real = phase >= 0.9999f;
        pipeline.queue(queueCount, real && DEBUG_HOLD ? 0.5f : real ? 1f : phase, camera);
        queueDue[queueCount] = pacer.due(phase);
        queueGenerated[queueCount] = !real;
        queueWindow = window;
        queueCount++;
    }

    /**
     * What the last frame left over ends with its real frame, which is shown even when the new frame
     * starts at once, in place of that one's first generated picture; only a newer real frame
     * replaces it.
     */
    static boolean showsLeftover(boolean startsNow, double[] phases) {
        return !startsNow || (phases.length > 0 && phases[0] < 0.9999);
    }

    /** True when a left over frame was shown just now. */
    private static boolean finishQueue(boolean startsNow, double[] phases) {
        boolean shown = false;
        try {
            while (queueNext < queueCount) {
                if (queueNext + 1 < queueCount || !showsLeftover(startsNow, phases)) dropQueued();
                else {
                    presentQueued();
                    shown = true;
                }
            }
        } catch (Throwable t) {
            asyncFailed(t);
        }
        clearQueue();
        return shown;
    }

    /** Presents what is due within the time the game may be held for. */
    private static void holdForQueue() {
        long limit = pacer.holdLimit();
        try {
            while (queueNext < queueCount && queueDue[queueNext] <= limit) {
                pacer.waitUntilDue(queueDue[queueNext]);
                presentQueued();
            }
        } catch (Throwable t) {
            asyncFailed(t);
        }
    }

    private static void timed(SkGfxPacer p, int index, Runnable pass) {
        if (!GPU_TIME) {
            pass.run();
            return;
        }
        GL11.glFinish();
        long start = System.nanoTime();
        pass.run();
        GL11.glFinish();
        p.gpu(index, (System.nanoTime() - start) / 1e6);
    }

    public static void swapBuffers(long window) {
        if (SkGfxTrace.ENABLED) SkGfxTrace.onSwap();
        if (!firstSwapLogged) {
            firstSwapLogged = true;
            System.err.println("[skgfx] first frame: offscreen pipeline "
                    + (active ? "on" : "off")
                    + ", post-processing "
                    + (FX ? "on" : "off")
                    + ", frame generation "
                    + (FRAME_GEN ? "on" : "off"));
        }
        renderThread = Thread.currentThread();
        checkContext(window);
        SkGfxPacer p = pacer;
        boolean mayGenerate = p != null && p.beginFrame(window);
        String counter = COUNTER && !overlayFailed && p != null ? p.counterText() : null;
        SkGfxCamera.Estimate camera = null;
        if (cameraOn) {
            try {
                trackCamera();
                camera = debugEstimate(CAMERA.estimate());
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        // A resize with the HUD open drops the layer and the answer to "was this a HUD frame": ask
        // first.
        boolean hudBefore = pipeline != null && pipeline.inUi();
        boolean shows = true; // whether the swap below has a new picture
        if (active) {
            try {
                if (pipeline == null) pipeline = new SkGfxPipeline();
                pipeline.setOverlay(counter, false);
                if (pipeline.prepare(window)) {
                    double[] phases = FRAME_GEN && p != null && pipeline.canBlend() && SkGfxPipeline.blitAvailable()
                            ? p.plan(mayGenerate)
                            : NO_PHASES;
                    boolean async = asyncPresent && phases.length > 0;
                    if (async) shows = p.due(phases[0]) <= System.nanoTime() + 300_000L;
                    boolean replaced = finishQueue(shows, phases) && shows;
                    async &= asyncPresent;
                    shows = !async || (shows && !replaced);
                    pipeline.setOverlay(counter, generating(phases));
                    pipeline.flowFrame(generating(phases), camera);
                    if (phases.length > 0 && SkGfxPacer.SWAP_INTERVAL_0 && !swapIntervalForced) {
                        swapIntervalForced = true;
                        GLFW.glfwSwapInterval(0);
                    }
                    if (async) {
                        for (int i = replaced ? 1 : 0; i < phases.length; i++) {
                            final float phase = (float) phases[i];
                            final SkGfxCamera.Estimate estimate = camera;
                            if (i > 0 || !shows)
                                timed(p, phase < 0.9999f ? 0 : 1, () -> queue(window, phase, estimate));
                            else if (phase >= 0.9999f)
                                timed(p, 1, () -> pipeline.draw(DEBUG_HOLD ? 0.5f : 1f, estimate));
                            else {
                                timed(p, 0, () -> pipeline.draw(phase, estimate));
                                p.generatedFrame();
                            }
                        }
                        pipeline.storeHistory();
                    } else if (phases.length > 0) {
                        // Each frame is the scene at its phase between the previous and this real frame (1.0 =
                        // this one); the last is shown
                        // by the swap below. The previous frame stays in history until every generated frame is
                        // drawn.
                        for (int i = 0; i < phases.length; i++) {
                            final float phase = (float) phases[i];
                            final boolean realFrame = phase >= 0.9999f;
                            if (i > 0) {
                                p.segment(2);
                                p.waitSpacing();
                                p.segment(3);
                            }
                            final SkGfxCamera.Estimate estimate = camera;
                            if (realFrame) {
                                // Test aid: -Dskgfx.fg.debugHold shows a generated frame in place of the real one.
                                if (DEBUG_HOLD) pipeline.draw(0.5f, estimate);
                                else timed(p, 1, () -> pipeline.draw(1f));
                            } else {
                                timed(p, 0, () -> pipeline.draw(phase, estimate));
                                p.generatedFrame();
                            }
                            if (i < phases.length - 1) {
                                p.segment(0);
                                GLFW.glfwSwapBuffers(window);
                                p.segment(1);
                                p.swapped();
                            }
                        }
                        pipeline.storeHistory();
                        p.segment(4);
                    } else {
                        pipeline.draw(1f);
                        if (FRAME_GEN) pipeline.storeHistory();
                        if (p != null) p.segment(0);
                    }
                } else {
                    clearQueue(); // its pictures went with the old targets
                    shows = !pipeline.resized();
                }
            } catch (Throwable t) {
                disable(t);
            }
        }
        if (p != null) p.segment(0);
        // No offscreen pipeline: the game drew into the window, so the counter goes on top.
        if (!active && counter != null) drawCounterOnWindow(window, counter);
        if (shows) {
            GLFW.glfwSwapBuffers(window);
            if (p != null) {
                p.segment(5);
                p.swapped();
            }
        }
        if (active && queueCount > 0) {
            holdForQueue();
            p.segment(3);
        }
        if (active) {
            try {
                boolean hud = sceneNeedsRestoring(hudBefore, pipeline.inUi());
                pipeline.endUi();
                pipeline.afterSwap();
                if (hud) restoreSceneState();
            } catch (Throwable t) {
                disable(t);
            }
        }
        worldDraws = 0;
        UP.finishFrame();
        LIGHTS.finishFrame();
        if (p != null) {
            p.segment(6);
            p.endFrame();
        }
    }

    private static boolean firstSwapLogged;
    private static long lastWindow;
    private static Thread renderThread;

    /**
     * New window, new GL context: our objects are forgotten, not deleted (their names mean something
     * else now), and rebuilt.
     */
    private static void checkContext(long window) {
        if (isNewWindow(lastWindow, window) && pipeline != null) {
            System.err.println("[skgfx] the game's window was recreated: building the offscreen target again");
            pipeline = null;
            clearQueue();
            SkGfxPipeline.forgetContext();
            swapIntervalForced = false;
            blendSeparate = null;
            onDefaultFramebuffer = true;
            depthTest = false;
            worldDraws = 0;
            if (pacer != null) pacer.windowChanged();
        }
        if (window != 0) lastWindow = window;
    }

    /** Render thread only. */
    private static boolean onDefaultFramebuffer = true;

    public static void bindFramebuffer(int target, int framebuffer) {
        boolean reads = target == GL_READ_FRAMEBUFFER;
        // Only a bind that sets the draw framebuffer says where the game draws.
        if (!reads) onDefaultFramebuffer = framebuffer == 0;
        if (active && framebuffer == 0 && pipeline != null) {
            // A worker's shared context is not a recreated window.
            if (Thread.currentThread() == renderThread) checkContext(GLFW.glfwGetCurrentContext());
            if (pipeline != null)
                framebuffer = redirected(target, framebuffer, pipeline.framebuffer(), pipeline.readFramebuffer());
        }
        GL30.glBindFramebuffer(target, framebuffer);
        // The HUD layer's alpha rule belongs to the HUD layer only, not to a framebuffer of the game's
        // own.
        if (!reads && inUi()) applyBlend();
    }

    static final int GL_READ_FRAMEBUFFER = 0x8CA8;

    /**
     * Window (0) maps to the offscreen target: the multisampled one to draw into, the resolved one to
     * read from.
     */
    static int redirected(int target, int framebuffer, int drawTarget, int readTarget) {
        if (framebuffer != 0) return framebuffer;
        return target == GL_READ_FRAMEBUFFER ? readTarget : drawTarget;
    }

    /** A multisampled target cannot be read: resolve first, then point reads at the copy. */
    public static void beforeRead() {
        if (active && onDefaultFramebuffer && pipeline != null) {
            try {
                if (pipeline.inUi()) pipeline.compositeUiForRead();
                else pipeline.resolve();
            } catch (Throwable t) {
                disable(t);
            }
        }
    }

    /** Rasterize into the scaled target; the game's own offscreen passes keep their real sizes. */
    public static void viewport(int x, int y, int width, int height) {
        vx = x;
        vy = y;
        vw = width;
        vh = height;
        haveViewport = true;
        if (active && onDefaultFramebuffer && !inUi()) {
            GL11.glViewport(scaledPos(x), scaledPos(y), scaledRect(width, SCALE), scaledRect(height, SCALE));
        } else {
            GL11.glViewport(x, y, width, height);
        }
    }

    public static void scissor(int x, int y, int width, int height) {
        sx = x;
        sy = y;
        sw = width;
        sh = height;
        haveScissor = true;
        if (active && onDefaultFramebuffer && !inUi()) {
            GL11.glScissor(scaledPos(x), scaledPos(y), scaledRect(width, SCALE), scaledRect(height, SCALE));
        } else {
            GL11.glScissor(x, y, width, height);
        }
    }

    // HUD split: state the game believes it has, restored when the layer ends.
    private static int vx, vy, vw, vh, sx, sy, sw, sh;
    private static boolean haveViewport, haveScissor;
    // GL's defaults until the game says otherwise.
    private static int blendSrc = GL11.GL_ONE, blendDst = GL11.GL_ZERO;
    private static boolean depthTest;
    private static int worldDraws;
    private static boolean hudAnnounced;
    private static int cameraFrames, cameraValid;

    /**
     * Test aid: {@code -Dskgfx.fg.debugShift=dx,dy,dz} replaces the camera delta with a fixed
     * eye-space translation.
     */
    private static final boolean DEBUG_HOLD = Boolean.getBoolean("skgfx.fg.debugHold");

    private static final double[] DEBUG_SHIFT = parseShift(System.getProperty("skgfx.fg.debugShift"));

    /**
     * A malformed test property is ignored with a warning: it must never stop the game from starting.
     */
    static double[] parseShift(String value) {
        if (value == null) return null;
        String[] parts = value.split(",");
        if (parts.length != 3) {
            System.err.println("[skgfx] ignoring skgfx.fg.debugShift: expected dx,dy,dz but got \"" + value + "\"");
            return null;
        }
        try {
            return SkGfxCamera.translation(
                    Double.parseDouble(parts[0].trim()),
                    Double.parseDouble(parts[1].trim()),
                    Double.parseDouble(parts[2].trim()));
        } catch (NumberFormatException e) {
            System.err.println("[skgfx] ignoring skgfx.fg.debugShift: \"" + value + "\" is not three numbers");
            return null;
        }
    }

    private static SkGfxCamera.Estimate debugEstimate(SkGfxCamera.Estimate real) {
        if (DEBUG_SHIFT == null || real.projection() == null) return real;
        return new SkGfxCamera.Estimate(DEBUG_SHIFT, real.pairs(), real.agreeing(), real.projection());
    }

    private static void trackCamera() {
        CAMERA.finishFrame();
        SkGfxCamera.Estimate e = CAMERA.estimate();
        cameraFrames++;
        if (e.valid()) cameraValid++;
        if (cameraFrames % 300 == 0) {
            String move = "";
            if (e.valid()) {
                double[] d = e.delta();
                move = String.format(", last move %.4f %.4f %.4f", d[12], d[13], d[14]);
            }
            System.err.println("[skgfx] camera: valid "
                    + cameraValid
                    + "/"
                    + cameraFrames
                    + " frames, last pairs "
                    + e.pairs()
                    + " agreeing "
                    + e.agreeing()
                    + move);
            cameraFrames = cameraValid = 0;
        }
    }

    // Camera tracking: replays the game's matrix, bind and draw calls.
    static final SkGfxCamera CAMERA = FRAME_GEN ? new SkGfxCamera() : null;

    /** Off after one failure; the real GL calls always go through. */
    private static volatile boolean cameraOn = CAMERA != null;

    /** Frames are still presented. */
    static void cameraFailed(Throwable t) {
        if (cameraOn) System.err.println("[skgfx] camera tracking stopped after error: " + t);
        cameraOn = false;
    }

    static boolean cameraTracking() {
        return cameraOn;
    }

    public static void matrixMode(int mode) {
        projectionMode = mode == SkGfxCamera.PROJECTION;
        if (cameraOn) {
            try {
                CAMERA.matrixMode(mode);
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        GL11.glMatrixMode(mode);
    }

    public static void loadIdentity() {
        if (projectionMode) projectionIdentity = true;
        if (cameraOn) {
            try {
                CAMERA.loadIdentity();
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        GL11.glLoadIdentity();
    }

    public static void pushMatrix() {
        if (cameraOn) {
            try {
                CAMERA.push();
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        GL11.glPushMatrix();
    }

    public static void popMatrix() {
        if (cameraOn) {
            try {
                CAMERA.pop();
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        GL11.glPopMatrix();
    }

    public static void translatef(float x, float y, float z) {
        if (cameraOn) {
            try {
                CAMERA.translate(x, y, z);
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        GL11.glTranslatef(x, y, z);
    }

    public static void scalef(float x, float y, float z) {
        if (cameraOn) {
            try {
                CAMERA.scale(x, y, z);
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        GL11.glScalef(x, y, z);
    }

    public static void rotatef(float angle, float x, float y, float z) {
        if (FX && !projectionMode && depthTest) UP.rotated(angle, x, y, z);
        if (cameraOn) {
            try {
                CAMERA.rotate(angle, x, y, z);
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        GL11.glRotatef(angle, x, y, z);
    }

    public static void loadMatrixf(java.nio.FloatBuffer m) {
        if (projectionMode) projectionLoaded(m);
        if (cameraOn) {
            try {
                CAMERA.load(m);
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        GL11.glLoadMatrixf(m);
    }

    public static void multMatrixf(java.nio.FloatBuffer m) {
        if (projectionMode && projectionIdentity) projectionLoaded(m);
        else if (projectionMode) projectionIdentity = false;
        if (cameraOn) {
            try {
                CAMERA.multiply(m);
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        GL11.glMultMatrixf(m);
    }

    public static void frustum(double l, double r, double b, double t, double n, double f) {
        if (cameraOn) {
            try {
                CAMERA.perspective(l, r, b, t, n, f);
            } catch (Throwable e) {
                cameraFailed(e);
            }
        }
        if (projectionMode && SkGfxCamera.validFrustum(l, r, b, t, n, f)) {
            frustumNow = new double[] {l, r, b, t, n, f};
            projectionIdentity = false;
        }
        GL11.glFrustum(l, r, b, t, n, f);
    }

    public static void bindTexture(int target, int texture) {
        pump();
        if (cameraOn) {
            try {
                CAMERA.bindTexture(texture);
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        GL11.glBindTexture(target, texture);
    }

    public static void bindBuffer(int target, int buffer) {
        if (cameraOn) {
            try {
                if (target == org.lwjgl.opengl.GL15.GL_ARRAY_BUFFER) CAMERA.bindArray(buffer);
                else if (target == org.lwjgl.opengl.GL15.GL_ELEMENT_ARRAY_BUFFER) CAMERA.bindElement(buffer);
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        org.lwjgl.opengl.GL15.glBindBuffer(target, buffer);
    }

    public static void drawRangeElements(int mode, int start, int end, int count, int type, long offset) {
        pump();
        if (depthTest) {
            worldDraws++;
            if (frustumNow != null) worldFrustum = frustumNow;
            if (onDefaultFramebuffer && !inUi()) LIGHTS.drawn();
        }
        if (cameraOn) {
            try {
                CAMERA.draw(mode, start, end, count, type, offset);
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        org.lwjgl.opengl.GL12.glDrawRangeElements(mode, start, end, count, type, offset);
    }

    private static Boolean blendSeparate;

    private static boolean blendSeparate() {
        if (blendSeparate == null) blendSeparate = GL.getCapabilities().glBlendFuncSeparate != 0L;
        return blendSeparate;
    }

    private static boolean inUi() {
        return pipeline != null && pipeline.inUi();
    }

    public static void enable(int cap) {
        if (cap == GL11.GL_DEPTH_TEST) depthTest = true;
        else LIGHTS.enabled(cap, true);
        GL11.glEnable(cap);
    }

    public static void disable(int cap) {
        if (cap == GL11.GL_DEPTH_TEST) depthTest = false;
        else LIGHTS.enabled(cap, false);
        GL11.glDisable(cap);
    }

    /** Counts depth-tested draws, i.e. 3D world geometry. */
    public static void beforeDraw() {
        pump();
        if (depthTest) {
            worldDraws++;
            if (frustumNow != null) worldFrustum = frustumNow;
            if (onDefaultFramebuffer && !inUi()) LIGHTS.drawn();
        }
    }

    // Post-processing: the projection the 3D world was drawn with, read from the game's glFrustum
    // calls.
    private static boolean projectionMode, projectionIdentity;
    private static double[] frustumNow, worldFrustum;

    /** Most engines set the matrix directly: read the frustum from it if perspective. */
    private static void projectionLoaded(java.nio.FloatBuffer m) {
        projectionIdentity = false;
        double[] f = frustumOf(m);
        if (f != null) frustumNow = f;
    }

    /**
     * {l, r, b, t, near, far} of a column-major perspective matrix, null for anything else (ortho,
     * identity, mirrored).
     */
    static double[] frustumOf(java.nio.FloatBuffer m) {
        int p = m.position();
        if (m.remaining() < 16) return null;
        double m0 = m.get(p), m5 = m.get(p + 5), m8 = m.get(p + 8), m9 = m.get(p + 9), m10 = m.get(p + 10);
        double m11 = m.get(p + 11), m14 = m.get(p + 14), m15 = m.get(p + 15);
        if (m11 != -1.0 || m15 != 0.0 || !(m0 > 0) || !(m5 > 0)) return null;
        double near = m14 / (m10 - 1.0), far = m14 / (m10 + 1.0);
        if (!(near > 0) || !(far > near) || !Double.isFinite(far)) return null;
        double[] frustum = {
            near * (m8 - 1.0) / m0, near * (m8 + 1.0) / m0, near * (m9 - 1.0) / m5, near * (m9 + 1.0) / m5, near, far
        };
        return SkGfxCamera.validFrustum(frustum[0], frustum[1], frustum[2], frustum[3], near, far) ? frustum : null;
    }

    /** Which way is up in eye space, as most of the world's objects have it. */
    private static final SkGfxUp UP = new SkGfxUp();

    private static final SkGfxLights LIGHTS = new SkGfxLights();

    static SkGfxLights lights() {
        return LIGHTS;
    }

    public static void lightfv(int light, int name, java.nio.FloatBuffer value) {
        GL11.glLightfv(light, name, value);
        LIGHTS.set(light, name, value);
    }

    public static void lightf(int light, int name, float value) {
        GL11.glLightf(light, name, value);
        LIGHTS.falloff(light, name, value);
    }

    static double[] worldUp() {
        return UP.direction();
    }

    /**
     * The solid world is drawn writing depth, then what floats over it without: the first switch off
     * is the moment to keep a picture of the solid world alone.
     */
    public static void depthMask(boolean write) {
        if (!write && active && onDefaultFramebuffer && depthTest && worldDraws >= MIN_WORLD_DRAWS && !inUi()) {
            if (pipeline != null) pipeline.solidDone();
        }
        GL11.glDepthMask(write);
    }

    /** Of the last perspective projection a depth-tested draw used, or null. */
    static double[] worldFrustum() {
        return worldFrustum;
    }

    /**
     * The first full-window ortho after the 3D world is where the HUD starts: from there draws go to
     * the HUD layer.
     */
    public static void ortho(double left, double right, double bottom, double top, double near, double far) {
        GL11.glOrtho(left, right, bottom, top, near, far);
        if (projectionMode) frustumNow = null;
        if (cameraOn) {
            try {
                CAMERA.orthographic();
            } catch (Throwable t) {
                cameraFailed(t);
            }
        }
        if (active
                && onDefaultFramebuffer
                && worldDraws >= MIN_WORLD_DRAWS
                && pipeline != null
                && !pipeline.inUi()
                && pipeline.matchesWindow(right - left, top - bottom)) {
            try {
                pipeline.beginUi();
                if (cameraOn) {
                    try {
                        CAMERA.endWorld();
                    } catch (Throwable t) {
                        cameraFailed(t);
                    }
                }
                if (!hudAnnounced) {
                    hudAnnounced = true;
                    System.err.println("[skgfx] HUD layer starts after " + worldDraws + " depth-tested draws");
                }
                if (pipeline.inUi()) {
                    // The scene's scaled scissor and the pipeline's real-sized viewport are not what the game
                    // believes it has.
                    if (haveViewport) GL11.glViewport(vx, vy, vw, vh);
                    if (haveScissor) GL11.glScissor(sx, sy, sw, sh);
                    applyBlend();
                }
            } catch (Throwable t) {
                disable(t);
            }
        }
    }

    /**
     * In the HUD layer, colour blends as the game asked but alpha accumulates as coverage, so the
     * layer composites.
     */
    public static void blendFunc(int src, int dst) {
        blendSrc = src;
        blendDst = dst;
        applyBlend();
    }

    /** Alpha accumulates as coverage, except under additive blending. */
    static int coverageSrcAlpha(int dst) {
        return dst == GL11.GL_ONE ? GL11.GL_ZERO : GL11.GL_ONE;
    }

    static int coverageDstAlpha(int dst) {
        // Additive light (dst = ONE) covers nothing: alpha is left alone or glows would darken the
        // scene behind them.
        return dst == GL11.GL_ONE ? GL11.GL_ONE : GL11.GL_ONE_MINUS_SRC_ALPHA;
    }

    private static void applyBlend() {
        if (inUi() && onDefaultFramebuffer && blendSeparate()) {
            GL14.glBlendFuncSeparate(blendSrc, blendDst, coverageSrcAlpha(blendDst), coverageDstAlpha(blendDst));
        } else {
            GL11.glBlendFunc(blendSrc, blendDst);
        }
    }

    private static void restoreSceneState() {
        GL11.glBlendFunc(blendSrc, blendDst);
        if (haveViewport) GL11.glViewport(scaledPos(vx), scaledPos(vy), scaledRect(vw, SCALE), scaledRect(vh, SCALE));
        else if (pipeline != null) GL11.glViewport(0, 0, pipeline.scaledWidth(), pipeline.scaledHeight());
        if (haveScissor) GL11.glScissor(scaledPos(sx), scaledPos(sy), scaledRect(sw, SCALE), scaledRect(sh, SCALE));
    }

    /** At least 1: a framebuffer cannot be empty. */
    static int scaled(int size) {
        return Math.max(1, Math.round(size * SCALE));
    }

    /**
     * May be empty: a zero-wide scissor discards everything, and rounding it up to 1 would let a
     * pixel column through.
     */
    static int scaledRect(int size, float scale) {
        return size <= 0 ? size : Math.max(1, Math.round(size * scale));
    }

    private static int scaledPos(int position) {
        return Math.round(position * SCALE);
    }

    private static void disable(Throwable t) {
        boolean hud = inUi();
        active = false;
        cameraOn = false;
        clearQueue();
        System.err.println("[skgfx] disabled after error: " + t);
        t.printStackTrace();
        try {
            if (pipeline != null) pipeline.release();
        } catch (Throwable ignored) {
            // the original error is the one that matters
        }
        pipeline = null;
        // The game carries on drawing straight into the window: with what it believes it has set, not
        // our scaled state.
        try {
            onDefaultFramebuffer = true;
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            if (hud) GL11.glBlendFunc(blendSrc, blendDst);
            if (haveViewport) GL11.glViewport(vx, vy, vw, vh);
            if (haveScissor) GL11.glScissor(sx, sy, sw, sh);
        } catch (Throwable ignored) {
            // no usable context: nothing more to put back
        }
    }

    static float floatProp(String key, float fallback) {
        return (float) SkGfxPacer.finiteOr(System.getProperty(key), fallback);
    }

    private static float clamp(float value, float min, float max) {
        return Math.min(max, Math.max(min, value));
    }

    private SkGfxHook() {}
}
