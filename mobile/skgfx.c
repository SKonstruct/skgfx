// SKapsule's graphics present pass. See skgfx.h. The single source for SKapsule (Android) and SKapsule-iOS.
//
// The game believes it draws into the window (framebuffer 0). gl4es maps that to a framebuffer we
// choose (gl4es_skgfx_set_main_framebuffer), so the game lands in our scene target; at swap time one
// fullscreen draw puts it on the window, sharpened by CAS when asked. With Sharp HUD, the game's HUD
// pass (found by the same rule on desktop: the first full-window glOrtho after the 3D world) is
// redirected into a second target at the window's real resolution and composited over the scene.
//
// Shader effects (skgfx_set_fx): ambient occlusion, bloom and colour grading on the 3D scene, before the HUD layer is laid
// over it. The scene target then keeps its depth as a texture; the world's projection is read from gl4es' own matrix
// (glGetFloatv(GL_PROJECTION_MATRIX)) while the world is drawn, so nothing of the game is named. The chain is the desktop
// agent's (SkGfxFx.java) in GLSL ES 1.00, with the values of skgfx-settings.json, but lighter for a phone: 6 occlusion
// samples, and the bloom at a quarter of the scene's size. Fails open: no depth texture, no highp, a shader that does not
// compile, or an error leaves the picture as the game drew it.
//
// GL discipline: gl4es caches GL state, so anything it tracks is changed through its own entry points,
// and everything we change behind its back (our programs, bindings, vertex attribute 0) is restored to
// exactly what it was. Nothing here draws text: the FPS counter is a native view fed by skgfx_frames().

#include "skgfx.h"

#include <dlfcn.h>
#include <math.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#if defined(__ANDROID__)
#include <sys/system_properties.h>
#endif

#if defined(__APPLE__)
#include <OpenGLES/ES2/gl.h>
#include <OpenGLES/ES2/glext.h>
#else
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#endif

#if defined(__ANDROID__)
#include <android/log.h>
#define SKLOG(...) __android_log_print(ANDROID_LOG_INFO, "skgfx", __VA_ARGS__)
#else
#define SKLOG(...) do { fprintf(stderr, "[skgfx] "); fprintf(stderr, __VA_ARGS__); fputc('\n', stderr); } while (0)
#endif

// Must match gl4es_skgfx_hooks_t in gl4es' framebuffers.h.
typedef struct {
    void (*ortho)(double left, double right, double bottom, double top, int on_default_fb);
    void (*draw)(int depth_test);
    void (*viewport)(int on_default_fb, GLint *x, GLint *y, GLsizei *width, GLsizei *height);
    void (*scissor)(int on_default_fb, GLint *x, GLint *y, GLsizei *width, GLsizei *height);
    int (*blendfunc)(GLenum sfactor, GLenum dfactor);
} gl4es_hooks_t;

// An orthographic pass counts as the HUD only after this many depth-tested draws (menus have a 2D
// background first).
#define MIN_WORLD_DRAWS 20
#define MAX_ATTRIBS 16

// --- configuration (any thread) ---------------------------------------------------------------
static _Atomic int cfg_enabled;
static _Atomic int cfg_scale_pm = 1000;  // per mille
static _Atomic int cfg_sharp_pm;         // per mille
static _Atomic int cfg_hud;
static _Atomic int cfg_fx;             // shader effects wanted
static _Atomic int cfg_failed;           // set once the pass could not be set up: everything stays off
static atomic_uint_fast64_t frame_count;

static int scaled_dim(int n, int pm) {
    int v = (int)(((long long)n * pm + 500) / 1000);
    return v < 1 ? 1 : v;
}

// The offscreen path is wanted for scale, sharpening, Sharp HUD or the shader effects.
static int cfg_wanted(void) { return atomic_load(&cfg_enabled) || atomic_load(&cfg_fx); }

// The HUD gets its own full-resolution layer only when Sharp HUD is on and the scene is smaller than the window. The
// shader effects never change this (nor the size the game is told): see skgfx_believed_size in skgfx.h.
static int hud_effective(int nw, int nh) {
    int pm = atomic_load(&cfg_scale_pm);
    return atomic_load(&cfg_hud) && (scaled_dim(nw, pm) != nw || scaled_dim(nh, pm) != nh);
}

void skgfx_set_config(int enabled, float scale, float sharpen, int hud) {
    // A NaN passes every comparison below and would reach an int cast (undefined behaviour): use the defaults.
    if (scale != scale) scale = 1.0f;
    if (sharpen != sharpen) sharpen = 0.0f;
    if (scale < 0.25f) scale = 0.25f;
    if (scale > 1.0f) scale = 1.0f;
    if (sharpen < 0.0f) sharpen = 0.0f;
    if (sharpen > 1.0f) sharpen = 1.0f;
    atomic_store(&cfg_scale_pm, (int)(scale * 1000.0f + 0.5f));
    atomic_store(&cfg_sharp_pm, (int)(sharpen * 1000.0f + 0.5f));
    atomic_store(&cfg_hud, hud != 0);
    atomic_store(&cfg_enabled, enabled != 0);
}

void skgfx_set_fx(int on) { atomic_store(&cfg_fx, on != 0); }

void skgfx_believed_size(int nw, int nh, int *bw, int *bh) {
    if (!bw || !bh) return;
    // A surface that is gone or not laid out yet reports 0 x 0: there is nothing to scale, so the platform's own
    // numbers are returned unchanged (scaled_dim would turn 0 into 1 and the scale factor into infinity).
    if (nw <= 0 || nh <= 0 || !cfg_wanted() || atomic_load(&cfg_failed)) {
        *bw = nw;
        *bh = nh;
        return;
    }
    if (hud_effective(nw, nh)) {
        *bw = nw;  // Sharp HUD: the game lays out at the window's real size
        *bh = nh;
    } else {
        int pm = atomic_load(&cfg_scale_pm);
        *bw = scaled_dim(nw, pm);
        *bh = scaled_dim(nh, pm);
    }
}

uint64_t skgfx_frames(void) { return atomic_load(&frame_count); }

int skgfx_wanted(void) { return cfg_wanted() && !atomic_load(&cfg_failed); }

// --- render-thread state ----------------------------------------------------------------------
// kind: TARGET_DEPTH_RB (colour and a depth/stencil renderbuffer, what the game draws into), TARGET_COLOR (colour only,
// for the effect passes) or TARGET_DEPTH_TEX (colour and the depth/stencil as a texture, which the effects sample).
enum { TARGET_DEPTH_RB, TARGET_COLOR, TARGET_DEPTH_TEX };
typedef struct {
    GLuint fbo, tex, depth, dtex;
    int w, h, kind;
} target_t;

static struct {
    int ready;
    int engaged;
    int hud_broken;
    int bypass;       // our own viewport calls must not be rescaled by the hooks
    int ui_active;
    int packed_ds;    // packed depth+stencil renderbuffers available
    int nw, nh;       // native window size at the last reconfigure
    int hud_eff;
    float fx, fy;     // scene size / window size, for scaling the game's viewport and scissor
    target_t scene, ui;
    // Shader effects: supported by this GL, the projection of the world pass, and the passes' targets and programs.
    int fx_supported, fx_built, fx_samples, fx_active, fx_es3;
    int fx_done;       // the chain already ran on this frame's scene (at the HUD start, when there is no HUD layer)
    int have_frustum;
    float frustum[6];
    target_t fx_out, fx_raw, ao_a, ao_b, bright, bloom_a, bloom_b;
    int fx_wrote_back;  // the graded picture replaced the scene's colour this frame: fx_raw holds what to put back
    GLuint prog_ao, prog_blur, prog_bright, prog_final;
    void (*glGetFloatv_gl4es)(GLenum, GLfloat *);
    GLuint prog_cas, prog_copy, vbo;
    GLint cas_tex, cas_texel, cas_sharp, copy_tex;
    int world_draws;
    // What the game believes it set, so the scene's state can be put back after the HUD layer. A zero-sized scissor is
    // a real setting (it clips everything), so whether one was recorded is a flag, not a size above zero.
    GLint bvx, bvy, bvw, bvh, bsx, bsy, bsw, bsh;
    int have_vp, have_sc;
    GLenum bblend_s, bblend_d;
    int errors_logged;
    gl4es_hooks_t *hooks;
    void (*set_main_fb)(GLuint);
    void (*glViewport)(GLint, GLint, GLsizei, GLsizei);
    void (*glScissor)(GLint, GLint, GLsizei, GLsizei);
    void (*glBlendFunc)(GLenum, GLenum);
    void (*glBlendFuncSeparate)(GLenum, GLenum, GLenum, GLenum);
} g = { .bblend_s = GL_SRC_ALPHA, .bblend_d = GL_ONE_MINUS_SRC_ALPHA };

// Defined with the effect passes below; the disengage and reconfigure code above them needs them.
static void fx_free_targets(void);
static void fx_unsupported(const char *why);
static void fx_in_scene(void);
static void fx_note_no_frustum(void);
static void fx_note_idle(void);

static int drain_errors(const char *where) {
    int n = 0;
    GLenum first = GL_NO_ERROR, e;
    while ((e = glGetError()) != GL_NO_ERROR && n < 16) {
        if (!n) first = e;
        n++;
    }
    if (n && !g.errors_logged) {
        g.errors_logged = 1;
        SKLOG("GL error 0x%x (%d in all) after %s (logged once)", (unsigned)first, n, where);
    }
    return n;
}

// Errors the game (or gl4es) left in the queue are not ours: clear them before our own GL work, so only our own
// calls can make a following drain_errors() fail the pass.
static void clear_pending_errors(void) {
    int n = 0;
    while (glGetError() != GL_NO_ERROR && n < 16) n++;
}

// --- shaders ----------------------------------------------------------------------------------
static const char *VERT_SRC =
    "attribute vec2 aPos;\n"
    "varying vec2 vUv;\n"
    "void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }\n";

// Contrast-adaptive sharpening, after AMD FidelityFX CAS (MIT, see THIRD-PARTY-NOTICES.md): the neighbours' range
// sets how hard each pixel is pushed, so flat areas are left alone and already-contrasty edges do not ring.
static const char *CAS_SRC =
    "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
    "precision highp float;\n"
    "#else\n"
    "precision mediump float;\n"
    "#endif\n"
    "uniform sampler2D uTex;\n"
    "uniform vec2 uTexel;\n"
    "uniform float uSharp;\n"
    "varying vec2 vUv;\n"
    "void main() {\n"
    "  vec3 e = texture2D(uTex, vUv).rgb;\n"
    "  if (uSharp <= 0.0) { gl_FragColor = vec4(e, 1.0); return; }\n"
    "  vec3 b = texture2D(uTex, vUv + vec2(0.0, -uTexel.y)).rgb;\n"
    "  vec3 d = texture2D(uTex, vUv + vec2(-uTexel.x, 0.0)).rgb;\n"
    "  vec3 f = texture2D(uTex, vUv + vec2(uTexel.x, 0.0)).rgb;\n"
    "  vec3 h = texture2D(uTex, vUv + vec2(0.0, uTexel.y)).rgb;\n"
    "  vec3 mn = min(min(min(d, e), min(f, b)), h);\n"
    "  vec3 mx = max(max(max(d, e), max(f, b)), h);\n"
    "  vec3 amp = clamp(min(mn, 1.0 - mx) / (mx + 1e-4), 0.0, 1.0);\n"
    "  amp = sqrt(amp);\n"
    "  float peak = -1.0 / mix(8.0, 5.0, uSharp);\n"
    "  vec3 w = amp * peak;\n"
    "  gl_FragColor = vec4(clamp(((b + d + f + h) * w + e) / (4.0 * w + 1.0), 0.0, 1.0), 1.0);\n"
    "}\n";

// The HUD layer is sampled with the same vUv as the scene: mediump (fp16) would quantise it to 1/1024 steps across
// the right half of a wide screen, so it asks for highp like CAS_SRC does.
static const char *COPY_SRC =
    "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
    "precision highp float;\n"
    "#else\n"
    "precision mediump float;\n"
    "#endif\n"
    "uniform sampler2D uTex;\n"
    "varying vec2 vUv;\n"
    "void main() { gl_FragColor = texture2D(uTex, vUv); }\n";

static GLuint compile(GLenum type, const char *src) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, NULL);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512] = {0};
        glGetShaderInfoLog(s, sizeof log - 1, NULL, log);
        SKLOG("shader compile failed: %s", log);
        glDeleteShader(s);
        return 0;
    }
    return s;
}

static GLuint link_program(const char *frag) {
    GLuint v = compile(GL_VERTEX_SHADER, VERT_SRC), f = compile(GL_FRAGMENT_SHADER, frag);
    if (!v || !f) {
        if (v) glDeleteShader(v);
        if (f) glDeleteShader(f);
        return 0;
    }
    GLuint p = glCreateProgram();
    glAttachShader(p, v);
    glAttachShader(p, f);
    glBindAttribLocation(p, 0, "aPos");
    glLinkProgram(p);
    glDeleteShader(v);
    glDeleteShader(f);
    GLint ok = 0;
    glGetProgramiv(p, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[512] = {0};
        glGetProgramInfoLog(p, sizeof log - 1, NULL, log);
        SKLOG("program link failed: %s", log);
        glDeleteProgram(p);
        return 0;
    }
    return p;
}

// --- shader effects ---------------------------------------------------------------------------
// The values of the desktop agent's skgfx-settings.json (keep in step: SkGfxMobileDefaultsTest checks them).
#define FX_AO 0.8f
#define FX_AO_RADIUS 0.4f
#define FX_BLOOM 0.5f
#define FX_BLOOM_THRESHOLD 0.8f
#define FX_SATURATION 1.05f
#define FX_CONTRAST 1.03f
#define FX_VIGNETTE 0.1f

#define FX_PRECISION \
    "precision highp float;\n"
// The shaders that never read depth (bright pass, final grade) need no more than mediump: cheaper on mobile GPUs.
#define FX_PRECISION_MED \
    "precision mediump float;\n"

// Window depth to a view-space position, from the glFrustum parameters of the world's projection.
#define FX_VIEW \
    "uniform vec4 uFrustum;\n" \
    "uniform vec2 uNearFar;\n" \
    "float linearZ(float d) {\n" \
    "  float ndc = d * 2.0 - 1.0;\n" \
    "  return 2.0 * uNearFar.x * uNearFar.y / (uNearFar.y + uNearFar.x - ndc * (uNearFar.y - uNearFar.x));\n" \
    "}\n" \
    "vec3 viewPos(vec2 uv, float d) {\n" \
    "  float z = linearZ(d);\n" \
    "  vec2 ndc = uv * 2.0 - 1.0;\n" \
    "  float x = (ndc.x * (uFrustum.y - uFrustum.x) * 0.5 + (uFrustum.y + uFrustum.x) * 0.5) * z / uNearFar.x;\n" \
    "  float y = (ndc.y * (uFrustum.w - uFrustum.z) * 0.5 + (uFrustum.w + uFrustum.z) * 0.5) * z / uNearFar.x;\n" \
    "  return vec3(x, y, -z);\n" \
    "}\n"

// Ambient occlusion from the depth buffer, at half the scene's size. SAMPLES is defined in front of it.
static const char *FX_AO_SRC =
    FX_PRECISION
    "uniform highp sampler2D uDepth;\n"
    "uniform vec2 uTexel;\n"
    "uniform float uRadius;\n"
    "uniform float uStrength;\n"
    "varying vec2 vUv;\n"
    FX_VIEW
    "vec3 at(vec2 uv) { return viewPos(uv, texture2D(uDepth, uv).r); }\n"
    "float ign(vec2 p) { return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715)))); }\n"
    "void main() {\n"
    "  vec2 uv = vUv;\n"
    "  float d = texture2D(uDepth, uv).r;\n"
    "  if (d >= 0.9999) { gl_FragColor = vec4(1.0); return; }\n"
    "  vec3 p = viewPos(uv, d);\n"
    "  vec2 tx = uTexel * 2.0;\n"
    "  vec3 r = at(uv + vec2(tx.x, 0.0)); vec3 l = at(uv - vec2(tx.x, 0.0));\n"
    "  vec3 u = at(uv + vec2(0.0, tx.y)); vec3 b = at(uv - vec2(0.0, tx.y));\n"
    "  vec3 dx = abs(r.z - p.z) < abs(p.z - l.z) ? r - p : p - l;\n"
    "  vec3 dy = abs(u.z - p.z) < abs(p.z - b.z) ? u - p : p - b;\n"
    "  vec3 n = normalize(cross(dx, dy));\n"
    "  if (n.z < 0.0) n = -n;\n"
    "  float uvRadius = uRadius * uNearFar.x / (-p.z) / (uFrustum.y - uFrustum.x);\n"
    "  uvRadius = clamp(uvRadius, 4.0 * uTexel.x, 0.12);\n"
    "  float spin = ign(gl_FragCoord.xy) * 6.2831853;\n"
    "  float occ = 0.0;\n"
    "  for (int i = 0; i < SAMPLES; i++) {\n"
    "    float t = (float(i) + 0.5) / float(SAMPLES);\n"
    "    float a = spin + t * 6.2831853 * 3.0;\n"
    "    vec2 suv = uv + vec2(cos(a), sin(a)) * sqrt(t) * uvRadius * vec2(1.0, (uFrustum.y - uFrustum.x) / (uFrustum.w - uFrustum.z));\n"
    "    if (suv.x < 0.0 || suv.y < 0.0 || suv.x > 1.0 || suv.y > 1.0) continue;\n"
    "    float sd = texture2D(uDepth, suv).r;\n"
    "    if (sd >= 0.9999) continue;\n"
    "    vec3 v = viewPos(suv, sd) - p;\n"
    "    float dist = length(v);\n"
    "    if (dist < 0.0001) continue;\n"
    "    float facing = dot(n, v / dist);\n"
    "    float range = 1.0 - smoothstep(uRadius, uRadius * 3.0, dist);\n"
    "    occ += max(0.0, facing - 0.05) * (uRadius / (uRadius + dist)) * range;\n"
    "  }\n"
    "  float ao = clamp(1.0 - uStrength * clamp(occ / float(SAMPLES) * 2.0, 0.0, 1.0), 0.0, 1.0);\n"
    "  gl_FragColor = vec4(ao, ao, ao, 1.0);\n"
    "}\n";

// Five-tap blur along one axis (a nine-tap Gaussian through linear filtering); with depth, taps across a depth edge are dropped so occlusion does not bleed.
static const char *FX_BLUR_SRC =
    FX_PRECISION
    "uniform sampler2D uTex;\n"
    "uniform highp sampler2D uDepth;\n"
    "uniform vec2 uStep;\n"
    "uniform float uUseDepth;\n"
    "varying vec2 vUv;\n"
    FX_VIEW
    "void main() {\n"
    "  vec2 uv = vUv;\n"
    "  float cd = uUseDepth > 0.5 ? linearZ(texture2D(uDepth, uv).r) : 0.0;\n"
    "  vec4 sum = texture2D(uTex, uv) * 0.2270;\n"
    "  float wsum = 0.2270;\n"
    "  for (int i = 1; i <= 2; i++) {\n"
    "    float w = i == 1 ? 0.3162 : 0.0703;\n"
    "    for (int s = -1; s <= 1; s += 2) {\n"
    "      vec2 o = uv + uStep * (i == 1 ? 1.3846 : 3.2308) * float(s);\n"
    "      float k = w;\n"
    "      if (uUseDepth > 0.5) k *= 1.0 - smoothstep(0.1, 0.6, abs(linearZ(texture2D(uDepth, o).r) - cd) / max(cd * 0.05, 0.05));\n"
    "      sum += texture2D(uTex, o) * k;\n"
    "      wsum += k;\n"
    "    }\n"
    "  }\n"
    "  gl_FragColor = sum / wsum;\n"
    "}\n";

// What glows: the scene's luminance (not its brightest channel, which made every sunlit sandy floor glow) above the
// threshold, with a soft knee. Four bilinear taps average the 4x4 block this quarter-size texel stands for, so the bloom
// does not shimmer as the camera moves. uOff is one source pixel.
static const char *FX_BRIGHT_SRC =
    FX_PRECISION
    "uniform sampler2D uTex;\n"
    "uniform vec2 uOff;\n"
    "uniform float uThreshold;\n"
    "varying vec2 vUv;\n"
    "void main() {\n"
    "  vec3 c = texture2D(uTex, vUv + uOff * vec2(-1.0, -1.0)).rgb + texture2D(uTex, vUv + uOff * vec2(1.0, -1.0)).rgb\n"
    "         + texture2D(uTex, vUv + uOff * vec2(-1.0, 1.0)).rgb + texture2D(uTex, vUv + uOff * vec2(1.0, 1.0)).rgb;\n"
    "  c *= 0.25;\n"
    "  float l = dot(c, vec3(0.2126, 0.7152, 0.0722));\n"
    "  gl_FragColor = vec4(c * smoothstep(uThreshold, uThreshold + max(1.0 - uThreshold, 0.2), l), 1.0);\n"
    "}\n";

// Occlusion darkens, bloom fills the dark around bright things (and fades out where the scene is already bright, so sunlit
// areas do not wash out), then grading: contrast about mid grey, saturation along the line through grey, eased off in the
// highlights so warm sunlit surfaces do not turn neon, and a vignette. A pixel pushed past white is scaled back by its
// brightest channel, which keeps its hue.
static const char *FX_FINAL_SRC =
    FX_PRECISION
    "uniform sampler2D uScene;\n"
    "uniform sampler2D uAoTex;\n"
    "uniform sampler2D uBloomTex;\n"
    "uniform float uAo, uBloom, uSaturation, uContrast, uVignette;\n"
    "varying vec2 vUv;\n"
    "void main() {\n"
    "  vec2 uv = vUv;\n"
    "  vec3 c = texture2D(uScene, uv).rgb;\n"
    "  if (uAo > 0.5) c *= texture2D(uAoTex, uv).r;\n"
    "  c += texture2D(uBloomTex, uv).rgb * uBloom * (1.0 - clamp(dot(c, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0));\n"
    "  c = max((c - 0.5) * uContrast + 0.5, 0.0);\n"
    "  float g = dot(c, vec3(0.2126, 0.7152, 0.0722));\n"
    "  c = max(mix(vec3(g), c, mix(uSaturation, 1.0, smoothstep(0.6, 1.0, g))), 0.0);\n"
    "  float peak = max(c.r, max(c.g, c.b));\n"
    "  if (peak > 1.0) c /= peak;\n"
    "  c *= 1.0 - uVignette * smoothstep(0.35, 1.0, length(uv - 0.5) * 1.4142);\n"
    "  gl_FragColor = vec4(c, 1.0);\n"
    "}\n";

static struct {
    GLint ao_depth, ao_frustum, ao_nearfar, ao_texel, ao_radius, ao_strength;
    GLint blur_tex, blur_depth, blur_step, blur_usedepth, blur_nearfar;
    GLint bright_tex, bright_threshold, bright_off;
    GLint final_scene, final_ao, final_bloom, final_use_ao, final_bloom_k, final_sat, final_contrast, final_vignette;
} fxu;

// The perspective projection in a column-major matrix (what glFrustum builds) as l, r, b, t, near, far; 0 when the matrix is
// anything else (orthographic, identity, mirrored).
static int frustum_of(const GLfloat m[16], float out[6]) {
    double m0 = m[0], m5 = m[5], m8 = m[8], m9 = m[9], m10 = m[10], m11 = m[11], m14 = m[14], m15 = m[15];
    if (m11 != -1.0 || m15 != 0.0 || !(m0 > 0.0) || !(m5 > 0.0)) return 0;
    double n = m14 / (m10 - 1.0), f = m14 / (m10 + 1.0);
    if (!(n > 0.0) || !(f > n) || !isfinite(f)) return 0;
    out[0] = (float)(n * (m8 - 1.0) / m0);
    out[1] = (float)(n * (m8 + 1.0) / m0);
    out[2] = (float)(n * (m9 - 1.0) / m5);
    out[3] = (float)(n * (m9 + 1.0) / m5);
    out[4] = (float)n;
    out[5] = (float)f;
    return 1;
}

// --- targets ----------------------------------------------------------------------------------
// (Re)allocates a colour texture + depth/stencil renderbuffer behind one framebuffer. The framebuffer
// name never changes, so what gl4es holds stays valid across a resize.
static int target_resize(target_t *t, int w, int h, int kind) {
    GLint prev_fbo = 0, prev_tex = 0, prev_rb = 0;
    clear_pending_errors();
    glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prev_fbo);
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &prev_tex);
    glGetIntegerv(GL_RENDERBUFFER_BINDING, &prev_rb);
    if (!t->fbo) {
        glGenFramebuffers(1, &t->fbo);
        glGenTextures(1, &t->tex);
    }
    glBindTexture(GL_TEXTURE_2D, t->tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    glBindFramebuffer(GL_FRAMEBUFFER, t->fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t->tex, 0);
    if (kind == TARGET_DEPTH_RB) {
        if (!t->depth) glGenRenderbuffers(1, &t->depth);
        glBindRenderbuffer(GL_RENDERBUFFER, t->depth);
        glRenderbufferStorage(GL_RENDERBUFFER, g.packed_ds ? GL_DEPTH24_STENCIL8_OES : GL_DEPTH_COMPONENT16, w, h);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, t->depth);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_STENCIL_ATTACHMENT, GL_RENDERBUFFER, g.packed_ds ? t->depth : 0);
    } else if (kind == TARGET_DEPTH_TEX) {
        // Depth and stencil as one packed texture (needs ES 3 or OES_depth_texture with OES_packed_depth_stencil).
        if (!t->dtex) glGenTextures(1, &t->dtex);
        glBindTexture(GL_TEXTURE_2D, t->dtex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        // ES 3 wants the sized format for a depth-stencil texture; the ES 2 extension only knows the unsized one.
        glTexImage2D(GL_TEXTURE_2D, 0, g.fx_es3 ? GL_DEPTH24_STENCIL8_OES : GL_DEPTH_STENCIL_OES, w, h, 0,
                     GL_DEPTH_STENCIL_OES, GL_UNSIGNED_INT_24_8_OES, NULL);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, 0);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_STENCIL_ATTACHMENT, GL_RENDERBUFFER, 0);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, t->dtex, 0);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_STENCIL_ATTACHMENT, GL_TEXTURE_2D, t->dtex, 0);
    }
    GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prev_fbo);
    glBindRenderbuffer(GL_RENDERBUFFER, (GLuint)prev_rb);
    glBindTexture(GL_TEXTURE_2D, (GLuint)prev_tex);
    int errs = drain_errors("target resize");
    if (status != GL_FRAMEBUFFER_COMPLETE || errs) {
        SKLOG("target %dx%d incomplete (status 0x%x, kind %d)", w, h, status, kind);
        return 0;
    }
    t->w = w;
    t->h = h;
    t->kind = kind;
    return 1;
}

static void target_free(target_t *t) {
    if (t->fbo) glDeleteFramebuffers(1, &t->fbo);
    if (t->tex) glDeleteTextures(1, &t->tex);
    if (t->depth) glDeleteRenderbuffers(1, &t->depth);
    if (t->dtex) glDeleteTextures(1, &t->dtex);
    memset(t, 0, sizeof *t);
}

// --- the game's GL calls, as seen through gl4es -----------------------------------------------
static int round_pos(GLint v, float f) { return (int)(v * f + (v < 0 ? -0.5f : 0.5f)); }
// A viewport or scissor may be empty (an empty scissor clips everything): zero stays zero, a real size never
// rounds to nothing. (Targets are never empty: scaled_dim.)
static int round_size(GLsizei v, float f) {
    if (v <= 0) return (int)v;
    int r = (int)(v * f + 0.5f);
    return r < 1 ? 1 : r;
}

// Alpha blend factors for the HUD layer's coverage: it accumulates (over), except under additive blending
// (destination factor ONE: glow adds colour and covers nothing, or it would darken the scene behind it).
static GLenum coverage_src_alpha(GLenum dfactor) { return dfactor == GL_ONE ? GL_ZERO : GL_ONE; }
static GLenum coverage_dst_alpha(GLenum dfactor) { return dfactor == GL_ONE ? GL_ONE : GL_ONE_MINUS_SRC_ALPHA; }

static void h_draw(int depth_test) {
    if (!depth_test) return;
    g.world_draws++;
    // The world's projection, from gl4es' own matrix (cheap: a copy), every few depth-tested draws.
    if (g.fx_active && g.glGetFloatv_gl4es && (g.world_draws & 15) == 1) {
        GLfloat m[16];
        float f[6];
        g.glGetFloatv_gl4es(0x0BA7 /* GL_PROJECTION_MATRIX */, m);
        if (frustum_of(m, f)) {
            memcpy(g.frustum, f, sizeof f);
            g.have_frustum = 1;
        }
    }
}

static void h_viewport(int on_default, GLint *x, GLint *y, GLsizei *w, GLsizei *h) {
    if (g.bypass || !on_default) return;
    g.bvx = *x; g.bvy = *y; g.bvw = *w; g.bvh = *h;
    g.have_vp = 1;
    if (g.engaged && g.hud_eff && !g.ui_active) {
        *x = round_pos(*x, g.fx); *y = round_pos(*y, g.fy);
        *w = round_size(*w, g.fx); *h = round_size(*h, g.fy);
    }
}

static void h_scissor(int on_default, GLint *x, GLint *y, GLsizei *w, GLsizei *h) {
    if (g.bypass || !on_default) return;
    g.bsx = *x; g.bsy = *y; g.bsw = *w; g.bsh = *h;
    g.have_sc = 1;
    if (g.engaged && g.hud_eff && !g.ui_active) {
        *x = round_pos(*x, g.fx); *y = round_pos(*y, g.fy);
        *w = round_size(*w, g.fx); *h = round_size(*h, g.fy);
    }
}

static int h_blendfunc(GLenum s, GLenum d) {
    g.bblend_s = s;
    g.bblend_d = d;
    if (g.ui_active) {
        // The HUD layer starts transparent: colour blends as the game asked, alpha accumulates as coverage.
        g.glBlendFuncSeparate(s, d, coverage_src_alpha(d), coverage_dst_alpha(d));
        return 1;
    }
    return 0;
}

// The HUD starts here: the scene is complete, so the game draws on into a cleared, transparent layer
// at the window's real size.
static void begin_ui(void) {
    if (g.ui.w != g.nw || g.ui.h != g.nh) {
        if (!target_resize(&g.ui, g.nw, g.nh, TARGET_DEPTH_RB)) {
            SKLOG("Sharp HUD layer unavailable: HUD stays in the scene");
            g.hud_broken = 1;
            target_free(&g.ui);
            return;
        }
    }
    g.set_main_fb(g.ui.fbo);
    static int announced;
    if (!announced) {
        announced = 1;
        SKLOG("HUD layer starts after %d depth-tested draws", g.world_draws);
    }
    // Defaults for what a failed query leaves untouched, so nothing uninitialised is replayed below.
    GLboolean cmask[4] = { GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE }, dmask = GL_TRUE, scissor = glIsEnabled(GL_SCISSOR_TEST);
    GLint smask = 0xFF, smask_back = 0xFF, sclear = 0;
    GLfloat ccol[4] = { 0.0f, 0.0f, 0.0f, 0.0f }, dclear = 1.0f;
    glGetBooleanv(GL_COLOR_WRITEMASK, cmask);
    glGetBooleanv(GL_DEPTH_WRITEMASK, &dmask);
    glGetIntegerv(GL_STENCIL_WRITEMASK, &smask);
    glGetIntegerv(GL_STENCIL_BACK_WRITEMASK, &smask_back);
    glGetFloatv(GL_COLOR_CLEAR_VALUE, ccol);
    glGetFloatv(GL_DEPTH_CLEAR_VALUE, &dclear);
    glGetIntegerv(GL_STENCIL_CLEAR_VALUE, &sclear);
    glDisable(GL_SCISSOR_TEST);
    glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    glDepthMask(GL_TRUE);
    glStencilMask(0xFF);
    glClearColor(0.0f, 0.0f, 0.0f, 0.0f);
    glClearDepthf(1.0f);
    glClearStencil(0);
    glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT | GL_STENCIL_BUFFER_BIT);
    glClearColor(ccol[0], ccol[1], ccol[2], ccol[3]);
    glClearDepthf(dclear);
    glClearStencil(sclear);
    glStencilMaskSeparate(GL_FRONT, (GLuint)smask);
    glStencilMaskSeparate(GL_BACK, (GLuint)smask_back);
    glDepthMask(dmask);
    glColorMask(cmask[0], cmask[1], cmask[2], cmask[3]);
    if (scissor) glEnable(GL_SCISSOR_TEST);
    drain_errors("HUD begin");
    // The game believes its viewport and scissor are unchanged and will not issue them again: the scene's were
    // scaled, so put back what it set (the whole window when it never set a viewport).
    g.bypass = 1;
    if (g.have_vp) g.glViewport(g.bvx, g.bvy, g.bvw, g.bvh);
    else g.glViewport(0, 0, g.nw, g.nh);
    if (g.have_sc) g.glScissor(g.bsx, g.bsy, g.bsw, g.bsh);
    g.bypass = 0;
    g.ui_active = 1;
    g.glBlendFuncSeparate(g.bblend_s, g.bblend_d, coverage_src_alpha(g.bblend_d), coverage_dst_alpha(g.bblend_d));
}

static void h_ortho(double l, double r, double b, double t, int on_default) {
    if (!g.engaged || g.ui_active || !on_default) return;
    if (g.world_draws < MIN_WORLD_DRAWS) return;
    double w = r - l, h = t - b;
    if (g.hud_eff) {
        // Sharp HUD: the HUD goes to its own layer at the window's real size.
        if (g.hud_broken) return;
        if (w < g.nw - 1.5 || w > g.nw + 1.5 || h < g.nh - 1.5 || h > g.nh + 1.5) return;
        begin_ui();
        return;
    }
    // No HUD layer: the game lays out at the scene's size and draws the HUD into the scene. With the shader effects the
    // chain runs on the finished scene right here, before the HUD, and the HUD then keeps drawing over the result.
    if (!g.fx_active || g.fx_done) return;
    if (w < g.scene.w - 1.5 || w > g.scene.w + 1.5 || h < g.scene.h - 1.5 || h > g.scene.h + 1.5) return;
    fx_in_scene();
}

// --- engaging and resizing --------------------------------------------------------------------
// The viewport and scissor the game believes it has set, put back as they are (the hooks must not scale them).
static void apply_game_state(void) {
    g.bypass = 1;
    if (g.have_vp) g.glViewport(g.bvx, g.bvy, g.bvw, g.bvh);
    if (g.have_sc) g.glScissor(g.bsx, g.bsy, g.bsw, g.bsh);
    g.bypass = 0;
}

// The same, scaled to the scene target the game is drawing into while Sharp HUD keeps its own size unscaled.
static void apply_scene_state(void) {
    if (!g.engaged || !g.hud_eff || g.ui_active) return;
    g.bypass = 1;
    if (g.have_vp) g.glViewport(round_pos(g.bvx, g.fx), round_pos(g.bvy, g.fy), round_size(g.bvw, g.fx), round_size(g.bvh, g.fy));
    else g.glViewport(0, 0, g.scene.w, g.scene.h);
    if (g.have_sc) g.glScissor(round_pos(g.bsx, g.fx), round_pos(g.bsy, g.fy), round_size(g.bsw, g.fx), round_size(g.bsh, g.fy));
    g.bypass = 0;
}

static void disengage(unsigned window_fbo) {
    if (g.engaged) {
        SKLOG("disengaged: the game draws into the window again");
        g.set_main_fb(window_fbo);
        // Whatever the hooks changed behind the game's back goes back to what it believes: its plain blend function
        // after the HUD layer, and its own (unscaled) viewport and scissor after the scene's scaled ones.
        if (g.ui_active) g.glBlendFunc(g.bblend_s, g.bblend_d);
        if (g.hud_eff && !g.ui_active) apply_game_state();
    }
    g.engaged = 0;
    g.ui_active = 0;
    target_free(&g.ui);
    target_free(&g.scene);
    fx_free_targets();
    g.fx_active = 0;
}

static void fail(unsigned window_fbo, const char *why) {
    SKLOG("graphics pass disabled: %s", why);
    atomic_store(&cfg_failed, 1);
    disengage(window_fbo);
}

static void reconfigure(unsigned window_fbo, int nw, int nh) {
    if (!g.ready) return;
    // A surface of 0 x 0 (backgrounded, mid-rotation) is not a size to build targets for; the next frame's size
    // is. Nothing changes until then.
    if (nw <= 0 || nh <= 0) return;
    if (!cfg_wanted() || atomic_load(&cfg_failed)) {
        if (g.engaged) disengage(window_fbo);
        return;
    }
    int pm = atomic_load(&cfg_scale_pm);
    int sw = scaled_dim(nw, pm), sh = scaled_dim(nh, pm);
    g.nw = nw;
    g.nh = nh;
    g.hud_eff = hud_effective(nw, nh);
    g.fx = (float)sw / (float)nw;
    g.fy = (float)sh / (float)nh;
    if (!g.hud_eff && g.ui.fbo) target_free(&g.ui);
    // The shader effects need the scene's depth as a texture; without them it stays a renderbuffer.
    int want_fx = atomic_load(&cfg_fx) && g.fx_supported;
    int kind = want_fx ? TARGET_DEPTH_TEX : TARGET_DEPTH_RB;
    if (g.scene.w != sw || g.scene.h != sh || g.scene.kind != kind) {
        if (!target_resize(&g.scene, sw, sh, kind)) {
            if (want_fx) {
                // No depth texture here after all: the effects are off and the scene goes back to a renderbuffer.
                fx_unsupported("a scene target with a depth texture is not complete");
                want_fx = 0;
                kind = TARGET_DEPTH_RB;
                if (!target_resize(&g.scene, sw, sh, kind)) {
                    fail(window_fbo, "scene target");
                    return;
                }
            } else {
                fail(window_fbo, "scene target");
                return;
            }
        }
    }
    if (want_fx) {
        int aw = sw / 2 < 1 ? 1 : sw / 2, ah = sh / 2 < 1 ? 1 : sh / 2;
        int bw = sw / 4 < 1 ? 1 : sw / 4, bh = sh / 4 < 1 ? 1 : sh / 4;
        int ok = 1;
        if (g.fx_out.w != sw || g.fx_out.h != sh) ok = ok && target_resize(&g.fx_out, sw, sh, TARGET_COLOR);
        if (g.fx_raw.w != sw || g.fx_raw.h != sh) ok = ok && target_resize(&g.fx_raw, sw, sh, TARGET_COLOR);
        if (g.ao_a.w != aw || g.ao_a.h != ah) ok = ok && target_resize(&g.ao_a, aw, ah, TARGET_COLOR);
        if (g.ao_b.w != aw || g.ao_b.h != ah) ok = ok && target_resize(&g.ao_b, aw, ah, TARGET_COLOR);
        if (g.bright.w != bw || g.bright.h != bh) ok = ok && target_resize(&g.bright, bw, bh, TARGET_COLOR);
        if (g.bloom_a.w != bw || g.bloom_a.h != bh) ok = ok && target_resize(&g.bloom_a, bw, bh, TARGET_COLOR);
        if (g.bloom_b.w != bw || g.bloom_b.h != bh) ok = ok && target_resize(&g.bloom_b, bw, bh, TARGET_COLOR);
        if (!ok) {
            fx_unsupported("an effect target is not complete");
            want_fx = 0;
        }
    } else if (g.fx_out.fbo) {
        fx_free_targets();
    }
    g.fx_active = want_fx;
    if (!g.engaged) {
        g.set_main_fb(g.scene.fbo);
        g.engaged = 1;
        g.world_draws = 0;
        SKLOG("engaged: scene %dx%d in window %dx%d, sharpen %d, Sharp HUD %d", sw, sh, nw, nh,
              atomic_load(&cfg_sharp_pm) / 10, g.hud_eff);
    }
}

// --- the present pass -------------------------------------------------------------------------
typedef struct {
    GLint fbo, prog, array_buf, viewport[4], active_tex, tex0, tex1, tex2;
    GLboolean scissor, depth, stencil, cull, blend, polyoff;
    GLint blend_src_rgb, blend_dst_rgb, blend_src_a, blend_dst_a, eq_rgb, eq_a;
    GLboolean cmask[4];
    GLint max_attribs, attrib_on[MAX_ATTRIBS];
    GLint a0_size, a0_type, a0_norm, a0_stride, a0_buf;
    void *a0_ptr;
} saved_t;

static void save_state(saved_t *s) {
    // Defaults for what a failed query leaves untouched, so restore_state never replays garbage.
    s->a0_size = 4;
    s->a0_type = GL_FLOAT;
    s->active_tex = GL_TEXTURE0;
    glGetIntegerv(GL_FRAMEBUFFER_BINDING, &s->fbo);
    glGetIntegerv(GL_CURRENT_PROGRAM, &s->prog);
    glGetIntegerv(GL_ARRAY_BUFFER_BINDING, &s->array_buf);
    glGetIntegerv(GL_VIEWPORT, s->viewport);
    glGetIntegerv(GL_ACTIVE_TEXTURE, &s->active_tex);
    glActiveTexture(GL_TEXTURE0);
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &s->tex0);
    // The effect passes use units 1 and 2 as well.
    glActiveTexture(GL_TEXTURE1);
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &s->tex1);
    glActiveTexture(GL_TEXTURE2);
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &s->tex2);
    glActiveTexture(GL_TEXTURE0);
    s->scissor = glIsEnabled(GL_SCISSOR_TEST);
    s->depth = glIsEnabled(GL_DEPTH_TEST);
    s->stencil = glIsEnabled(GL_STENCIL_TEST);
    s->cull = glIsEnabled(GL_CULL_FACE);
    s->blend = glIsEnabled(GL_BLEND);
    s->polyoff = glIsEnabled(GL_POLYGON_OFFSET_FILL);
    glGetIntegerv(GL_BLEND_SRC_RGB, &s->blend_src_rgb);
    glGetIntegerv(GL_BLEND_DST_RGB, &s->blend_dst_rgb);
    glGetIntegerv(GL_BLEND_SRC_ALPHA, &s->blend_src_a);
    glGetIntegerv(GL_BLEND_DST_ALPHA, &s->blend_dst_a);
    glGetIntegerv(GL_BLEND_EQUATION_RGB, &s->eq_rgb);
    glGetIntegerv(GL_BLEND_EQUATION_ALPHA, &s->eq_a);
    glGetBooleanv(GL_COLOR_WRITEMASK, s->cmask);
    glGetIntegerv(GL_MAX_VERTEX_ATTRIBS, &s->max_attribs);
    if (s->max_attribs > MAX_ATTRIBS) s->max_attribs = MAX_ATTRIBS;
    if (s->max_attribs < 0) s->max_attribs = 0;
    for (int i = 0; i < s->max_attribs; i++) glGetVertexAttribiv(i, GL_VERTEX_ATTRIB_ARRAY_ENABLED, &s->attrib_on[i]);
    glGetVertexAttribiv(0, GL_VERTEX_ATTRIB_ARRAY_SIZE, &s->a0_size);
    glGetVertexAttribiv(0, GL_VERTEX_ATTRIB_ARRAY_TYPE, &s->a0_type);
    glGetVertexAttribiv(0, GL_VERTEX_ATTRIB_ARRAY_NORMALIZED, &s->a0_norm);
    glGetVertexAttribiv(0, GL_VERTEX_ATTRIB_ARRAY_STRIDE, &s->a0_stride);
    glGetVertexAttribiv(0, GL_VERTEX_ATTRIB_ARRAY_BUFFER_BINDING, &s->a0_buf);
    glGetVertexAttribPointerv(0, GL_VERTEX_ATTRIB_ARRAY_POINTER, &s->a0_ptr);
}

static void restore_state(const saved_t *s) {
    // Vertex attribute 0 first (it needs its own buffer bound while the pointer is set).
    glBindBuffer(GL_ARRAY_BUFFER, (GLuint)s->a0_buf);
    if (s->a0_size >= 1 && s->a0_size <= 4)
        glVertexAttribPointer(0, s->a0_size, (GLenum)s->a0_type, (GLboolean)s->a0_norm, s->a0_stride, s->a0_ptr);
    for (int i = 0; i < s->max_attribs; i++) {
        if (s->attrib_on[i]) glEnableVertexAttribArray(i); else glDisableVertexAttribArray(i);
    }
    glBindBuffer(GL_ARRAY_BUFFER, (GLuint)s->array_buf);
    glUseProgram((GLuint)s->prog);
    glActiveTexture(GL_TEXTURE2);
    glBindTexture(GL_TEXTURE_2D, (GLuint)s->tex2);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, (GLuint)s->tex1);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, (GLuint)s->tex0);
    glActiveTexture((GLenum)s->active_tex);
    glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)s->fbo);
    glViewport(s->viewport[0], s->viewport[1], s->viewport[2], s->viewport[3]);
    glColorMask(s->cmask[0], s->cmask[1], s->cmask[2], s->cmask[3]);
    glBlendEquationSeparate((GLenum)s->eq_rgb, (GLenum)s->eq_a);
    glBlendFuncSeparate((GLenum)s->blend_src_rgb, (GLenum)s->blend_dst_rgb, (GLenum)s->blend_src_a, (GLenum)s->blend_dst_a);
    if (s->scissor) glEnable(GL_SCISSOR_TEST); else glDisable(GL_SCISSOR_TEST);
    if (s->depth) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
    if (s->stencil) glEnable(GL_STENCIL_TEST); else glDisable(GL_STENCIL_TEST);
    if (s->cull) glEnable(GL_CULL_FACE); else glDisable(GL_CULL_FACE);
    if (s->blend) glEnable(GL_BLEND); else glDisable(GL_BLEND);
    if (s->polyoff) glEnable(GL_POLYGON_OFFSET_FILL); else glDisable(GL_POLYGON_OFFSET_FILL);
}

// Opt-in measurement of what the pass costs the GPU (it stalls the pipeline, so never on by default):
// Android `setprop debug.skgfx.time 1` before the game starts, iOS the SKGFX_TIME environment variable.
static int timing_enabled(void) {
    static int on = -1;
    if (on < 0) {
#if defined(__ANDROID__)
        char value[PROP_VALUE_MAX] = {0};
        on = __system_property_get("debug.skgfx.time", value) > 0 && value[0] == '1';
#else
        const char *value = getenv("SKGFX_TIME");
        on = value && value[0] == '1';  // SKGFX_TIME=0 (or empty) is off, as on Android
#endif
    }
    return on;
}

static double ms_since(const struct timespec *t0) {
    struct timespec t1;
    clock_gettime(CLOCK_MONOTONIC, &t1);
    return (double)(t1.tv_sec - t0->tv_sec) * 1e3 + (double)(t1.tv_nsec - t0->tv_nsec) / 1e6;
}

// The state every full-screen pass of ours needs: no scissor, depth, stencil, cull or polygon offset, all colour channels
// writable, and our quad as vertex attribute 0 with every other attribute off. The caller binds a framebuffer and viewport.
static void fullscreen_setup(const saved_t *s) {
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_STENCIL_TEST);
    glDisable(GL_CULL_FACE);
    glDisable(GL_POLYGON_OFFSET_FILL);
    glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    glBindBuffer(GL_ARRAY_BUFFER, g.vbo);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, (const void *)0);
    for (int i = 0; i < s->max_attribs; i++) {
        if (i == 0) glEnableVertexAttribArray(0); else glDisableVertexAttribArray(i);
    }
}

static void draw_quad(GLuint prog, GLuint tex) {
    glUseProgram(prog);
    glBindTexture(GL_TEXTURE_2D, tex);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

// --- the effect passes ------------------------------------------------------------------------
static void fx_free_targets(void) {
    target_free(&g.fx_out);
    target_free(&g.fx_raw);
    g.fx_wrote_back = 0;
    target_free(&g.ao_a);
    target_free(&g.ao_b);
    target_free(&g.bright);
    target_free(&g.bloom_a);
    target_free(&g.bloom_b);
}

static void fx_free_programs(void) {
    if (g.prog_ao) glDeleteProgram(g.prog_ao);
    if (g.prog_blur) glDeleteProgram(g.prog_blur);
    if (g.prog_bright) glDeleteProgram(g.prog_bright);
    if (g.prog_final) glDeleteProgram(g.prog_final);
    g.prog_ao = g.prog_blur = g.prog_bright = g.prog_final = 0;
    g.fx_built = 0;
}

// The effects cannot run here (no depth texture, a shader that does not compile, a target that is not complete): they
// stay off for the rest of the run and the scene goes on as the game drew it.
static void fx_unsupported(const char *why) {
    SKLOG("shader effects off: %s", why);
    g.fx_supported = 0;
    g.fx_active = 0;
    fx_free_targets();
    fx_free_programs();
}

static int fx_build(void) {
    char ao[6144];
    snprintf(ao, sizeof ao, "#define SAMPLES %d\n%s", g.fx_samples, FX_AO_SRC);
    g.prog_ao = link_program(ao);
    g.prog_blur = link_program(FX_BLUR_SRC);
    g.prog_bright = link_program(FX_BRIGHT_SRC);
    g.prog_final = link_program(FX_FINAL_SRC);
    if (!g.prog_ao || !g.prog_blur || !g.prog_bright || !g.prog_final) {
        fx_free_programs();
        return 0;
    }
    fxu.ao_depth = glGetUniformLocation(g.prog_ao, "uDepth");
    fxu.ao_frustum = glGetUniformLocation(g.prog_ao, "uFrustum");
    fxu.ao_nearfar = glGetUniformLocation(g.prog_ao, "uNearFar");
    fxu.ao_texel = glGetUniformLocation(g.prog_ao, "uTexel");
    fxu.ao_radius = glGetUniformLocation(g.prog_ao, "uRadius");
    fxu.ao_strength = glGetUniformLocation(g.prog_ao, "uStrength");
    fxu.blur_tex = glGetUniformLocation(g.prog_blur, "uTex");
    fxu.blur_depth = glGetUniformLocation(g.prog_blur, "uDepth");
    fxu.blur_step = glGetUniformLocation(g.prog_blur, "uStep");
    fxu.blur_usedepth = glGetUniformLocation(g.prog_blur, "uUseDepth");
    fxu.blur_nearfar = glGetUniformLocation(g.prog_blur, "uNearFar");
    fxu.bright_tex = glGetUniformLocation(g.prog_bright, "uTex");
    fxu.bright_threshold = glGetUniformLocation(g.prog_bright, "uThreshold");
    fxu.bright_off = glGetUniformLocation(g.prog_bright, "uOff");
    fxu.final_scene = glGetUniformLocation(g.prog_final, "uScene");
    fxu.final_ao = glGetUniformLocation(g.prog_final, "uAoTex");
    fxu.final_bloom = glGetUniformLocation(g.prog_final, "uBloomTex");
    fxu.final_use_ao = glGetUniformLocation(g.prog_final, "uAo");
    fxu.final_bloom_k = glGetUniformLocation(g.prog_final, "uBloom");
    fxu.final_sat = glGetUniformLocation(g.prog_final, "uSaturation");
    fxu.final_contrast = glGetUniformLocation(g.prog_final, "uContrast");
    fxu.final_vignette = glGetUniformLocation(g.prog_final, "uVignette");
    glUseProgram(g.prog_ao);
    glUniform1i(fxu.ao_depth, 0);
    glUseProgram(g.prog_blur);
    glUniform1i(fxu.blur_tex, 0);
    glUniform1i(fxu.blur_depth, 1);
    glUseProgram(g.prog_bright);
    glUniform1i(fxu.bright_tex, 0);
    glUseProgram(g.prog_final);
    glUniform1i(fxu.final_scene, 0);
    glUniform1i(fxu.final_ao, 1);
    glUniform1i(fxu.final_bloom, 2);
    return 1;
}

static void fx_bind(int unit, GLuint tex) {
    glActiveTexture(GL_TEXTURE0 + unit);
    glBindTexture(GL_TEXTURE_2D, tex);
}

static void fx_target(const target_t *dst, GLuint prog) {
    glBindFramebuffer(GL_FRAMEBUFFER, dst->fbo);
    glViewport(0, 0, dst->w, dst->h);
    glUseProgram(prog);
}

// One direction of a separable blur from `from` into `to`; the depth-aware kind when `depth` is a texture.
static void fx_blur(const target_t *from, const target_t *to, GLuint depth, float dx, float dy) {
    fx_target(to, g.prog_blur);
    glUniform2f(fxu.blur_step, dx / (float)from->w, dy / (float)from->h);
    glUniform1f(fxu.blur_usedepth, depth ? 1.0f : 0.0f);
    glUniform2f(fxu.blur_nearfar, g.frustum[4], g.frustum[5]);
    fx_bind(1, depth ? depth : from->tex);  // an unused sampler still needs a complete texture
    fx_bind(0, from->tex);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

// Runs the effects over the finished scene. Returns the texture the present pass should show: the graded result, or the
// scene itself when there is nothing to do (effects off, no world projection seen yet, or a failure).
static GLuint run_fx(void) {
    if (!g.fx_active || !g.scene.dtex || !g.fx_out.fbo) return g.scene.tex;
    if (!g.have_frustum) {
        fx_note_no_frustum();
        return g.scene.tex;
    }
    static int announced;
    if (!announced) {
        announced = 1;
        SKLOG("shader effects: the chain runs (scene %dx%d, projection near %.4f far %.1f, HUD layer %d)", g.scene.w,
              g.scene.h, g.frustum[4], g.frustum[5], g.hud_eff);
    }
    if (!g.fx_built && !fx_build()) {
        fx_unsupported("the shaders did not compile");
        return g.scene.tex;
    }
    // Occlusion at half size, blurred along both axes with the depth keeping it off silhouettes.
    fx_target(&g.ao_a, g.prog_ao);
    glUniform4f(fxu.ao_frustum, g.frustum[0], g.frustum[1], g.frustum[2], g.frustum[3]);
    glUniform2f(fxu.ao_nearfar, g.frustum[4], g.frustum[5]);
    glUniform2f(fxu.ao_texel, 1.0f / (float)g.scene.w, 1.0f / (float)g.scene.h);
    glUniform1f(fxu.ao_radius, FX_AO_RADIUS);
    glUniform1f(fxu.ao_strength, FX_AO);
    fx_bind(0, g.scene.dtex);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    fx_blur(&g.ao_a, &g.ao_b, g.scene.dtex, 1.0f, 0.0f);
    fx_blur(&g.ao_b, &g.ao_a, g.scene.dtex, 0.0f, 1.0f);
    // The bright parts of the scene, blurred at a quarter of its size.
    fx_target(&g.bright, g.prog_bright);
    glUniform1f(fxu.bright_threshold, FX_BLOOM_THRESHOLD);
    glUniform2f(fxu.bright_off, 1.0f / (float)g.scene.w, 1.0f / (float)g.scene.h);
    fx_bind(0, g.scene.tex);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    // One horizontal and one vertical pass: at a quarter of the scene's size that is already a soft glow, and half the cost of two pairs.
    fx_blur(&g.bright, &g.bloom_a, 0, 1.0f, 0.0f);
    fx_blur(&g.bloom_a, &g.bloom_b, 0, 0.0f, 1.0f);
    // Everything together, at the scene's size.
    fx_target(&g.fx_out, g.prog_final);
    glUniform1f(fxu.final_use_ao, 1.0f);
    glUniform1f(fxu.final_bloom_k, FX_BLOOM);
    glUniform1f(fxu.final_sat, FX_SATURATION);
    glUniform1f(fxu.final_contrast, FX_CONTRAST);
    glUniform1f(fxu.final_vignette, FX_VIGNETTE);
    fx_bind(2, g.bloom_b.tex);
    fx_bind(1, g.ao_a.tex);
    fx_bind(0, g.scene.tex);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glActiveTexture(GL_TEXTURE0);
    if (drain_errors("effects")) {
        fx_unsupported("a GL error in the effect passes");
        return g.scene.tex;
    }
    return g.fx_out.tex;
}

// --- the effects without a HUD layer ----------------------------------------------------------
static void fx_note_no_frustum(void) {
    static int noted;
    if (noted) return;
    noted = 1;
    SKLOG("shader effects on, but the world's projection has not been seen (%d depth-tested draws so far): idle", g.world_draws);
}

// Frames in a row in which the effects were wanted but the HUD start was not found (a 3D scene is drawn, the game then
// switches to a full-window orthographic pass; neither was seen).
static int fx_idle_frames;
static void fx_note_idle(void) {
    static int noted;
    if (noted || ++fx_idle_frames < 180) return;
    noted = 1;
    SKLOG("shader effects on, but no HUD start was found in %d frames (last frame: %d depth-tested draws): idle", fx_idle_frames, g.world_draws);
}

// The scene is complete (the game starts its HUD): run the effects over it and write the result back into the scene's
// colour, so the HUD then draws over the graded picture and the present pass shows the scene as it is.
static void fx_in_scene(void) {
    g.fx_done = 1;  // once per frame, whatever happens below
    if (!g.have_frustum) {
        fx_note_no_frustum();
        return;
    }
    saved_t s;
    memset(&s, 0, sizeof s);
    save_state(&s);
    fullscreen_setup(&s);
    // The game does not redraw every pixel every frame (a loading screen, areas it leaves alone): what it leaves in the
    // scene is the next frame's starting point. Writing the graded picture back would feed it through the grade again and
    // again until it is black or pure primaries, so the raw scene is kept and put back after the present.
    if (g.fx_raw.fbo) {
        glActiveTexture(GL_TEXTURE0);
        glBindFramebuffer(GL_FRAMEBUFFER, g.fx_raw.fbo);
        glViewport(0, 0, g.fx_raw.w, g.fx_raw.h);
        glDisable(GL_BLEND);
        glUseProgram(g.prog_copy);
        draw_quad(g.prog_copy, g.scene.tex);
    }
    GLuint out = run_fx();
    if (out != g.scene.tex) {
        glBindFramebuffer(GL_FRAMEBUFFER, g.scene.fbo);
        glViewport(0, 0, g.scene.w, g.scene.h);
        glDisable(GL_BLEND);
        glUseProgram(g.prog_copy);
        draw_quad(g.prog_copy, out);
        g.fx_wrote_back = g.fx_raw.fbo != 0;
    }
    restore_state(&s);
    drain_errors("effects at the HUD start");
}

int skgfx_present(unsigned window_fbo, int nw, int nh) {
    atomic_fetch_add(&frame_count, 1);
    if (!g.ready || !g.engaged || nw <= 0 || nh <= 0) return 0;
    saved_t s;
    memset(&s, 0, sizeof s);
    struct timespec t0;
    int timed = timing_enabled();
    if (timed) {
        glFinish();  // the game's own frame finishes first, so only our pass is measured below
        clock_gettime(CLOCK_MONOTONIC, &t0);
    }
    save_state(&s);
    glBindFramebuffer(GL_FRAMEBUFFER, window_fbo);
    glViewport(0, 0, nw, nh);
    fullscreen_setup(&s);
    // The shader effects over the scene (they bind their own targets, so the window is bound again after them). Without
    // a HUD layer they already ran at the HUD start and the scene holds the result.
    GLuint source = (g.hud_eff && !g.fx_done) ? run_fx() : g.scene.tex;
    if (g.fx_done) fx_idle_frames = 0;  // a frame with a HUD start: the idle count is of frames in a row
    else if (g.fx_active && !g.hud_eff) fx_note_idle();
    glBindFramebuffer(GL_FRAMEBUFFER, window_fbo);
    glViewport(0, 0, nw, nh);
    glActiveTexture(GL_TEXTURE0);
    // Scene -> window, sharpened when asked (a sharpness of 0 is a plain copy).
    glDisable(GL_BLEND);
    glUseProgram(g.prog_cas);
    glUniform2f(g.cas_texel, 1.0f / (float)g.scene.w, 1.0f / (float)g.scene.h);
    glUniform1f(g.cas_sharp, (float)atomic_load(&cfg_sharp_pm) / 1000.0f);
    draw_quad(g.prog_cas, source);
    // The HUD layer over it, premultiplied.
    if (g.ui_active) {
        glEnable(GL_BLEND);
        glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);
        glBlendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        draw_quad(g.prog_copy, g.ui.tex);
    }
    if (g.fx_wrote_back) {  // the next frame starts from the raw scene, not the graded one
        g.fx_wrote_back = 0;
        glDisable(GL_BLEND);
        glBindFramebuffer(GL_FRAMEBUFFER, g.scene.fbo);
        glViewport(0, 0, g.scene.w, g.scene.h);
        draw_quad(g.prog_copy, g.fx_raw.tex);
    }
    restore_state(&s);
    drain_errors("present");
    if (timed) {
        static double total_ms;
        static int frames;
        glFinish();
        total_ms += ms_since(&t0);
        if (++frames == 120) {
            SKLOG("present pass: %.2f ms per frame over %d frames (scene %dx%d -> window %dx%d, HUD %d)",
                  total_ms / frames, frames, g.scene.w, g.scene.h, nw, nh, g.ui_active);
            total_ms = 0;
            frames = 0;
        }
    }
    return 1;
}

void skgfx_after_swap(unsigned window_fbo, int nw, int nh) {
    if (!g.ready) return;
    int was_ui = g.ui_active;
    g.fx_done = 0;
    int was_engaged = g.engaged, was_hud = g.hud_eff;
    float was_fx = g.fx, was_fy = g.fy;
    g.world_draws = 0;
    reconfigure(window_fbo, nw, nh);  // may disengage (and then undo the HUD's blend function itself)
    if (g.engaged) {
        // The HUD layer is over: the game goes back to the scene, with the scene's viewport, scissor and blend
        // function (it does not repeat them). The same when the scene was just engaged or its size changed.
        g.ui_active = 0;
        // Anything else on this thread may have rebound a framebuffer since (SKapsule-iOS rebuilds the window's
        // renderbuffers between frames), so say where the game draws, every frame.
        g.set_main_fb(g.scene.fbo);
        if (was_ui) g.glBlendFunc(g.bblend_s, g.bblend_d);
        if (was_ui || !was_engaged || was_hud != g.hud_eff || was_fx != g.fx || was_fy != g.fy) apply_scene_state();
    } else {
        g.ui_active = 0;
    }
}

// --- setup ------------------------------------------------------------------------------------
// gl4es' own entry point for a GL function: the gl4es_ name (the only one a dylib on iOS exports, where
// the bare name would clash with the OpenGLES framework), else the bare one (Android).
static void *gl4es_sym(void *h, const char *name) {
    char prefixed[64];
    snprintf(prefixed, sizeof prefixed, "gl4es_%s", name);
    void *p = dlsym(h, prefixed);
    return p ? p : dlsym(h, name);
}

int skgfx_init(void *h) {
    if (g.ready) return 1;
    if (atomic_load(&cfg_failed) || !h) return 0;
    g.hooks = dlsym(h, "gl4es_skgfx_hooks");
    g.set_main_fb = (void (*)(GLuint))dlsym(h, "gl4es_skgfx_set_main_framebuffer");
    g.glViewport = (void (*)(GLint, GLint, GLsizei, GLsizei))gl4es_sym(h, "glViewport");
    g.glScissor = (void (*)(GLint, GLint, GLsizei, GLsizei))gl4es_sym(h, "glScissor");
    g.glBlendFunc = (void (*)(GLenum, GLenum))gl4es_sym(h, "glBlendFunc");
    g.glBlendFuncSeparate = (void (*)(GLenum, GLenum, GLenum, GLenum))gl4es_sym(h, "glBlendFuncSeparate");
    if (!g.hooks || !g.set_main_fb || !g.glViewport || !g.glScissor || !g.glBlendFunc || !g.glBlendFuncSeparate) {
        SKLOG("this gl4es has no graphics hooks: pass off");
        atomic_store(&cfg_failed, 1);
        return 0;
    }
    clear_pending_errors();
    const char *ext = (const char *)glGetString(GL_EXTENSIONS);
    const char *ver = (const char *)glGetString(GL_VERSION);
    g.packed_ds = (ext && strstr(ext, "GL_OES_packed_depth_stencil")) || (ver && strstr(ver, "OpenGL ES 3"));
    // The shader effects need: the scene's depth as a texture (ES 3, or OES_depth_texture with packed depth-stencil), highp
    // in fragment shaders, and gl4es' matrix getter for the world's projection.
    {
        int es3 = ver && strstr(ver, "OpenGL ES 3");
        int depth_tex = es3 || (ext && strstr(ext, "GL_OES_depth_texture") && strstr(ext, "GL_OES_packed_depth_stencil"));
        GLint range[2] = { 0, 0 }, precision = 0;
        glGetShaderPrecisionFormat(GL_FRAGMENT_SHADER, GL_HIGH_FLOAT, range, &precision);
        g.glGetFloatv_gl4es = (void (*)(GLenum, GLfloat *))gl4es_sym(h, "glGetFloatv");
        g.fx_samples = 6;
        g.fx_es3 = es3;
        g.fx_supported = depth_tex && g.packed_ds && precision > 0 && g.glGetFloatv_gl4es != NULL;
        clear_pending_errors();
    }
    GLint prev_prog = 0, prev_buf = 0;
    glGetIntegerv(GL_CURRENT_PROGRAM, &prev_prog);
    glGetIntegerv(GL_ARRAY_BUFFER_BINDING, &prev_buf);
    g.prog_cas = link_program(CAS_SRC);
    g.prog_copy = link_program(COPY_SRC);
    int ok = g.prog_cas && g.prog_copy;
    if (ok) {
        g.cas_tex = glGetUniformLocation(g.prog_cas, "uTex");
        g.cas_texel = glGetUniformLocation(g.prog_cas, "uTexel");
        g.cas_sharp = glGetUniformLocation(g.prog_cas, "uSharp");
        g.copy_tex = glGetUniformLocation(g.prog_copy, "uTex");
        glUseProgram(g.prog_cas);
        glUniform1i(g.cas_tex, 0);
        glUseProgram(g.prog_copy);
        glUniform1i(g.copy_tex, 0);
        static const GLfloat quad[8] = { -1.f, -1.f, 1.f, -1.f, -1.f, 1.f, 1.f, 1.f };
        glGenBuffers(1, &g.vbo);
        glBindBuffer(GL_ARRAY_BUFFER, g.vbo);
        glBufferData(GL_ARRAY_BUFFER, sizeof quad, quad, GL_STATIC_DRAW);
    }
    glBindBuffer(GL_ARRAY_BUFFER, (GLuint)prev_buf);
    glUseProgram((GLuint)prev_prog);
    if (!ok || drain_errors("init")) {
        // Nothing of the half-built pass stays behind: the programs and the buffer go back to GL.
        if (g.prog_cas) glDeleteProgram(g.prog_cas);
        if (g.prog_copy) glDeleteProgram(g.prog_copy);
        if (g.vbo) glDeleteBuffers(1, &g.vbo);
        g.prog_cas = g.prog_copy = g.vbo = 0;
        atomic_store(&cfg_failed, 1);
        return 0;
    }
    g.hooks->ortho = h_ortho;
    g.hooks->draw = h_draw;
    g.hooks->viewport = h_viewport;
    g.hooks->scissor = h_scissor;
    g.hooks->blendfunc = h_blendfunc;
    g.ready = 1;
    SKLOG("ready (packed depth-stencil %d, shader effects %s)", g.packed_ds, g.fx_supported ? "available" : "not available");
    return 1;
}
