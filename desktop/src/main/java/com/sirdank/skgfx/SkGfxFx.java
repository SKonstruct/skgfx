package com.sirdank.skgfx;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.GL_TEXTURE0;
import static org.lwjgl.opengl.GL13.glActiveTexture;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Post-processing of the finished 3D scene (before the HUD): occlusion, bounced light, shadows,
 * glow, haze, grading, edge smoothing. Fragment shaders only (GLSL 1.20, see {@link
 * SkGfxFxShaders}) for the game's GL 2.1 compat context on every desktop platform. Nothing names a
 * game class: colour and depth come from the pipeline's target, the projection and the world's up
 * from the game's matrix calls and the light from GL's own light state, so updates cannot break it.
 *
 * <p>Per frame: copy the scene aside, light it at half size, put that on the picture in a
 * higher-precision target, build the blurs from it, and one final grade writes back over the scene.
 * Render thread only; a failure is the cue to stop using it. An effect whose shader the driver
 * refuses is left out and the rest carries on.
 */
final class SkGfxFx {
    private static final int BLOOM_LEVELS = 5;
    private static final int WIDE_LEVELS = 5;

    /** Shadow tone, light tone, gain (three each) per {@code look}, from 1. */
    private static final float[][] LOOKS = {
        {0.05f, 0.015f, -0.03f, 0.09f, 0.05f, -0.05f, 1.04f, 1.0f, 0.93f},
        {-0.04f, 0.03f, 0.07f, 0.10f, 0.03f, -0.07f, 1.03f, 1.0f, 0.98f},
        {-0.02f, 0.02f, 0.10f, -0.03f, 0.02f, 0.07f, 0.88f, 0.95f, 1.10f},
        {0.07f, 0.05f, 0.09f, 0.05f, 0.03f, 0.0f, 1.0f, 1.0f, 1.0f},
        {0.02f, -0.01f, 0.06f, 0.08f, -0.01f, 0.03f, 1.05f, 0.96f, 1.03f},
    };

    private final SkGfxFxSettings settings;
    private final int tier;

    SkGfxFx(SkGfxFxSettings settings) {
        this.settings = settings;
        tier = Math.max(0, Math.min(SkGfxFxShaders.TIERS.length - 1, Math.round(settings.get("aoQuality"))));
    }

    private float value(String option) {
        return settings.get(option);
    }

    private static final class Target {
        final int width, height;
        int texture, framebuffer;

        /** The first of {@code formats} the driver can draw into. */
        Target(int width, int height, int filter, int... formats) {
            this.width = Math.max(1, width);
            this.height = Math.max(1, height);
            int status = 0;
            for (int format : formats) {
                int saved = glGetInteger(GL_TEXTURE_BINDING_2D);
                texture = glGenTextures();
                glBindTexture(GL_TEXTURE_2D, texture);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                int type = format == GL_RGBA8 ? GL_UNSIGNED_BYTE : GL_FLOAT;
                glTexImage2D(GL_TEXTURE_2D, 0, format, this.width, this.height, 0, GL_RGBA, type, (ByteBuffer) null);
                glBindTexture(GL_TEXTURE_2D, saved);
                framebuffer = glGenFramebuffers();
                glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
                status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
                if (status == GL_FRAMEBUFFER_COMPLETE) return;
                delete();
                while (glGetError() != GL_NO_ERROR) {} // the refused format's, not the game's
            }
            throw new IllegalStateException("fx target incomplete: 0x" + Integer.toHexString(status));
        }

        void delete() {
            if (framebuffer != 0) {
                glDeleteFramebuffers(framebuffer);
                framebuffer = 0;
            }
            if (texture != 0) {
                glDeleteTextures(texture);
                texture = 0;
            }
        }
    }

    /** Uniform locations are cached: asking the driver per uniform per frame is wasted calls. */
    private static final class Program {
        final int id;
        final Map<String, Integer> locations = new HashMap<>();

        Program(int id) {
            this.id = id;
        }

        private int loc(String name) {
            return locations.computeIfAbsent(name, n -> glGetUniformLocation(id, n));
        }

        Program set(String name, float x) {
            glUniform1f(loc(name), x);
            return this;
        }

        Program set(String name, float x, float y) {
            glUniform2f(loc(name), x, y);
            return this;
        }

        Program set(String name, float x, float y, float z) {
            glUniform3f(loc(name), x, y, z);
            return this;
        }

        Program set(String name, float x, float y, float z, float w) {
            glUniform4f(loc(name), x, y, z, w);
            return this;
        }

        Program texture(int unit, String name, int texture) {
            glActiveTexture(GL_TEXTURE0 + unit);
            glBindTexture(GL_TEXTURE_2D, texture);
            glUniform1i(loc(name), unit);
            return this;
        }
    }

    private int width, height;

    /** The lighting is worked out for every so many pixels each way. */
    private int every;

    private final List<Target> targets = new ArrayList<>();
    private Target copy, solid, surface, colour, light, lightB, shadow, shadowB, mirror, mirrorB, lit, tilt, graded;
    /** Framebuffers over light, shadow and mirror (the finished ones) and over their B twins. */
    private int smooth, spare;

    private Target shaftsA, shaftsB, wideSmooth;
    private final Target[] bloomDown = new Target[BLOOM_LEVELS], bloomUp = new Target[BLOOM_LEVELS];
    private final Target[] wide = new Target[WIDE_LEVELS], air = new Target[WIDE_LEVELS];
    private final Map<String, Program> programs = new HashMap<>();
    private final Set<String> refused = new HashSet<>();
    private int logged;
    private double[] lastFrustum;

    /** {@link #copy} still holds the raw scene to put back. */
    private boolean wroteBack;

    /** {@link #solid} holds this frame's world without its smoke, fire and beams. */
    private boolean solidReady;

    /** The depth that belongs to {@link #solid}, and a framebuffer of the two; 0 where the driver refuses it. */
    private int solidDepth, solidKeep;

    private double[] up = {0, 0.74, 0.67};
    private final float[] sun = new float[3], sunColor = {1f, 1f, 1f};
    private boolean sunKnown;
    private final List<SkGfxLights.Light> distant = new ArrayList<>();
    private final SkGfxLights.Fader fader = new SkGfxLights.Fader(SkGfxFxShaders.LAMPS);
    private List<SkGfxLights.Light> lamps = List.of();
    private long lampsAt;

    /** This frame's up (null keeps the last one) and lights, in eye space. */
    void world(double[] direction, List<SkGfxLights.Light> lights) {
        if (direction != null) up = direction;
        distant.clear();
        List<SkGfxLights.Light> found = new ArrayList<>();
        for (SkGfxLights.Light l : lights) (l.reach > 0f ? found : distant).add(l);
        long now = System.nanoTime();
        lamps = fader.next(found, lampsAt == 0 ? Double.MAX_VALUE : (now - lampsAt) / 1e9);
        lampsAt = now;
    }

    /**
     * Called when the game stops writing depth, i.e. between the solid world and what floats over it
     * (see {@code SkGfxFxShaders.LIT}). Restores the bindings it found.
     */
    void solidDone(int framebuffer, int w, int h) {
        int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        glPushAttrib(GL_ENABLE_BIT | GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT | GL_SCISSOR_BIT);
        try {
            glDisable(GL_SCISSOR_TEST);
            glColorMask(true, true, true, true);
            ensure(w, h);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffer);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, solidDepth != 0 ? solidKeep : solid.framebuffer);
            int depth = solidDepth != 0 ? GL_DEPTH_BUFFER_BIT : 0;
            glDepthMask(true);
            glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL_COLOR_BUFFER_BIT | depth, GL_NEAREST);
            solidReady = true;
        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
            glPopAttrib();
        }
    }

    /**
     * Leaves the result in the same colour texture; the raw scene stays in a copy (see {@link
     * #restoreRaw}). Without a frustum ({@code l, r, b, t, near, far}) the frame is left as it is.
     */
    void apply(int framebuffer, int colorTexture, int depthTexture, int w, int h, double[] frustum) {
        if (frustum == null || depthTexture == 0) {
            solidReady = false;
            return;
        }
        if (logged < 6 && (lastFrustum == null || !Arrays.equals(lastFrustum, frustum))) {
            logged++;
            lastFrustum = frustum.clone();
            System.err.printf(
                    "[skgfx] fx: frustum l=%.3f r=%.3f b=%.3f t=%.3f near=%.3f far=%.1f%n",
                    frustum[0], frustum[1], frustum[2], frustum[3], frustum[4], frustum[5]);
        }
        int drawBinding = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int readBinding = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        int program = glGetInteger(GL_CURRENT_PROGRAM);
        glPushAttrib(SkGfxPipeline.SAVED_STATE);
        try {
            SkGfxPipeline.fullScreenState();
            findSun();
            ensure(w, h);

            // Every pass reads the scene colour and the last rewrites it: read a copy.
            glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffer);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, copy.framebuffer);
            glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL_COLOR_BUFFER_BIT, GL_NEAREST);

            if (solidReady && solidDepth != 0 && program("solid") != null) {
                into(solid, "solid")
                        .texture(2, "uDepthThen", solidDepth)
                        .texture(1, "uDepth", depthTexture)
                        .texture(0, "uScene", copy.texture);
                SkGfxPipeline.drawFullScreenQuad();
            }
            int scene = relight(depthTexture, frustum);
            int glow = bloom(scene);
            int rays = value("shafts") > 0f && glow != 0 ? shafts(depthTexture, frustum) : 0;
            boolean spread = (value("clarity") > 0f || value("haze") > 0f || value("contrast") != 1f && tier > 1)
                    && program("down") != null
                    && program("up") != null;
            if (spread) spreadWide(scene);
            boolean blurred = value("tiltShift") > 0f && tiltShift(scene);

            Program edges = value("antialias") > 0f ? program("edges") : null;
            Program p = into(edges != null ? graded.framebuffer : framebuffer, w, h, program("final"));
            view(p, frustum);
            p.texture(1, "uBloomTex", glow != 0 ? glow : scene).set("uBloom", glow != 0 ? value("bloom") : 0f);
            p.texture(2, "uWideTex", spread ? wideSmooth.texture : scene).set("uClarity", value("clarity") * 1.6f);
            p.texture(3, "uAirTex", spread ? air[2].texture : scene).set("uHaze", spread ? value("haze") : 0f);
            p.set("uSpread", spread ? 1f : 0f);
            p.texture(4, "uShaftTex", rays != 0 ? rays : scene).set("uShafts", rays != 0 ? value("shafts") * 2.5f : 0f);
            p.texture(5, "uTiltTex", blurred ? tilt.texture : scene).set("uTilt", blurred ? 1f : 0f);
            p.texture(6, "uDepth", depthTexture).set("uHazeStart", value("hazeStart"));
            p.texture(0, "uScene", scene);
            p.set("uSaturation", value("saturation")).set("uVibrance", value("vibrance"));
            p.set("uContrast", value("contrast")).set("uVignette", value("vignette"));
            p.set("uGrain", value("grain"));
            int look = Math.round(value("look"));
            p.set("uLook", look > 0 ? value("lookStrength") : 0f);
            float[] tone = LOOKS[Math.max(0, Math.min(LOOKS.length, look) - 1)];
            p.set("uShadowTone", tone[0], tone[1], tone[2]);
            p.set("uLightTone", tone[3], tone[4], tone[5]);
            p.set("uGain", tone[6], tone[7], tone[8]);
            SkGfxPipeline.drawFullScreenQuad();

            if (edges != null) {
                into(framebuffer, w, h, edges)
                        .texture(0, "uTex", graded.texture)
                        .set("uOff", 1f / w, 1f / h);
                SkGfxPipeline.drawFullScreenQuad();
            }
            wroteBack = true;
        } finally {
            solidReady = false;
            glUseProgram(program);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, drawBinding);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, readBinding);
            glPopAttrib(); // the active texture unit and every unit's binding too
        }
    }

    /**
     * The distant light above the ground that lights the most of the world. Eased in, so shadows
     * swing over rather than jump when the area's lighting changes.
     */
    private void findSun() {
        double best = 0;
        double x = up[0] * 0.8 - 0.42, y = up[1] * 0.8 + 0.1, z = up[2] * 0.8 + 0.2;
        float r = 1f, g = 0.97f, b = 0.9f;
        for (SkGfxLights.Light l : distant) {
            double n = Math.sqrt(l.x * l.x + l.y * l.y + l.z * l.z);
            if (!(n > 1e-6)) continue;
            double height = (l.x * up[0] + l.y * up[1] + l.z * up[2]) / n;
            double weight = l.brightness() * (height - 0.1) * Math.sqrt(l.uses);
            if (!(weight > best)) continue;
            best = weight;
            x = l.x / n;
            y = l.y / n;
            z = l.z / n;
            float peak = Math.max(l.r, Math.max(l.g, l.b));
            r = l.r / peak;
            g = l.g / peak;
            b = l.b / peak;
        }
        // Neither grazing (endless shadows) nor straight overhead (none).
        double height = x * up[0] + y * up[1] + z * up[2];
        double want = Math.max(0.5, Math.min(0.85, height));
        double fx = x - height * up[0], fy = y - height * up[1], fz = z - height * up[2];
        double flat = Math.sqrt(fx * fx + fy * fy + fz * fz);
        if (flat < 1e-3) {
            fx = -1;
            fy = fz = 0;
            flat = 1;
        }
        double side = Math.sqrt(1 - want * want) / flat;
        float ease = sunKnown ? 0.06f : 1f;
        sunKnown = true;
        float[] target = {
            (float) (up[0] * want + fx * side), (float) (up[1] * want + fy * side), (float) (up[2] * want + fz * side)
        };
        float[] tint = {0.5f + 0.5f * r, 0.5f + 0.5f * g, 0.5f + 0.5f * b};
        double length = 0;
        for (int i = 0; i < 3; i++) {
            sun[i] += (target[i] - sun[i]) * ease;
            sunColor[i] += (tint[i] - sunColor[i]) * ease;
            length += sun[i] * sun[i];
        }
        length = Math.sqrt(length);
        if (length < 1e-3) System.arraycopy(target, 0, sun, 0, 3); // half a turn: do not divide by nothing
        else for (int i = 0; i < 3; i++) sun[i] /= (float) length;
    }

    /** The picture with its lighting, or the plain copy when no lighting effect is on. */
    private int relight(int depth, double[] frustum) {
        float ao = value("ao"), bounce = value("gi"), shade = value("shadows"), reflections = value("reflections");
        boolean any = ao > 0f
                || bounce > 0f
                || shade > 0f
                || reflections > 0f
                || value("lamps") > 0f
                || value("lampGlow") > 0f
                || value("rim") > 0f
                || value("relief") > 0f
                || value("outline") > 0f;
        if (!any || surface == null || program("surface") == null || program("lit") == null) return copy.texture;
        int hw = surface.width, hh = surface.height;
        Program p = into(surface, "surface")
                .texture(0, "uDepth", depth)
                .set("uFull", width, height)
                .set("uEvery", every);
        view(p, frustum);
        SkGfxPipeline.drawFullScreenQuad();

        if (program("down") == null) bounce = reflections = 0f;
        if (bounce > 0f || reflections > 0f) {
            into(colour, "down").texture(0, "uTex", copy.texture).set("uOff", 1f / width, 1f / height);
            SkGfxPipeline.drawFullScreenQuad();
        }
        if ((ao > 0f || bounce > 0f) && program("light") != null) {
            float radius = value("aoRadius");
            p = into(light, "light").texture(1, "uColor", colour.texture).texture(0, "uSurface", surface.texture);
            view(p, frustum);
            p.set("uHalf", hw, hh).set("uRadius", radius * 3f).set("uReach", radius * (bounce > 0f ? 5f : 3f));
            p.set("uStrength", ao * 1.6f).set("uGather", bounce);
            SkGfxPipeline.drawFullScreenQuad();
        } else {
            ao = bounce = 0f;
        }
        if (shade > 0f && program("shadow") != null) {
            p = into(shadow, "shadow").texture(1, "uDepth", depth).texture(0, "uSurface", surface.texture);
            view(p, frustum);
            p.set("uFull", width, height).set("uEvery", every);
            p.set("uHalf", hw, hh).set("uLight", sun[0], sun[1], sun[2]).set("uLength", value("shadowLength"));
            SkGfxPipeline.drawFullScreenQuad();
        } else {
            shade = 0f;
        }
        if (reflections > 0f && program("reflect") != null) {
            p = into(mirror, "reflect").texture(2, "uDepth", depth).texture(1, "uColor", colour.texture);
            p.texture(0, "uSurface", surface.texture);
            view(p, frustum);
            p.set("uFull", width, height).set("uEvery", every);
            p.set("uHalf", hw, hh).set("uUp", (float) up[0], (float) up[1], (float) up[2]);
            SkGfxPipeline.drawFullScreenQuad();
        } else {
            reflections = 0f;
        }
        if (ao > 0f || bounce > 0f || shade > 0f || reflections > 0f) denoise(frustum);

        p = into(lit, "lit").texture(1, "uSolid", solidReady ? solid.texture : copy.texture);
        p.texture(2, "uDepth", depth).texture(3, "uIndirect", ao > 0f || bounce > 0f ? light.texture : copy.texture);
        p.texture(4, "uShadow", shade > 0f ? shadow.texture : copy.texture);
        p.texture(5, "uReflection", reflections > 0f ? mirror.texture : copy.texture);
        p.texture(6, "uSurface", surface.texture).texture(0, "uScene", copy.texture);
        view(p, frustum);
        float sx = sun[0], sy = sun[1], n = (float) Math.sqrt(sx * sx + sy * sy);
        p.set("uLightDir", n > 0.05f ? sx / n : 0f, n > 0.05f ? sy / n : 1f);
        p.set("uLightColor", sunColor[0], sunColor[1], sunColor[2]);
        p.set("uFull", width, height).set("uHalf", hw, hh).set("uEvery", every);
        p.set("uAo", ao).set("uBounce", bounce * 2.2f).set("uShade", shade);
        p.set("uRim", value("rim")).set("uRelief", value("relief")).set("uOutline", value("outline"));
        p.set("uMirror", reflections);
        p.set("uLampLight", value("lamps")).set("uLampGlow", value("lampGlow"));
        for (int i = 0; i < SkGfxFxShaders.LAMPS; i++) {
            SkGfxLights.Light l = i < lamps.size() ? lamps.get(i) : null;
            p.set(
                    "uLamp[" + i + "]",
                    l == null ? 0f : l.x,
                    l == null ? 0f : l.y,
                    l == null ? 0f : l.z,
                    l == null ? 0f : l.reach);
            if (l != null) p.set("uLampColor[" + i + "]", l.r, l.g, l.b);
        }
        SkGfxPipeline.drawFullScreenQuad();
        return lit.texture;
    }

    private void denoise(double[] frustum) {
        Program p = program(mirror != null ? "denoise mirror" : "denoise");
        if (p == null) return;
        for (int i = 0; i < 2; i++) {
            into(i == 0 ? spare : smooth, light.width, light.height, p)
                    .texture(3, "uSurface", surface.texture)
                    .texture(1, "uShadow", (i == 0 ? shadow : shadowB).texture)
                    .texture(0, "uTex", (i == 0 ? light : lightB).texture);
            if (mirror != null) p.texture(2, "uMirror", (i == 0 ? mirror : mirrorB).texture);
            view(p, frustum);
            p.set("uHalf", light.width, light.height);
            p.set("uStep", i == 0 ? 1f / light.width : 0f, i == 0 ? 0f : 1f / light.height);
            SkGfxPipeline.drawFullScreenQuad();
        }
    }

    /** A framebuffer over several targets of one size, all written by one pass. */
    private static int together(Target... all) {
        int framebuffer = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
        int[] buffers = new int[all.length];
        for (int i = 0; i < all.length; i++) {
            buffers[i] = GL_COLOR_ATTACHMENT0 + i;
            glFramebufferTexture2D(GL_FRAMEBUFFER, buffers[i], GL_TEXTURE_2D, all[i].texture, 0);
        }
        glDrawBuffers(buffers);
        int status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        if (status == GL_FRAMEBUFFER_COMPLETE) return framebuffer;
        glDeleteFramebuffers(framebuffer);
        throw new IllegalStateException("fx targets do not go together: 0x" + Integer.toHexString(status));
    }

    /** 0 when off. */
    private int bloom(int scene) {
        if (value("bloom") <= 0f && value("shafts") <= 0f) return 0;
        if (program("bright") == null || program("down") == null || program("up") == null) return 0;
        into(bloomDown[0], "bright")
                .texture(2, "uSolid", solidReady ? solid.texture : copy.texture)
                .texture(1, "uScene", copy.texture)
                .texture(0, "uTex", scene)
                .set("uOff", 1f / width, 1f / height)
                .set("uThreshold", value("bloomThreshold"))
                .set("uEffects", solidReady ? value("effectGlow") : 0f);
        SkGfxPipeline.drawFullScreenQuad();
        for (int i = 1; i < BLOOM_LEVELS; i++) halve(bloomDown[i - 1], bloomDown[i]);
        return rebuild(bloomDown, bloomUp, 0, 1f, 0.35f + 0.75f * value("bloomSpread"));
    }

    private void halve(Target from, Target to) {
        into(to, "down").texture(0, "uTex", from.texture).set("uOff", 1f / from.width, 1f / from.height);
        SkGfxPipeline.drawFullScreenQuad();
    }

    /** From the widest level back up to {@code top}; the texture of that level. */
    private int rebuild(Target[] down, Target[] up, int top, float keep, float spread) {
        Target below = down[down.length - 1];
        for (int i = down.length - 2; i >= top; i--) {
            into(up[i], "up")
                    .texture(1, "uWide", below.texture)
                    .texture(0, "uTex", down[i].texture)
                    .set("uOff", 1f / below.width, 1f / below.height)
                    .set("uKeep", keep)
                    .set("uSpread", spread);
            SkGfxPipeline.drawFullScreenQuad();
            below = up[i];
        }
        return below.texture;
    }

    private int shafts(int depth, double[] frustum) {
        if (program("shafts") == null) return 0;
        float n = Math.max(0.05f, (float) Math.sqrt(sun[0] * sun[0] + sun[1] * sun[1]));
        float x = 0.5f + 0.9f * sun[0] / n, y = Math.max(1.25f, 0.5f + 1.1f * sun[1] / n);
        for (int i = 0; i < 2; i++) {
            Program p = into(i == 0 ? shaftsA : shaftsB, "shafts");
            view(p, frustum);
            p.texture(1, "uDepth", depth)
                    .set("uSky", i == 0 ? 1f : 0f)
                    .texture(0, "uTex", i == 0 ? bloomUp[1].texture : shaftsA.texture)
                    .set("uSun", x, y)
                    .set("uReach", i == 0 ? 0.4f : 0.04f);
            SkGfxPipeline.drawFullScreenQuad();
        }
        return shaftsB.texture;
    }

    /** The surroundings' brightness (local contrast) and the colour of the air (haze). */
    private void spreadWide(int scene) {
        into(wide[0], "down").texture(0, "uTex", scene).set("uOff", 1f / width, 1f / height);
        SkGfxPipeline.drawFullScreenQuad();
        for (int i = 1; i < WIDE_LEVELS; i++) halve(wide[i - 1], wide[i]);
        rebuild(wide, air, 2, 0f, 1f);
        into(wideSmooth, "up")
                .texture(1, "uWide", wide[2].texture)
                .texture(0, "uTex", wide[1].texture)
                .set("uOff", 1f / wide[2].width, 1f / wide[2].height)
                .set("uKeep", 0.4f)
                .set("uSpread", 0.6f);
        SkGfxPipeline.drawFullScreenQuad();
    }

    private boolean tiltShift(int scene) {
        if (program("tilt") == null) return false;
        into(tilt, "tilt")
                .texture(0, "uTex", scene)
                .set("uOff", 1f / width, 1f / height)
                .set("uAmount", value("tiltShift") * height / 60f);
        SkGfxPipeline.drawFullScreenQuad();
        return true;
    }

    /**
     * The game does not redraw every pixel each frame (loading screens), so the scene target at frame
     * end is the next frame's start: leaving the graded picture would regrade until black or pure
     * primaries, so the raw scene is put back. {@code restore} is false for a multisampled target,
     * whose resolve rewrites every pixel. Leaves framebuffer bindings changed: the caller points them
     * at the game's target.
     */
    void restoreRaw(int framebuffer, int w, int h, boolean restore) {
        solidReady = false;
        if (!wroteBack) return;
        wroteBack = false;
        if (!restore || copy == null || copy.width != w || copy.height != h) return;
        glPushAttrib(GL_ENABLE_BIT | GL_COLOR_BUFFER_BIT | GL_SCISSOR_BIT);
        try {
            glDisable(GL_SCISSOR_TEST); // the game's scissor rectangle would clip the blit
            glColorMask(true, true, true, true);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, copy.framebuffer);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
            glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        } finally {
            glPopAttrib();
        }
    }

    private Program into(Target target, String name) {
        return into(target.framebuffer, target.width, target.height, program(name));
    }

    /** The caller sets textures and uniforms and draws. */
    private static Program into(int framebuffer, int w, int h, Program program) {
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
        glViewport(0, 0, w, h);
        glUseProgram(program.id);
        return program;
    }

    private static void view(Program p, double[] f) {
        p.set("uViewA", (float) ((f[1] - f[0]) / f[4]), (float) ((f[3] - f[2]) / f[4]));
        p.set("uViewB", (float) (f[0] / f[4]), (float) (f[2] / f[4]));
        p.set("uDepthK", (float) (1 / f[5]), (float) (1 / f[4] - 1 / f[5]));
    }

    /** Null when the driver refuses it, which only {@code final} may not be. */
    private Program program(String name) {
        Program p = programs.get(name);
        if (p != null || refused.contains(name)) return p;
        String source = SkGfxFxShaders.all(tier).get(name);
        try {
            p = new Program(SkGfxPipeline.program(SkGfxPipeline.VERTEX_SOURCE, source));
        } catch (IllegalStateException e) {
            if (name.equals("final")) throw e;
            refused.add(name);
            System.err.println("[skgfx] fx: going without \"" + name + "\": " + e.getMessage());
            return null;
        }
        programs.put(name, p);
        return p;
    }

    private Target target(int w, int h, int filter, int... formats) {
        Target t = new Target(w, h, filter, formats);
        targets.add(t);
        return t;
    }

    private Target soft(int w, int h) {
        return target(w, h, GL_LINEAR, GL_RGBA16F, GL_RGBA8);
    }

    private void ensure(int w, int h) {
        if (copy != null && w == width && h == height) return;
        deleteTargets();
        width = w;
        height = h;
        // On a dense screen a coarser grid is still finer than soft shadows need, at half the cost.
        every = tier < 2 ? (h > 1300 ? 4 : 3) : h > (tier == 2 ? 900 : 1300) ? 3 : 2;
        int hw = (w + every - 1) / every, hh = (h + every - 1) / every, qw = w / 4, qh = h / 4;
        copy = target(w, h, GL_LINEAR, GL_RGBA8);
        solid = target(w, h, GL_LINEAR, GL_RGBA8);
        keepSolidDepth();
        graded = target(w, h, GL_LINEAR, GL_RGBA8);
        lit = soft(w, h);
        try {
            // 16 bits are too coarse for a distance: normals would terrace.
            surface = target(hw, hh, GL_NEAREST, GL_RGBA32F);
            colour = soft(qw, qh);
            light = target(hw, hh, GL_NEAREST, GL_RGBA16F, GL_RGBA8);
            lightB = target(hw, hh, GL_NEAREST, GL_RGBA16F, GL_RGBA8);
            shadow = target(hw, hh, GL_NEAREST, GL_RGBA8);
            shadowB = target(hw, hh, GL_NEAREST, GL_RGBA8);
            if (value("reflections") > 0f) {
                mirror = target(hw, hh, GL_NEAREST, GL_RGBA16F, GL_RGBA8);
                mirrorB = target(hw, hh, GL_NEAREST, GL_RGBA16F, GL_RGBA8);
                smooth = together(light, shadow, mirror);
                spare = together(lightB, shadowB, mirrorB);
            } else {
                smooth = together(light, shadow);
                spare = together(lightB, shadowB);
            }
        } catch (IllegalStateException e) {
            surface = null;
            System.err.println("[skgfx] fx: no float targets, going without the lighting: " + e.getMessage());
        }
        for (int i = 0; i < BLOOM_LEVELS; i++) {
            bloomDown[i] = soft(qw >> i, qh >> i);
            bloomUp[i] = soft(qw >> i, qh >> i);
        }
        for (int i = 0; i < WIDE_LEVELS; i++) {
            wide[i] = soft(qw >> i, qh >> i);
            air[i] = soft(qw >> i, qh >> i);
        }
        wideSmooth = soft(qw / 2, qh / 2);
        if (value("shafts") > 0f) {
            shaftsA = soft(qw, qh);
            shaftsB = soft(qw, qh);
        }
        if (value("tiltShift") > 0f) tilt = soft(w / 2, h / 2);
    }

    private void keepSolidDepth() {
        int saved = glGetInteger(GL_TEXTURE_BINDING_2D);
        solidDepth = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, solidDepth);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        // The scene's own format: a blit copies depth between equal ones only.
        glTexImage2D(
                GL_TEXTURE_2D,
                0,
                GL_DEPTH24_STENCIL8,
                solid.width,
                solid.height,
                0,
                GL_DEPTH_STENCIL,
                GL_UNSIGNED_INT_24_8,
                (ByteBuffer) null);
        glBindTexture(GL_TEXTURE_2D, saved);
        solidKeep = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, solidKeep);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, solid.texture, 0);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_TEXTURE_2D, solidDepth, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) deleteSolidDepth();
    }

    private void deleteSolidDepth() {
        if (solidKeep != 0) glDeleteFramebuffers(solidKeep);
        if (solidDepth != 0) glDeleteTextures(solidDepth);
        solidKeep = solidDepth = 0;
    }

    private void deleteTargets() {
        deleteSolidDepth();
        for (Target t : targets) t.delete();
        targets.clear();
        if (smooth != 0) glDeleteFramebuffers(smooth);
        if (spare != 0) glDeleteFramebuffers(spare);
        smooth = spare = 0;
        mirror = mirrorB = null;
        copy = null;
        surface = null;
        wroteBack = false;
        solidReady = false;
    }

    void release() {
        deleteTargets();
        for (Program p : programs.values()) glDeleteProgram(p.id);
        programs.clear();
    }

    /** For the shader validation test. */
    static Map<String, String> sources(int tier) {
        return SkGfxFxShaders.all(tier);
    }
}
