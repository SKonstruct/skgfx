package com.sirdank.skgfx;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.GL_TEXTURE0;
import static org.lwjgl.opengl.GL13.glActiveTexture;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

import java.nio.FloatBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import org.lwjgl.BufferUtils;

/**
 * Per-pixel motion between the previous and current real frame, so what moves on its own (knights,
 * monsters, projectiles) is followed, not blended. Fragment shaders only (GLSL 1.20) for the game's
 * GL 2.1 compat context.
 *
 * <p>The scene becomes a luma pyramid (1/4 to 1/32) whose texels each hold a 2x2 block, so a 4x4
 * window is four fetches. Coarse to fine, each pixel tries the vectors of its parents, no motion and
 * the camera's own motion (from depth), then searches around the best (block matching, written from
 * scratch; the current frame's pixels are looked for in the previous one). Per generated frame,
 * {@link #project} picks the vector passing through each pixel at that phase. The warp takes the
 * still world from full-resolution depth, with what either frame hides, and those vectors where the
 * two frames disagree about it. Render thread only; a
 * failure is the cue to stop using flow (reprojection and plain blend still work).
 */
final class SkGfxFlow {
    static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("skgfx.fg.flow"));

    static final int LEVELS = 4;

    private static final class Target {
        int texture, framebuffer;

        Target(int width, int height, int internalFormat, int format, int type) {
            int saved = glGetInteger(GL_TEXTURE_BINDING_2D);
            texture = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, texture);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glTexImage2D(GL_TEXTURE_2D, 0, internalFormat, width, height, 0, format, type, (java.nio.ByteBuffer) null);
            glBindTexture(GL_TEXTURE_2D, saved);
            framebuffer = glGenFramebuffers();
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
            int status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
            if (status != GL_FRAMEBUFFER_COMPLETE) {
                delete();
                throw new IllegalStateException("flow target incomplete: 0x" + Integer.toHexString(status));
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

    private int sourceWidth, sourceHeight;
    private final int[] width = new int[LEVELS], height = new int[LEVELS];

    /** {@code luma[frame][level]}; {@code current} says which frame is newest. */
    private final Target[][] luma = new Target[2][LEVELS];

    /** Inverse eye depth per frame, at the finest level. */
    private final Target[] depth = new Target[2];

    private int current;
    private final Target[] flow = new Target[LEVELS];
    private Target refined, cut, motion;
    private boolean analyzed, hasPrevious, solved, hasDepth, previousHasDepth, cameraKnown;

    private int sceneDepth;
    private final double[] frustum = new double[6];
    private final FloatBuffer toPrevious = BufferUtils.createFloatBuffer(16);

    private Shader pack, shrink, depthPass, wide, match, refine, cutPass, project, warp;

    /** A linked program and the uniforms it uses. */
    private static final class Shader {
        final int program;
        private final Map<String, Integer> locations = new java.util.HashMap<>();

        Shader(String source, String... samplers) {
            program = SkGfxPipeline.program(SkGfxPipeline.VERTEX_SOURCE, source);
            int saved = glGetInteger(GL_CURRENT_PROGRAM);
            glUseProgram(program);
            for (int i = 0; i < samplers.length; i++) glUniform1i(at(samplers[i]), i);
            glUseProgram(saved);
        }

        int at(String name) {
            Integer location = locations.get(name);
            if (location == null) locations.put(name, location = glGetUniformLocation(program, name));
            return location;
        }
    }

    boolean canSolve() {
        return analyzed && hasPrevious;
    }

    boolean solved() {
        return solved;
    }

    void analyze(int colorTexture, int w, int h) {
        analyze(colorTexture, 0, null, w, h);
    }

    /** One real frame: {@link #analyze}, and with {@code solve} {@link #solve}. */
    void frame(int colorTexture, int depthTexture, double[] projection, int w, int h, boolean solve, double[] delta) {
        State state = State.save();
        try {
            analyze(colorTexture, depthTexture, projection, w, h);
            if (solve) solve(delta);
        } finally {
            state.restore();
        }
    }

    /**
     * {@code depthTexture} 0 or {@code projection} null: no camera motion for this frame. Changes the
     * same state as {@link #project}, as {@link #solve} does.
     */
    void analyze(int colorTexture, int depthTexture, double[] projection, int w, int h) {
        solved = false;
        analyzed = false;
        ensure(w, h);
        glUseProgram(pack.program);
        glUniform2f(pack.at("uTexel"), 1f / width[0], 1f / height[0]);
        pass(luma[current][0], 0, colorTexture);
        glUseProgram(shrink.program);
        for (int level = 1; level < LEVELS; level++) {
            glUniform2f(shrink.at("uTexel"), 1f / width[level], 1f / height[level]);
            glUniform2f(shrink.at("uFine"), 1f / width[level - 1], 1f / height[level - 1]);
            pass(luma[current][level], level, luma[current][level - 1].texture);
        }
        hasDepth = depthTexture != 0 && projection != null;
        sceneDepth = depthTexture;
        if (hasDepth) {
            System.arraycopy(projection, 0, frustum, 0, 6);
            glUseProgram(depthPass.program);
            glUniform2f(depthPass.at("uNearFar"), (float) frustum[4], (float) frustum[5]);
            glUniform2f(depthPass.at("uTap"), 1f / sourceWidth, 1f / sourceHeight);
            pass(depth[current], 0, depthTexture);
        }
        analyzed = true;
    }

    void solve() {
        solve(null);
    }

    /** {@code delta} takes the previous camera's space to the current one's; null when unknown. */
    void solve(double[] delta) {
        solved = false;
        if (!canSolve()) return;
        double[] inverse = delta == null ? null : SkGfxCamera.affineInverse(delta);
        cameraKnown = inverse != null && hasDepth && previousHasDepth;
        if (cameraKnown) {
            toPrevious.clear();
            for (double v : inverse) toPrevious.put((float) v);
            toPrevious.flip();
        }
        for (int level = LEVELS - 1; level >= 0; level--) {
            boolean top = level == LEVELS - 1;
            Shader shader = top ? wide : match;
            glUseProgram(shader.program);
            field(shader, level);
            if (!top) glUniform2f(shader.at("uParent"), width[level + 1], height[level + 1]);
            match(flow[level], level, flow[top ? 0 : level + 1].texture);
        }
        glUseProgram(refine.program);
        field(refine, 0);
        match(refined, 0, flow[0].texture);
        glUseProgram(cutPass.program);
        glViewport(0, 0, 1, 1);
        draw(cut, refined.texture);
        solved = true;
    }

    private void field(Shader shader, int level) {
        glUniform2f(shader.at("uTexel"), 1f / width[level], 1f / height[level]);
        camera(shader);
    }

    private void match(Target target, int level, int prediction) {
        pass(
                target,
                level,
                luma[current][level].texture,
                luma[current ^ 1][level].texture,
                depth[current].texture,
                prediction);
    }

    private void camera(Shader shader) {
        glUniform1f(shader.at("uHasCamera"), cameraKnown ? 1f : 0f);
        if (!cameraKnown) return;
        glUniformMatrix4fv(shader.at("uCamera"), false, toPrevious);
        glUniform4f(
                shader.at("uFrustum"),
                (float) (frustum[0] / frustum[4]),
                (float) (frustum[1] / frustum[4]),
                (float) (frustum[2] / frustum[4]),
                (float) (frustum[3] / frustum[4]));
    }

    private void pass(Target target, int level, int... textures) {
        glViewport(0, 0, width[level], height[level]);
        draw(target, textures);
    }

    private static void draw(Target target, int... textures) {
        glBindFramebuffer(GL_FRAMEBUFFER, target.framebuffer);
        bind(textures);
        SkGfxPipeline.drawFullScreenQuad();
    }

    /** Leaves unit 0 active. */
    private static void bind(int... textures) {
        for (int unit = textures.length - 1; unit >= 0; unit--) {
            glActiveTexture(GL_TEXTURE0 + unit);
            glBindTexture(GL_TEXTURE_2D, textures[unit]);
        }
    }

    /** RG: finest-level pixels, B: match cost, A: cost of the still world. */
    int cutTexture() {
        return cut.texture;
    }

    /** RG: finest-level pixels, B: match cost. */
    int flowTexture() {
        return refined.texture;
    }

    /** Once per real frame, after its generated frames are drawn. */
    void swap() {
        if (!analyzed) return;
        current ^= 1;
        hasPrevious = true;
        previousHasDepth = hasDepth;
        analyzed = false;
        solved = false;
    }

    /** The frame after this one has no previous one to compare with. */
    void forget() {
        hasPrevious = analyzed = solved = previousHasDepth = false;
    }

    /**
     * The motion through each pixel at {@code phase}; needed before {@link #useWarp} at that phase.
     * Leaves the program, framebuffer, viewport and textures changed.
     */
    void project(float phase) {
        glUseProgram(project.program);
        glUniform1f(project.at("uPhase"), phase);
        glUniform2f(project.at("uTexel"), 1f / width[0], 1f / height[0]);
        glUniform2f(project.at("uGrid"), width[0], height[0]);
        camera(project);
        pass(
                motion,
                0,
                luma[current][0].texture,
                luma[current ^ 1][0].texture,
                depth[current].texture,
                refined.texture,
                depth[current ^ 1].texture);
    }

    /** {@code phase} is the current frame's weight (0 previous, 1 current). */
    void useWarp(float phase, int currentColor, int previousColor) {
        glUseProgram(warp.program);
        glUniform1f(warp.at("uPhase"), phase);
        glUniform2f(warp.at("uTexel"), 1f / width[0], 1f / height[0]);
        glUniform2f(warp.at("uGrid"), sourceWidth, sourceHeight);
        glUniform2f(warp.at("uNearFar"), (float) frustum[4], (float) frustum[5]);
        camera(warp);
        bind(
                currentColor,
                previousColor,
                motion.texture,
                cut.texture,
                cameraKnown ? sceneDepth : cut.texture,
                depth[current ^ 1].texture);
    }

    private void ensure(int w, int h) {
        if (warp == null) {
            Map<String, String> sources = sources();
            pack = new Shader(sources.get("flow-pack"), "uTex");
            shrink = new Shader(sources.get("flow-shrink"), "uTex");
            depthPass = new Shader(sources.get("flow-depth"), "uDepth");
            wide = new Shader(sources.get("flow-wide"), "uA", "uB", "uInvDepth");
            match = new Shader(sources.get("flow-match"), "uA", "uB", "uInvDepth", "uPred");
            refine = new Shader(sources.get("flow-refine"), "uA", "uB", "uInvDepth", "uPred");
            cutPass = new Shader(sources.get("flow-cut"), "uFlow");
            project = new Shader(sources.get("flow-project"), "uA", "uB", "uInvDepth", "uBack", "uInvPrev");
            warp = new Shader(sources.get("flow-warp"), "uCur", "uPrev", "uMotion", "uCut", "uDepth", "uInvPrev");
        }
        if (luma[0][0] != null && w == sourceWidth && h == sourceHeight) return;
        deleteTargets();
        sourceWidth = w;
        sourceHeight = h;
        try {
            width[0] = Math.max(1, w / 4);
            height[0] = Math.max(1, h / 4);
            for (int level = 1; level < LEVELS; level++) {
                width[level] = Math.max(1, width[level - 1] / 2);
                height[level] = Math.max(1, height[level - 1] / 2);
            }
            for (int i = 0; i < 2; i++) {
                for (int level = 0; level < LEVELS; level++) {
                    luma[i][level] = new Target(width[level], height[level], GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE);
                }
                depth[i] = vectors(0);
            }
            for (int level = 0; level < LEVELS; level++) flow[level] = vectors(level);
            refined = vectors(0);
            motion = vectors(0);
            cut = new Target(1, 1, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE);
        } catch (RuntimeException e) {
            deleteTargets();
            throw e;
        }
        current = 0;
    }

    private Target vectors(int level) {
        return new Target(width[level], height[level], GL_RGBA16F, GL_RGBA, GL_FLOAT);
    }

    private static Target delete(Target target) {
        if (target != null) target.delete();
        return null;
    }

    private void deleteTargets() {
        for (int level = 0; level < LEVELS; level++) {
            for (int frame = 0; frame < 2; frame++) luma[frame][level] = delete(luma[frame][level]);
            flow[level] = delete(flow[level]);
        }
        for (int frame = 0; frame < 2; frame++) depth[frame] = delete(depth[frame]);
        refined = delete(refined);
        motion = delete(motion);
        cut = delete(cut);
        sourceWidth = sourceHeight = 0;
        hasPrevious = analyzed = solved = previousHasDepth = false;
    }

    /** The previous frame is gone. */
    void dispose() {
        deleteTargets();
    }

    void release() {
        deleteTargets();
        for (Shader s : new Shader[] {pack, shrink, depthPass, wide, match, refine, cutPass, project, warp}) {
            if (s != null) glDeleteProgram(s.program);
        }
        pack = shrink = depthPass = wide = match = refine = cutPass = project = warp = null;
    }

    /** Put back afterwards: the game caches its own and never expects ours. */
    private record State(int program, int framebuffer) {
        static State save() {
            glPushAttrib(SkGfxPipeline.SAVED_STATE);
            State state = new State(glGetInteger(GL_CURRENT_PROGRAM), glGetInteger(GL_FRAMEBUFFER_BINDING));
            SkGfxPipeline.fullScreenState();
            return state;
        }

        void restore() {
            glActiveTexture(GL_TEXTURE0);
            glUseProgram(program);
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
            glPopAttrib();
        }
    }

    /** Every fragment shader by name, for the harness and glslangValidator. */
    static Map<String, String> sources() {
        Map<String, String> all = new LinkedHashMap<>();
        all.put("flow-pack", PACK_SOURCE);
        all.put("flow-shrink", SHRINK_SOURCE);
        all.put("flow-depth", DEPTH_SOURCE);
        all.put("flow-wide", MATCH_COMMON + WIDE_MAIN);
        all.put("flow-match", MATCH_COMMON + MATCH_MAIN);
        all.put("flow-refine", MATCH_COMMON + REFINE_MAIN);
        all.put("flow-cut", CUT_SOURCE);
        all.put("flow-project", PROJECT_SOURCE);
        all.put("flow-warp", WARP_SOURCE);
        return all;
    }

    /** RGBA: the luma of this finest-level pixel and of its right, upper and upper right neighbours. */
    private static final String PACK_SOURCE = """
      #version 120
      uniform sampler2D uTex;
      uniform vec2 uTexel; // one finest-level pixel, four of the picture's
      float luma(vec2 uv) {
        vec2 t = uTexel * 0.25;
        vec3 c = texture2D(uTex, uv - t).rgb + texture2D(uTex, uv + t).rgb
               + texture2D(uTex, uv + vec2(-t.x, t.y)).rgb + texture2D(uTex, uv + vec2(t.x, -t.y)).rgb;
        return dot(c, vec3(0.07475, 0.14675, 0.0285));
      }
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        gl_FragColor = vec4(luma(uv), luma(uv + vec2(uTexel.x, 0.0)), luma(uv + vec2(0.0, uTexel.y)), luma(uv + uTexel));
      }
      """;

    private static final String SHRINK_SOURCE = """
      #version 120
      uniform sampler2D uTex;
      uniform vec2 uTexel;
      uniform vec2 uFine;
      float block(vec2 uv) { return dot(texture2D(uTex, uv - 0.5 * uFine), vec4(0.25)); }
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        gl_FragColor =
            vec4(block(uv), block(uv + vec2(uTexel.x, 0.0)), block(uv + vec2(0.0, uTexel.y)), block(uv + uTexel));
      }
      """;

    /** Inverse eye distance of the nearest of four samples: thin things keep their own motion. */
    private static final String DEPTH_SOURCE = """
      #version 120
      uniform sampler2D uDepth;
      uniform vec2 uNearFar;
      uniform vec2 uTap;
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        float d = min(min(texture2D(uDepth, uv - uTap).r, texture2D(uDepth, uv + uTap).r),
                      min(texture2D(uDepth, uv + vec2(uTap.x, -uTap.y)).r, texture2D(uDepth, uv + vec2(-uTap.x, uTap.y)).r));
        gl_FragColor = vec4(mix(1.0 / uNearFar.x, 1.0 / uNearFar.y, d));
      }
      """;

    /**
     * Where the camera's motion alone moves the pixel at {@code uv}, in {@code uTexel} units, and (z)
     * its inverse distance in the other frame. {@code inverseDepth} is up to the shader.
     */
    private static final String CAMERA_SOURCE = """
      uniform mat4 uCamera;   // this frame's eye space -> the other frame's
      uniform vec4 uFrustum;  // left right bottom top at distance 1
      uniform float uHasCamera;
      uniform vec2 uTexel;
      vec3 cameraMotion(vec2 uv) {
        vec3 ray = vec3(mix(uFrustum.xz, uFrustum.yw, uv), -1.0);
        float inverse = inverseDepth(uv);
        vec3 p = mat3(uCamera[0].xyz, uCamera[1].xyz, uCamera[2].xyz) * ray + uCamera[3].xyz * inverse;
        if (p.z > -1e-3) return vec3(0.0);
        return vec3(((p.xy / -p.z - uFrustum.xz) / (uFrustum.yw - uFrustum.xz) - uv) / uTexel, inverse / -p.z);
      }
      """;

    /** The still world through a pixel at {@code uPhase}: its vector, and which frames show it. */
    private static final String WORLD_SOURCE = """
      uniform sampler2D uInvPrev; // the previous frame's inverse depth
      vec4 world(vec2 uv) {
        vec3 v = cameraMotion(uv);
        vec3 w = cameraMotion(uv - (1.0 - uPhase) * v.xy * uTexel);
        vec2 off = abs(w.xy - v.xy) * uTexel * uGrid;
        // The search settles on the surface that is at this pixel; at a surface only the previous frame shows, it cannot.
        float current = max(off.x, off.y) < 1.0 ? 1.0 : 0.0;
        vec2 p = uv + uPhase * w.xy * uTexel;
        float previous = texture2D(uInvPrev, p).r < w.z * 1.05 && p.x > 0.0 && p.y > 0.0 && p.x < 1.0 && p.y < 1.0 ? 1.0 : 0.0;
        return vec4(w.xy, current, previous);
      }
      """;

    private static final String MATCH_COMMON = """
      #version 120
      uniform sampler2D uA; // the frame the field belongs to
      uniform sampler2D uB; // the frame matched against
      uniform sampler2D uInvDepth;
      float inverseDepth(vec2 uv) { return texture2D(uInvDepth, uv).r; }
      """ + CAMERA_SOURCE + """
      vec4 a0, a1, a2, a3;
      vec2 best;
      float bestCost;
      void window(vec2 uv) {
        a0 = texture2D(uA, uv + vec2(-2.0, -2.0) * uTexel);
        a1 = texture2D(uA, uv + vec2(1.0, -2.0) * uTexel);
        a2 = texture2D(uA, uv + vec2(-2.0, 1.0) * uTexel);
        a3 = texture2D(uA, uv + vec2(1.0, 1.0) * uTexel);
      }
      float cost(vec2 uv, vec2 v) {
        vec2 at = uv + v * uTexel;
        vec4 d = abs(a0 - texture2D(uB, at + vec2(-2.0, -2.0) * uTexel))
               + abs(a1 - texture2D(uB, at + vec2(1.0, -2.0) * uTexel))
               + abs(a2 - texture2D(uB, at + vec2(-2.0, 1.0) * uTexel))
               + abs(a3 - texture2D(uB, at + vec2(1.0, 1.0) * uTexel));
        vec2 outside = max(-at, at - 1.0);
        return dot(d, vec4(0.0625)) + (max(outside.x, outside.y) > 0.0 ? 0.03 : 0.0);
      }
      void consider(vec2 uv, vec2 v, float bias) {
        float c = cost(uv, v) + bias;
        if (c < bestCost) { bestCost = c; best = v; }
      }
      void known(vec2 uv) {
        consider(uv, vec2(0.0), 0.0);
        if (uHasCamera > 0.5) consider(uv, cameraMotion(uv).xy, -0.002);
      }
      """;

    /** Everything within reach at the coarsest level (a blurred picture gives a descent local minima). */
    private static final String WIDE_MAIN = """
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        window(uv);
        best = vec2(0.0);
        bestCost = 1e3;
        known(uv);
        for (int j = -4; j <= 4; j++) {
          for (int i = -4; i <= 4; i++) {
            vec2 v = vec2(float(i), float(j));
            consider(uv, v, 0.002 + 0.001 * length(v));
          }
        }
        gl_FragColor = vec4(best, bestCost, 1.0);
      }
      """;

    private static final String MATCH_MAIN = """
      uniform sampler2D uPred;
      uniform vec2 uParent; // the coarser level's size
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        window(uv);
        best = vec2(0.0);
        bestCost = 1e3;
        known(uv);
        // Whole parent vectors, not a mix: between two motions the average is neither.
        vec2 corner = (floor(uv * uParent - 0.5) + 0.5) / uParent;
        vec2 next = 1.0 / uParent;
        consider(uv, texture2D(uPred, corner).rg * 2.0, 0.0);
        consider(uv, texture2D(uPred, corner + vec2(next.x, 0.0)).rg * 2.0, 0.0);
        consider(uv, texture2D(uPred, corner + vec2(0.0, next.y)).rg * 2.0, 0.0);
        consider(uv, texture2D(uPred, corner + next).rg * 2.0, 0.0);
        if (bestCost > 0.004) {
          vec2 centre = best;
          for (int j = -1; j <= 1; j++) {
            for (int i = -1; i <= 1; i++) {
              if (i != 0 || j != 0) consider(uv, centre + vec2(float(i), float(j)), 0.002);
            }
          }
        }
        gl_FragColor = vec4(best, bestCost, 1.0);
      }
      """;

    /** Neighbours' vectors, then a sub-pixel fit; the camera's exact vector wins when it is as good. */
    private static final String REFINE_MAIN = """
      uniform sampler2D uPred;
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        window(uv);
        best = texture2D(uPred, uv).rg;
        bestCost = cost(uv, best);
        if (bestCost > 0.004) {
          consider(uv, texture2D(uPred, uv + vec2(2.0, 0.0) * uTexel).rg, 0.0005);
          consider(uv, texture2D(uPred, uv + vec2(-2.0, 0.0) * uTexel).rg, 0.0005);
          consider(uv, texture2D(uPred, uv + vec2(0.0, 2.0) * uTexel).rg, 0.0005);
          consider(uv, texture2D(uPred, uv + vec2(0.0, -2.0) * uTexel).rg, 0.0005);
        }
        float l = cost(uv, best - vec2(0.5, 0.0)), r = cost(uv, best + vec2(0.5, 0.0));
        float b = cost(uv, best - vec2(0.0, 0.5)), t = cost(uv, best + vec2(0.0, 0.5));
        // Absolute differences fall off in a V: the vertex is where the two slopes meet.
        vec2 fit = 0.25 * vec2(l - r, b - t) / max(vec2(max(l, r), max(b, t)) - min(bestCost, min(min(l, r), min(b, t))), 1e-4);
        consider(uv, best + clamp(fit, -0.5, 0.5), 0.0);
        // Light and smoke match nowhere exactly: unless a vector is clearly better, the ground's is steadier.
        float still = cost(uv, vec2(0.0)), unmoved = still;
        if (still <= bestCost + 0.003 || bestCost > max(0.6 * still, 0.02)) { best = vec2(0.0); bestCost = still; }
        if (uHasCamera > 0.5) {
          vec2 camera = cameraMotion(uv).xy;
          float c = cost(uv, camera);
          unmoved = min(unmoved, c);
          // Hidden in the other frame: nothing there to match, so assume it belongs to the world.
          if (c <= bestCost + 0.003 || bestCost > max(0.6 * c, 0.02)) { best = camera; bestCost = c; }
        }
        gl_FragColor = vec4(best, bestCost, unmoved);
      }
      """;

    /**
     * 1 for a cut, from a grid of samples: the frames differ and following motion hardly helps.
     */
    private static final String CUT_SOURCE = """
      #version 120
      uniform sampler2D uFlow;
      void main() {
        vec2 sum = vec2(0.0);
        for (int j = 0; j < 12; j++) {
          for (int i = 0; i < 12; i++) sum += texture2D(uFlow, (vec2(float(i), float(j)) + 0.5) / 12.0).ba;
        }
        sum /= 144.0;
        gl_FragColor = vec4(sum.y > 0.05 && sum.x > 0.25 * sum.y ? 1.0 : 0.0, sum * 4.0, 1.0);
      }
      """;

    /**
     * Candidate vectors through this pixel at this phase, scored by how well both frames agree along
     * them. RG: vector (current to previous), B and A: seen in the current and the previous frame.
     */
    private static final String PROJECT_SOURCE = """
      #version 120
      uniform sampler2D uA; // current
      uniform sampler2D uB; // previous
      uniform sampler2D uInvDepth;
      uniform sampler2D uBack;
      uniform vec2 uGrid;
      uniform float uPhase;
      float inverseDepth(vec2 uv) { return texture2D(uInvDepth, uv).r; }
      """ + CAMERA_SOURCE + WORLD_SOURCE + """
      vec2 uv;
      vec4 best;
      float bestScore;
      float inside(vec2 p) { return p.x >= 0.0 && p.y >= 0.0 && p.x <= 1.0 && p.y <= 1.0 ? 1.0 : 0.0; }
      float agrees(vec2 a, vec2 b) {
        vec2 d = a - b;
        return 1.0 - smoothstep(0.25, 1.0 + 0.02 * dot(b, b), dot(d, d));
      }
      float disagreement(vec2 c, vec2 p) {
        vec4 d = abs(texture2D(uA, c + vec2(-1.0, -1.0) * uTexel) - texture2D(uB, p + vec2(-1.0, -1.0) * uTexel))
               + abs(texture2D(uA, c + vec2(0.0, -1.0) * uTexel) - texture2D(uB, p + vec2(0.0, -1.0) * uTexel))
               + abs(texture2D(uA, c + vec2(-1.0, 0.0) * uTexel) - texture2D(uB, p + vec2(-1.0, 0.0) * uTexel))
               + abs(texture2D(uA, c) - texture2D(uB, p));
        return dot(d, vec4(0.0625));
      }
      void consider(vec2 v, float bias) {
        vec2 c = uv - (1.0 - uPhase) * v * uTexel;
        vec2 p = uv + uPhase * v * uTexel;
        float score = disagreement(c, p) + bias + 0.1 * (1.0 - inside(c) * inside(p));
        if (score < bestScore) { bestScore = score; best = vec4(v, inside(c), inside(p)); }
      }
      vec2 back(vec2 at) {
        vec2 v = texture2D(uBack, at).rg;
        return texture2D(uBack, at - (1.0 - uPhase) * v * uTexel).rg;
      }
      void main() {
        uv = gl_TexCoord[0].st;
        best = uHasCamera > 0.5 ? world(uv) : vec4(0.0, 0.0, 1.0, 1.0);
        vec2 c = uv - (1.0 - uPhase) * best.rg * uTexel, p = uv + uPhase * best.rg * uTexel;
        float still = disagreement(c, p);
        if (best.b * best.a < 0.5) { // hidden in one frame: believed when the current one's field says so
          float agreed = best.b > 0.5 ? agrees(texture2D(uBack, c).rg, best.rg) : 0.5;
          still = mix(max(still, 0.1), 0.04, agreed);
        }
        // Most of a frame is the still world; anything else has to be clearly better.
        bestScore = 0.6 * still;
        if (still > 0.006) {
          consider(back(uv), 0.0);
          consider(back(uv + vec2(3.0, 0.0) * uTexel), 0.002);
          consider(back(uv - vec2(3.0, 0.0) * uTexel), 0.002);
          consider(back(uv + vec2(0.0, 3.0) * uTexel), 0.002);
          consider(back(uv - vec2(0.0, 3.0) * uTexel), 0.002);
        }
        gl_FragColor = best;
      }
      """;

    private static final String WARP_SOURCE = """
      #version 120
      uniform sampler2D uCur;
      uniform sampler2D uPrev;
      uniform sampler2D uMotion;
      uniform sampler2D uCut;
      uniform sampler2D uDepth;
      uniform vec2 uNearFar;
      uniform vec2 uGrid;  // the picture's size
      uniform float uPhase; // weight of the current frame
      float inverseDepth(vec2 uv) { return mix(1.0 / uNearFar.x, 1.0 / uNearFar.y, texture2D(uDepth, uv).r); }
      """ + CAMERA_SOURCE + WORLD_SOURCE + """
      vec2 uv;
      vec3 color;
      float bestScore;
      vec3 along(vec4 m, out float score) {
        vec2 v = m.rg * uTexel;
        vec3 c = texture2D(uCur, uv - (1.0 - uPhase) * v).rgb;
        vec3 p = texture2D(uPrev, uv + uPhase * v).rgb;
        vec3 d = abs(c - p);
        score = max(d.r, max(d.g, d.b));
        float wc = uPhase * (m.b + 0.001), wp = (1.0 - uPhase) * (m.a + 0.001);
        return mix(p, c, wc / (wc + wp));
      }
      void consider(vec4 m, float weight) {
        float score;
        vec3 c = along(m, score);
        score += 0.03 * (1.0 - weight);
        if (score < bestScore) { bestScore = score; color = c; }
      }
      void main() {
        uv = gl_TexCoord[0].st;
        if (texture2D(uCut, vec2(0.5)).r > 0.5) { // a cut: nothing to interpolate
          gl_FragColor = vec4(texture2D(uCur, uv).rgb, 1.0);
          return;
        }
        vec4 still = uHasCamera > 0.5 ? world(uv) : vec4(0.0, 0.0, 1.0, 1.0);
        color = along(still, bestScore);
        if (bestScore > 0.015) {
          vec2 at = uv / uTexel - 0.5;
          vec2 f = fract(at);
          vec2 corner = (floor(at) + 0.5) * uTexel;
          vec4 m00 = texture2D(uMotion, corner), m10 = texture2D(uMotion, corner + vec2(uTexel.x, 0.0));
          vec4 m01 = texture2D(uMotion, corner + vec2(0.0, uTexel.y)), m11 = texture2D(uMotion, corner + uTexel);
          if (still.b * still.a < 0.5) { // hidden in one frame: believed where the field around says the same
            vec4 far = step(vec4(0.7), vec4(distance(m00.rg, still.rg), distance(m10.rg, still.rg),
                                            distance(m01.rg, still.rg), distance(m11.rg, still.rg)));
            float moving = mix(mix(far.x, far.y, f.x), mix(far.z, far.w, f.x), f.y);
            bestScore = mix(0.12, max(bestScore, 0.25), moving);
          }
          bestScore *= 0.85;
          vec4 spread = max(max(m00, m10), max(m01, m11)) - min(min(m00, m10), min(m01, m11));
          if (max(max(spread.r, spread.g), 2.0 * max(spread.b, spread.a)) < 0.5) {
            consider(mix(mix(m00, m10, f.x), mix(m01, m11, f.x), f.y), 1.0);
          } else { // a motion edge: whichever vector the two frames agree on at this very pixel
            consider(m00, (1.0 - f.x) * (1.0 - f.y));
            consider(m10, f.x * (1.0 - f.y));
            consider(m01, (1.0 - f.x) * f.y);
            consider(m11, f.x * f.y);
          }
        }
        gl_FragColor = vec4(color, 1.0);
      }
      """;
}
