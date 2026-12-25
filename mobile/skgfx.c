// SKapsule's graphics present pass. See skgfx.h. The single source for SKapsule (Android) and SKapsule-iOS.
//
// The game believes it draws into the window (framebuffer 0). gl4es maps that to our scene target
// (gl4es_skgfx_set_main_framebuffer); at swap one fullscreen draw puts it on the window, CAS-sharpened when asked.
// Sharp HUD redirects the HUD pass (the first full-window glOrtho after the 3D world) into a second target at the
// window's real resolution, composited over the scene.
//
// Shader effects (skgfx_set_fx) run on the 3D scene before the HUD layer: the scene target keeps depth as a texture and
// the world's projection, up and lights are read from gl4es' state, so no game name is needed. Quality 0 is occlusion
// (6 samples), a quarter-size bloom and the grade; 1 to 3 (skgfx_set_fx_quality) run the desktop's lighting
// (SkGfxFx.java) in fewer passes, with their own shaders (the FX2_ sources). Fails open: no depth texture, no highp, a
// shader that fails to compile, or any error leaves the picture as the game drew it.
//
// GL discipline: gl4es caches GL state, so what it tracks changes through its entry points and everything else (our
// programs, bindings, vertex attribute 0) is restored exactly. No text here: the FPS counter is a native view fed by
// skgfx_frames().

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
#define SKLOG(...)                    \
    do {                              \
        fprintf(stderr, "[skgfx] ");  \
        fprintf(stderr, __VA_ARGS__); \
        fputc('\n', stderr);          \
    } while (0)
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
#define TEX_UNITS 9  // units our passes bind; saved and restored

static _Atomic int cfg_enabled;
static _Atomic int cfg_scale_pm = 1000;  // per mille
static _Atomic int cfg_sharp_pm;         // per mille
static _Atomic int cfg_hud;
static _Atomic int cfg_fx;  // shader effects wanted
static _Atomic int cfg_fx_quality;
static _Atomic int cfg_failed;  // set once the pass could not be set up: everything stays off
static atomic_uint_fast64_t frame_count;

static int scaled_dim(int n, int pm) {
    int v = (int)(((long long)n * pm + 500) / 1000);
    return v < 1 ? 1 : v;
}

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

void skgfx_set_fx_quality(int quality) {
    if (quality < SKGFX_FX_LOW) quality = SKGFX_FX_LOW;
    if (quality > SKGFX_FX_ULTRA) quality = SKGFX_FX_ULTRA;
    atomic_store(&cfg_fx_quality, quality);
}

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

// kind: TARGET_DEPTH_RB (colour and a depth/stencil renderbuffer, what the game draws into), TARGET_COLOR (colour only,
// for the effect passes), TARGET_COLOR10 (the same with 10 bits a channel on ES 3, against banding in wide glows) or
// TARGET_DEPTH_TEX (colour and the depth/stencil as a texture, which the effects sample).
enum { TARGET_DEPTH_RB, TARGET_COLOR, TARGET_COLOR10, TARGET_DEPTH_TEX };
typedef struct {
    GLuint fbo, tex, depth, dtex;
    GLuint more[2];  // further colour textures of the lighting targets
    int w, h, kind;
} target_t;

#define FX_BLOOM_LEVELS 4  // from an eighth of the scene down

static struct {
    int ready;
    int engaged;
    int hud_broken;
    int bypass;  // our own viewport calls must not be rescaled by the hooks
    int ui_active;
    int packed_ds;  // packed depth+stencil renderbuffers available
    int nw, nh;     // native window size at the last reconfigure
    int hud_eff;
    float fx, fy;  // scene size / window size, for scaling the game's viewport and scissor
    target_t scene, ui;
    int fx_supported, fx_built, fx_samples, fx_active, fx_es3;
    int fx_done;  // the chain already ran on this frame's scene (at the HUD start, when there is no HUD layer)
    int have_frustum;
    float frustum[6];
    target_t fx_out, ao_a, ao_b, bright, bloom_a, bloom_b;
    int fx_swapped;  // fx_out's texture stands in for the scene's colour while the HUD draws (fx_in_scene)
    GLuint prog_ao, prog_blur, prog_bright, prog_final;
    int fx_quality;      // of the targets and programs now held
    int fx_quality_cap;  // lowered when a quality does not work here
    target_t quarter, wide_a, wide_b, bloom[FX_BLOOM_LEVELS];
    GLuint prog2_light, prog2_blur, prog2_quarter, prog2_down, prog2_up, prog2_glow, prog2_final;
    target_t solid;    // the scene before its smoke, fire and beams
    int solid_ready;   // for this frame
    int solid_writes;  // world draws of this frame that write depth
    int solid_expect;  // and of the last one
    GLuint prog_upscale;
    GLint up_texel, up_sharp;
    int upscale_failed;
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
    void (*glGetLightfv_gl4es)(GLenum, GLenum, GLfloat *);
    // The driver's own; ES 3 only, else NULL.
    void (*glInvalidateFramebuffer)(GLenum, GLsizei, const GLenum *);
    void (*glDrawBuffers)(GLsizei, const GLenum *);
    void (*glBlitFramebuffer)(GLint, GLint, GLint, GLint, GLint, GLint, GLint, GLint, GLbitfield, GLenum);
} g = {.bblend_s = GL_SRC_ALPHA, .bblend_d = GL_ONE_MINUS_SRC_ALPHA, .fx_quality_cap = SKGFX_FX_ULTRA};

// Defined with the effect passes below; the disengage and reconfigure code above them needs them.
static void fx_free_targets(void);
static void fx_free_programs(void);
static int fx_targets(int sw, int sh);
static void fx_unsupported(const char *why);
static void fx_failed(const char *why);
static void fx_in_scene(void);
static void fx_unswap(void);
static void fx_note_no_frustum(void);
static void fx_note_idle(void);
static void world_draw(void);
static void world_reset(void);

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

static GLuint compile(GLenum type, const char *version, const char *defines, const char *src) {
    GLuint s = glCreateShader(type);
    const char *parts[3] = {version, defines, src};
    glShaderSource(s, 3, parts, NULL);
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

// GLSL ES 3.00 for the passes that write more than one texture.
#define VERT_ES3 "#version 300 es\n#define attribute in\n#define varying out\n"
#define FRAG_ES3 "#version 300 es\n#define varying in\n#define texture2D texture\n"

static GLuint link_version(int es3, const char *defines, const char *frag) {
    GLuint v = compile(GL_VERTEX_SHADER, es3 ? VERT_ES3 : "", "", VERT_SRC);
    GLuint f = compile(GL_FRAGMENT_SHADER, es3 ? FRAG_ES3 : "", defines, frag);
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

static GLuint link_defined(const char *defines, const char *frag) { return link_version(0, defines, frag); }
static GLuint link_program(const char *frag) { return link_defined("", frag); }

// The values of the desktop agent's skgfx-settings.json (keep in step: SkGfxMobileDefaultsTest checks them).
#define FX_AO 0.8f
#define FX_AO_RADIUS 0.4f
#define FX_BLOOM 0.5f
#define FX_BLOOM_THRESHOLD 0.8f
#define FX_SATURATION 1.05f
#define FX_CONTRAST 1.03f
#define FX_VIGNETTE 0.1f
#define FX_GI 0.6f
#define FX_SHADOWS 0.55f
#define FX_SHADOW_LENGTH 1.1f
#define FX_LAMPS 0.7f
#define FX_LAMP_GLOW 0.25f
#define FX_RELIEF 0.35f

#define FX_PRECISION "precision highp float;\n"
// The shaders that never read depth (bright pass, final grade) need no more than mediump: cheaper on mobile GPUs.
#define FX_PRECISION_MED "precision mediump float;\n"

#define FX_VIEW                                                                                                   \
    "uniform vec4 uFrustum;\n"                                                                                    \
    "uniform vec2 uNearFar;\n"                                                                                    \
    "float linearZ(float d) {\n"                                                                                  \
    "  float ndc = d * 2.0 - 1.0;\n"                                                                              \
    "  return 2.0 * uNearFar.x * uNearFar.y / (uNearFar.y + uNearFar.x - ndc * (uNearFar.y - uNearFar.x));\n"     \
    "}\n"                                                                                                         \
    "vec3 viewPos(vec2 uv, float d) {\n"                                                                          \
    "  float z = linearZ(d);\n"                                                                                   \
    "  vec2 ndc = uv * 2.0 - 1.0;\n"                                                                              \
    "  float x = (ndc.x * (uFrustum.y - uFrustum.x) * 0.5 + (uFrustum.y + uFrustum.x) * 0.5) * z / uNearFar.x;\n" \
    "  float y = (ndc.y * (uFrustum.w - uFrustum.z) * 0.5 + (uFrustum.w + uFrustum.z) * 0.5) * z / uNearFar.x;\n" \
    "  return vec3(x, y, -z);\n"                                                                                  \
    "}\n"

// Bright surfaces fill their own creases with light (fit after Jimenez et al. 2016), as on the desktop: without it
// every leaf of pale grass throws a dark blob.
#define FX_CREASE                                                                                     \
    "vec3 crease(vec3 c, float a) {\n"                                                                \
    "  vec3 k = clamp(c, 0.0, 1.0);\n"                                                                \
    "  vec3 lit = (a * (2.0404 * k - 0.3324) + (0.6417 - 4.7951 * k)) * a + (2.7552 * k + 0.6903);\n" \
    "  return max(vec3(a), lit * a);\n"                                                               \
    "}\n"

// How much something looks like a light. Painted white (snow, frost, a wall in the sun) stays under the threshold; a
// saturated light (a crystal, a lamp, a spell) is dim in luminance and counts by its brightest channel.
#define FX_LEVEL                                                                   \
    "float level(vec3 c) {\n"                                                      \
    "  float peak = max(c.r, max(c.g, c.b));\n"                                    \
    "  return max(0.8 * dot(c, vec3(0.2126, 0.7152, 0.0722)),\n"                   \
    "             peak * smoothstep(0.4, 0.8, peak - min(c.r, min(c.g, c.b))));\n" \
    "}\n"

// Half size. SAMPLES is defined in front of it.
static const char *FX_AO_SRC = FX_PRECISION
    "uniform highp sampler2D uDepth;\n"
    "uniform vec2 uTexel;\n"
    "uniform float uRadius;\n"
    "uniform float uStrength;\n"
    "varying vec2 vUv;\n" FX_VIEW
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
    "    vec2 suv = uv + vec2(cos(a), sin(a)) * sqrt(t) * uvRadius * vec2(1.0, (uFrustum.y - uFrustum.x) / (uFrustum.w "
    "- uFrustum.z));\n"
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

// Five taps act as a nine-tap Gaussian through linear filtering; with depth, taps across an edge are dropped.
static const char *FX_BLUR_SRC = FX_PRECISION
    "uniform sampler2D uTex;\n"
    "uniform highp sampler2D uDepth;\n"
    "uniform vec2 uStep;\n"
    "uniform float uUseDepth;\n"
    "varying vec2 vUv;\n" FX_VIEW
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
    "      if (uUseDepth > 0.5) k *= 1.0 - smoothstep(0.1, 0.6, abs(linearZ(texture2D(uDepth, o).r) - cd) / max(cd * "
    "0.05, 0.05));\n"
    "      sum += texture2D(uTex, o) * k;\n"
    "      wsum += k;\n"
    "    }\n"
    "  }\n"
    "  gl_FragColor = sum / wsum;\n"
    "}\n";

// FX_LEVEL (the brightest channel alone made every sunlit sandy floor glow) with a soft knee; four bilinear taps
// average the 4x4 block a quarter-size texel stands for, so the bloom does not shimmer. uOff is one source pixel.
static const char *FX_BRIGHT_SRC = FX_PRECISION
    "uniform sampler2D uTex;\n"
    "uniform vec2 uOff;\n"
    "uniform float uThreshold;\n"
    "varying vec2 vUv;\n" FX_LEVEL
    "void main() {\n"
    "  vec3 c = texture2D(uTex, vUv + uOff * vec2(-1.0, -1.0)).rgb + texture2D(uTex, vUv + uOff * vec2(1.0, "
    "-1.0)).rgb\n"
    "         + texture2D(uTex, vUv + uOff * vec2(-1.0, 1.0)).rgb + texture2D(uTex, vUv + uOff * vec2(1.0, 1.0)).rgb;\n"
    "  c *= 0.25;\n"
    "  gl_FragColor = vec4(c * smoothstep(uThreshold, uThreshold + max(1.0 - uThreshold, 0.2), level(c)), 1.0);\n"
    "}\n";

// Bloom fades where the scene is already bright in any channel (no wash-out); saturation eases off in highlights so
// sunlit surfaces do not go neon; a pixel past white is scaled by its brightest channel, keeping its hue.
static const char *FX_FINAL_SRC = FX_PRECISION
    "uniform sampler2D uScene;\n"
    "uniform sampler2D uAoTex;\n"
    "uniform sampler2D uBloomTex;\n"
    "uniform float uAo, uBloom, uSaturation, uContrast, uVignette;\n"
    "varying vec2 vUv;\n" FX_CREASE
    "void main() {\n"
    "  vec2 uv = vUv;\n"
    "  vec3 c = texture2D(uScene, uv).rgb;\n"
    "  if (uAo > 0.5) c *= crease(c, texture2D(uAoTex, uv).r);\n"
    "  float full = mix(dot(c, vec3(0.2126, 0.7152, 0.0722)), max(c.r, max(c.g, c.b)), 0.75);\n"
    "  c += texture2D(uBloomTex, uv).rgb * uBloom * (1.0 - clamp(full, 0.0, 1.0));\n"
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

// The chain of qualities 1 to 3, the desktop's lighting in fewer passes. One reduced pass works out all of it from
// depth: occlusion, the shadow away from the area's own light, the light of lamps and of what stands close by, and the
// floor's mirror image. They leave in up to three textures at once and share one blur. The first also holds the
// distance they belong to, so the blur and the final upsample read no depth.
#define FX2_AO_REACH 3.0f     // how far occluders count, in FX_AO_RADIUS
#define FX2_BLOOM_WIDE 12.0f  // the wide glow, whose levels hold a quarter of it
#define FX2_CLARITY 0.35f     // local contrast
#define FX2_VIBRANCE 0.12f    // extra saturation for colours that have little
#define FX2_CURVE 0.2f        // S-curve
#define FX2_LIFT 0.16f        // brightens places that are dark all around
#define FX2_SKY 0.18f         // light from above: tops warmer and lighter, undersides and sides cooler and darker
#define FX2_SPLIT 1.0f        // split toning
#define FX2_RIM 0.30f
#define FX2_MIRROR 0.35f       // floor reflections
#define FX2_BOUNCE_REACH 5.0f  // how far bounced light is gathered, in FX_AO_RADIUS
#define FX2_LAMPS 6
#define FX2_HAZE 0.15f

// Distance from depth, 1 / z = x + y * (1 - depth), counted from the far plane: with a tiny near plane (0.001 on the
// logon screen) FX_VIEW's way round loses it in rounding. grain is two steps of a 24-bit depth buffer as a distance,
// nothing with the near plane at 1 and more than a pixel at 0.001: every depth tolerance adds it. sky replaces a fixed
// depth limit, which with such a near plane cut off everything past 8 units.
#define FX2_DEPTH                                                                \
    "uniform vec2 uDepthK;\n"                                                    \
    "float lin(float d) { return 1.0 / (uDepthK.x + uDepthK.y * (1.0 - d)); }\n" \
    "float grain(float z) { return z * z * uDepthK.y * 1.2e-7; }\n"              \
    "bool sky(float d) { return (1.0 - d) * uDepthK.y < 5e-4 * uDepthK.x; }\n"

#define FX2_DEPTH_PACK                                                                                    \
    "vec2 packZ(float z) { float t = z / (z + 8.0) * 255.0; return vec2(floor(t) / 255.0, fract(t)); }\n" \
    "float unpackZ(vec2 v) { float t = min(v.x + v.y / 255.0, 0.9999); return 8.0 * t / (1.0 - t); }\n"

#define FX2_LAMPS_IN                 \
    "uniform highp vec4 uLamp[6];\n" \
    "uniform highp vec3 uLampColor[6];\n"

// Occlusion is ground-truth style (after Jimenez et al. 2016): per slice through the view ray, the horizon on both
// sides and the closed-form cosine-weighted visibility between them; with BOUNCE, what raises a horizon also gives its
// colour. The shadow and the mirror image are marched through the depth buffer. SLICES, STEPS and SHADOW_STEPS come
// from the quality. The 4x4 pattern of angles and offsets is exactly what FX2_BLUR_SRC averages out. Sampled at the
// centre of a depth texel: a reduced pixel's own centre may lie on a corner between four, and the mismatch reads as a
// slope.
static const char *FX2_LIGHT_SRC = FX_PRECISION
    "uniform highp sampler2D uDepth;\n"
    "uniform mediump sampler2D uColor;\n"
    "uniform vec2 uTexel;\n"
    "uniform float uReach, uRadius;\n"  // of the search, of the occlusion
    "uniform vec2 uViewA, uViewB;\n"    // eye xy = (uv * A + B) * z
    "uniform vec3 uUp, uSun;\n"         // eye space
    "uniform float uShadowLength, uBounce, uLampLight;\n" FX2_LAMPS_IN
    "varying vec2 vUv;\n"
    "layout(location = 0) out vec4 oSeen;\n"   // occlusion, shadow, distance
    "layout(location = 1) out vec4 oLight;\n"  // light to add (root of its half), how far up the surface faces
    "#ifdef MIRROR\n"
    "layout(location = 2) out vec4 oMirror;\n"
    "#endif\n" FX2_DEPTH FX2_DEPTH_PACK
    "vec3 eye(vec2 uv, float z) { return vec3((uv * uViewA + uViewB) * z, -z); }\n"
    "vec2 screen(vec3 p) { return (p.xy / -p.z - uViewB) / uViewA; }\n"
    "vec3 at(vec2 uv) { return eye(uv, lin(texture2D(uDepth, uv).r)); }\n"
    "bool outside(vec2 uv) { return uv.x < 0.0 || uv.y < 0.0 || uv.x > 1.0 || uv.y > 1.0; }\n"
    "vec3 bounce = vec3(0.0);\n"
    "float horizon(vec2 uv, vec2 dir, float jitter, vec3 p, vec3 v, vec3 n, float low) {\n"
    "  float h = low;\n"
    "#ifdef BOUNCE\n"
    "  float lit = low;\n"
    "#endif\n"
    "  for (int i = 0; i < STEPS; i++) {\n"
    "    float t = (float(i) + jitter) / float(STEPS);\n"
    "    vec2 o = dir * t * t;\n"
    "    o += sign(dir) * uTexel * step(abs(o), uTexel) * step(uTexel * 0.01, abs(dir));\n"
    "    vec2 suv = (floor((uv + o) / uTexel) + 0.5) * uTexel;\n"
    "    if (outside(suv)) break;\n"
    "    vec3 d = at(suv) - p;\n"
    "    float len2 = dot(d, d) + 1e-8;\n"
    "    float fall = clamp(1.0 - len2 / (uRadius * uRadius), 0.0, 1.0);\n"
    "    float inv = inversesqrt(len2), c = dot(d, v) * inv;\n"
    "    h = max(h, mix(low, c, fall));\n"
    "#ifdef BOUNCE\n"
    "    if (c > lit) {\n"
    "      float close = clamp(1.0 - len2 * inv / uReach, 0.0, 1.0);\n"
    "      bounce += texture2D(uColor, suv).rgb * ((c - lit) * clamp(dot(n, d) * inv, 0.0, 1.0) * close);\n"
    "      lit = mix(lit, c, close);\n"
    "    }\n"
    "#endif\n"
    "  }\n"
    "  return h;\n"
    "}\n"
    // Stops behind anything no thicker than a character; softer and fainter with distance from the caster.
    "float shadow(vec3 p, vec3 n, float z, float jitter) {\n"
    "  float facing = dot(n, uSun), shade = 0.0;\n"
    "  if (facing <= 0.02) return 1.0;\n"
    "  p += n * 0.0025 * z;\n"
    "  float rough = 0.0015 * z + grain(z);\n"
    "  for (int i = 0; i < SHADOW_STEPS; i++) {\n"
    "    float t = (float(i) + jitter) / float(SHADOW_STEPS);\n"
    "    t *= 0.35 + 0.65 * t;\n"
    "    vec3 q = p + uSun * (uShadowLength * t + 0.01);\n"
    "    if (q.z > -1e-4) break;\n"
    "    vec2 uv = screen(q);\n"
    "    if (outside(uv)) break;\n"
    "    float behind = -q.z - lin(texture2D(uDepth, uv).r);\n"
    "    if (behind > rough && behind < 0.55 + 0.3 * t) {\n"
    "      vec2 edge = smoothstep(vec2(0.0), vec2(0.04), min(uv, 1.0 - uv));\n"
    "      shade = max(shade, (1.0 - t * t) * edge.x * edge.y);\n"
    "    }\n"
    "  }\n"
    "  return 1.0 - shade * smoothstep(0.02, 0.25, facing);\n"
    "}\n"
    "#ifdef MIRROR\n"
    // On level ground only; a is how much of it to show.
    "vec4 mirror(vec3 p, vec3 n, float z, float jitter) {\n"
    "  float level = smoothstep(0.96, 0.995, dot(n, uUp));\n"
    "  if (level <= 0.0) return vec4(0.0);\n"
    "  vec3 v = normalize(p), r = reflect(v, uUp);\n"
    "  float last = 0.0;\n"
    "  for (int i = 0; i < 20; i++) {\n"
    "    float t = (float(i) + jitter) / 20.0;\n"
    "    t = 0.03 + 3.0 * t * t;\n"
    "    vec3 q = p + r * t;\n"
    "    vec2 uv = screen(q);\n"
    "    if (q.z > -0.05 || outside(uv)) break;\n"
    "    float behind = -q.z - lin(texture2D(uDepth, uv).r);\n"
    "    if (behind > grain(z) && behind < 0.25 + t - last) {\n"
    "      vec2 edge = smoothstep(vec2(0.0), vec2(0.08), min(uv, 1.0 - uv));\n"
    "      float fresnel = 0.35 + 0.65 * pow(1.0 - clamp(-dot(v, uUp), 0.0, 1.0), 3.0);\n"
    "      float a = (1.0 - t / 3.03) * edge.x * edge.y * level * fresnel;\n"
    "      return vec4(texture2D(uColor, uv).rgb * a, a);\n"
    "    }\n"
    "    last = t;\n"
    "  }\n"
    "  return vec4(0.0);\n"
    "}\n"
    "#endif\n"
    "void main() {\n"
    // The quarter keeps rounding from choosing between two texels: vUv / uTexel is a whole number at half size.
    "  vec2 uv = (floor(vUv / uTexel + 0.25) + 0.5) * uTexel;\n"
    "  float d = texture2D(uDepth, uv).r;\n"
    "#ifdef MIRROR\n"
    "  oMirror = vec4(0.0);\n"
    "#endif\n"
    "  if (sky(d)) { oSeen = vec4(0.625, 1.0, 1.0, 1.0); oLight = vec4(0.0, 0.0, 0.0, 1.0); return; }\n"
    "  float z = lin(d);\n"
    "  vec3 p = eye(uv, z);\n"
    // Neighbours further apart where depth is too coarse for one pixel. Past the border a tap repeats the last pixel.
    "  vec2 t = uTexel * clamp(ceil(grain(z) / (0.15 * z * uViewA.x * uTexel.x)), 1.0, 8.0);\n"
    "  vec3 r = at(uv + vec2(t.x, 0.0)); vec3 l = at(uv - vec2(t.x, 0.0));\n"
    "  vec3 u = at(uv + vec2(0.0, t.y)); vec3 b = at(uv - vec2(0.0, t.y));\n"
    "  bool right = uv.x < t.x || (uv.x < 1.0 - t.x && abs(r.z - p.z) < abs(p.z - l.z));\n"
    "  bool up = uv.y < t.y || (uv.y < 1.0 - t.y && abs(u.z - p.z) < abs(p.z - b.z));\n"
    "  vec3 dx = right ? r - p : p - l;\n"
    "  vec3 dy = up ? u - p : p - b;\n"
    "  vec3 n = normalize(cross(dx, dy));\n"
    "  vec3 v = normalize(-p);\n"
    "  if (dot(n, v) < 0.0) n = -n;\n"
    "  p += n * grain(z);\n"
    "  float radius = clamp(uReach / (z * uViewA.x), 6.0 * uTexel.x, 0.15);\n"
    "  vec2 toUv = radius * vec2(1.0, uViewA.x / uViewA.y);\n"
    "  vec2 cell = mod(floor(gl_FragCoord.xy), 4.0);\n"
    "  float turn = (mod(cell.x + cell.y, 4.0) * 4.0 + cell.x + 0.5) / 16.0;\n"
    "  float first = (mod(cell.y - cell.x + 4.0, 4.0) * 4.0 + mod(cell.y + 2.0 * cell.x, 4.0) + 0.5) / 16.0;\n"
    "  float seen = 0.0, jitter = first;\n"
    "  for (int s = 0; s < SLICES; s++) {\n"
    "    float phi = (float(s) + turn) / float(SLICES) * 3.14159265;\n"
    "    vec3 dir = vec3(cos(phi), sin(phi), 0.0);\n"
    "    vec3 along = dir - v * dot(dir, v);\n"
    "    vec3 axis = normalize(cross(dir, v));\n"
    "    vec3 pn = n - axis * dot(n, axis);\n"
    "    float pl = max(length(pn), 1e-4);\n"
    "    float cn = clamp(dot(pn, v) / pl, -1.0, 1.0);\n"
    "    float gam = (dot(along, pn) < 0.0 ? -1.0 : 1.0) * acos(cn);\n"
    "    float sn = sin(gam);\n"
    "    float hp = horizon(uv, dir.xy * toUv, jitter, p, v, n, -sn);\n"               // cos(gam + pi/2)
    "    float hm = horizon(uv, -dir.xy * toUv, fract(jitter + 0.5), p, v, n, sn);\n"  // cos(gam - pi/2)
    "    float a = 2.0 * acos(clamp(hp, -1.0, 1.0));\n"
    "    float c = -2.0 * acos(clamp(hm, -1.0, 1.0));\n"
    "    seen += pl * 0.25 * (2.0 * cn + (a + c) * sn - cos(a - gam) - cos(c - gam));\n"
    "    jitter = fract(jitter + 0.382);\n"
    "  }\n"
    "  seen /= float(SLICES);\n"
    // The game lights corners only and blends across the face; a lamp's pool on a large tile is lost.
    "  vec3 pool = vec3(0.0);\n"
    "  for (int i = 0; i < 6; i++) {\n"
    "    float reach = uLamp[i].w;\n"
    "    if (reach <= 0.0) break;\n"
    "    vec3 to = uLamp[i].xyz - p;\n"
    "    float dist = max(length(to), 1e-4), fall = clamp(1.0 - dist / reach, 0.0, 1.0);\n"
    "    pool += uLampColor[i] * (fall * fall * clamp(dot(n, to) / dist * 0.75 + 0.25, 0.0, 1.0));\n"
    "  }\n"
    "  vec3 add = pool * uLampLight * mix(0.5, 1.0, clamp(seen, 0.0, 1.0)) + bounce * (uBounce / float(SLICES));\n"
    // One slice alone can pass 1: room for it, or the average over the pattern comes out too dark.
    "  oSeen = vec4(seen * 0.625, shadow(p, n, z, first), packZ(z));\n"
    "  oLight = vec4(sqrt(min(add * 0.5, 1.0)), 0.5 + 0.5 * dot(n, uUp));\n"
    "#ifdef MIRROR\n"
    "  oMirror = mirror(p, n, z, first);\n"
    "#endif\n"
    "}\n";

// A period of four pixels, ends at half weight: along both axes it cancels the 4x4 pattern. Whole texels, because
// packed depth cannot be filtered. The slope towards both sides keeps a floor seen at an angle in the average.
static const char *FX2_BLUR_SRC = FX_PRECISION
    "uniform highp sampler2D uTex;\n"
    "uniform mediump sampler2D uLight, uMirror;\n"
    "uniform vec2 uStep;\n"
    "varying vec2 vUv;\n"
    "layout(location = 0) out vec4 oSeen;\n"
    "layout(location = 1) out vec4 oLight;\n"
    "#ifdef MIRROR\n"
    "layout(location = 2) out vec4 oMirror;\n"
    "#endif\n" FX2_DEPTH FX2_DEPTH_PACK
    "void main() {\n"
    "  vec2 u1 = vUv - uStep * 2.0, u2 = vUv - uStep, u3 = vUv + uStep, u4 = vUv + uStep * 2.0;\n"
    "  vec4 c = texture2D(uTex, vUv);\n"
    "  vec4 m1 = texture2D(uTex, u2); vec4 p1 = texture2D(uTex, u3);\n"
    "  vec4 m2 = texture2D(uTex, u1); vec4 p2 = texture2D(uTex, u4);\n"
    "  float z = unpackZ(c.ba);\n"
    "  vec4 dz = vec4(unpackZ(m2.ba), unpackZ(m1.ba), unpackZ(p1.ba), unpackZ(p2.ba)) - z;\n"
    "  float slope = abs(dz.y) < abs(dz.z) ? -dz.y : dz.z;\n"
    "  vec4 off = abs(dz - slope * vec4(-2.0, -1.0, 1.0, 2.0));\n"
    "  vec4 w = vec4(0.5, 1.0, 1.0, 0.5) * clamp(1.5 - off / (z * 0.012 + 0.01 + grain(z)), 0.0, 1.0);\n"
    "  float total = 1.0 / (1.0 + dot(w, vec4(1.0)));\n"
    "  vec2 sum = c.rg + w.x * m2.rg + w.y * m1.rg + w.z * p1.rg + w.w * p2.rg;\n"
    "  oSeen = vec4(sum * total, c.ba);\n"
    "  oLight = (texture2D(uLight, vUv) + w.x * texture2D(uLight, u1) + w.y * texture2D(uLight, u2)\n"
    "          + w.z * texture2D(uLight, u3) + w.w * texture2D(uLight, u4)) * total;\n"
    "#ifdef MIRROR\n"
    "  oMirror = (texture2D(uMirror, vUv) + w.x * texture2D(uMirror, u1) + w.y * texture2D(uMirror, u2)\n"
    "           + w.z * texture2D(uMirror, u3) + w.w * texture2D(uMirror, u4)) * total;\n"
    "#endif\n"
    "}\n";

// The air around lamps: the integral of 1 / distance^2 to each along the ray, up to the surface, so a lamp behind a
// wall does not glow through it. Added to the finest bloom level, which is soft enough for it and an eighth of the
// size.
static const char *FX2_GLOW_SRC = FX_PRECISION
    "uniform highp sampler2D uDepth;\n"
    "uniform vec2 uViewA, uViewB;\n"
    "uniform float uGlow;\n" FX2_LAMPS_IN "varying vec2 vUv;\n" FX2_DEPTH
    "void main() {\n"
    "  vec3 ray = vec3(vUv * uViewA + uViewB, -1.0);\n"
    "  float len = length(ray), far = lin(texture2D(uDepth, vUv).r) * len;\n"
    "  ray /= len;\n"
    "  vec3 air = vec3(0.0);\n"
    "  for (int i = 0; i < 6; i++) {\n"
    "    float reach = uLamp[i].w;\n"
    "    if (reach <= 0.0) break;\n"
    "    float along = dot(uLamp[i].xyz, ray);\n"
    "    float miss = max(length(uLamp[i].xyz - ray * along), 0.02 * reach);\n"
    "    if (miss > reach) continue;\n"
    "    float edge = 1.0 - miss / reach;\n"
    "    air += uLampColor[i] * ((atan((far - along) / miss) + atan(along / miss)) / miss * edge * edge * 0.06 * "
    "reach);\n"
    "  }\n"
    "  gl_FragColor = vec4(air / (1.0 + max(air.r, max(air.g, air.b))) * uGlow, 1.0);\n"
    "}\n";

// The scene at a quarter size, its bright part (as FX_BRIGHT_SRC picks it) as a mask in alpha: the tight glow, the
// first bloom level and the wide average all start from it. From here on samplers ask for mediump: without a precision
// they are lowp, which promises 8 bits, and the glow's levels have 10.
static const char *FX2_QUARTER_SRC = FX_PRECISION
    "uniform mediump sampler2D uTex, uSolid;\n"
    "uniform vec2 uOff;\n"
    "uniform float uThreshold;\n"
    "varying vec2 vUv;\n" FX_LEVEL
    "vec3 block(sampler2D t) {\n"
    "  return 0.25 * (texture2D(t, vUv - uOff).rgb + texture2D(t, vUv + uOff).rgb\n"
    "       + texture2D(t, vUv + uOff * vec2(1.0, -1.0)).rgb + texture2D(t, vUv + uOff * vec2(-1.0, 1.0)).rgb);\n"
    "}\n"
    "void main() {\n"
    "  vec3 c = block(uTex);\n"
    "  float mask = smoothstep(uThreshold, uThreshold + max(1.0 - uThreshold, 0.2), level(c));\n"
    "#ifdef SOLID\n"
    // Fire and magic are lights in their own right, unless colourless: that is mostly see-through frost.
    "  vec3 o = block(uSolid), ratio = (c + 0.004) / (o + 0.004);\n"
    "  vec3 added = max(c - o * clamp(min(ratio.r, min(ratio.g, ratio.b)), 0.0, 1.0), 0.0);\n"
    "  float most = max(added.r, max(added.g, added.b));\n"
    "  float pure = 1.0 - min(added.r, min(added.g, added.b)) / (most + 1e-3);\n"
    "  mask = max(mask, 0.6 * smoothstep(0.12, 0.6, most) * smoothstep(0.1, 0.5, pure));\n"
    "#endif\n"
    "  gl_FragColor = vec4(c, mask);\n"
    "}\n";

// Halving: the centre and four diagonals (dual filtering, after Bjorge 2015). uMasked weighs each tap by the bright
// mask for the first bloom level. The scene stops at white, so a lamp and a white wall look the same: what is fully in
// the mask counts four times, as the light it stands for would. The level is stored at a quarter of its strength for
// that.
static const char *FX2_DOWN_SRC = FX_PRECISION
    "uniform mediump sampler2D uTex;\n"
    "uniform vec2 uOff;\n"
    "uniform float uMasked;\n"
    "varying vec2 vUv;\n"
    "vec3 tap(vec2 o) {\n"
    "  vec4 c = texture2D(uTex, vUv + uOff * o);\n"
    "  float m = c.a * c.a;\n"
    "  return c.rgb * mix(1.0, c.a * (0.25 + 0.75 * m * m), uMasked);\n"
    "}\n"
    "void main() {\n"
    "  vec3 c = tap(vec2(0.0)) * 4.0 + tap(vec2(-1.0)) + tap(vec2(1.0)) + tap(vec2(1.0, -1.0)) + tap(vec2(-1.0, "
    "1.0));\n"
    "  gl_FragColor = vec4(c / 8.0, 1.0);\n"
    "}\n";

// Doubling, blended over the level above it by uMix.
static const char *FX2_UP_SRC = FX_PRECISION
    "uniform mediump sampler2D uTex;\n"
    "uniform vec2 uOff;\n"
    "uniform float uMix;\n"
    "varying vec2 vUv;\n"
    "vec3 tap(float x, float y) { return texture2D(uTex, vUv + uOff * vec2(x, y)).rgb; }\n"
    "void main() {\n"
    "  vec3 c = tap(-1.0, 0.0) + tap(1.0, 0.0) + tap(0.0, -1.0) + tap(0.0, 1.0)\n"
    "         + 2.0 * (tap(-0.5, -0.5) + tap(0.5, -0.5) + tap(-0.5, 0.5) + tap(0.5, 0.5));\n"
    "  gl_FragColor = vec4(c / 12.0, uMix);\n"
    "}\n";

// Everything that needs the full size, in one pass. smoothEdges follows the idea of FXAA (Lottes 2009). RELIEF, RIM,
// HAZE, MIRROR and SOLID come from the quality. In order: edge anti-aliasing on the raw scene, the lighting (a
// depth-aware upsample), local contrast against the wide average, haze, rim, bloom, the grade of FX_FINAL_SRC with
// vibrance, an S-curve and split toning, and dithering last. With SOLID, smoke, fire and beams are taken off the scene
// first and put back over the lit world; without it near-white pixels, mostly such light, are spared the shading.
static const char *FX2_FINAL_SRC = FX_PRECISION
    "uniform mediump sampler2D uScene;\n"
    "uniform highp sampler2D uDepth;\n"
    "uniform highp sampler2D uAoTex;\n"
    "uniform mediump sampler2D uQuarter;\n"
    "uniform mediump sampler2D uBloomTex;\n"
    "uniform mediump sampler2D uWide;\n"
    "uniform mediump sampler2D uLight, uMirrorTex, uSolid;\n"
    "uniform vec2 uSunDir;\n"  // towards it, on screen
    "uniform vec3 uSunColor;\n"
    "uniform float uShade, uRelief, uMirror;\n"
    "uniform vec2 uTexel;\n"
    "uniform vec4 uAoSize;\n"
    "uniform float uStrength, uBloom, uBloomWide, uSaturation, uContrast, uVignette, uClarity, uVibrance, uCurve, "
    "uSplit;\n"
    "uniform float uRim, uHaze, uSky, uLift;\n"
    "varying vec2 vUv;\n" FX2_DEPTH FX2_DEPTH_PACK FX_CREASE
    "float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }\n"
    "vec3 smoothEdges(vec3 c) {\n"
    "  float nw = luma(texture2D(uScene, vUv + uTexel * vec2(-0.5, 0.5)).rgb);\n"
    "  float ne = luma(texture2D(uScene, vUv + uTexel * vec2(0.5, 0.5)).rgb);\n"
    "  float sw = luma(texture2D(uScene, vUv + uTexel * vec2(-0.5, -0.5)).rgb);\n"
    "  float se = luma(texture2D(uScene, vUv + uTexel * vec2(0.5, -0.5)).rgb);\n"
    "  float m = luma(c);\n"
    "  float lo = min(m, min(min(nw, ne), min(sw, se)));\n"
    "  float hi = max(m, max(max(nw, ne), max(sw, se)));\n"
    "  if (hi - lo < max(0.04, hi * 0.12)) return c;\n"
    "  vec2 g = vec2(ne + se - nw - sw, nw + ne - sw - se);\n"
    "  vec2 t = vec2(-g.y, g.x);\n"  // along the edge
    "  t *= min(1.0 / (min(abs(t.x), abs(t.y)) + 0.06 * (nw + ne + sw + se) + 0.01), 8.0 / max(max(abs(t.x), "
    "abs(t.y)), 1e-4));\n"
    "  t *= uTexel;\n"
    "  vec3 near = 0.5 * (texture2D(uScene, vUv - t * 0.17).rgb + texture2D(uScene, vUv + t * 0.17).rgb);\n"
    "  vec3 far = 0.5 * near + 0.25 * (texture2D(uScene, vUv - t * 0.5).rgb + texture2D(uScene, vUv + t * 0.5).rgb);\n"
    "  float lf = luma(far);\n"
    "  return lf < lo || lf > hi ? near : far;\n"
    "}\n"
    "vec2 seen;\n"
    "vec4 light;\n"
    "#ifdef MIRROR\n"
    "vec4 mirror;\n"
    "#endif\n"
    "void lighting(float z) {\n"
    "  vec2 q = vUv * uAoSize.xy - 0.5;\n"
    "  vec2 f = fract(q);\n"
    "  vec2 o = (floor(q) + 0.5) * uAoSize.zw;\n"
    "  vec2 ob = o + vec2(uAoSize.z, 0.0), oc = o + vec2(0.0, uAoSize.w), od = o + uAoSize.zw;\n"
    "  vec4 a = texture2D(uAoTex, o), b = texture2D(uAoTex, ob);\n"
    "  vec4 c = texture2D(uAoTex, oc), d = texture2D(uAoTex, od);\n"
    "  vec4 dz = abs(vec4(unpackZ(a.ba), unpackZ(b.ba), unpackZ(c.ba), unpackZ(d.ba)) - z);\n"
    "  vec4 w = vec4((1.0 - f.x) * (1.0 - f.y), f.x * (1.0 - f.y), (1.0 - f.x) * f.y, f.x * f.y) + 0.01;\n"
    "  w /= dz / (z * 0.01 + grain(z)) + 0.05;\n"
    "  w /= dot(w, vec4(1.0));\n"
    "  seen = a.rg * w.x + b.rg * w.y + c.rg * w.z + d.rg * w.w;\n"
    "  light = texture2D(uLight, o) * w.x + texture2D(uLight, ob) * w.y + texture2D(uLight, oc) * w.z\n"
    "        + texture2D(uLight, od) * w.w;\n"
    "#ifdef MIRROR\n"
    "  mirror = texture2D(uMirrorTex, o) * w.x + texture2D(uMirrorTex, ob) * w.y + texture2D(uMirrorTex, oc) * w.z\n"
    "         + texture2D(uMirrorTex, od) * w.w;\n"
    "#endif\n"
    "}\n"
    "void main() {\n"
    "  vec3 raw = texture2D(uScene, vUv).rgb;\n"
    "  vec3 c = smoothEdges(raw);\n"
    "  float before = max(c.r, max(c.g, c.b));\n"
    "  float d = texture2D(uDepth, vUv).r;\n"
    "  float z = lin(d);\n"
    "  vec3 wide = texture2D(uWide, vUv).rgb;\n"
    "  float solid = sky(d) ? 0.0 : 1.0;\n"
    "#if defined(RIM) || defined(RELIEF)\n"
    "  vec2 e = uSunDir * max(1.0, 1.0 / (uTexel.y * 640.0)) * uTexel;\n"
    "  float gap = lin(texture2D(uDepth, vUv + e).r) - z;\n"
    "#endif\n"
    "  vec3 over = vec3(0.0);\n"
    "  if (solid > 0.5) {\n"
    "#ifdef SOLID\n"
    // With O the solid world and F the finished scene, F >= through * O in every channel: the rest was added.
    "    vec3 world = texture2D(uSolid, vUv).rgb, ratio = (raw + 0.004) / (world + 0.004);\n"
    "    over = max(raw - world * clamp(min(ratio.r, min(ratio.g, ratio.b)), 0.0, 1.0), 0.0);\n"
    "    c = max(c - over, 0.0);\n"
    "#endif\n"
    "    lighting(z);\n"
    // Never quite black: these surfaces are painted, not lit from nowhere else.
    "    float ao = 0.2 + 0.8 * pow(max(min(seen.x / 0.625, 1.0), 1e-4), uStrength), shadow = seen.y;\n"
    "#ifndef SOLID\n"
    "    float spare = smoothstep(0.88, 1.0, luma(c));\n"
    "    ao = mix(ao, 1.0, spare);\n"
    "    shadow = mix(shadow, 1.0, spare);\n"
    "#endif\n"
    // The game paints its own shadow under a character: darker than around it in every channel alike, unlike a surface
    // of another colour (doubled, as the wide average has the shadow in it). Mostly the darker of the three counts, as
    // all multiplied leave a black hole.
    "    vec3 rel = c / (wide + 0.01);\n"
    "    float painted = clamp(1.0 - 2.0 * (1.0 - max(rel.r, max(rel.g, rel.b))), 0.3, 1.0);\n"
    "    ao = min(ao / painted, 1.0) * mix(1.0, max(ao, painted), 0.3);\n"
    "    vec3 paint = c, closed = crease(c, ao);\n"
    "    vec3 shade = min(mix(vec3(0.34, 0.38, 0.52), vec3(1.0), 1.0 - (1.0 - shadow) * uShade) / painted, 1.0);\n"
    "#ifdef RELIEF\n"
    // The painted texture as a height map, lit from the light's side of the screen.
    "    float slope = luma(texture2D(uSolid, vUv - e).rgb - texture2D(uSolid, vUv + e).rgb);\n"
    "    float even = 1.0 - smoothstep(0.004, 0.012, (abs(gap) - grain(z)) / z);\n"
    "    c *= 1.0 + uRelief * even * clamp(slope * 2.2 / (luma(paint) + 0.12), -0.45, 0.6);\n"
    "#endif\n"
    "    c *= min(closed, shade) * mix(vec3(1.0), max(closed, shade), 0.3);\n"
    "    c *= 1.0 + uSky * (mix(vec3(-0.8, -0.55, -0.25), vec3(0.35, 0.3, 0.2), smoothstep(-0.1, 1.0, light.a * 2.0 - "
    "1.0)));\n"
    // Less where it is bright already, in any one channel too: snow and orange metal would lose their texture.
    "    float full = mix(luma(paint), max(paint.r, max(paint.g, paint.b)), 0.75);\n"
    "    c += light.rgb * light.rgb * 2.0 * (paint + 0.03) * (1.0 - 0.9 * smoothstep(0.35, 0.95, full));\n"
    "#ifdef MIRROR\n"
    "    c = mix(c, c * 0.6 + mirror.rgb / max(mirror.a, 1e-3) * (0.35 + luma(paint)), mirror.a * uMirror);\n"
    "#endif\n"
    "    c += over;\n"
    "  }\n"
    "  float l = luma(c);\n"
    "  c *= 1.0 + uLift * (1.0 - smoothstep(0.0, 0.45, luma(wide)));\n"
    "  float detail = clamp(l - luma(wide), -0.3, 0.3);\n"
    "  c *= 1.0 + uClarity * detail * 4.0 * (1.0 - l) * l / (l + 0.05);\n"
    "#ifdef HAZE\n"
    "  c = mix(c, wide + 0.02, uHaze * solid * smoothstep(0.35, 1.0, z * uDepthK.x));\n"
    "#endif\n"
    "#ifdef RIM\n"
    // Open space behind an edge that faces the light lights it, a nearer surface shades what is right behind it.
    "  float edge = z * 0.01 + 0.05 + grain(z);\n"
    "  c += (c + 0.08) * (wide * 0.5 + 0.5) * uSunColor * (uRim * solid * smoothstep(edge, edge * 3.0, gap) * (1.0 - "
    "l));\n"
    "  c *= 1.0 - uRim * 0.6 * smoothstep(edge, edge * 3.0, -gap);\n"
    "#endif\n"
    "  vec4 q = texture2D(uQuarter, vUv);\n"
    "  vec3 glow = texture2D(uBloomTex, vUv).rgb * uBloomWide;\n"
    "  glow = q.rgb * q.a * 0.4 + glow / (1.0 + 0.6 * max(glow.r, max(glow.g, glow.b)));\n"
    "  float peak = max(c.r, max(c.g, c.b));\n"
    "  c += glow * uBloom * (1.0 - clamp(mix(luma(c), peak, 0.75), 0.0, 1.0));\n"
    "  c = max((c - 0.5) * uContrast + 0.5, 0.0);\n"
    // The nearer to full a pixel was, the less it is brightened, so what was darker beside it stays darker.
    "  peak = max(c.r, max(c.g, c.b));\n"
    "  float held = 1.0 + before * before * before * before * max(peak / (before + 0.01) - 1.0, 0.0);\n"
    "  c /= max(held, peak);\n"
    "  c = mix(c, c * c * (3.0 - 2.0 * c), uCurve);\n"
    "  float g = luma(c);\n"
    "  peak = max(c.r, max(c.g, c.b));\n"
    "  float chroma = (peak - min(c.r, min(c.g, c.b))) / (peak + 0.01);\n"
    "  c = max(mix(vec3(g), c, mix(uSaturation + uVibrance * (1.0 - chroma), 1.0, smoothstep(0.6, 1.0, g))), 0.0);\n"
    "  c += uSplit * g * (1.0 - g) * mix(vec3(-0.045, 0.0, 0.06), vec3(0.06, 0.02, -0.05), smoothstep(0.15, 0.75, "
    "g));\n"
    "  c *= 1.0 - uVignette * smoothstep(0.35, 1.0, length(vUv - 0.5) * 1.4142);\n"
    "  float noise = fract(52.9829189 * fract(dot(floor(vUv / uTexel) + 0.5, vec2(0.06711056, 0.00583715))));\n"
    "  gl_FragColor = vec4(c + (noise - 0.5) / 255.0, 1.0);\n"
    "}\n";

// Enlarging along edges instead of across them (the idea and tap layout of AMD FSR 1 EASU, own code): twelve taps under
// a Catmull-Rom kernel, stretched along the local edge as far as the structure tensor of the four nearest pixels says
// there is one, and held to those pixels' range so its negative lobes do not ring. uSharp takes the place of the CAS
// pass.
static const char *UPSCALE_SRC = FX_PRECISION
    "uniform sampler2D uTex;\n"
    "uniform vec2 uTexel;\n"
    "uniform float uSharp;\n"
    "varying vec2 vUv;\n"
    "vec2 origin, frac, axis, scale;\n"
    "vec4 sum;\n"
    "vec3 tap(float x, float y) { return texture2D(uTex, origin + uTexel * vec2(x, y)).rgb; }\n"
    "float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }\n"
    "void add(vec3 c, float x, float y) {\n"
    "  vec2 d = vec2(x, y) - frac;\n"
    "  d = vec2(dot(d, axis), dot(d, vec2(-axis.y, axis.x))) * scale;\n"
    "  float r = min(length(d), 2.0);\n"
    "  float w = r < 1.0 ? (1.5 * r - 2.5) * r * r + 1.0 : ((2.5 - 0.5 * r) * r - 4.0) * r + 2.0;\n"
    "  sum += vec4(c * w, w);\n"
    "}\n"
    "vec3 tensor(float x0, float x1, float y0, float y1, float w) {\n"
    "  vec2 g = vec2(x1 - x0, y1 - y0);\n"
    "  return vec3(g.x * g.x, g.x * g.y, g.y * g.y) * w;\n"
    "}\n"
    "void main() {\n"
    "  vec2 p = vUv / uTexel - 0.5;\n"
    "  frac = fract(p);\n"
    "  origin = (floor(p) + 0.5) * uTexel;\n"
    "  vec3 b = tap(0.0, -1.0), c = tap(1.0, -1.0);\n"
    "  vec3 e = tap(-1.0, 0.0), f = tap(0.0, 0.0), g = tap(1.0, 0.0), h = tap(2.0, 0.0);\n"
    "  vec3 i = tap(-1.0, 1.0), j = tap(0.0, 1.0), k = tap(1.0, 1.0), l = tap(2.0, 1.0);\n"
    "  vec3 n = tap(0.0, 2.0), o = tap(1.0, 2.0);\n"
    "  float lf = luma(f), lg = luma(g), lj = luma(j), lk = luma(k);\n"
    "  vec3 t = tensor(luma(e), lg, luma(b), lj, (1.0 - frac.x) * (1.0 - frac.y))\n"
    "         + tensor(lf, luma(h), luma(c), lk, frac.x * (1.0 - frac.y))\n"
    "         + tensor(luma(i), lk, lf, luma(n), (1.0 - frac.x) * frac.y)\n"
    "         + tensor(lj, luma(l), lg, luma(o), frac.x * frac.y);\n"
    "  float diff = t.x - t.z;\n"
    "  float root = sqrt(diff * diff + 4.0 * t.y * t.y);\n"
    "  axis = vec2(diff + root, 2.0 * t.y);\n"  // across the edge
    "  if (diff < 0.0) axis = vec2(2.0 * t.y, root - diff);\n"
    "  float len = length(axis);\n"
    "  axis = len > 1e-6 ? axis / len : vec2(1.0, 0.0);\n"
    "  float edge = root / (t.x + t.z + 1e-3) * smoothstep(0.0005, 0.01, t.x + t.z);\n"
    "  scale = vec2(1.0 + 0.15 * edge, 1.0 - 0.5 * edge);\n"
    "  sum = vec4(0.0);\n"
    "  add(b, 0.0, -1.0); add(c, 1.0, -1.0);\n"
    "  add(e, -1.0, 0.0); add(f, 0.0, 0.0); add(g, 1.0, 0.0); add(h, 2.0, 0.0);\n"
    "  add(i, -1.0, 1.0); add(j, 0.0, 1.0); add(k, 1.0, 1.0); add(l, 2.0, 1.0);\n"
    "  add(n, 0.0, 2.0); add(o, 1.0, 2.0);\n"
    "  vec3 lo = min(min(f, g), min(j, k)), hi = max(max(f, g), max(j, k));\n"
    "  vec3 r = clamp(sum.rgb / sum.a, lo, hi);\n"
    "  vec3 mean = (b + c + e + h + i + l + n + o) * 0.0625 + (f + g + j + k) * 0.125;\n"
    "  vec3 room = 0.25 * uSharp * (hi - lo);\n"
    "  gl_FragColor = vec4(clamp(r + (r - mean) * uSharp, max(lo - room, 0.0), min(hi + room, 1.0)), 1.0);\n"
    "}\n";

// Column-major glFrustum-style matrix to l, r, b, t, near, far; 0 for anything else (ortho, identity, mirrored).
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

// Clears the bound framebuffer to transparent, far and stencil 0 whatever masks and scissor the game has set.
static void clear_bound(GLbitfield what) {
    // Defaults for what a failed query leaves untouched, so nothing uninitialised is replayed below.
    GLboolean cmask[4] = {GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE}, dmask = GL_TRUE, scissor = glIsEnabled(GL_SCISSOR_TEST);
    GLint smask = 0xFF, smask_back = 0xFF, sclear = 0;
    GLfloat ccol[4] = {0.0f, 0.0f, 0.0f, 0.0f}, dclear = 1.0f;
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
    glClear(what);
    glClearColor(ccol[0], ccol[1], ccol[2], ccol[3]);
    glClearDepthf(dclear);
    glClearStencil(sclear);
    glStencilMaskSeparate(GL_FRONT, (GLuint)smask);
    glStencilMaskSeparate(GL_BACK, (GLuint)smask_back);
    glDepthMask(dmask);
    glColorMask(cmask[0], cmask[1], cmask[2], cmask[3]);
    if (scissor) glEnable(GL_SCISSOR_TEST);
}

// (Re)allocates a colour texture + depth/stencil renderbuffer behind one framebuffer. The framebuffer
// name never changes, so what gl4es holds stays valid across a resize. A change of the depth's kind alone keeps the
// colour: the game does not redraw every pixel, so what it drew before must survive the effects going on or off.
static int target_resize(target_t *t, int w, int h, int kind) {
    GLint prev_fbo = 0, prev_tex = 0, prev_rb = 0;
    int keep = t->w == w && t->h == h && t->kind != TARGET_COLOR10 && kind != TARGET_COLOR10;
    t->w = t->h = 0;  // until it is known to be complete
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
    if (keep)
        ;  // same size and format
    else if (kind == TARGET_COLOR10 && g.fx_es3)
        glTexImage2D(GL_TEXTURE_2D, 0, 0x8059 /* GL_RGB10_A2 */, w, h, 0, GL_RGBA,
                     0x8368 /* GL_UNSIGNED_INT_2_10_10_10_REV */, NULL);
    else
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    glBindFramebuffer(GL_FRAMEBUFFER, t->fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t->tex, 0);
    if (kind == TARGET_DEPTH_RB) {
        if (!t->depth) glGenRenderbuffers(1, &t->depth);
        glBindRenderbuffer(GL_RENDERBUFFER, t->depth);
        glRenderbufferStorage(GL_RENDERBUFFER, g.packed_ds ? GL_DEPTH24_STENCIL8_OES : GL_DEPTH_COMPONENT16, w, h);
        if (t->dtex) {
            // The effects went off in the middle of a game: some drivers refuse the mix with the depth texture still
            // attached.
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, 0, 0);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_STENCIL_ATTACHMENT, GL_TEXTURE_2D, 0, 0);
            glDeleteTextures(1, &t->dtex);
            t->dtex = 0;
        }
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, t->depth);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_STENCIL_ATTACHMENT, GL_RENDERBUFFER, g.packed_ds ? t->depth : 0);
    } else if (kind == TARGET_DEPTH_TEX) {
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
        if (t->depth) glDeleteRenderbuffers(1, &t->depth);
        t->depth = 0;
    }
    GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    // New storage holds anything, and the game or an effect may read a pixel nothing has drawn yet.
    if (status == GL_FRAMEBUFFER_COMPLETE && (kind == TARGET_DEPTH_RB || kind == TARGET_DEPTH_TEX))
        clear_bound((keep ? 0 : GL_COLOR_BUFFER_BIT) | GL_DEPTH_BUFFER_BIT | GL_STENCIL_BUFFER_BIT);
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
    for (int i = 0; i < 2; i++)
        if (t->more[i]) glDeleteTextures(1, &t->more[i]);
    memset(t, 0, sizeof *t);
}

// Further colour textures of the same size, all written by one pass (ES 3).
static int target_more(target_t *t, int count) {
    static const GLenum all[] = {GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT0 + 1, GL_COLOR_ATTACHMENT0 + 2};
    GLint prev_fbo = 0, prev_tex = 0;
    glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prev_fbo);
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &prev_tex);
    glBindFramebuffer(GL_FRAMEBUFFER, t->fbo);
    for (int i = 0; i < count; i++) {
        if (!t->more[i]) glGenTextures(1, &t->more[i]);
        glBindTexture(GL_TEXTURE_2D, t->more[i]);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, t->w, t->h, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
        glFramebufferTexture2D(GL_FRAMEBUFFER, all[i + 1], GL_TEXTURE_2D, t->more[i], 0);
    }
    g.glDrawBuffers(count + 1, all);
    int ok = glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
    glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prev_fbo);
    glBindTexture(GL_TEXTURE_2D, (GLuint)prev_tex);
    return !drain_errors("lighting target") && ok;
}

static int round_pos(GLint v, float f) { return (int)(v * f + (v < 0 ? -0.5f : 0.5f)); }
// A viewport or scissor may be empty (an empty scissor clips everything): zero stays zero, a real size never
// rounds to nothing. (Targets are never empty: scaled_dim.)
static int round_size(GLsizei v, float f) {
    if (v <= 0) return (int)v;
    int r = (int)(v * f + 0.5f);
    return r < 1 ? 1 : r;
}

// Alpha accumulates as coverage (over), except under additive blending (destination ONE covers nothing).
static GLenum coverage_src_alpha(GLenum dfactor) { return dfactor == GL_ONE ? GL_ZERO : GL_ONE; }
static GLenum coverage_dst_alpha(GLenum dfactor) { return dfactor == GL_ONE ? GL_ONE : GL_ONE_MINUS_SRC_ALPHA; }

static void h_draw(int depth_test) {
    if (!depth_test) return;
    g.world_draws++;
    // The world's projection, from gl4es' own matrix (cheap: a copy), every few depth-tested draws. Not after the HUD
    // start: the HUD's own 3D pictures have another one, and with a HUD layer the effects run after them.
    if (g.fx_active && !g.ui_active && g.glGetFloatv_gl4es && (g.world_draws & 15) == 1) {
        GLfloat m[16];
        float f[6];
        g.glGetFloatv_gl4es(0x0BA7 /* GL_PROJECTION_MATRIX */, m);
        if (frustum_of(m, f)) {
            memcpy(g.frustum, f, sizeof f);
            g.have_frustum = 1;
        }
    }
    if (g.fx_active && g.fx_quality != SKGFX_FX_LOW) world_draw();
}

static void h_viewport(int on_default, GLint *x, GLint *y, GLsizei *w, GLsizei *h) {
    if (g.bypass || !on_default) return;
    g.bvx = *x;
    g.bvy = *y;
    g.bvw = *w;
    g.bvh = *h;
    g.have_vp = 1;
    if (g.engaged && g.hud_eff && !g.ui_active) {
        *x = round_pos(*x, g.fx);
        *y = round_pos(*y, g.fy);
        *w = round_size(*w, g.fx);
        *h = round_size(*h, g.fy);
    }
}

static void h_scissor(int on_default, GLint *x, GLint *y, GLsizei *w, GLsizei *h) {
    if (g.bypass || !on_default) return;
    g.bsx = *x;
    g.bsy = *y;
    g.bsw = *w;
    g.bsh = *h;
    g.have_sc = 1;
    if (g.engaged && g.hud_eff && !g.ui_active) {
        *x = round_pos(*x, g.fx);
        *y = round_pos(*y, g.fy);
        *w = round_size(*w, g.fx);
        *h = round_size(*h, g.fy);
    }
}

static int h_blendfunc(GLenum s, GLenum d) {
    g.bblend_s = s;
    g.bblend_d = d;
    if (g.ui_active) {
        g.glBlendFuncSeparate(s, d, coverage_src_alpha(d), coverage_dst_alpha(d));
        return 1;
    }
    return 0;
}

// The scene is complete: the game draws on into a cleared transparent layer at the window's real size.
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
    clear_bound(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT | GL_STENCIL_BUFFER_BIT);
    drain_errors("HUD begin");
    // The game believes its viewport and scissor are unchanged and will not issue them again: the scene's were
    // scaled, so put back what it set (the whole window when it never set a viewport).
    g.bypass = 1;
    if (g.have_vp)
        g.glViewport(g.bvx, g.bvy, g.bvw, g.bvh);
    else
        g.glViewport(0, 0, g.nw, g.nh);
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
        if (g.hud_broken) return;
        if (w < g.nw - 1.5 || w > g.nw + 1.5 || h < g.nh - 1.5 || h > g.nh + 1.5) return;
        begin_ui();
        return;
    }
    // No HUD layer: the HUD draws into the scene, so the effects run on the finished scene here, before it.
    if (!g.fx_active || g.fx_done) return;
    if (w < g.scene.w - 1.5 || w > g.scene.w + 1.5 || h < g.scene.h - 1.5 || h > g.scene.h + 1.5) return;
    fx_in_scene();
}

static void apply_game_state(void) {
    g.bypass = 1;
    if (g.have_vp) g.glViewport(g.bvx, g.bvy, g.bvw, g.bvh);
    if (g.have_sc) g.glScissor(g.bsx, g.bsy, g.bsw, g.bsh);
    g.bypass = 0;
}

static void apply_scene_state(void) {
    if (!g.engaged || !g.hud_eff || g.ui_active) return;
    g.bypass = 1;
    if (g.have_vp)
        g.glViewport(round_pos(g.bvx, g.fx), round_pos(g.bvy, g.fy), round_size(g.bvw, g.fx), round_size(g.bvh, g.fy));
    else
        g.glViewport(0, 0, g.scene.w, g.scene.h);
    if (g.have_sc)
        g.glScissor(round_pos(g.bsx, g.fx), round_pos(g.bsy, g.fy), round_size(g.bsw, g.fx), round_size(g.bsh, g.fy));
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
    fx_free_programs();
    g.fx_active = 0;
}

static void fail(unsigned window_fbo, const char *why) {
    SKLOG("graphics pass disabled: %s", why);
    atomic_store(&cfg_failed, 1);
    disengage(window_fbo);
}

static void reconfigure(unsigned window_fbo, int nw, int nh) {
    if (!g.ready) return;
    // A 0 x 0 surface (backgrounded, mid-rotation): build nothing until the next frame's size.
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
        int quality = atomic_load(&cfg_fx_quality);
        if (quality > g.fx_quality_cap) quality = g.fx_quality_cap;
        if (quality != g.fx_quality) {
            fx_free_targets();
            fx_free_programs();
            g.fx_quality = quality;
        }
        if (!fx_targets(sw, sh)) {
            fx_failed("an effect target is not complete");
            want_fx = 0;
        }
    } else if (g.fx_out.fbo || g.fx_built) {
        fx_free_targets();
        fx_free_programs();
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

typedef struct {
    GLint fbo, prog, array_buf, viewport[4], active_tex, tex[TEX_UNITS];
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
    for (int i = TEX_UNITS - 1; i >= 0; i--) {
        glActiveTexture(GL_TEXTURE0 + i);
        glGetIntegerv(GL_TEXTURE_BINDING_2D, &s->tex[i]);
    }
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
        if (s->attrib_on[i])
            glEnableVertexAttribArray(i);
        else
            glDisableVertexAttribArray(i);
    }
    glBindBuffer(GL_ARRAY_BUFFER, (GLuint)s->array_buf);
    glUseProgram((GLuint)s->prog);
    for (int i = TEX_UNITS - 1; i >= 0; i--) {
        glActiveTexture(GL_TEXTURE0 + i);
        glBindTexture(GL_TEXTURE_2D, (GLuint)s->tex[i]);
    }
    glActiveTexture((GLenum)s->active_tex);
    glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)s->fbo);
    glViewport(s->viewport[0], s->viewport[1], s->viewport[2], s->viewport[3]);
    glColorMask(s->cmask[0], s->cmask[1], s->cmask[2], s->cmask[3]);
    glBlendEquationSeparate((GLenum)s->eq_rgb, (GLenum)s->eq_a);
    glBlendFuncSeparate((GLenum)s->blend_src_rgb, (GLenum)s->blend_dst_rgb, (GLenum)s->blend_src_a,
                        (GLenum)s->blend_dst_a);
    if (s->scissor)
        glEnable(GL_SCISSOR_TEST);
    else
        glDisable(GL_SCISSOR_TEST);
    if (s->depth)
        glEnable(GL_DEPTH_TEST);
    else
        glDisable(GL_DEPTH_TEST);
    if (s->stencil)
        glEnable(GL_STENCIL_TEST);
    else
        glDisable(GL_STENCIL_TEST);
    if (s->cull)
        glEnable(GL_CULL_FACE);
    else
        glDisable(GL_CULL_FACE);
    if (s->blend)
        glEnable(GL_BLEND);
    else
        glDisable(GL_BLEND);
    if (s->polyoff)
        glEnable(GL_POLYGON_OFFSET_FILL);
    else
        glDisable(GL_POLYGON_OFFSET_FILL);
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

// The state every full-screen pass of ours needs: no blend, scissor, depth, stencil, cull or polygon offset, all colour
// channels writable, and our quad as vertex attribute 0 with every other attribute off. The caller binds a framebuffer
// and viewport.
static void fullscreen_setup(const saved_t *s) {
    glDisable(GL_BLEND);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_STENCIL_TEST);
    glDisable(GL_CULL_FACE);
    glDisable(GL_POLYGON_OFFSET_FILL);
    glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    glBindBuffer(GL_ARRAY_BUFFER, g.vbo);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, (const void *)0);
    for (int i = 0; i < s->max_attribs; i++) {
        if (i == 0)
            glEnableVertexAttribArray(0);
        else
            glDisableVertexAttribArray(i);
    }
}

static void draw_quad(GLuint prog, GLuint tex) {
    glUseProgram(prog);
    glBindTexture(GL_TEXTURE_2D, tex);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

// solid: smoke, fire and beams are told from the world under them, for a copy of the scene in the middle of the frame.
static const struct {
    int slices, steps, shadow_steps, bounce, solid, rim, haze, mirror;
} FX2_QUALITY[] = {
    [SKGFX_FX_MEDIUM] = {.slices = 1, .steps = 3, .shadow_steps = 10},
    [SKGFX_FX_HIGH] = {.slices = 2, .steps = 4, .shadow_steps = 14, .bounce = 1, .solid = 1, .rim = 1},
    [SKGFX_FX_ULTRA] =
        {.slices = 3, .steps = 5, .shadow_steps = 22, .bounce = 1, .solid = 1, .rim = 1, .haze = 1, .mirror = 1},
};

static void fx_free_targets(void) {
    target_free(&g.fx_out);
    target_free(&g.ao_a);
    target_free(&g.ao_b);
    target_free(&g.bright);
    target_free(&g.bloom_a);
    target_free(&g.bloom_b);
    target_free(&g.quarter);
    target_free(&g.wide_a);
    target_free(&g.wide_b);
    target_free(&g.solid);
    g.solid_ready = 0;
    for (int i = 0; i < FX_BLOOM_LEVELS; i++) target_free(&g.bloom[i]);
}

static int fx_target_sized(target_t *t, int sw, int sh, int div, int kind) {
    int w = sw / div < 1 ? 1 : sw / div, h = sh / div < 1 ? 1 : sh / div;
    return (t->w == w && t->h == h && t->kind == kind) || target_resize(t, w, h, kind);
}

static int fx2_light_target(target_t *t, int sw, int sh, int div) {
    if (t->w == sw / div && t->h == sh / div && t->more[0]) return 1;
    return fx_target_sized(t, sw, sh, div, TARGET_COLOR) && target_more(t, FX2_QUALITY[g.fx_quality].mirror ? 2 : 1);
}

static int fx_targets(int sw, int sh) {
    int ok = fx_target_sized(&g.fx_out, sw, sh, 1, TARGET_COLOR);
    // On a dense screen a coarser grid is still finer than soft light needs, at less than half the cost.
    int div = (sw < sh ? sw : sh) >= 1000 ? 3 : 2;
    if (g.fx_quality == SKGFX_FX_LOW)
        return ok && fx_target_sized(&g.ao_a, sw, sh, div, TARGET_COLOR) &&
               fx_target_sized(&g.ao_b, sw, sh, div, TARGET_COLOR) &&
               fx_target_sized(&g.bright, sw, sh, 4, TARGET_COLOR) &&
               fx_target_sized(&g.bloom_a, sw, sh, 4, TARGET_COLOR) &&
               fx_target_sized(&g.bloom_b, sw, sh, 4, TARGET_COLOR);
    ok = ok && fx2_light_target(&g.ao_a, sw, sh, div) && fx2_light_target(&g.ao_b, sw, sh, div) &&
         (!FX2_QUALITY[g.fx_quality].solid || fx_target_sized(&g.solid, sw, sh, 1, TARGET_COLOR)) &&
         fx_target_sized(&g.quarter, sw, sh, 4, TARGET_COLOR) &&
         fx_target_sized(&g.wide_a, sw, sh, 16, TARGET_COLOR10) &&
         fx_target_sized(&g.wide_b, sw, sh, 16, TARGET_COLOR10);
    for (int i = 0; ok && i < FX_BLOOM_LEVELS; i++) ok = fx_target_sized(&g.bloom[i], sw, sh, 8 << i, TARGET_COLOR10);
    return ok;
}

static void fx_free_programs(void) {
    if (g.prog_ao) glDeleteProgram(g.prog_ao);
    if (g.prog_blur) glDeleteProgram(g.prog_blur);
    if (g.prog_bright) glDeleteProgram(g.prog_bright);
    if (g.prog_final) glDeleteProgram(g.prog_final);
    g.prog_ao = g.prog_blur = g.prog_bright = g.prog_final = 0;
    GLuint *second[] = {&g.prog2_light, &g.prog2_blur, &g.prog2_quarter, &g.prog2_down,
                        &g.prog2_up,    &g.prog2_glow, &g.prog2_final,   &g.prog_upscale};
    for (size_t i = 0; i < sizeof second / sizeof second[0]; i++) {
        if (*second[i]) glDeleteProgram(*second[i]);
        *second[i] = 0;
    }
    g.fx_built = 0;
}

// Off for the rest of the run: the scene goes on as the game drew it.
static void fx_unsupported(const char *why) {
    SKLOG("shader effects off: %s", why);
    g.fx_supported = 0;
    g.fx_active = 0;
    fx_free_targets();
    fx_free_programs();
}

// A quality that does not work here falls back to the plain chain before the effects go off altogether.
static void fx_failed(const char *why) {
    if (g.fx_quality == SKGFX_FX_LOW) {
        fx_unsupported(why);
        return;
    }
    SKLOG("shader effects quality %d not usable, falling back to %d: %s", g.fx_quality, SKGFX_FX_LOW, why);
    g.fx_quality_cap = SKGFX_FX_LOW;  // the next frame's reconfigure rebuilds
    g.fx_active = 0;
    fx_free_targets();
    fx_free_programs();
}

static int fx_build(void) {
    char defines[32];
    snprintf(defines, sizeof defines, "#define SAMPLES %d\n", g.fx_samples);
    g.prog_ao = link_defined(defines, FX_AO_SRC);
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
    g.fx_built = 1;
    return 1;
}

static void fx_bind(int unit, GLuint tex) {
    glActiveTexture(GL_TEXTURE0 + unit);
    glBindTexture(GL_TEXTURE_2D, tex);
}

static void fx_target(const target_t *dst, GLuint prog) {
    glBindFramebuffer(GL_FRAMEBUFFER, dst->fbo);
    glViewport(0, 0, dst->w, dst->h);
    glClear(GL_COLOR_BUFFER_BIT);  // every pixel is overwritten: this spares a tile-based GPU loading the old ones
    glUseProgram(prog);
}

static void fx_blur(const target_t *from, const target_t *to, GLuint depth, float dx, float dy) {
    fx_target(to, g.prog_blur);
    glUniform2f(fxu.blur_step, dx / (float)from->w, dy / (float)from->h);
    glUniform1f(fxu.blur_usedepth, depth ? 1.0f : 0.0f);
    glUniform2f(fxu.blur_nearfar, g.frustum[4], g.frustum[5]);
    fx_bind(1, depth ? depth : from->tex);  // an unused sampler still needs a complete texture
    fx_bind(0, from->tex);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

// The world's own light, read from gl4es' copy of the state the game draws with: calls that touch no driver.
typedef struct {
    float p[3], c[3], reach;  // eye space; reach is where a lamp has faded out, 0 for a distant light
    int uses;
} light_t;

typedef struct {
    light_t l;
    float weight;
    int here, on;
} lamp_t;

#define LIGHT_SLOTS 8
#define MAX_LIGHTS 32
#define MAX_LAMPS 16  // followed at once; the shaders take the first FX2_LAMPS

static struct {
    light_t seen[MAX_LIGHTS];
    int count;
    float slot[LIGHT_SLOTS][8];  // the last position and colour each light had
    int slot_on[LIGHT_SLOTS];
    float hud[LIGHT_SLOTS][4];  // positions set for the HUD's 3D pictures: still set when the next frame starts
    int hud_on[LIGHT_SLOTS];
    float vote[3], up[3];  // towards the world's up
    int lead, voters, agreed;
    float sun[3], sun_color[3];
    int sun_known;
    lamp_t lamps[MAX_LAMPS];
    int lamp_count;
    struct timespec lamps_at;
} world = {.up = {0.0f, 0.74f, 0.67f}, .sun_color = {1.0f, 1.0f, 1.0f}};

static float dot3(const float *a, const float *b) { return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]; }

// Where GL's own falloff leaves a tenth; a lamp without falloff gets a room's worth.
static float lamp_reach(float constant, float linear, float square) {
    float over = constant - 10.0f, found = 5.0f;
    if (square > 1e-5f)
        found = (-linear + sqrtf(linear * linear - 4.0f * square * over)) / (2.0f * square);
    else if (linear > 1e-5f)
        found = -over / linear;
    if (!isfinite(found)) return 5.0f;
    return found < 1.0f ? 1.0f : found > 12.0f ? 12.0f : found;
}

static void world_light(int i) {
    float *now = world.slot[i], w = now[3];
    light_t l = {.uses = 1};
    for (int k = 0; k < 3; k++) {
        l.p[k] = w != 0.0f ? now[k] / w : now[k];
        l.c[k] = now[4 + k];
    }
    if (!isfinite(dot3(l.p, l.p) + dot3(l.c, l.c)) || dot3(l.p, l.p) == 0.0f) return;
    if (w != 0.0f) {
        float f[3][4] = {{1.0f}};
        for (int k = 0; k < 3; k++)
            g.glGetLightfv_gl4es(0x4000 + (GLenum)i, 0x1207 /* GL_CONSTANT_ATTENUATION */ + (GLenum)k, f[k]);
        l.reach = lamp_reach(f[0][0], f[1][0], f[2][0]);
    }
    for (int k = 0; k < world.count; k++) {
        light_t *o = &world.seen[k];
        if (!memcmp(o->p, l.p, sizeof l.p) && !memcmp(o->c, l.c, sizeof l.c) && (o->reach > 0) == (l.reach > 0)) {
            o->uses++;
            return;
        }
    }
    if (world.count < MAX_LIGHTS) world.seen[world.count++] = l;
}

// The game draws the solid world, stops writing depth and then draws what is see-through. The picture at that point
// lets the lighting change only the solid part. Something small may be see-through in the middle of the world: the last
// frame says how much of it is still to come.
static void keep_solid(void) {
    GLint draw = 0, read = 0;
    GLboolean scissor = glIsEnabled(GL_SCISSOR_TEST);
    glGetIntegerv(0x8CA6 /* GL_DRAW_FRAMEBUFFER_BINDING */, &draw);
    glGetIntegerv(0x8CAA /* GL_READ_FRAMEBUFFER_BINDING */, &read);
    if ((GLuint)draw != g.scene.fbo) return;  // the game is drawing a texture of its own
    if (scissor) glDisable(GL_SCISSOR_TEST);
    glBindFramebuffer(0x8CA8 /* GL_READ_FRAMEBUFFER */, g.scene.fbo);
    glBindFramebuffer(0x8CA9 /* GL_DRAW_FRAMEBUFFER */, g.solid.fbo);
    g.glBlitFramebuffer(0, 0, g.scene.w, g.scene.h, 0, 0, g.scene.w, g.scene.h, GL_COLOR_BUFFER_BIT, GL_NEAREST);
    glBindFramebuffer(0x8CA8, (GLuint)read);
    glBindFramebuffer(0x8CA9, (GLuint)draw);
    if (scissor) glEnable(GL_SCISSOR_TEST);
    g.solid_ready = 1;
}

// Before a depth-tested draw.
static void world_draw(void) {
    int hud = g.ui_active || g.fx_done;
    for (int i = 0; i < LIGHT_SLOTS; i++) {
        float on[4] = {0.0f}, now[8] = {0.0f};
        g.glGetFloatv_gl4es(0x4000 /* GL_LIGHT0 */ + (GLenum)i, on);
        if (on[0] == 0.0f) {
            world.slot_on[i] = 0;
            continue;
        }
        g.glGetLightfv_gl4es(0x4000 + (GLenum)i, 0x1203 /* GL_POSITION */, now);
        g.glGetLightfv_gl4es(0x4000 + (GLenum)i, 0x1201 /* GL_DIFFUSE */, now + 4);
        if (world.slot_on[i] && !memcmp(now, world.slot[i], sizeof now)) continue;
        if (hud) {
            if (memcmp(now, world.slot[i], sizeof world.hud[i])) {
                memcpy(world.hud[i], now, sizeof world.hud[i]);
                world.hud_on[i] = 1;
            }
            continue;
        }
        memcpy(world.slot[i], now, sizeof now);
        world.slot_on[i] = 1;
        if (world.hud_on[i] && !memcmp(now, world.hud[i], sizeof world.hud[i])) continue;
        world_light(i);
    }
    if (hud) return;
    // Every object's modelview is camera x object and most objects are only turned about the vertical, so the direction
    // their z axes agree on is up (a majority vote).
    if ((g.world_draws & 3) == 1) {
        GLfloat m[16] = {0.0f};
        g.glGetFloatv_gl4es(0x0BA6 /* GL_MODELVIEW_MATRIX */, m);
        float *z = m + 8, n = sqrtf(dot3(z, z));
        if (n > 1e-6f) {
            for (int k = 0; k < 3; k++) z[k] /= n;
            world.voters++;
            if (dot3(z, world.vote) > 0.9995f) {
                world.lead++;
                world.agreed++;
            } else if (!world.lead) {
                memcpy(world.vote, z, sizeof world.vote);
                world.lead = world.agreed = 1;
            } else {
                world.lead--;
            }
        }
    }
    if (!g.solid.fbo) return;
    GLfloat writes[4] = {1.0f};
    g.glGetFloatv_gl4es(GL_DEPTH_WRITEMASK, writes);
    if (writes[0] != 0.0f)
        g.solid_writes++;
    else if (!g.solid_ready && g.solid_writes >= MIN_WORLD_DRAWS && g.solid_writes * 10 >= g.solid_expect * 8)
        keep_solid();
}

// At the end of a frame.
static void world_reset(void) {
    world.count = world.lead = world.voters = world.agreed = 0;
    memset(world.slot_on, 0, sizeof world.slot_on);
    g.solid_expect = g.solid_writes;
    g.solid_writes = 0;
    g.solid_ready = 0;
}

// The distant light above the ground that lights the most of the world, eased in, so shadows swing over rather than
// jump when the area's lighting changes.
static void find_sun(void) {
    const float *up = world.up;
    float best = 0.0f, d[3] = {up[0] * 0.8f - 0.42f, up[1] * 0.8f + 0.1f, up[2] * 0.8f + 0.2f}, c[3] = {1, 0.97f, 0.9f};
    for (int i = 0; i < world.count; i++) {
        const light_t *l = &world.seen[i];
        float n = sqrtf(dot3(l->p, l->p)), peak = fmaxf(l->c[0], fmaxf(l->c[1], l->c[2]));
        if (l->reach > 0.0f || !(n > 1e-6f) || !(peak > 0.0f)) continue;
        float bright = 0.2126f * l->c[0] + 0.7152f * l->c[1] + 0.0722f * l->c[2];
        float weight = bright * (dot3(l->p, up) / n - 0.1f) * sqrtf((float)l->uses);
        if (!(weight > best)) continue;
        best = weight;
        for (int k = 0; k < 3; k++) {
            d[k] = l->p[k] / n;
            c[k] = l->c[k] / peak;
        }
    }
    // Neither grazing (endless shadows) nor straight overhead (none).
    float height = dot3(d, up), want = fmaxf(0.5f, fminf(0.85f, height)), flat[3], length = 0.0f;
    for (int k = 0; k < 3; k++) flat[k] = d[k] - height * up[k];
    float n = sqrtf(dot3(flat, flat));
    if (n < 1e-3f) {
        flat[0] = -1.0f;
        flat[1] = flat[2] = 0.0f;
        n = 1.0f;
    }
    float side = sqrtf(1.0f - want * want) / n, ease = world.sun_known ? 0.06f : 1.0f, target[3];
    world.sun_known = 1;
    for (int k = 0; k < 3; k++) {
        target[k] = up[k] * want + flat[k] * side;
        world.sun[k] += (target[k] - world.sun[k]) * ease;
        world.sun_color[k] += (0.5f + 0.5f * c[k] - world.sun_color[k]) * ease;
    }
    length = sqrtf(dot3(world.sun, world.sun));
    if (length < 1e-3f)
        memcpy(world.sun, target, sizeof target);  // half a turn: do not divide by nothing
    else
        for (int k = 0; k < 3; k++) world.sun[k] /= length;
}

static float lamp_distance(const float *a, const float *b) {
    float d[3] = {a[0] - b[0], a[1] - b[1], a[2] - b[2]};
    return sqrtf(dot3(d, d));
}

// From the middle of the view, where the camera follows the knight. One already shown keeps its place until another is
// nearer by a margin.
static float lamp_rank(const lamp_t *f) {
    static const float middle[3] = {0.0f, 0.0f, -10.0f};
    return lamp_distance(f->l.p, middle) - f->l.reach - (f->weight > 0.0f ? 1.5f : 0.0f);
}

// The few lamps there is room for, faded in and out as they come, go or lose their place. The game gives a lamp no name
// and its position moves with the camera, so one is followed by looking for it near where it was.
static void follow_lamps(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    float seconds = (float)(now.tv_sec - world.lamps_at.tv_sec) + (float)(now.tv_nsec - world.lamps_at.tv_nsec) / 1e9f;
    world.lamps_at = now;
    int fresh = !(seconds < 0.5f);  // after a gap there is nothing on screen to fade from
    if (fresh) world.lamp_count = 0;
    int taken[MAX_LIGHTS] = {0}, matched = 0;
    float moved[3] = {0.0f, 0.0f, 0.0f};
    for (int i = 0; i < world.count; i++) {
        const light_t *l = &world.seen[i];
        float bright = 0.2126f * l->c[0] + 0.7152f * l->c[1] + 0.0722f * l->c[2];
        if (l->reach <= 0.0f || bright < 0.02f || l->p[2] > l->reach) taken[i] = 1;
    }
    for (int i = 0; i < world.lamp_count; i++) {
        lamp_t *f = &world.lamps[i];
        float nearest = 1.5f;
        int best = -1;
        for (int k = 0; k < world.count; k++) {
            float d = taken[k] ? nearest : lamp_distance(world.seen[k].p, f->l.p);
            if (!(d < nearest)) continue;
            nearest = d;
            best = k;
        }
        f->here = best >= 0;
        if (best < 0) continue;
        taken[best] = 1;
        matched++;
        for (int k = 0; k < 3; k++) moved[k] += world.seen[best].p[k] - f->l.p[k];
        f->l = world.seen[best];
    }
    // One that is gone stays where it was in the world, as far as the others tell.
    for (int i = 0; matched && i < world.lamp_count; i++)
        for (int k = 0; k < 3 && !world.lamps[i].here; k++) world.lamps[i].l.p[k] += moved[k] / (float)matched;
    for (int i = 0; i < world.count && world.lamp_count < MAX_LAMPS; i++)
        if (!taken[i]) world.lamps[world.lamp_count++] = (lamp_t){.l = world.seen[i], .here = 1};
    for (int i = 1; i < world.lamp_count; i++) {
        lamp_t f = world.lamps[i];
        int k = i;
        for (; k > 0 && lamp_rank(&world.lamps[k - 1]) > lamp_rank(&f); k--) world.lamps[k] = world.lamps[k - 1];
        world.lamps[k] = f;
    }
    float step = fresh ? 1.0f : seconds / 0.35f;
    int places = FX2_LAMPS, used = 0, kept = 0;
    for (int i = 0; i < world.lamp_count; i++) used += world.lamps[i].weight > 0.0f;
    for (int i = 0; i < world.lamp_count; i++) {
        lamp_t *f = &world.lamps[i];
        int wanted = f->here && places > 0;
        places -= wanted;
        if (!wanted)
            f->weight = fmaxf(0.0f, f->weight - step);
        else if (f->weight > 0.0f || used++ < FX2_LAMPS)
            f->weight = fminf(1.0f, f->weight + step);
    }
    for (int i = 0; i < world.lamp_count; i++)
        if (world.lamps[i].here || world.lamps[i].weight > 0.0f) world.lamps[kept++] = world.lamps[i];
    world.lamp_count = kept;
}

static struct {
    GLint light_a, light_b, light_depthk, light_up, light_sun, light_lamp, light_lamp_color;
    GLint blur_step, blur_depthk;
    GLint down_off, down_masked;
    GLint up_off, up_mix;
    GLint glow_a, glow_b, glow_depthk, glow_lamp, glow_lamp_color;
    GLint final_depthk, final_sun, final_sun_color;
} fx2u;

// Values that change only with the targets' sizes or the quality; both rebuild the programs or call this again.
static int fx2_w, fx2_h;
static void fx2_constants(void) {
    float tx = 1.0f / (float)g.scene.w, ty = 1.0f / (float)g.scene.h;
    fx2_w = g.scene.w;
    fx2_h = g.scene.h;
#define U(prog, name) glGetUniformLocation(prog, name)
    GLuint p = g.prog2_light;
    glUseProgram(p);
    glUniform1i(U(p, "uDepth"), 0);
    glUniform1i(U(p, "uColor"), 1);
    glUniform2f(U(p, "uTexel"), tx, ty);
    glUniform1f(U(p, "uRadius"), FX_AO_RADIUS * FX2_AO_REACH);
    glUniform1f(U(p, "uReach"), FX_AO_RADIUS * (FX2_QUALITY[g.fx_quality].bounce ? FX2_BOUNCE_REACH : FX2_AO_REACH));
    glUniform1f(U(p, "uShadowLength"), FX_SHADOW_LENGTH);
    // Half of the desktop's: which way the other surface faces is not known here.
    glUniform1f(U(p, "uBounce"), FX_GI * 1.2f);
    glUniform1f(U(p, "uLampLight"), FX_LAMPS * 1.5f);
    p = g.prog2_blur;
    glUseProgram(p);
    glUniform1i(U(p, "uTex"), 0);
    glUniform1i(U(p, "uLight"), 1);
    glUniform1i(U(p, "uMirror"), 2);
    p = g.prog2_quarter;
    glUseProgram(p);
    glUniform1i(U(p, "uTex"), 0);
    glUniform1i(U(p, "uSolid"), 1);
    glUniform2f(U(p, "uOff"), tx, ty);
    glUniform1f(U(p, "uThreshold"), FX_BLOOM_THRESHOLD);
    p = g.prog2_glow;
    glUseProgram(p);
    glUniform1i(U(p, "uDepth"), 0);
    glUniform1f(U(p, "uGlow"), FX_LAMP_GLOW / (FX_BLOOM * FX2_BLOOM_WIDE));
    p = g.prog2_final;
    glUseProgram(p);
    static const char *samplers[] = {"uScene", "uDepth", "uAoTex",     "uQuarter", "uBloomTex",
                                     "uWide",  "uLight", "uMirrorTex", "uSolid"};
    for (int i = 0; i < TEX_UNITS; i++) glUniform1i(U(p, samplers[i]), i);
    glUniform2f(U(p, "uTexel"), tx, ty);
    glUniform4f(U(p, "uAoSize"), (float)g.ao_a.w, (float)g.ao_a.h, 1.0f / (float)g.ao_a.w, 1.0f / (float)g.ao_a.h);
    glUniform1f(U(p, "uStrength"), FX_AO * 1.6f);
    glUniform1f(U(p, "uShade"), FX_SHADOWS);
    glUniform1f(U(p, "uRelief"), FX_RELIEF);
    glUniform1f(U(p, "uMirror"), FX2_MIRROR);
    glUniform1f(U(p, "uBloom"), FX_BLOOM);
    glUniform1f(U(p, "uBloomWide"), FX2_BLOOM_WIDE);
    glUniform1f(U(p, "uSaturation"), FX_SATURATION);
    glUniform1f(U(p, "uContrast"), FX_CONTRAST);
    glUniform1f(U(p, "uVignette"), FX_VIGNETTE);
    glUniform1f(U(p, "uClarity"), FX2_CLARITY);
    glUniform1f(U(p, "uVibrance"), FX2_VIBRANCE);
    glUniform1f(U(p, "uCurve"), FX2_CURVE);
    glUniform1f(U(p, "uSplit"), FX2_SPLIT);
    glUniform1f(U(p, "uRim"), FX2_RIM);
    glUniform1f(U(p, "uSky"), FX2_SKY);
    glUniform1f(U(p, "uLift"), FX2_LIFT);
    glUniform1f(U(p, "uHaze"), FX2_HAZE);
#undef U
}

static int fx2_build(void) {
    char light[128], last[128];
    int q = g.fx_quality, solid = FX2_QUALITY[q].solid;
    const char *mirror = FX2_QUALITY[q].mirror ? "#define MIRROR\n" : "";
    snprintf(light, sizeof light, "%s%s#define SLICES %d\n#define STEPS %d\n#define SHADOW_STEPS %d\n", mirror,
             FX2_QUALITY[q].bounce ? "#define BOUNCE\n" : "", FX2_QUALITY[q].slices, FX2_QUALITY[q].steps,
             FX2_QUALITY[q].shadow_steps);
    snprintf(last, sizeof last, "%s%s%s%s", mirror, solid ? "#define SOLID\n#define RELIEF\n" : "",
             FX2_QUALITY[q].rim ? "#define RIM\n" : "", FX2_QUALITY[q].haze ? "#define HAZE\n" : "");
    g.prog2_light = link_version(1, light, FX2_LIGHT_SRC);
    g.prog2_blur = link_version(1, mirror, FX2_BLUR_SRC);
    g.prog2_quarter = link_defined(solid ? "#define SOLID\n" : "", FX2_QUARTER_SRC);
    g.prog2_down = link_program(FX2_DOWN_SRC);
    g.prog2_up = link_program(FX2_UP_SRC);
    g.prog2_glow = link_program(FX2_GLOW_SRC);
    g.prog2_final = link_defined(last, FX2_FINAL_SRC);
    if (!g.prog2_light || !g.prog2_blur || !g.prog2_quarter || !g.prog2_down || !g.prog2_up || !g.prog2_glow ||
        !g.prog2_final) {
        fx_free_programs();
        return 0;
    }
    fx2u.light_a = glGetUniformLocation(g.prog2_light, "uViewA");
    fx2u.light_b = glGetUniformLocation(g.prog2_light, "uViewB");
    fx2u.light_depthk = glGetUniformLocation(g.prog2_light, "uDepthK");
    fx2u.light_up = glGetUniformLocation(g.prog2_light, "uUp");
    fx2u.light_sun = glGetUniformLocation(g.prog2_light, "uSun");
    fx2u.light_lamp = glGetUniformLocation(g.prog2_light, "uLamp");
    fx2u.light_lamp_color = glGetUniformLocation(g.prog2_light, "uLampColor");
    fx2u.blur_step = glGetUniformLocation(g.prog2_blur, "uStep");
    fx2u.blur_depthk = glGetUniformLocation(g.prog2_blur, "uDepthK");
    fx2u.down_off = glGetUniformLocation(g.prog2_down, "uOff");
    fx2u.down_masked = glGetUniformLocation(g.prog2_down, "uMasked");
    fx2u.up_off = glGetUniformLocation(g.prog2_up, "uOff");
    fx2u.up_mix = glGetUniformLocation(g.prog2_up, "uMix");
    fx2u.glow_a = glGetUniformLocation(g.prog2_glow, "uViewA");
    fx2u.glow_b = glGetUniformLocation(g.prog2_glow, "uViewB");
    fx2u.glow_depthk = glGetUniformLocation(g.prog2_glow, "uDepthK");
    fx2u.glow_lamp = glGetUniformLocation(g.prog2_glow, "uLamp");
    fx2u.glow_lamp_color = glGetUniformLocation(g.prog2_glow, "uLampColor");
    fx2u.final_depthk = glGetUniformLocation(g.prog2_final, "uDepthK");
    fx2u.final_sun = glGetUniformLocation(g.prog2_final, "uSunDir");
    fx2u.final_sun_color = glGetUniformLocation(g.prog2_final, "uSunColor");
    fx2_w = fx2_h = 0;
    g.fx_built = 1;
    return 1;
}

static void fx2_blur(const target_t *from, const target_t *to, float dx, float dy) {
    fx_target(to, g.prog2_blur);
    glUniform2f(fx2u.blur_step, dx / (float)from->w, dy / (float)from->h);
    fx_bind(2, from->more[1] ? from->more[1] : from->more[0]);  // an unused sampler still needs a complete texture
    fx_bind(1, from->more[0]);
    fx_bind(0, from->tex);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
}

// reach: the taps' distance in source texels.
static void fx2_down(const target_t *from, const target_t *to, float reach, int masked) {
    fx_target(to, g.prog2_down);
    glUniform2f(fx2u.down_off, reach / (float)from->w, reach / (float)from->h);
    glUniform1f(fx2u.down_masked, masked ? 1.0f : 0.0f);
    draw_quad(g.prog2_down, from->tex);
}

static GLuint run_fx2(void) {
    if (fx2_w != g.scene.w || fx2_h != g.scene.h) fx2_constants();
    // Seen from above, never from below: anything else is a stray vote.
    if (world.agreed >= 4 && world.agreed * 3 >= world.voters && world.vote[1] > 0.0f && world.vote[2] > -0.2f)
        memcpy(world.up, world.vote, sizeof world.up);
    find_sun();
    follow_lamps();
    float lamp[FX2_LAMPS][4] = {{0.0f}}, lamp_color[FX2_LAMPS][3] = {{0.0f}};
    int lamps = 0;
    for (int i = 0; i < world.lamp_count && lamps < FX2_LAMPS; i++) {
        const lamp_t *f = &world.lamps[i];
        if (f->weight <= 0.0f) continue;
        for (int k = 0; k < 3; k++) {
            lamp[lamps][k] = f->l.p[k];
            lamp_color[lamps][k] = f->l.c[k] * f->weight * f->weight * (3.0f - 2.0f * f->weight);
        }
        lamp[lamps++][3] = f->l.reach;
    }
    GLuint solid = g.solid_ready ? g.solid.tex : g.scene.tex;

    fx_target(&g.quarter, g.prog2_quarter);
    fx_bind(1, solid);
    fx_bind(0, g.scene.tex);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);

    const float *f = g.frustum;
    float kx = 1.0f / f[5], ky = 1.0f / f[4] - 1.0f / f[5];
    fx_target(&g.ao_a, g.prog2_light);
    glUniform2f(fx2u.light_a, (f[1] - f[0]) / f[4], (f[3] - f[2]) / f[4]);
    glUniform2f(fx2u.light_b, f[0] / f[4], f[2] / f[4]);
    glUniform2f(fx2u.light_depthk, kx, ky);
    glUniform3fv(fx2u.light_up, 1, world.up);
    glUniform3fv(fx2u.light_sun, 1, world.sun);
    glUniform4fv(fx2u.light_lamp, FX2_LAMPS, lamp[0]);
    glUniform3fv(fx2u.light_lamp_color, FX2_LAMPS, lamp_color[0]);
    fx_bind(1, g.quarter.tex);
    fx_bind(0, g.scene.dtex);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glUseProgram(g.prog2_blur);
    glUniform2f(fx2u.blur_depthk, kx, ky);
    fx2_blur(&g.ao_a, &g.ao_b, 1.0f, 0.0f);
    fx2_blur(&g.ao_b, &g.ao_a, 0.0f, 1.0f);

    fx2_down(&g.quarter, &g.wide_a, 2.0f, 0);
    fx2_down(&g.wide_a, &g.wide_b, 1.5f, 0);
    fx2_down(&g.quarter, &g.bloom[0], 1.0f, 1);
    for (int i = 1; i < FX_BLOOM_LEVELS; i++) fx2_down(&g.bloom[i - 1], &g.bloom[i], 1.0f, 0);
    // Back up, each level blended over the next finer one, so no second set of targets is needed.
    glEnable(GL_BLEND);
    glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);
    glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ZERO);
    glUseProgram(g.prog2_up);
    for (int i = FX_BLOOM_LEVELS - 1; i > 0; i--) {
        const target_t *from = &g.bloom[i], *to = &g.bloom[i - 1];
        glBindFramebuffer(GL_FRAMEBUFFER, to->fbo);
        glViewport(0, 0, to->w, to->h);
        glUniform2f(fx2u.up_off, 1.0f / (float)from->w, 1.0f / (float)from->h);
        glUniform1f(fx2u.up_mix, 0.75f);
        draw_quad(g.prog2_up, from->tex);
    }
    if (lamps) {
        glBlendFuncSeparate(GL_ONE, GL_ONE, GL_ONE, GL_ZERO);
        glUseProgram(g.prog2_glow);
        glUniform2f(fx2u.glow_a, (f[1] - f[0]) / f[4], (f[3] - f[2]) / f[4]);
        glUniform2f(fx2u.glow_b, f[0] / f[4], f[2] / f[4]);
        glUniform2f(fx2u.glow_depthk, kx, ky);
        glUniform4fv(fx2u.glow_lamp, FX2_LAMPS, lamp[0]);
        glUniform3fv(fx2u.glow_lamp_color, FX2_LAMPS, lamp_color[0]);
        draw_quad(g.prog2_glow, g.scene.dtex);
    }
    glDisable(GL_BLEND);

    fx_target(&g.fx_out, g.prog2_final);
    glUniform2f(fx2u.final_depthk, kx, ky);
    float flat = sqrtf(world.sun[0] * world.sun[0] + world.sun[1] * world.sun[1]);
    glUniform2f(fx2u.final_sun, flat > 0.05f ? world.sun[0] / flat : 0.0f, flat > 0.05f ? world.sun[1] / flat : 1.0f);
    glUniform3fv(fx2u.final_sun_color, 1, world.sun_color);
    fx_bind(8, solid);
    fx_bind(7, g.ao_a.more[1] ? g.ao_a.more[1] : g.ao_a.more[0]);
    fx_bind(6, g.ao_a.more[0]);
    fx_bind(5, g.wide_b.tex);
    fx_bind(4, g.bloom[0].tex);
    fx_bind(3, g.quarter.tex);
    fx_bind(2, g.ao_a.tex);
    fx_bind(1, g.scene.dtex);
    fx_bind(0, g.scene.tex);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (drain_errors("effects")) {
        fx_failed("a GL error in the effect passes");
        return g.scene.tex;
    }
    return g.fx_out.tex;
}

// Returns the texture to present: the graded result, or the scene itself when nothing ran.
static GLuint run_fx(void) {
    if (!g.fx_active || !g.scene.dtex || !g.fx_out.fbo) return g.scene.tex;
    if (!g.have_frustum) {
        fx_note_no_frustum();
        return g.scene.tex;
    }
    static int announced = -1;
    if (announced != g.fx_quality) {
        announced = g.fx_quality;
        SKLOG("shader effects: the chain runs (scene %dx%d, projection near %.4f far %.1f, HUD layer %d, quality %d)",
              g.scene.w, g.scene.h, g.frustum[4], g.frustum[5], g.hud_eff, g.fx_quality);
    }
    clear_pending_errors();  // one the game left would read as a failed pass and turn the effects off
    if (!g.fx_built && !(g.fx_quality == SKGFX_FX_LOW ? fx_build() : fx2_build())) {
        fx_failed("the shaders did not compile");
        return g.scene.tex;
    }
    if (g.fx_quality != SKGFX_FX_LOW) return run_fx2();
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
    fx_target(&g.bright, g.prog_bright);
    glUniform1f(fxu.bright_threshold, FX_BLOOM_THRESHOLD);
    glUniform2f(fxu.bright_off, 1.0f / (float)g.scene.w, 1.0f / (float)g.scene.h);
    fx_bind(0, g.scene.tex);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    // One horizontal and one vertical pass: at a quarter of the scene's size that is already a soft glow, and half the
    // cost of two pairs.
    fx_blur(&g.bright, &g.bloom_a, 0, 1.0f, 0.0f);
    fx_blur(&g.bloom_a, &g.bloom_b, 0, 0.0f, 1.0f);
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
        fx_failed("a GL error in the effect passes");
        return g.scene.tex;
    }
    return g.fx_out.tex;
}

static void fx_note_no_frustum(void) {
    static int noted;
    if (noted) return;
    noted = 1;
    SKLOG("shader effects on, but the world's projection has not been seen (%d depth-tested draws so far): idle",
          g.world_draws);
}

// Frames in a row in which the effects were wanted but the HUD start was not found (a 3D scene is drawn, the game then
// switches to a full-window orthographic pass; neither was seen).
static int fx_idle_frames;
static void fx_note_idle(void) {
    static int noted;
    if (noted || ++fx_idle_frames < 180) return;
    noted = 1;
    SKLOG("shader effects on, but no HUD start was found in %d frames (last frame: %d depth-tested draws): idle",
          fx_idle_frames, g.world_draws);
}

// Which texture is the scene framebuffer's colour. The framebuffer's name, all that gl4es knows, stays the same.
static int scene_color(GLuint tex) {
    glBindFramebuffer(GL_FRAMEBUFFER, g.scene.fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
    return glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
}

// The HUD draws over the graded picture. The game does not redraw every pixel each frame, and grading a graded picture
// again ends in black or pure primaries: so the raw scene is never written to. The graded texture takes its place in
// the scene framebuffer until the frame is presented (fx_unswap).
static double fx_scene_ms;  // measured there, reported with the present pass
static void fx_in_scene(void) {
    g.fx_done = 1;  // once per frame, whatever happens below
    if (!g.have_frustum) {
        fx_note_no_frustum();
        return;
    }
    struct timespec t0;
    if (timing_enabled()) {
        glFinish();
        clock_gettime(CLOCK_MONOTONIC, &t0);
    }
    saved_t s;
    memset(&s, 0, sizeof s);
    save_state(&s);
    fullscreen_setup(&s);
    GLuint out = run_fx();
    if (out != g.scene.tex) {
        if (scene_color(out)) {
            g.fx_swapped = 1;
        } else {
            scene_color(g.scene.tex);
            fx_unsupported("the scene does not take the graded picture");
        }
    }
    restore_state(&s);
    drain_errors("effects at the HUD start");
    if (timing_enabled()) {
        glFinish();
        fx_scene_ms += ms_since(&t0);
    }
}

// The game's next frame starts from the raw scene.
static void fx_unswap(void) {
    if (!g.fx_swapped) return;
    g.fx_swapped = 0;
    GLint prev = 0;
    glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prev);
    scene_color(g.scene.tex);
    glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prev);
}

// The edge-adaptive upscale stands in for the CAS pass when it has something to enlarge.
static int upscale_wanted(int nw, int nh) {
    if (!g.fx_active || g.fx_quality < SKGFX_FX_HIGH || g.upscale_failed) return 0;
    if (g.scene.w >= nw && g.scene.h >= nh) return 0;
    if (g.prog_upscale) return 1;
    g.prog_upscale = link_program(UPSCALE_SRC);
    if (!g.prog_upscale) {
        g.upscale_failed = 1;
        return 0;
    }
    g.up_texel = glGetUniformLocation(g.prog_upscale, "uTexel");
    g.up_sharp = glGetUniformLocation(g.prog_upscale, "uSharp");
    glUseProgram(g.prog_upscale);
    glUniform1i(glGetUniformLocation(g.prog_upscale, "uTex"), 0);
    return 1;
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
    fullscreen_setup(&s);
    if (g.ui_active && g.glInvalidateFramebuffer) {
        // The next HUD start clears the layer's depth: a tile-based GPU need not write it to memory.
        static const GLenum depth_stencil[] = {GL_DEPTH_ATTACHMENT, GL_STENCIL_ATTACHMENT};
        glBindFramebuffer(GL_FRAMEBUFFER, g.ui.fbo);
        g.glInvalidateFramebuffer(GL_FRAMEBUFFER, 2, depth_stencil);
    }
    // The shader effects over the scene (they bind their own targets, so the window is bound again after them). Without
    // a HUD layer they already ran at the HUD start and the scene holds the result. A frame whose HUD start was missed
    // has the HUD in the scene: no effects, or the world's occlusion shows through the game's windows.
    GLuint source = g.ui_active ? run_fx() : g.fx_swapped ? g.fx_out.tex : g.scene.tex;
    if (g.fx_done || g.ui_active)
        fx_idle_frames = 0;  // a frame with a HUD start: the idle count is of frames in a row
    else if (g.fx_active)
        fx_note_idle();
    glBindFramebuffer(GL_FRAMEBUFFER, window_fbo);
    glViewport(0, 0, nw, nh);
    glClear(GL_COLOR_BUFFER_BIT);  // as in fx_target; iOS presents a renderbuffer that would be loaded otherwise
    glActiveTexture(GL_TEXTURE0);
    int upscale = upscale_wanted(nw, nh);
    GLuint prog = upscale ? g.prog_upscale : g.prog_cas;
    glUseProgram(prog);
    glUniform2f(upscale ? g.up_texel : g.cas_texel, 1.0f / (float)g.scene.w, 1.0f / (float)g.scene.h);
    glUniform1f(upscale ? g.up_sharp : g.cas_sharp, (float)atomic_load(&cfg_sharp_pm) / 1000.0f);
    draw_quad(prog, source);
    // The HUD layer over it, premultiplied.
    if (g.ui_active) {
        glEnable(GL_BLEND);
        glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);
        glBlendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        draw_quad(g.prog_copy, g.ui.tex);
    }
    fx_unswap();
    restore_state(&s);
    drain_errors("present");
    if (timed) {
        static double total_ms;
        static int frames;
        glFinish();
        total_ms += ms_since(&t0) + fx_scene_ms;
        fx_scene_ms = 0;
        if (++frames == 120) {
            SKLOG("present pass: %.2f ms per frame over %d frames (scene %dx%d -> window %dx%d, HUD %d, effects %d)",
                  total_ms / frames, frames, g.scene.w, g.scene.h, nw, nh, g.ui_active,
                  g.fx_active ? g.fx_quality : -1);
            SKLOG(
                "lighting: %d lights, sun %.2f %.2f %.2f, up %.2f %.2f %.2f (%d of %d), lamps %d, solid %d of %d draws",
                world.count, world.sun[0], world.sun[1], world.sun[2], world.up[0], world.up[1], world.up[2],
                world.agreed, world.voters, world.lamp_count, g.solid_ready ? g.solid_writes : 0, g.world_draws);
            total_ms = 0;
            frames = 0;
        }
    }
    return 1;
}

void skgfx_after_swap(unsigned window_fbo, int nw, int nh) {
    if (!g.ready) return;
    int was_ui = g.ui_active;
    fx_unswap();  // a frame that was never presented
    g.fx_done = 0;
    world_reset();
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
    // The shader effects need: the scene's depth as a texture (ES 3, or OES_depth_texture with packed depth-stencil),
    // highp in fragment shaders, and gl4es' matrix getter for the world's projection.
    {
        int es3 = ver && strstr(ver, "OpenGL ES 3");
        int depth_tex =
            es3 || (ext && strstr(ext, "GL_OES_depth_texture") && strstr(ext, "GL_OES_packed_depth_stencil"));
        GLint range[2] = {0, 0}, precision = 0;
        glGetShaderPrecisionFormat(GL_FRAGMENT_SHADER, GL_HIGH_FLOAT, range, &precision);
        g.glGetFloatv_gl4es = (void (*)(GLenum, GLfloat *))gl4es_sym(h, "glGetFloatv");
        g.fx_samples = 6;
        g.fx_es3 = es3;
        g.glGetLightfv_gl4es = (void (*)(GLenum, GLenum, GLfloat *))gl4es_sym(h, "glGetLightfv");
        if (es3) {
#if defined(__ANDROID__)
            void *driver = dlopen("libGLESv3.so", RTLD_NOW);  // gl4es has functions of the same names
#else
            void *driver = RTLD_DEFAULT;
#endif
            g.glInvalidateFramebuffer =
                (void (*)(GLenum, GLsizei, const GLenum *))dlsym(driver, "glInvalidateFramebuffer");
            g.glDrawBuffers = (void (*)(GLsizei, const GLenum *))dlsym(driver, "glDrawBuffers");
            g.glBlitFramebuffer = (void (*)(GLint, GLint, GLint, GLint, GLint, GLint, GLint, GLint, GLbitfield,
                                            GLenum))dlsym(driver, "glBlitFramebuffer");
        }
        if (!g.glDrawBuffers || !g.glBlitFramebuffer || !g.glGetLightfv_gl4es) g.fx_quality_cap = SKGFX_FX_LOW;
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
        static const GLfloat quad[8] = {-1.f, -1.f, 1.f, -1.f, -1.f, 1.f, 1.f, 1.f};
        glGenBuffers(1, &g.vbo);
        glBindBuffer(GL_ARRAY_BUFFER, g.vbo);
        glBufferData(GL_ARRAY_BUFFER, sizeof quad, quad, GL_STATIC_DRAW);
    }
    glBindBuffer(GL_ARRAY_BUFFER, (GLuint)prev_buf);
    glUseProgram((GLuint)prev_prog);
    if (!ok || drain_errors("init")) {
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
    SKLOG("ready (packed depth-stencil %d, shader effects %s)", g.packed_ds,
          g.fx_supported ? "available" : "not available");
    return 1;
}
