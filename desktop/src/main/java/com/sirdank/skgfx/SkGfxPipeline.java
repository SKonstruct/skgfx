package com.sirdank.skgfx;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.GL_SAMPLES;
import static org.lwjgl.opengl.GL13.GL_TEXTURE0;
import static org.lwjgl.opengl.GL13.GL_TEXTURE1;
import static org.lwjgl.opengl.GL13.glActiveTexture;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import org.lwjgl.BufferUtils;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;

/**
 * Offscreen target the game is steered into, plus the full-screen present pass: bilinear scale with
 * optional CAS. Written for the game's own context (GL 2.1 compat, GLSL 1.20, FBOs via the GL30
 * entry points it uses).
 *
 * <p>Per frame: the game draws into {@link #framebuffer()}, {@link #prepare(long)} and {@link
 * #draw(float)} composite it just before the real swap, and {@link #afterSwap()} rebinds it.
 * Without the HUD split the HUD scales with the scene.
 *
 * <p>MSAA is a window setting that would be lost offscreen, so the target takes the window's sample
 * count and is resolved before presenting and before game read-backs.
 */
final class SkGfxPipeline {
    private final IntBuffer widthBuf = BufferUtils.createIntBuffer(1);
    private final IntBuffer heightBuf = BufferUtils.createIntBuffer(1);

    private int realWidth, realHeight;
    private int framebuffer, colorTexture, depthStencil, program;

    /** Frame generation only, for camera reprojection; 0 when unavailable. */
    private int depthTexture;

    private int reprojProgram;
    private int reprojToCur, reprojToPrev, reprojFrustum, reprojPhase, reprojNearFar;
    private final FloatBuffer matrixA = BufferUtils.createFloatBuffer(16), matrixB = BufferUtils.createFloatBuffer(16);

    /** All zero without window MSAA. */
    private int samples, msaaFramebuffer, msaaColor, msaaDepth;

    private int scaledWidth, scaledHeight;
    private int texelUniform, sharpenUniform, blendUniform;
    private boolean hasFrame;
    private boolean minimizedLogged;
    private int historyTexture, historyFramebuffer;
    private boolean historyValid, historyHud;
    private static Boolean blitAvailable;

    /** Transparent real-resolution layer the HUD pass is redirected into (see beginUi). */
    private int uiFramebuffer, uiTexture, uiDepth, uiProgram;

    private boolean inUi;

    /** Nothing draws into the scene after the HUD begins, so presenting need not resolve again. */
    private boolean sceneResolvedForUi;

    private int uiSamples, uiMsaaFramebuffer, uiMsaaColor, uiMsaaDepth;
    private int genFramebuffer, genTexture;

    /** Finished window pictures waiting for their moment (see {@link #queue}). */
    private int[] queueFramebuffers = new int[0], queueTextures = new int[0];

    /** Where {@link #draw} puts the finished picture: the window, or one of the queue's. */
    private int outputFramebuffer;

    /**
     * The game runs with LWJGL NoChecks: a missing entry point is a JVM crash, so blit and
     * multisample code is gated on this.
     */
    static boolean blitAvailable() {
        if (blitAvailable == null) {
            try {
                GLCapabilities caps = GL.getCapabilities();
                blitAvailable = caps.glBlitFramebuffer != 0L && caps.glRenderbufferStorageMultisample != 0L;
            } catch (Throwable t) {
                blitAvailable = false;
            }
            System.err.println(
                    "[skgfx] framebuffer blit/multisample " + (blitAvailable ? "available" : "NOT available"));
        }
        return blitAvailable;
    }

    int scaledWidth() {
        return scaledWidth;
    }

    int scaledHeight() {
        return scaledHeight;
    }

    int framebuffer() {
        if (inUi) return uiSamples > 0 ? uiMsaaFramebuffer : uiFramebuffer;
        return samples > 0 ? msaaFramebuffer : framebuffer;
    }

    int readFramebuffer() {
        return inUi ? uiFramebuffer : framebuffer;
    }

    boolean inUi() {
        return inUi;
    }

    boolean matchesWindow(double width, double height) {
        return realWidth > 0 && Math.abs(width - realWidth) < 1.5 && Math.abs(height - realHeight) < 1.5;
    }

    /**
     * Resolves the scene, then redirects the game into a cleared transparent HUD layer at window
     * resolution, so the HUD is never warped or blended and stays crisp at a lower scene scale.
     */
    void beginUi() {
        if (framebuffer == 0 || realWidth == 0) return;
        resolve();
        sceneResolvedForUi = true;
        runFx();
        ensureUi();
        inUi = true;
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer());
        glPushAttrib(
                GL_COLOR_BUFFER_BIT | GL_SCISSOR_BIT | GL_ENABLE_BIT | GL_DEPTH_BUFFER_BIT | GL_STENCIL_BUFFER_BIT);
        try {
            glDisable(GL_SCISSOR_TEST);
            glColorMask(true, true, true, true);
            glDepthMask(true);
            glStencilMask(0xFF);
            glClearColor(0f, 0f, 0f, 0f);
            glClearDepth(1.0);
            glClearStencil(0);
            glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT | GL_STENCIL_BUFFER_BIT);
        } finally {
            glPopAttrib();
        }
        // The game's viewport state is the scene's (scaled); the HUD layer is real-sized.
        glViewport(0, 0, realWidth, realHeight);
    }

    void endUi() {
        inUi = false;
        sceneResolvedForUi = false;
    }

    private void ensureUi() {
        if (uiFramebuffer != 0) return;
        int savedTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
        uiTexture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, uiTexture);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(
                GL_TEXTURE_2D, 0, GL_RGBA8, realWidth, realHeight, 0, GL_RGBA, GL_UNSIGNED_BYTE, (java.nio.ByteBuffer)
                        null);
        glBindTexture(GL_TEXTURE_2D, savedTexture);
        uiDepth = glGenRenderbuffers();
        glBindRenderbuffer(GL_RENDERBUFFER, uiDepth);
        glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH24_STENCIL8, realWidth, realHeight);
        glBindRenderbuffer(GL_RENDERBUFFER, 0);
        uiFramebuffer = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, uiFramebuffer);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, uiTexture, 0);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_RENDERBUFFER, uiDepth);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("HUD framebuffer incomplete");
        }
        createUiMultisample();
        ensureUiProgram();
    }

    private void ensureUiProgram() {
        if (uiProgram != 0) return;
        uiProgram = program(VERTEX_SOURCE, """
              #version 120
              uniform sampler2D uTex;
              void main() { gl_FragColor = texture2D(uTex, gl_TexCoord[0].st); }
              """);
        int savedProgram = glGetInteger(GL_CURRENT_PROGRAM);
        glUseProgram(uiProgram);
        glUniform1i(glGetUniformLocation(uiProgram, "uTex"), 0);
        glUseProgram(savedProgram);
    }

    /** Leaves the game drawing into the multisampled layer. */
    void resolveUi() {
        if (!inUi || uiSamples == 0) return;
        blit(uiMsaaFramebuffer, uiFramebuffer, false, realWidth, realHeight);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, uiMsaaFramebuffer);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, uiFramebuffer);
    }

    private void createUiMultisample() {
        uiSamples = 0;
        if (samples < 2 || !blitAvailable()) return;
        try {
            uiMsaaColor = glGenRenderbuffers();
            glBindRenderbuffer(GL_RENDERBUFFER, uiMsaaColor);
            glRenderbufferStorageMultisample(GL_RENDERBUFFER, samples, GL_RGBA8, realWidth, realHeight);
            uiMsaaDepth = glGenRenderbuffers();
            glBindRenderbuffer(GL_RENDERBUFFER, uiMsaaDepth);
            glRenderbufferStorageMultisample(GL_RENDERBUFFER, samples, GL_DEPTH24_STENCIL8, realWidth, realHeight);
            glBindRenderbuffer(GL_RENDERBUFFER, 0);
            uiMsaaFramebuffer = glGenFramebuffers();
            glBindFramebuffer(GL_FRAMEBUFFER, uiMsaaFramebuffer);
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, uiMsaaColor);
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_RENDERBUFFER, uiMsaaDepth);
            if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("multisampled HUD framebuffer incomplete");
            }
            uiSamples = samples;
        } catch (Throwable t) {
            System.err.println("[skgfx] no MSAA on the HUD layer: " + t);
            disposeUiMultisample();
            while (glGetError() != GL_NO_ERROR) {}
        }
    }

    private void ensureGen() {
        if (genFramebuffer != 0) return;
        genTexture = windowTexture();
        genFramebuffer = framebufferFor(genTexture);
    }

    private int windowTexture() {
        int savedTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int texture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, texture);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(
                GL_TEXTURE_2D, 0, GL_RGBA8, realWidth, realHeight, 0, GL_RGBA, GL_UNSIGNED_BYTE, (java.nio.ByteBuffer)
                        null);
        glBindTexture(GL_TEXTURE_2D, savedTexture);
        return texture;
    }

    private static int framebufferFor(int texture) {
        int target = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, target);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("generated-frame framebuffer incomplete");
        }
        return target;
    }

    /** As {@link #draw}, but kept for {@link #present} instead of shown. */
    void queue(int index, float blend, SkGfxCamera.Estimate camera) {
        if (index >= queueFramebuffers.length) {
            queueFramebuffers = java.util.Arrays.copyOf(queueFramebuffers, index + 1);
            queueTextures = java.util.Arrays.copyOf(queueTextures, index + 1);
        }
        ensureUiProgram();
        if (queueFramebuffers[index] == 0) {
            queueTextures[index] = windowTexture();
            queueFramebuffers[index] = framebufferFor(queueTextures[index]);
        }
        outputFramebuffer = queueFramebuffers[index];
        try {
            draw(blend, camera);
        } finally {
            outputFramebuffer = 0;
        }
    }

    /**
     * Draws a queued picture into the window from the middle of the game's frame: everything it had
     * set, both framebuffer bindings included, is as before afterwards.
     */
    void present(int index, Runnable swap) {
        int drawBinding = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int readBinding = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        int savedProgram = glGetInteger(GL_CURRENT_PROGRAM);
        glPushAttrib(SAVED_STATE);
        try {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            fullScreenState();
            glViewport(0, 0, realWidth, realHeight);
            glUseProgram(uiProgram);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, queueTextures[index]);
            drawFullScreenQuad();
            swap.run();
        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, drawBinding);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, readBinding);
            glUseProgram(savedProgram);
            glPopAttrib();
        }
    }

    /** Every pass of the agent's saves this and then calls {@link #fullScreenState}. */
    static final int SAVED_STATE = GL_ENABLE_BIT
            | GL_COLOR_BUFFER_BIT
            | GL_DEPTH_BUFFER_BIT
            | GL_TEXTURE_BIT
            | GL_CURRENT_BIT
            | GL_VIEWPORT_BIT
            | GL_SCISSOR_BIT
            | GL_STENCIL_BUFFER_BIT
            | GL_POLYGON_BIT;

    static void fullScreenState() {
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_STENCIL_TEST);
        glDisable(GL_SCISSOR_TEST);
        glDisable(GL_BLEND);
        glDisable(GL_ALPHA_TEST);
        glDisable(GL_CULL_FACE); // a face left culled by the game would cull the full-screen quad
        for (int plane = 0; plane < 6; plane++) glDisable(GL_CLIP_PLANE0 + plane);
        glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
        glColorMask(true, true, true, true);
    }

    private void disposeQueue() {
        for (int i = 0; i < queueFramebuffers.length; i++) {
            if (queueFramebuffers[i] != 0) glDeleteFramebuffers(queueFramebuffers[i]);
            if (queueTextures[i] != 0) glDeleteTextures(queueTextures[i]);
        }
        queueFramebuffers = new int[0];
        queueTextures = new int[0];
    }

    private void disposeUiMultisample() {
        if (uiMsaaFramebuffer != 0) {
            glDeleteFramebuffers(uiMsaaFramebuffer);
            uiMsaaFramebuffer = 0;
        }
        if (uiMsaaColor != 0) {
            glDeleteRenderbuffers(uiMsaaColor);
            uiMsaaColor = 0;
        }
        if (uiMsaaDepth != 0) {
            glDeleteRenderbuffers(uiMsaaDepth);
            uiMsaaDepth = 0;
        }
        uiSamples = 0;
    }

    private void disposeUi() {
        disposeUiMultisample();
        if (genFramebuffer != 0) {
            glDeleteFramebuffers(genFramebuffer);
            genFramebuffer = 0;
        }
        if (genTexture != 0) {
            glDeleteTextures(genTexture);
            genTexture = 0;
        }
        if (uiFramebuffer != 0) {
            glDeleteFramebuffers(uiFramebuffer);
            uiFramebuffer = 0;
        }
        if (uiTexture != 0) {
            glDeleteTextures(uiTexture);
            uiTexture = 0;
        }
        if (uiDepth != 0) {
            glDeleteRenderbuffers(uiDepth);
            uiDepth = 0;
        }
        inUi = false;
        sceneResolvedForUi = false;
    }

    static void drawFullScreenQuad() {
        glBegin(GL_QUADS);
        glTexCoord2f(0f, 0f);
        glVertex2f(-1f, -1f);
        glTexCoord2f(1f, 0f);
        glVertex2f(1f, -1f);
        glTexCoord2f(1f, 1f);
        glVertex2f(1f, 1f);
        glTexCoord2f(0f, 1f);
        glVertex2f(-1f, 1f);
        glEnd();
    }

    /**
     * Lays the HUD over the scene so a screenshot taken during the HUD reads the finished picture.
     */
    void compositeUiForRead() {
        if (!inUi || uiFramebuffer == 0) return;
        resolveUi();
        int savedProgram = glGetInteger(GL_CURRENT_PROGRAM);
        glPushAttrib(SAVED_STATE);
        try {
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
            fullScreenState();
            glEnable(GL_BLEND);
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            glViewport(0, 0, scaledWidth, scaledHeight);
            glUseProgram(uiProgram);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, uiTexture);
            drawFullScreenQuad();
        } finally {
            glUseProgram(savedProgram);
            glPopAttrib();
        }
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer());
        glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffer);
    }

    /** Leaves reads on the resolved copy and draws on the multisampled target. */
    void resolve() {
        if (samples == 0 || msaaFramebuffer == 0) return;
        blit(msaaFramebuffer, framebuffer, true);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, msaaFramebuffer);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffer);
    }

    /** The blit ignores scissor only when it is off. */
    private void blit(int source, int target, boolean depth) {
        blit(source, target, depth, scaledWidth, scaledHeight);
    }

    private void blit(int source, int target, boolean depth, int width, int height) {
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        if (scissor) glDisable(GL_SCISSOR_TEST);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, source);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
        glBlitFramebuffer(
                0,
                0,
                width,
                height,
                0,
                0,
                width,
                height,
                GL_COLOR_BUFFER_BIT | (depth && depthTexture != 0 ? GL_DEPTH_BUFFER_BIT : 0),
                GL_NEAREST);
        if (scissor) glEnable(GL_SCISSOR_TEST);
    }

    static boolean isMinimized(int width, int height) {
        return width <= 0 || height <= 0;
    }

    /**
     * The window changed size and the last frame went with the old target: the window's own buffer is
     * empty, and swapping it would flash black.
     */
    boolean resized() {
        return resized;
    }

    private boolean resized;

    /** False when there is nothing of ours to show and the window should stay as the game drew it. */
    boolean prepare(long window) {
        resized = false;
        GLFW.glfwGetFramebufferSize(window, widthBuf, heightBuf);
        // Minimized (0 x 0): keep the targets for when the window comes back instead of rebuilding them
        // 1 x 1 and again.
        if (isMinimized(widthBuf.get(0), heightBuf.get(0))) {
            if (!minimizedLogged) {
                minimizedLogged = true;
                System.err.println("[skgfx] the window reports a framebuffer of "
                        + widthBuf.get(0)
                        + " x "
                        + heightBuf.get(0)
                        + ": waiting for a real size");
            }
            return false;
        }
        boolean first = realWidth == 0;
        boolean fresh = ensure(window);
        resized = fresh && !first;
        if (fresh) historyValid = false;
        if (fresh || !hasFrame) return false;
        // Without a HUD start the game's windows are already in the scene: no effects over those.
        if (!sceneResolvedForUi) resolve();
        resolveUi();
        return true;
    }

    /** With the plain blend set up instead when the shader is refused, now and from then on. */
    private void reproject(double[] toCur, double[] toPrev, double[] frustum, float phase) {
        try {
            useReprojection(toCur, toPrev, frustum, phase);
        } catch (Throwable t) {
            System.err.println("[skgfx] camera reprojection stopped after error: " + t);
            reprojectionOn = false;
            while (glGetError() != GL_NO_ERROR) {} // not the game's
            useBlend(phase, 0f);
        }
    }

    private void useBlend(float blend, float sharpen) {
        glUseProgram(program);
        glUniform2f(texelUniform, 1f / scaledWidth, 1f / scaledHeight);
        glUniform1f(sharpenUniform, sharpen);
        glUniform1f(blendUniform, blend);
        if (blend < 1f) {
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, historyTexture);
        }
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, colorTexture);
    }

    /**
     * The in-between frame is the scene from a camera halfway between the real frames: each pixel is
     * lifted to 3D with the current depth and sampled in both frames; where they disagree (things
     * that moved on their own) the current wins.
     */
    private void useReprojection(double[] toCur, double[] toPrev, double[] frustum, float phase) {
        if (reprojProgram == 0) {
            reprojProgram = program(VERTEX_SOURCE, REPROJECT_SOURCE);
            int saved = glGetInteger(GL_CURRENT_PROGRAM);
            glUseProgram(reprojProgram);
            glUniform1i(glGetUniformLocation(reprojProgram, "uCur"), 0);
            glUniform1i(glGetUniformLocation(reprojProgram, "uPrev"), 1);
            glUniform1i(glGetUniformLocation(reprojProgram, "uDepth"), 2);
            glUseProgram(saved);
            reprojToCur = glGetUniformLocation(reprojProgram, "uToCur");
            reprojToPrev = glGetUniformLocation(reprojProgram, "uToPrev");
            reprojFrustum = glGetUniformLocation(reprojProgram, "uFrustum");
            reprojPhase = glGetUniformLocation(reprojProgram, "uPhase");
            reprojNearFar = glGetUniformLocation(reprojProgram, "uNearFar");
        }
        glUseProgram(reprojProgram);
        matrixA.clear();
        matrixB.clear();
        for (int i = 0; i < 16; i++) {
            matrixA.put((float) toCur[i]);
            matrixB.put((float) toPrev[i]);
        }
        matrixA.flip();
        matrixB.flip();
        glUniformMatrix4fv(reprojToCur, false, matrixA);
        glUniformMatrix4fv(reprojToPrev, false, matrixB);
        glUniform4f(reprojFrustum, (float) frustum[0], (float) frustum[1], (float) frustum[2], (float) frustum[3]);
        glUniform1f(reprojPhase, phase);
        glUniform2f(reprojNearFar, (float) frustum[4], (float) frustum[5]);
        glActiveTexture(GL_TEXTURE2);
        glBindTexture(GL_TEXTURE_2D, depthTexture);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, historyTexture);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, colorTexture);
    }

    private static final String REPROJECT_SOURCE = """
      #version 120
      uniform sampler2D uCur;
      uniform sampler2D uPrev;
      uniform sampler2D uDepth;
      uniform mat4 uToCur;   // intermediate-camera eye space -> current-frame eye space
      uniform mat4 uToPrev;  // intermediate-camera eye space -> previous-frame eye space
      uniform vec4 uFrustum; // left right bottom top at the near plane
      uniform vec2 uNearFar;
      uniform float uPhase;  // how far from the previous frame to the current one this frame is
      vec3 unproject(vec2 uv, float depth) {
        float n = uNearFar.x, f = uNearFar.y;
        float ze = 2.0 * f * n / ((f - n) * (depth * 2.0 - 1.0) - (f + n));
        vec2 ndc = uv * 2.0 - 1.0;
        float x = (ndc.x * (uFrustum.y - uFrustum.x) * 0.5 + (uFrustum.y + uFrustum.x) * 0.5) / n * -ze;
        float y = (ndc.y * (uFrustum.w - uFrustum.z) * 0.5 + (uFrustum.w + uFrustum.z) * 0.5) / n * -ze;
        return vec3(x, y, ze);
      }
      // A point at or behind the camera: dividing by -p.z would fold it back into the picture, so send it far outside.
      vec2 project(vec3 p) {
        if (p.z > -1e-4) return vec2(-1.0e4);
        float n = uNearFar.x;
        float xn = (2.0 * n / (uFrustum.y - uFrustum.x) * p.x + (uFrustum.y + uFrustum.x) / (uFrustum.y - uFrustum.x) * p.z) / -p.z;
        float yn = (2.0 * n / (uFrustum.w - uFrustum.z) * p.y + (uFrustum.w + uFrustum.z) / (uFrustum.w - uFrustum.z) * p.z) / -p.z;
        return vec2(xn, yn) * 0.5 + 0.5;
      }
      bool inside(vec2 uv) { return uv.x >= 0.0 && uv.y >= 0.0 && uv.x <= 1.0 && uv.y <= 1.0; }
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        vec3 pc = unproject(uv, texture2D(uDepth, uv).r);
        vec2 uvCur = project((uToCur * vec4(pc, 1.0)).xyz);
        vec2 uvPrev = project((uToPrev * vec4(pc, 1.0)).xyz);
        // Static world (shifted by the camera) or camera-locked (the followed knight): sample both frames per reading, the
        // better-agreeing one wins so the knight is not dragged half a camera step each generated frame (a wobble).
        vec3 curR = texture2D(uCur, inside(uvCur) ? uvCur : uv).rgb;
        vec3 prevR = texture2D(uPrev, inside(uvPrev) ? uvPrev : uv).rgb;
        vec3 curS = texture2D(uCur, uv).rgb;
        vec3 prevS = texture2D(uPrev, uv).rgb;
        vec3 dR = abs(curR - prevR);
        vec3 dS = abs(curS - prevS);
        float errR = max(dR.r, max(dR.g, dR.b));
        float errS = max(dS.r, max(dS.g, dS.b));
        vec3 color;
        if (errR <= 0.05) color = mix(prevR, curR, uPhase);        // static world: the reprojection is right
        else if (errS < errR - 0.02) color = mix(prevS, curS, uPhase); // fixed on screen: no camera shift
        else color = curS;                                         // moved on its own: show the current frame as it is
        gl_FragColor = vec4(color, 1.0);
      }
      """;

    private String overlayText;
    private boolean overlayGenerating;

    /** Null for none. */
    void setOverlay(String text, boolean generating) {
        overlayText = text;
        overlayGenerating = generating;
    }

    /** Null until needed, and for good after a failure. */
    private SkGfxFx fx;

    private static volatile boolean fxOn = SkGfxHook.FX;
    private boolean fxDone;
    private long fxNanos;
    private int fxFrames;

    /** Once per real frame, after the scene resolves and before the HUD goes over it. */
    private void runFx() {
        if (!fxOn || fxDone || depthTexture == 0 || !blitAvailable()) return;
        fxDone = true;
        try {
            if (fx == null) {
                SkGfxFxSettings settings = SkGfxFxSettings.fromSystem();
                if (settings == null || !settings.anything()) {
                    fxOn = false; // unreadable settings, or every effect set to "off": no cost
                    return;
                }
                fx = new SkGfxFx(settings);
            }
            boolean timing = SkGfxHook.gpuTime();
            long start = 0;
            if (timing) {
                glFinish();
                start = System.nanoTime();
            }
            fx.world(SkGfxHook.worldUp(), SkGfxHook.lights().take());
            fx.apply(framebuffer, colorTexture, depthTexture, scaledWidth, scaledHeight, SkGfxHook.worldFrustum());
            if (timing) {
                glFinish();
                fxNanos += System.nanoTime() - start;
                if (++fxFrames >= 120) {
                    System.err.printf(
                            "[skgfx] post-processing: %.2f ms per frame (measured with a stall)%n",
                            fxNanos / 1e6 / fxFrames);
                    fxNanos = 0;
                    fxFrames = 0;
                }
            }
        } catch (Throwable t) {
            fxFailed(t);
        }
    }

    private boolean solidTaken;

    /** The first time each frame the game stops writing depth; see {@link SkGfxFx#solidDone}. */
    void solidDone() {
        if (solidTaken || fx == null || framebuffer == 0) return;
        solidTaken = true;
        try {
            fx.solidDone(samples > 0 ? msaaFramebuffer : framebuffer, scaledWidth, scaledHeight);
        } catch (Throwable t) {
            fxFailed(t);
        }
    }

    /** The game carries on with the plain scene. */
    private void fxFailed(Throwable t) {
        System.err.println("[skgfx] post-processing stopped after error: " + t);
        fxOn = false;
        try {
            if (fx != null) fx.release();
        } catch (Throwable ignored) {
            // the context may be gone; the objects go with it
        }
        fx = null;
        while (glGetError() != GL_NO_ERROR) {} // not the game's
    }

    private static volatile boolean reprojectionOn = true;

    /** Null until needed, and for good after a failure ({@link #flowOn}). */
    private SkGfxFlow flow;

    private static volatile boolean flowOn = SkGfxFlow.ENABLED;

    /** After this many real frames without a generated one, frames are no longer analysed ahead. */
    private static final int IDLE_FRAMES = 30;

    private int idleFrames;

    /**
     * Reduces the frame to a luma pyramid and, when generated frames follow, solves flow from the
     * previous one. A failure turns flow off for good; frame generation continues with reprojection
     * or blending.
     */
    void flowFrame(boolean generating, SkGfxCamera.Estimate camera) {
        if (!flowOn || !SkGfxHook.FRAME_GEN || !blitAvailable()) return;
        idleFrames = generating ? 0 : idleFrames + 1;
        try {
            if (idleFrames > IDLE_FRAMES) {
                if (flow != null) flow.forget();
                return;
            }
            if (flow == null) flow = new SkGfxFlow();
            flow.frame(
                    colorTexture,
                    depthTexture,
                    camera == null ? null : camera.projection(),
                    scaledWidth,
                    scaledHeight,
                    generating,
                    camera == null ? null : camera.delta());
        } catch (Throwable t) {
            flowFailed(t);
        }
    }

    private void flowFailed(Throwable t) {
        System.err.println("[skgfx] optical flow stopped after error: " + t);
        flowOn = false;
        try {
            if (flow != null) flow.release();
        } catch (Throwable ignored) {
            // the context may be gone; the objects go with it
        }
        flow = null;
        while (glGetError() != GL_NO_ERROR) {} // not the game's
    }

    private boolean projectFlow(float phase) {
        try {
            flow.project(phase);
            return true;
        } catch (Throwable t) {
            flowFailed(t);
            return false;
        }
    }

    /**
     * Also false between a frame with a HUD start and one without: only the first has its HUD apart
     * and the effects on its scene, and a mix of the two is neither.
     */
    boolean canBlend() {
        return historyValid && historyHud == inUi;
    }

    /** Needs the blit entry point. */
    void storeHistory() {
        if (!blitAvailable()) return;
        if (historyTexture == 0) {
            int savedTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
            historyTexture = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, historyTexture);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glTexImage2D(
                    GL_TEXTURE_2D,
                    0,
                    GL_RGBA8,
                    scaledWidth,
                    scaledHeight,
                    0,
                    GL_RGBA,
                    GL_UNSIGNED_BYTE,
                    (java.nio.ByteBuffer) null);
            glBindTexture(GL_TEXTURE_2D, savedTexture);
            historyFramebuffer = glGenFramebuffers();
            glBindFramebuffer(GL_FRAMEBUFFER, historyFramebuffer);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, historyTexture, 0);
            if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("history framebuffer incomplete");
            }
        }
        blit(framebuffer, historyFramebuffer, false);
        // The blit left the history target bound; the swap and any overlay hook must find the window.
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        historyValid = true;
        historyHud = inUi;
        if (flow != null) flow.swap();
    }

    /** {@code blend} is the current frame's weight: 1 as is, less mixes in the previous frame. */
    void draw(float blend) {
        draw(blend, null);
    }

    /**
     * As {@link #draw(float)}; with a valid camera estimate the in-between frame is reprojected
     * instead of mixed.
     */
    void draw(float blend, SkGfxCamera.Estimate camera) {
        int savedProgram = glGetInteger(GL_CURRENT_PROGRAM);
        glPushAttrib(SAVED_STATE);
        try {
            fullScreenState();
            // Points seen from the camera at this phase, relative to the previous (toPrev) and current
            // (toCur) cameras.
            double[] toCur = null, toPrev = null;
            boolean flowReady = blend < 1f && flow != null && flow.solved() && historyValid && projectFlow(blend);
            if (!flowReady
                    && reprojectionOn
                    && blend < 1f
                    && camera != null
                    && camera.valid()
                    && depthTexture != 0
                    && historyValid) {
                double[] before = SkGfxCamera.step(camera.delta(), blend);
                double[] after = SkGfxCamera.step(camera.delta(), 1.0 - blend);
                if (before != null && after != null) {
                    toPrev = SkGfxCamera.affineInverse(before);
                    toCur = after;
                }
            }
            glBindFramebuffer(GL_FRAMEBUFFER, outputFramebuffer);
            glViewport(0, 0, realWidth, realHeight);

            if (flowReady || (toCur != null && toPrev != null)) {
                boolean sharpen = SkGfxHook.SHARPEN > 0f;
                if (sharpen) {
                    ensureGen();
                    glBindFramebuffer(GL_FRAMEBUFFER, genFramebuffer);
                }
                if (flowReady) flow.useWarp(blend, colorTexture, historyTexture);
                else reproject(toCur, toPrev, camera.projection(), blend);
                drawFullScreenQuad();
                if (sharpen) {
                    // Sharpened like a real frame: second pass at window resolution.
                    glBindFramebuffer(GL_FRAMEBUFFER, outputFramebuffer);
                    glUseProgram(program);
                    glUniform2f(texelUniform, 1f / realWidth, 1f / realHeight);
                    glUniform1f(sharpenUniform, SkGfxHook.SHARPEN);
                    glUniform1f(blendUniform, 1f);
                    glActiveTexture(GL_TEXTURE0);
                    glBindTexture(GL_TEXTURE_2D, genTexture);
                    drawFullScreenQuad();
                }
            } else {
                useBlend(blend, SkGfxHook.SHARPEN);
                drawFullScreenQuad();
            }

            if (inUi) {
                glEnable(GL_BLEND);
                glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                glUseProgram(uiProgram);
                glBindTexture(GL_TEXTURE_2D, uiTexture);
                drawFullScreenQuad();
            }

            if (overlayText != null) {
                try {
                    SkGfxOverlay.draw(overlayText, realWidth, realHeight, overlayGenerating);
                } catch (Throwable t) {
                    overlayText = null;
                    SkGfxHook.overlayFailed(t); // so the hook does not hand the same text back next frame
                }
            }

            if (SkGfxHook.DEBUG_TINT) {
                glEnable(GL_SCISSOR_TEST);
                glScissor(10, 10, 60, 60);
                glClearColor(0.67f, 0.29f, 0.51f, 1f);
                glClear(GL_COLOR_BUFFER_BIT);
            }
        } finally {
            glUseProgram(savedProgram);
            glPopAttrib();
        }
    }

    void afterSwap() {
        fxDone = false;
        solidTaken = false;
        if (fx != null) {
            try {
                // The next frame starts from the raw scene, not the graded one (a multisampled target is
                // rewritten whole).
                fx.restoreRaw(framebuffer, scaledWidth, scaledHeight, samples == 0);
            } catch (Throwable t) {
                fxFailed(t);
            }
        }
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer());
        hasFrame = true;
    }

    /** True when (re)created this call, i.e. the game has not rendered into it yet. */
    private boolean ensure(long window) {
        GLFW.glfwGetFramebufferSize(window, widthBuf, heightBuf);
        int width = Math.max(1, widthBuf.get(0));
        int height = Math.max(1, heightBuf.get(0));
        if (framebuffer != 0 && width == realWidth && height == realHeight) {
            return false;
        }
        dispose();
        realWidth = width;
        realHeight = height;
        scaledWidth = SkGfxHook.scaled(width);
        scaledHeight = SkGfxHook.scaled(height);
        boolean multisampled = createMultisampleTarget();

        // The game caches GL state; put the texture binding back when done (renderbuffer is rebound to
        // 0 below).
        int savedTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
        colorTexture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, colorTexture);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(
                GL_TEXTURE_2D,
                0,
                GL_RGBA8,
                scaledWidth,
                scaledHeight,
                0,
                GL_RGBA,
                GL_UNSIGNED_BYTE,
                (java.nio.ByteBuffer) null);
        glBindTexture(GL_TEXTURE_2D, savedTexture);

        framebuffer = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, colorTexture, 0);
        if (SkGfxHook.FRAME_GEN || SkGfxHook.FX) {
            attachDepthTexture(savedTexture); // the scene's depth is a texture: the reprojection pass reads it
        } else if (!multisampled) {
            // Without MSAA the game draws here directly and needs depth/stencil; with it, only the
            // resolve target is kept.
            depthStencil = glGenRenderbuffers();
            glBindRenderbuffer(GL_RENDERBUFFER, depthStencil);
            glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH24_STENCIL8, scaledWidth, scaledHeight);
            glBindRenderbuffer(GL_RENDERBUFFER, 0);
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_RENDERBUFFER, depthStencil);
        }
        int status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        if (status != GL_FRAMEBUFFER_COMPLETE && depthTexture != 0) {
            // Depth as a texture isn't supported here: fall back to a plain depth renderbuffer, and no
            // reprojection.
            System.err.println("[skgfx] depth texture attachment unsupported (0x" + Integer.toHexString(status) + ")");
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_TEXTURE_2D, 0, 0);
            glDeleteTextures(depthTexture);
            depthTexture = 0;
            while (glGetError() != GL_NO_ERROR) {} // the attempt may have left errors behind: not the game's
            if (!multisampled) {
                depthStencil = glGenRenderbuffers();
                glBindRenderbuffer(GL_RENDERBUFFER, depthStencil);
                glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH24_STENCIL8, scaledWidth, scaledHeight);
                glBindRenderbuffer(GL_RENDERBUFFER, 0);
                glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_RENDERBUFFER, depthStencil);
            }
            status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        }
        if (status != GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("offscreen framebuffer incomplete: 0x" + Integer.toHexString(status));
        }

        if (program == 0) {
            program = buildProgram();
            texelUniform = glGetUniformLocation(program, "uTexel");
            sharpenUniform = glGetUniformLocation(program, "uSharp");
            blendUniform = glGetUniformLocation(program, "uBlend");
            int savedProgram = glGetInteger(GL_CURRENT_PROGRAM);
            glUseProgram(program);
            glUniform1i(glGetUniformLocation(program, "uTex"), 0);
            glUniform1i(glGetUniformLocation(program, "uPrev"), 1);
            glUseProgram(savedProgram);
        }

        hasFrame = false;
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer());
        System.err.println("[skgfx] target "
                + scaledWidth
                + "x"
                + scaledHeight
                + " for window "
                + width
                + "x"
                + height
                + (samples > 0 ? ", " + samples + "x MSAA" : ""));
        return true;
    }

    private void attachDepthTexture(int savedTexture) {
        depthTexture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, depthTexture);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(
                GL_TEXTURE_2D,
                0,
                GL_DEPTH24_STENCIL8,
                scaledWidth,
                scaledHeight,
                0,
                GL_DEPTH_STENCIL,
                GL_UNSIGNED_INT_24_8,
                (java.nio.ByteBuffer) null);
        glBindTexture(GL_TEXTURE_2D, savedTexture);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_TEXTURE_2D, depthTexture, 0);
    }

    /** Failure leaves {@code samples} at 0 and the single-sample target in use. */
    private boolean createMultisampleTarget() {
        samples = 0;
        try {
            if (!blitAvailable()) return false;
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            int wanted = Math.min(glGetInteger(GL_SAMPLES), glGetInteger(GL_MAX_SAMPLES));
            if (wanted < 2) return false;
            msaaColor = glGenRenderbuffers();
            glBindRenderbuffer(GL_RENDERBUFFER, msaaColor);
            glRenderbufferStorageMultisample(GL_RENDERBUFFER, wanted, GL_RGBA8, scaledWidth, scaledHeight);
            msaaDepth = glGenRenderbuffers();
            glBindRenderbuffer(GL_RENDERBUFFER, msaaDepth);
            glRenderbufferStorageMultisample(GL_RENDERBUFFER, wanted, GL_DEPTH24_STENCIL8, scaledWidth, scaledHeight);
            glBindRenderbuffer(GL_RENDERBUFFER, 0);
            msaaFramebuffer = glGenFramebuffers();
            glBindFramebuffer(GL_FRAMEBUFFER, msaaFramebuffer);
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, msaaColor);
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_RENDERBUFFER, msaaDepth);
            if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("multisampled framebuffer incomplete");
            }
            samples = wanted;
            return true;
        } catch (Throwable t) {
            System.err.println("[skgfx] no MSAA on the offscreen target: " + t);
            disposeMultisample();
            while (glGetError() != GL_NO_ERROR) {}
            return false;
        }
    }

    private void disposeMultisample() {
        if (msaaFramebuffer != 0) {
            glDeleteFramebuffers(msaaFramebuffer);
            msaaFramebuffer = 0;
        }
        if (msaaColor != 0) {
            glDeleteRenderbuffers(msaaColor);
            msaaColor = 0;
        }
        if (msaaDepth != 0) {
            glDeleteRenderbuffers(msaaDepth);
            msaaDepth = 0;
        }
        samples = 0;
    }

    void dispose() {
        if (framebuffer != 0) {
            glDeleteFramebuffers(framebuffer);
            framebuffer = 0;
        }
        if (colorTexture != 0) {
            glDeleteTextures(colorTexture);
            colorTexture = 0;
        }
        if (depthStencil != 0) {
            glDeleteRenderbuffers(depthStencil);
            depthStencil = 0;
        }
        if (depthTexture != 0) {
            glDeleteTextures(depthTexture);
            depthTexture = 0;
        }
        disposeMultisample();
        disposeUi();
        disposeQueue();
        if (historyFramebuffer != 0) {
            glDeleteFramebuffers(historyFramebuffer);
            historyFramebuffer = 0;
        }
        if (historyTexture != 0) {
            glDeleteTextures(historyTexture);
            historyTexture = 0;
        }
        if (flow != null) flow.dispose();
        historyValid = false;
        hasFrame = false;
    }

    void release() {
        dispose();
        if (program != 0) {
            glDeleteProgram(program);
            program = 0;
        }
        if (uiProgram != 0) {
            glDeleteProgram(uiProgram);
            uiProgram = 0;
        }
        if (reprojProgram != 0) {
            glDeleteProgram(reprojProgram);
            reprojProgram = 0;
        }
        if (flow != null) {
            flow.release();
            flow = null;
        }
        if (fx != null) {
            fx.release();
            fx = null;
        }
    }

    /** Blit support is asked again in a new context. */
    static void forgetContext() {
        blitAvailable = null;
    }

    private static int buildProgram() {
        // The sharpening below follows the algorithm of AMD FidelityFX CAS (MIT license, Copyright (c)
        // 2020 Advanced
        // Micro Devices, Inc.); the notice is reproduced in THIRD-PARTY-NOTICES.md at the repository
        // root.
        // uSharp 0 is a plain bilinear fetch.
        return program(VERTEX_SOURCE, """
        #version 120
        uniform sampler2D uTex;
        uniform sampler2D uPrev;
        uniform vec2 uTexel;
        uniform float uSharp;
        uniform float uBlend;
        // uBlend < 1 mixes in the previous frame: the generated in-between frame of the frame-generation prototype.
        vec3 fetch(vec2 p) {
          vec3 c = texture2D(uTex, p).rgb;
          return uBlend < 1.0 ? mix(texture2D(uPrev, p).rgb, c, uBlend) : c;
        }
        void main() {
          vec2 tc = gl_TexCoord[0].st;
          vec3 e = fetch(tc);
          if (uSharp <= 0.0) {
            gl_FragColor = vec4(e, 1.0);
            return;
          }
          vec3 b = fetch(tc + vec2(0.0, -uTexel.y));
          vec3 d = fetch(tc + vec2(-uTexel.x, 0.0));
          vec3 f = fetch(tc + vec2(uTexel.x, 0.0));
          vec3 h = fetch(tc + vec2(0.0, uTexel.y));
          vec3 mn = min(min(min(d, e), min(f, b)), h);
          vec3 mx = max(max(max(d, e), max(f, b)), h);
          vec3 amp = clamp(min(mn, 1.0 - mx) / (mx + 1e-4), 0.0, 1.0);
          amp = sqrt(amp);
          float peak = -1.0 / mix(8.0, 5.0, uSharp);
          vec3 w = amp * peak;
          gl_FragColor = vec4(clamp(((b + d + f + h) * w + e) / (4.0 * w + 1.0), 0.0, 1.0), 1.0);
        }
        """);
    }

    static final String VERTEX_SOURCE = """
      #version 120
      void main() {
        gl_Position = vec4(gl_Vertex.xy, 0.0, 1.0);
        gl_TexCoord[0] = gl_MultiTexCoord0;
      }
      """;

    /** Nothing is left behind when either stage fails. */
    static int program(String vertexSource, String fragmentSource) {
        int vertex = compile(GL_VERTEX_SHADER, vertexSource);
        int fragment;
        try {
            fragment = compile(GL_FRAGMENT_SHADER, fragmentSource);
        } catch (RuntimeException e) {
            glDeleteShader(vertex);
            throw e;
        }
        return link(vertex, fragment);
    }

    private static int link(int vertex, int fragment) {
        int program = glCreateProgram();
        glAttachShader(program, vertex);
        glAttachShader(program, fragment);
        glLinkProgram(program);
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        if (glGetProgrami(program, GL_LINK_STATUS) != GL_TRUE) {
            String log = glGetProgramInfoLog(program);
            glDeleteProgram(program);
            throw new IllegalStateException("shader link failed: " + log);
        }
        return program;
    }

    private static int compile(int type, String source) {
        int shader = glCreateShader(type);
        glShaderSource(shader, source);
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) != GL_TRUE) {
            String log = glGetShaderInfoLog(shader);
            glDeleteShader(shader);
            throw new IllegalStateException("shader compile failed: " + log);
        }
        return shader;
    }
}
