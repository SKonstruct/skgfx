package com.sirdank.skgfx;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.GL_TEXTURE0;
import static org.lwjgl.opengl.GL13.GL_TEXTURE1;
import static org.lwjgl.opengl.GL13.GL_TEXTURE2;
import static org.lwjgl.opengl.GL13.glActiveTexture;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

/**
 * Post-processing of the finished 3D scene (before the HUD): ambient occlusion, bloom, grading.
 * Fragment shaders only (GLSL 1.20) for the game's GL 2.1 compat context on every desktop platform.
 * Nothing names a game class: colour and depth come from the pipeline's target and the projection
 * from the game's glFrustum call, so updates cannot break it.
 *
 * <p>Per frame: copy the scene aside, compute and blur occlusion at half size, blur the bright
 * parts into a bloom, and one final pass writes the graded picture back over the scene. Render
 * thread only; a failure is the cue to stop using it.
 */
final class SkGfxFx {
    private final float ao, aoRadius, bloom, threshold, saturation, contrast, vignette;
    private final int aoSamples;

    SkGfxFx(SkGfxFxSettings settings) {
        ao = settings.get("ao");
        aoRadius = settings.get("aoRadius");
        bloom = settings.get("bloom");
        threshold = settings.get("bloomThreshold");
        saturation = settings.get("saturation");
        contrast = settings.get("contrast");
        vignette = settings.get("vignette");
        aoSamples = new int[] {8, 12, 20}[Math.round(settings.get("aoQuality"))];
    }

    private static final class Target {
        final int width, height;
        int texture, framebuffer;

        Target(int width, int height) {
            this.width = width;
            this.height = height;
            int saved = glGetInteger(GL_TEXTURE_BINDING_2D);
            texture = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, texture);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, (java.nio.ByteBuffer)
                    null);
            glBindTexture(GL_TEXTURE_2D, saved);
            framebuffer = glGenFramebuffers();
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
            int status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
            if (status != GL_FRAMEBUFFER_COMPLETE) {
                delete();
                throw new IllegalStateException("fx target incomplete: 0x" + Integer.toHexString(status));
            }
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

    private int width, height;
    private Target copy, aoA, aoB, brightT, bloomA, bloomB;
    private int aoProgram, blurProgram, brightProgram, finalProgram;
    private int logged;
    private double[] lastFrustum;

    /** {@link #copy} still holds the raw scene to put back. */
    private boolean wroteBack;

    /**
     * Leaves the result in the same colour texture; the raw scene stays in a copy (see {@link
     * #restoreRaw}). Without a frustum ({@code l, r, b, t, near, far}) the frame is left as it is.
     */
    void apply(int framebuffer, int colorTexture, int depthTexture, int w, int h, double[] frustum) {
        if (frustum == null || depthTexture == 0) return;
        if (logged < 6 && (lastFrustum == null || !java.util.Arrays.equals(lastFrustum, frustum))) {
            logged++;
            lastFrustum = frustum.clone();
            System.err.printf(
                    "[skgfx] fx: frustum l=%.3f r=%.3f b=%.3f t=%.3f near=%.3f far=%.1f%n",
                    frustum[0], frustum[1], frustum[2], frustum[3], frustum[4], frustum[5]);
        }
        int drawBinding = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int readBinding = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        int program = glGetInteger(GL_CURRENT_PROGRAM);
        glPushAttrib(GL_ENABLE_BIT
                | GL_COLOR_BUFFER_BIT
                | GL_DEPTH_BUFFER_BIT
                | GL_TEXTURE_BIT
                | GL_CURRENT_BIT
                | GL_VIEWPORT_BIT
                | GL_SCISSOR_BIT
                | GL_STENCIL_BUFFER_BIT);
        try {
            glDisable(GL_DEPTH_TEST);
            glDisable(GL_STENCIL_TEST);
            glDisable(GL_SCISSOR_TEST);
            glDisable(GL_BLEND);
            glDisable(GL_ALPHA_TEST);
            glDisable(GL_CULL_FACE);
            glColorMask(true, true, true, true);
            ensure(w, h);

            // Every pass reads the scene colour and the last rewrites it: read a copy.
            glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffer);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, copy.framebuffer);
            glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL_COLOR_BUFFER_BIT, GL_NEAREST);

            if (ao > 0f) {
                pass(aoA, aoProgram, depthTexture);
                float[] f = {(float) frustum[0], (float) frustum[1], (float) frustum[2], (float) frustum[3]};
                glUniform4f(loc(aoProgram, "uFrustum"), f[0], f[1], f[2], f[3]);
                glUniform2f(loc(aoProgram, "uNearFar"), (float) frustum[4], (float) frustum[5]);
                glUniform2f(loc(aoProgram, "uTexel"), 1f / aoA.width, 1f / aoA.height);
                glUniform1f(loc(aoProgram, "uRadius"), aoRadius);
                glUniform1f(loc(aoProgram, "uStrength"), ao);
                SkGfxPipeline.drawFullScreenQuad();
                blur(aoA, aoB, depthTexture, frustum, 1f, 0f);
                blur(aoB, aoA, depthTexture, frustum, 0f, 1f);
            }
            if (bloom > 0f) {
                pass(brightT, brightProgram, copy.texture);
                glUniform1f(loc(brightProgram, "uThreshold"), threshold);
                glUniform2f(loc(brightProgram, "uOff"), 1f / copy.width, 1f / copy.height);
                SkGfxPipeline.drawFullScreenQuad();
                blur(brightT, bloomA, 0, frustum, 1f, 0f);
                blur(bloomA, bloomB, 0, frustum, 0f, 1f);
                blur(bloomB, bloomA, 0, frustum, 1f, 0f);
                blur(bloomA, bloomB, 0, frustum, 0f, 1f);
            }

            glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
            glViewport(0, 0, w, h);
            glUseProgram(finalProgram);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, copy.texture);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, ao > 0f ? aoA.texture : copy.texture);
            glActiveTexture(GL_TEXTURE2);
            glBindTexture(GL_TEXTURE_2D, bloom > 0f ? bloomB.texture : copy.texture);
            glUniform1f(loc(finalProgram, "uAo"), ao > 0f ? 1f : 0f);
            glUniform1f(loc(finalProgram, "uBloom"), bloom > 0f ? bloom : 0f);
            glUniform1f(loc(finalProgram, "uSaturation"), saturation);
            glUniform1f(loc(finalProgram, "uContrast"), contrast);
            glUniform1f(loc(finalProgram, "uVignette"), vignette);
            SkGfxPipeline.drawFullScreenQuad();
            wroteBack = true;
        } finally {
            glActiveTexture(GL_TEXTURE0);
            glUseProgram(program);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, drawBinding);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, readBinding);
            glPopAttrib();
        }
    }

    /**
     * The game does not redraw every pixel each frame (loading screens), so the scene target at frame
     * end is the next frame's start: leaving the graded picture would regrade until black or pure
     * primaries, so the raw scene is put back. {@code restore} is false for a multisampled target,
     * whose resolve rewrites every pixel. Leaves framebuffer bindings changed: the caller points them
     * at the game's target.
     */
    void restoreRaw(int framebuffer, int w, int h, boolean restore) {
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

    /** The caller sets uniforms and draws. */
    private void pass(Target target, int program, int input) {
        glBindFramebuffer(GL_FRAMEBUFFER, target.framebuffer);
        glViewport(0, 0, target.width, target.height);
        glUseProgram(program);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, input);
        if (program == aoProgram) glUniform1i(loc(program, "uDepth"), 0);
        if (program == brightProgram) glUniform1i(loc(program, "uTex"), 0);
    }

    /** Depth-aware when depth is given. */
    private void blur(Target from, Target to, int depth, double[] frustum, float dx, float dy) {
        glBindFramebuffer(GL_FRAMEBUFFER, to.framebuffer);
        glViewport(0, 0, to.width, to.height);
        glUseProgram(blurProgram);
        glUniform1i(loc(blurProgram, "uTex"), 0);
        glUniform1i(loc(blurProgram, "uDepth"), 1);
        glUniform2f(loc(blurProgram, "uStep"), dx / from.width, dy / from.height);
        glUniform1f(loc(blurProgram, "uUseDepth"), depth != 0 ? 1f : 0f);
        glUniform2f(loc(blurProgram, "uNearFar"), (float) frustum[4], (float) frustum[5]);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(
                GL_TEXTURE_2D, depth != 0 ? depth : from.texture); // an unused sampler still needs a complete texture
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, from.texture);
        SkGfxPipeline.drawFullScreenQuad();
    }

    /** Cached: asking the driver per uniform per frame is wasted calls. */
    private final java.util.Map<Integer, java.util.Map<String, Integer>> locations = new java.util.HashMap<>();

    private int loc(int program, String name) {
        return locations
                .computeIfAbsent(program, p -> new java.util.HashMap<>())
                .computeIfAbsent(name, n -> glGetUniformLocation(program, n));
    }

    private void ensure(int w, int h) {
        if (copy != null && w == width && h == height) return;
        deleteTargets();
        width = w;
        height = h;
        int hw = Math.max(1, w / 2), hh = Math.max(1, h / 2);
        int qw = Math.max(1, w / 4), qh = Math.max(1, h / 4); // the bloom is soft anyway: a quarter of the pixels
        copy = new Target(w, h);
        aoA = new Target(hw, hh);
        aoB = new Target(hw, hh);
        brightT = new Target(qw, qh);
        bloomA = new Target(qw, qh);
        bloomB = new Target(qw, qh);
        if (aoProgram == 0) {
            aoProgram = SkGfxPipeline.program(
                    SkGfxPipeline.VERTEX_SOURCE, AO_SOURCE.replace("@SAMPLES@", String.valueOf(aoSamples)));
            blurProgram = SkGfxPipeline.program(SkGfxPipeline.VERTEX_SOURCE, BLUR_SOURCE);
            brightProgram = SkGfxPipeline.program(SkGfxPipeline.VERTEX_SOURCE, BRIGHT_SOURCE);
            finalProgram = SkGfxPipeline.program(SkGfxPipeline.VERTEX_SOURCE, FINAL_SOURCE);
            glUseProgram(finalProgram);
            glUniform1i(loc(finalProgram, "uScene"), 0);
            glUniform1i(loc(finalProgram, "uAoTex"), 1);
            glUniform1i(loc(finalProgram, "uBloomTex"), 2);
        }
    }

    private void deleteTargets() {
        for (Target t : new Target[] {copy, aoA, aoB, brightT, bloomA, bloomB}) if (t != null) t.delete();
        copy = aoA = aoB = brightT = bloomA = bloomB = null;
        wroteBack = false;
    }

    void release() {
        deleteTargets();
        if (aoProgram != 0) {
            glDeleteProgram(aoProgram);
            aoProgram = 0;
        }
        if (blurProgram != 0) {
            glDeleteProgram(blurProgram);
            blurProgram = 0;
        }
        if (brightProgram != 0) {
            glDeleteProgram(brightProgram);
            brightProgram = 0;
        }
        if (finalProgram != 0) {
            glDeleteProgram(finalProgram);
            finalProgram = 0;
        }
    }

    /** For the shader validation test. */
    static java.util.Map<String, String> sources(int aoSamples) {
        java.util.Map<String, String> all = new java.util.LinkedHashMap<>();
        all.put("ao", AO_SOURCE.replace("@SAMPLES@", String.valueOf(aoSamples)));
        all.put("blur", BLUR_SOURCE);
        all.put("bright", BRIGHT_SOURCE);
        all.put("final", FINAL_SOURCE);
        return all;
    }

    private static final String VIEW = """
      uniform vec4 uFrustum;  // left right bottom top at the near plane
      uniform vec2 uNearFar;
      float linearZ(float d) {
        float ndc = d * 2.0 - 1.0;
        return 2.0 * uNearFar.x * uNearFar.y / (uNearFar.y + uNearFar.x - ndc * (uNearFar.y - uNearFar.x));
      }
      vec3 viewPos(vec2 uv, float d) {
        float z = linearZ(d);                    // distance in front of the eye, positive
        vec2 ndc = uv * 2.0 - 1.0;
        float x = (ndc.x * (uFrustum.y - uFrustum.x) * 0.5 + (uFrustum.y + uFrustum.x) * 0.5) * z / uNearFar.x;
        float y = (ndc.y * (uFrustum.w - uFrustum.z) * 0.5 + (uFrustum.w + uFrustum.z) * 0.5) * z / uNearFar.x;
        return vec3(x, y, -z);
      }
      """;

    private static final String AO_SOURCE = """
      #version 120
      uniform sampler2D uDepth;
      uniform vec2 uTexel;     // one texel of the full-size depth
      uniform float uRadius;   // world units
      uniform float uStrength;
      """ + VIEW + """
          vec3 at(vec2 uv) { return viewPos(uv, texture2D(uDepth, uv).r); }
          float ign(vec2 p) { return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715)))); }
          void main() {
            vec2 uv = gl_TexCoord[0].st;
            float d = texture2D(uDepth, uv).r;
            if (d >= 0.9999) { gl_FragColor = vec4(1.0); return; }
            vec3 p = viewPos(uv, d);
            vec2 tx = uTexel * 2.0;
            vec3 r = at(uv + vec2(tx.x, 0.0)), l = at(uv - vec2(tx.x, 0.0));
            vec3 u = at(uv + vec2(0.0, tx.y)), b = at(uv - vec2(0.0, tx.y));
            vec3 dx = abs(r.z - p.z) < abs(p.z - l.z) ? r - p : p - l;
            vec3 dy = abs(u.z - p.z) < abs(p.z - b.z) ? u - p : p - b;
            vec3 n = normalize(cross(dx, dy));
            if (n.z < 0.0) n = -n;
            // Clamped so a close surface does not gather the whole screen.
            float uvRadius = uRadius * uNearFar.x / (-p.z) / (uFrustum.y - uFrustum.x);
            uvRadius = clamp(uvRadius, 4.0 * uTexel.x, 0.12);
            float spin = ign(gl_FragCoord.xy) * 6.2831853;
            float occ = 0.0;
            for (int i = 0; i < @SAMPLES@; i++) {
              float t = (float(i) + 0.5) / float(@SAMPLES@);
              float a = spin + t * 6.2831853 * 3.0;
              vec2 suv = uv + vec2(cos(a), sin(a)) * sqrt(t) * uvRadius * vec2(1.0, (uFrustum.y - uFrustum.x) / (uFrustum.w - uFrustum.z));
              if (suv.x < 0.0 || suv.y < 0.0 || suv.x > 1.0 || suv.y > 1.0) continue;
              float sd = texture2D(uDepth, suv).r;
              if (sd >= 0.9999) continue;
              vec3 v = viewPos(suv, sd) - p;
              float dist = length(v);
              if (dist < 0.0001) continue;
              float facing = dot(n, v / dist);
              float range = 1.0 - smoothstep(uRadius, uRadius * 3.0, dist);
              occ += max(0.0, facing - 0.05) * (uRadius / (uRadius + dist)) * range;
            }
            float ao = clamp(1.0 - uStrength * clamp(occ / float(@SAMPLES@) * 2.0, 0.0, 1.0), 0.0, 1.0);
            gl_FragColor = vec4(ao, ao, ao, 1.0);
          }
          """;

    /**
     * Five taps act as a nine-tap Gaussian through linear filtering; with depth, taps across an edge
     * are dropped so occlusion does not bleed.
     */
    private static final String BLUR_SOURCE = """
      #version 120
      uniform sampler2D uTex;
      uniform sampler2D uDepth;
      uniform vec2 uStep;
      uniform float uUseDepth;
      """ + VIEW + """
          void main() {
            vec2 uv = gl_TexCoord[0].st;
            float cd = uUseDepth > 0.5 ? linearZ(texture2D(uDepth, uv).r) : 0.0;
            vec4 sum = texture2D(uTex, uv) * 0.2270;
            float wsum = 0.2270;
            for (int i = 1; i <= 2; i++) {
              float w = i == 1 ? 0.3162 : 0.0703;
              for (int s = -1; s <= 1; s += 2) {
                vec2 o = uv + uStep * (i == 1 ? 1.3846 : 3.2308) * float(s);
                float k = w;
                if (uUseDepth > 0.5) k *= 1.0 - smoothstep(0.1, 0.6, abs(linearZ(texture2D(uDepth, o).r) - cd) / max(cd * 0.05, 0.05));
                sum += texture2D(uTex, o) * k;
                wsum += k;
              }
            }
            gl_FragColor = sum / wsum;
          }
          """;

    /**
     * Luminance above the threshold with a soft knee (the brightest channel made every sunlit sandy
     * floor glow). Four bilinear taps average the 4x4 block a quarter-size texel stands for, so the
     * bloom does not shimmer with the camera.
     */
    private static final String BRIGHT_SOURCE = """
      #version 120
      uniform sampler2D uTex;
      uniform vec2 uOff;       // one source pixel
      uniform float uThreshold;
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        vec3 c = texture2D(uTex, uv + uOff * vec2(-1.0, -1.0)).rgb + texture2D(uTex, uv + uOff * vec2(1.0, -1.0)).rgb
               + texture2D(uTex, uv + uOff * vec2(-1.0, 1.0)).rgb + texture2D(uTex, uv + uOff * vec2(1.0, 1.0)).rgb;
        c *= 0.25;
        float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
        gl_FragColor = vec4(c * smoothstep(uThreshold, uThreshold + max(1.0 - uThreshold, 0.2), l), 1.0);
      }
      """;

    /**
     * Bloom fades where the scene is already bright (no wash-out). Saturation is eased off in
     * highlights so sunlit surfaces do not go neon; a pixel pushed past white is scaled by its
     * brightest channel, keeping its hue.
     */
    private static final String FINAL_SOURCE = """
      #version 120
      uniform sampler2D uScene;
      uniform sampler2D uAoTex;
      uniform sampler2D uBloomTex;
      uniform float uAo, uBloom, uSaturation, uContrast, uVignette;
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        vec3 c = texture2D(uScene, uv).rgb;
        if (uAo > 0.5) c *= texture2D(uAoTex, uv).r;
        c += texture2D(uBloomTex, uv).rgb * uBloom * (1.0 - clamp(dot(c, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0));
        c = max((c - 0.5) * uContrast + 0.5, 0.0);
        float g = dot(c, vec3(0.2126, 0.7152, 0.0722));
        c = max(mix(vec3(g), c, mix(uSaturation, 1.0, smoothstep(0.6, 1.0, g))), 0.0);
        float peak = max(c.r, max(c.g, c.b));
        if (peak > 1.0) c /= peak;
        c *= 1.0 - uVignette * smoothstep(0.35, 1.0, length(uv - 0.5) * 1.4142);
        gl_FragColor = vec4(c, 1.0);
      }
      """;
}
