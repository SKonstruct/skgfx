package com.sirdank.skgfx;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Fragment shaders of {@link SkGfxFx}, GLSL 1.20 (what macOS gives the game's GL 2.1 context). Own
 * code; the published techniques followed are named where they are used.
 */
final class SkGfxFxShaders {
    /** Per quality tier: occlusion slices, steps per slice side, shadow steps. */
    static final int[][] TIERS = {{2, 3, 8}, {2, 5, 12}, {3, 6, 16}, {5, 8, 26}};

    static final int LAMPS = 6;

    static String tiered(String source, int tier) {
        int[] t = TIERS[tier];
        return source.replace("@SLICES@", String.valueOf(t[0]))
                .replace("@STEPS@", String.valueOf(t[1]))
                .replace("@SHADOW_STEPS@", String.valueOf(t[2]));
    }

    static Map<String, String> all(int tier) {
        Map<String, String> all = new LinkedHashMap<>();
        all.put("solid", SOLID);
        all.put("surface", SURFACE);
        all.put("light", tiered(LIGHT, tier));
        all.put("shadow", tiered(SHADOW, tier));
        all.put("denoise", DENOISE);
        all.put("denoise mirror", DENOISE.replace("#version 120", "#version 120\n#define MIRROR"));
        all.put("reflect", REFLECT);
        all.put("lit", LIT.replace("@LAMPS@", String.valueOf(LAMPS)));
        all.put("bright", BRIGHT);
        all.put("down", DOWN);
        all.put("up", UP);
        all.put("shafts", SHAFTS);
        all.put("tilt", TILT);
        all.put("final", FINAL);
        all.put("edges", EDGES);
        // the Switch emulator ignores a return from main(), so the passes leave early from a function instead
        all.replaceAll((name, source) -> source.replace("void main()", "void body()") + "\nvoid main() { body(); }\n");
        return all;
    }

    /**
     * Eye space from a depth texture: 1/z is linear in the depth value, counted from the far end because near / far
     * can be so small that the other way round is lost in rounding. grain is two steps of a 24-bit depth buffer as a
     * distance: finer differences are noise. It is nothing with the near plane at 1, and a pixel or more at 0.001.
     */
    private static final String VIEW = """
      uniform vec2 uViewA, uViewB;  // eye xy = (uv * A + B) * z
      uniform vec2 uDepthK;         // 1 / z = x + y * (1 - depth)
      float lin(float d) { return 1.0 / (uDepthK.x + uDepthK.y * (1.0 - d)); }
      float grain(float z) { return z * z * uDepthK.y * 1.2e-7; }
      bool sky(float d) { return (1.0 - d) * uDepthK.y < 5e-4 * uDepthK.x; }
      vec3 eye(vec2 uv, float z) { return vec3((uv * uViewA + uViewB) * z, -z); }
      vec2 screen(vec3 p) { return (p.xy / -p.z - uViewB) / uViewA; }
      """;

    // A shader that ends early does so from pixel(), never main(): Ryubing mishandles an early return there
    // (SKapsule-NX).

    /** Interleaved gradient noise (Jimenez): fixed per pixel, so nothing flickers between frames. */
    private static final String NOISE = """
      float noise(vec2 p) { return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715)))); }
      """;

    private static final String SURFACE_READ = """
      uniform sampler2D uSurface;  // eye distance, normal xy, 1 where there is geometry
      vec3 normalOf(vec4 s) { return vec3(s.yz, sqrt(max(0.0, 1.0 - dot(s.yz, s.yz)))); }
      """;

    /**
     * Reduced size: distance and normal of every uEvery-th pixel. Depth is linear across a plane on
     * screen, so extrapolating each neighbour pair says which side lies on the pixel's own surface
     * and edges keep clean normals. The pairs are further apart where depth is too coarse for one pixel.
     */
    static final String SURFACE = """
      #version 120
      uniform sampler2D uDepth;
      uniform vec2 uFull;
      uniform float uEvery;
      """ + VIEW + """
          float d(vec2 uv) { return texture2D(uDepth, uv).r; }
          vec4 pixel() {
            vec2 t = 1.0 / uFull;
            vec2 uv = (floor(gl_FragCoord.xy) * uEvery + 0.5) * t;
            float c = d(uv);
            if (sky(c)) { return vec4(lin(1.0), 0.0, 0.0, 0.0); }
            float zc = lin(c);
            t *= clamp(ceil(grain(zc) / (0.15 * zc * uViewA.x * t.x)), 1.0, 8.0);
            vec2 x = vec2(t.x, 0.0), y = vec2(0.0, t.y);
            float l = d(uv - x), r = d(uv + x), b = d(uv - y), a = d(uv + y);
            float el = abs(2.0 * l - d(uv - 2.0 * x) - c), er = abs(2.0 * r - d(uv + 2.0 * x) - c);
            float eb = abs(2.0 * b - d(uv - 2.0 * y) - c), ea = abs(2.0 * a - d(uv + 2.0 * y) - c);
            // past the border every tap repeats the last pixel, which looks perfectly flat
            if (uv.x < 2.0 * x.x) el = 2.0;
            if (uv.x > 1.0 - 2.0 * x.x) er = 2.0;
            if (uv.y < 2.0 * y.y) eb = 2.0;
            if (uv.y > 1.0 - 2.0 * y.y) ea = 2.0;
            vec3 p = eye(uv, zc);
            vec3 dx = el < er ? p - eye(uv - x, lin(l)) : eye(uv + x, lin(r)) - p;
            vec3 dy = eb < ea ? p - eye(uv - y, lin(b)) : eye(uv + y, lin(a)) - p;
            vec3 n = normalize(cross(dx, dy));
            return vec4(zc, n.xy, 1.0);
          }
          void main() { gl_FragColor = pixel(); }
          """;

    /**
     * Ground-truth occlusion (horizon integral after Jimenez et al. 2016) and, along the same
     * horizons, the light bounced off what raises them. rgb is the bounce, a the visibility.
     */
    static final String LIGHT = """
      #version 120
      uniform sampler2D uColor;
      uniform vec2 uHalf;
      uniform float uReach;     // how far the horizons are searched, world units
      uniform float uRadius;    // where occlusion has faded out, world units
      uniform float uStrength;
      uniform float uGather;    // 0 without bounced light, when nothing drew uColor
      """ + SURFACE_READ + VIEW + NOISE + """
          vec4 pixel() {
            vec2 uv = gl_FragCoord.xy / uHalf;
            vec4 s = texture2D(uSurface, uv);
            if (s.a < 0.5) { return vec4(0.0, 0.0, 0.0, 1.0); }
            vec3 n = normalOf(s);
            vec3 p = eye(uv, s.x);
            p += n * (0.002 * s.x + grain(s.x));
            vec3 v = normalize(-p);
            float reach = clamp(uReach / (s.x * uViewA.x), 6.0 / uHalf.x, 0.22);
            float aspect = uViewA.x / uViewA.y;
            float spin = noise(gl_FragCoord.xy), start = noise(gl_FragCoord.yx + 17.0);
            float visible = 0.0;
            vec3 bounce = vec3(0.0);
            for (int i = 0; i < @SLICES@; i++) {
              float phi = (float(i) + spin) * 3.14159265 / float(@SLICES@);
              vec3 dir = vec3(cos(phi), sin(phi), 0.0);
              vec3 ortho = dir - v * dot(dir, v);
              vec3 axis = normalize(cross(dir, v));
              vec3 pn = n - axis * dot(n, axis);
              float len = max(length(pn), 1e-4);
              float cn = clamp(dot(pn, v) / len, -1.0, 1.0);
              float bend = (dot(ortho, pn) < 0.0 ? -1.0 : 1.0) * acos(cn);
              float slice = cn;
              for (int k = 0; k < 2; k++) {
                float side = k == 0 ? -1.0 : 1.0;
                float low = cos(bend + side * 1.57079633);
                float horizon = low, lit = low;
                for (int j = 0; j < @STEPS@; j++) {
                  float t = (float(j) + start) / float(@STEPS@);
                  t = t * t * reach + 1.4 / uHalf.x;
                  vec2 at = uv + side * t * vec2(dir.x, dir.y * aspect);
                  if (at.x < 0.0 || at.y < 0.0 || at.x > 1.0 || at.y > 1.0) break;
                  at = (floor(at * uHalf) + 0.5) / uHalf;
                  vec4 o = texture2D(uSurface, at);
                  if (o.a < 0.5) continue;
                  vec3 to = eye(at, o.x) - p;
                  float dist = max(length(to), 1e-4);
                  to /= dist;
                  float c = dot(to, v);
                  float fade = dist / uRadius;
                  horizon = max(horizon, mix(low, c, clamp(1.0 - fade * fade, 0.0, 1.0)));
                  if (uGather > 0.0 && c > lit) {
                    float toward = clamp(dot(n, to), 0.0, 1.0) * (0.25 + 0.75 * clamp(-dot(normalOf(o), to), 0.0, 1.0));
                    float near = clamp(1.0 - dist / uReach, 0.0, 1.0);
                    bounce += texture2D(uColor, at).rgb * ((c - lit) * toward * near);
                    lit = mix(lit, c, near);
                  }
                }
                float h = bend + clamp(side * acos(clamp(horizon, -1.0, 1.0)) - bend, -1.57079633, 1.57079633);
                slice += 2.0 * h * sin(bend) - cos(2.0 * h - bend);
              }
              visible += len * 0.25 * (slice + cn);
            }
            visible = clamp(visible / float(@SLICES@), 0.0, 1.0);
            // Never quite black: these surfaces are painted, not lit from nowhere else.
            return vec4(bounce / float(@SLICES@), 0.2 + 0.8 * pow(max(visible, 1e-4), uStrength));
          }
          void main() { gl_FragColor = pixel(); }
          """;

    /**
     * Shadows of what is on screen: from each surface towards the light, stopping behind anything
     * no thicker than a character. Softer and fainter with distance from the caster.
     */
    static final String SHADOW = """
      #version 120
      uniform sampler2D uDepth;
      uniform vec2 uHalf, uFull;
      uniform float uEvery;
      uniform vec3 uLight;      // towards the light, eye space
      uniform float uLength;    // world units
      """ + SURFACE_READ + VIEW + NOISE + """
          vec4 pixel() {
            vec2 uv = gl_FragCoord.xy / uHalf;
            vec4 s = texture2D(uSurface, uv);
            vec3 n = normalOf(s);
            float facing = dot(n, uLight);
            if (s.a < 0.5 || facing <= 0.02) { return vec4(1.0); }
            vec3 p = eye((floor(gl_FragCoord.xy) * uEvery + 0.5) / uFull, s.x) + n * (0.0025 * s.x + grain(s.x));
            float start = noise(gl_FragCoord.xy + 5.0);
            float shade = 0.0;
            for (int i = 0; i < @SHADOW_STEPS@; i++) {
              float t = (float(i) + start) / float(@SHADOW_STEPS@);
              t *= 0.35 + 0.65 * t;
              vec3 q = p + uLight * (uLength * t + 0.01);
              if (q.z > -1e-4) break;
              vec2 at = screen(q);
              if (at.x < 0.0 || at.y < 0.0 || at.x > 1.0 || at.y > 1.0) break;
              float behind = -q.z - lin(texture2D(uDepth, at).r);
              if (behind > 0.0015 * s.x + grain(s.x) && behind < 0.55 + 0.3 * t) {
                vec2 edge = smoothstep(vec2(0.0), vec2(0.04), min(at, 1.0 - at));
                shade = max(shade, (1.0 - t * t) * edge.x * edge.y);
              }
            }
            shade *= smoothstep(0.02, 0.25, facing);
            return vec4(1.0 - shade);
          }
          void main() { gl_FragColor = pixel(); }
          """;

    /**
     * Keeps to the pixel's own plane, so nothing bleeds off a silhouette. Light, shadow and the mirror image at once:
     * finding the weights is most of the work.
     */
    static final String DENOISE = """
      #version 120
      uniform sampler2D uTex, uShadow, uMirror;
      uniform vec2 uHalf, uStep;
      """ + SURFACE_READ + VIEW + """
          void main() {
            vec2 uv = gl_FragCoord.xy / uHalf;
            vec4 s = texture2D(uSurface, uv);
            vec4 light = texture2D(uTex, uv), shadow = texture2D(uShadow, uv);
          #ifdef MIRROR
            vec4 mirror = texture2D(uMirror, uv);
          #endif
            float total = 1.0;
            if (s.a > 0.5) {
              vec3 n = normalOf(s), p = eye(uv, s.x);
              for (int i = -4; i <= 4; i++) {
                if (i == 0) continue;
                vec2 at = uv + uStep * float(i);
                vec4 o = texture2D(uSurface, at);
                if (o.a < 0.5) continue;
                float off = abs(dot(eye(at, o.x) - p, n)) / (0.004 * s.x + grain(s.x));
                float w = exp(-float(i * i) * 0.09 - off * off) * pow(clamp(dot(n, normalOf(o)), 0.0, 1.0), 6.0);
                light += texture2D(uTex, at) * w;
                shadow += texture2D(uShadow, at) * w;
          #ifdef MIRROR
                mirror += texture2D(uMirror, at) * w;
          #endif
                total += w;
              }
            }
            gl_FragData[0] = light / total;
            gl_FragData[1] = shadow / total;
          #ifdef MIRROR
            gl_FragData[2] = mirror / total;
          #endif
          }
          """;

    /** Mirror image on level ground only; a is how much of it to show. */
    static final String REFLECT = """
      #version 120
      uniform sampler2D uDepth, uColor;
      uniform vec2 uHalf, uFull;
      uniform float uEvery;
      uniform vec3 uUp;
      """ + SURFACE_READ + VIEW + NOISE + """
          vec4 pixel() {
            vec2 uv = gl_FragCoord.xy / uHalf;
            vec4 s = texture2D(uSurface, uv);
            vec3 n = normalOf(s);
            float level = smoothstep(0.96, 0.995, dot(n, uUp));
            if (s.a < 0.5 || level <= 0.0) { return vec4(0.0); }
            vec3 p = eye((floor(gl_FragCoord.xy) * uEvery + 0.5) / uFull, s.x);
            vec3 v = normalize(p);
            vec3 r = reflect(v, uUp);
            float start = noise(gl_FragCoord.xy + 11.0);
            vec4 hit = vec4(0.0);
            float last = 0.0;
            for (int i = 0; i < 24; i++) {
              float t = (float(i) + start) / 24.0;
              t = 0.03 + 3.0 * t * t;
              vec3 q = p + r * t;
              vec2 at = screen(q);
              if (q.z > -0.05 || at.x < 0.0 || at.y < 0.0 || at.x > 1.0 || at.y > 1.0) break;
              float behind = -q.z - lin(texture2D(uDepth, at).r);
              if (behind > grain(s.x) && behind < 0.25 + t - last) {
                vec2 edge = smoothstep(vec2(0.0), vec2(0.08), min(at, 1.0 - at));
                hit = vec4(texture2D(uColor, at).rgb, (1.0 - t / 3.03) * edge.x * edge.y);
                break;
              }
              last = t;
            }
            float fresnel = 0.35 + 0.65 * pow(1.0 - clamp(-dot(v, uUp), 0.0, 1.0), 3.0);
            hit.a *= level * fresnel;
            return vec4(hit.rgb * hit.a, hit.a);
          }
          void main() { gl_FragColor = pixel(); }
          """;

    /**
     * Puts the lighting on the picture. Smoke, fire and beams were drawn after the solid world and
     * write no depth, so only the light that came through them is changed: with O the solid world
     * and F the finished scene, F >= through * O in every channel.
     */
    static final String LIT = """
      #version 120
      uniform sampler2D uScene, uSolid, uDepth, uIndirect, uShadow, uReflection;
      uniform vec2 uFull, uHalf;
      uniform vec2 uLightDir;   // on screen
      uniform vec3 uLightColor;
      uniform float uEvery;
      uniform float uAo, uBounce, uShade, uRim, uRelief, uOutline, uMirror;
      uniform vec4 uLamp[@LAMPS@];       // eye space, reach
      uniform vec3 uLampColor[@LAMPS@];
      uniform float uLampLight, uLampGlow;
      """ + SURFACE_READ + VIEW + """
          const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
          float z(vec2 uv) { return lin(texture2D(uDepth, uv).r); }
          vec4 pixel() {
            vec2 t = 1.0 / uFull;
            vec2 uv = gl_FragCoord.xy * t;
            vec3 f = texture2D(uScene, uv).rgb;
            float d = texture2D(uDepth, uv).r;

            // Light scattered on the way to the eye: the integral of 1 / distance^2 to a lamp along the ray, up to
            // the surface, so a lamp behind a wall does not glow through it.
            vec3 view = eye(uv, lin(d));
            vec3 air = vec3(0.0);
            if (uLampGlow > 0.0) {
              float far = length(view);
              vec3 ray = view / far;
              for (int i = 0; i < @LAMPS@; i++) {
                float reach = uLamp[i].w;
                if (reach <= 0.0) break;
                float along = dot(uLamp[i].xyz, ray);
                float miss = max(length(uLamp[i].xyz - ray * along), 0.02 * reach);
                if (miss > reach) continue;
                float edge = 1.0 - miss / reach;
                air += uLampColor[i] * (atan((far - along) / miss) + atan(along / miss)) / miss * edge * edge * 0.06 * reach;
              }
              air = air / (1.0 + max(air.r, max(air.g, air.b))) * uLampGlow;
            }
            if (sky(d)) { return vec4(f + air * (1.0 - f), 1.0); }
            vec3 o = texture2D(uSolid, uv).rgb;
            vec3 ratio = (f + 0.004) / (o + 0.004);
            float through = clamp(min(ratio.r, min(ratio.g, ratio.b)), 0.0, 1.0);
            float zc = lin(d), rough = grain(zc);

            // Reduced texel i stands for full-size pixel i * uEvery. A texel off this surface has no say.
            vec2 h = floor(gl_FragCoord.xy) / uEvery;
            vec2 base = floor(h), part = h - base;
            vec4 indirect = vec4(0.0), mirror = vec4(0.0);
            vec2 bend = vec2(0.0);
            float shadow = 0.0, total = 0.0;
            for (int i = 0; i < 4; i++) {
              vec2 c = vec2(i == 1 || i == 3 ? 1.0 : 0.0, i >= 2 ? 1.0 : 0.0);
              vec2 at = (base + c + 0.5) / uHalf;
              vec2 b = mix(1.0 - part, part, c) + 0.02;
              vec4 s = texture2D(uSurface, at);
              float off = (s.x - zc) / (0.006 * zc + rough);
              float w = b.x * b.y * (1e-4 + s.a / (1.0 + off * off * off * off));
              indirect += texture2D(uIndirect, at) * w;
              if (uShade > 0.0) shadow += texture2D(uShadow, at).r * w;
              bend += s.yz * w;
              if (uMirror > 0.0) mirror += texture2D(uReflection, at) * w;
              total += w;
            }
            indirect /= total;
            shadow /= total;
            bend /= total;
            mirror /= total;

            vec3 lit = o;
            float ol = dot(o, LUMA), open = uAo > 0.0 ? indirect.a : 1.0;
            if (uRelief > 0.0) {
              // The painted texture as a height map, lit from the light's side of the screen.
              vec2 e = uLightDir * t * 1.25;
              float da = texture2D(uDepth, uv + e).r, db = texture2D(uDepth, uv - e).r;
              float flat_ = 1.0 - smoothstep(0.004, 0.012, (max(abs(lin(da) - zc), abs(lin(db) - zc)) - rough) / zc);
              float slope = dot(texture2D(uSolid, uv - e).rgb - texture2D(uSolid, uv + e).rgb, LUMA);
              lit *= 1.0 + uRelief * flat_ * clamp(slope * 2.2 / (ol + 0.12), -0.45, 0.6);
            }
            vec3 closed = vec3(1.0), shade = vec3(1.0);
            if (uAo > 0.0) {
              // Bright surfaces fill their own creases with light (fit after Jimenez et al. 2016).
              float a = open;
              vec3 k = clamp(o, 0.0, 1.0);
              closed = max(vec3(a), ((a * (2.0404 * k - 0.3324) + (0.6417 - 4.7951 * k)) * a + (2.7552 * k + 0.6903)) * a);
            }
            if (uShade > 0.0) shade = mix(vec3(0.34, 0.38, 0.52), vec3(1.0), 1.0 - (1.0 - shadow) * uShade);
            // Mostly the darker of the two: the game paints its own shadow under a character, and all three multiplied
            // leave a black hole.
            lit *= min(closed, shade) * mix(vec3(1.0), max(closed, shade), 0.3);
            // Added light is less where it is bright already, in any one channel too: orange metal would go flat.
            float full = mix(ol, max(o.r, max(o.g, o.b)), 0.6), room = 1.0 - 0.75 * smoothstep(0.35, 0.95, full);
            if (uLampLight > 0.0) {
              // The game lights corners only and blends across the face; a lamp's pool on a large tile is lost.
              vec3 n = vec3(bend, sqrt(max(0.0, 1.0 - dot(bend, bend)))), pool = vec3(0.0);
              for (int i = 0; i < @LAMPS@; i++) {
                float reach = uLamp[i].w;
                if (reach <= 0.0) break;
                vec3 to = uLamp[i].xyz - view;
                float dist = max(length(to), 1e-4);
                float fall = clamp(1.0 - dist / reach, 0.0, 1.0);
                pool += uLampColor[i] * fall * fall * clamp(dot(n, to) / dist * 0.75 + 0.25, 0.0, 1.0);
              }
              lit += pool * (o * 1.5 + 0.03) * mix(0.5, 1.0, open) * uLampLight * room;
            }
            // without bounce light nothing drew that texture, and NaN * 0 is still NaN
            if (uBounce > 0.0) lit += indirect.rgb * (o * 1.1 + 0.07) * uBounce * room;
            // The nearer to full a pixel was, the less it is brightened, so what was darker beside it stays darker.
            float before = min(max(o.r, max(o.g, o.b)), 1.0), after = max(lit.r, max(lit.g, lit.b));
            lit /= 1.0 + before * before * before * before * max(after / (before + 0.01) - 1.0, 0.0);
            if (uMirror > 0.0) lit = mix(lit, lit * 0.6 + mirror.rgb / max(mirror.a, 1e-3) * (0.35 + ol), mirror.a * uMirror);
            if (uRim > 0.0 || uOutline > 0.0) {
              vec2 px = 0.022 / (zc * uViewA);
              px = max(px, t * 1.5);
              vec2 e = uLightDir * px;
              float gap = min(z(uv + e), z(uv + e * 0.5)) - zc - rough; // both: a crack between two faces is not an edge
              float edge = smoothstep(0.12, 0.45, gap);
              lit += uRim * edge * (o * 1.6 + 0.12) * uLightColor;
              if (uOutline > 0.0) {
                vec2 q = max(0.012 / (zc * uViewA), t);
                float far = max(max(z(uv + vec2(q.x, 0.0)), z(uv - vec2(q.x, 0.0))), max(z(uv + vec2(0.0, q.y)), z(uv - vec2(0.0, q.y))));
                lit *= 1.0 - uOutline * smoothstep(0.1, 0.3, far - zc - rough) * (1.0 - edge * clamp(uRim * 2.0, 0.0, 1.0));
              }
            }
            f = max(f + through * (lit - o), 0.0);
            return vec4(f + air * max(1.0 - f, 0.0), 1.0);
          }
          void main() { gl_FragColor = pixel(); }
          """;

    /**
     * The game may still draw solid things after it first stops writing depth, most of all in an area
     * just entered. Left out of the picture of the solid world, they would count as added light and
     * glow all over.
     */
    static final String SOLID = """
      #version 120
      uniform sampler2D uScene, uDepth, uDepthThen;
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        if (abs(texture2D(uDepth, uv).r - texture2D(uDepthThen, uv).r) < 1.5e-7) discard;
        gl_FragColor = texture2D(uScene, uv);
      }
      """;

    /**
     * What glows. The brightest channel counts as colours get purer (crystals, neon); painted white
     * (snow, frost, a sunlit wall) stays under the default threshold however brightly it is lit. Light
     * added over the solid world is a real light source and glows on its own account, unless it is
     * colourless: that is mostly see-through frost. Weighted by brightness so a single hot pixel
     * cannot flicker.
     */
    static final String BRIGHT = """
      #version 120
      uniform sampler2D uTex, uScene, uSolid;
      uniform vec2 uOff;       // one source pixel
      uniform float uThreshold, uEffects;
      const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
      float tint(float pure) { return (0.25 + 0.75 * pure) * mix(0.1, 1.0, smoothstep(0.1, 0.4, pure)); }
      vec4 tap(vec2 uv) {
        vec3 c = texture2D(uTex, uv).rgb;
        float peak = max(c.r, max(c.g, c.b)), least = min(c.r, min(c.g, c.b));
        float pure = smoothstep(0.6, 0.92, (peak - least) / (peak + 1e-3));
        float level = mix(0.8 * min(dot(c, LUMA), 1.0), peak * 0.96, pure);
        vec3 glow = c * smoothstep(uThreshold, uThreshold + max(1.0 - uThreshold, 0.2), level);
        if (uEffects > 0.0) {
          vec3 f = texture2D(uScene, uv).rgb, o = texture2D(uSolid, uv).rgb;
          vec3 ratio = (f + 0.004) / (o + 0.004);
          vec3 added = max(f - o * clamp(min(ratio.r, min(ratio.g, ratio.b)), 0.0, 1.0), 0.0);
          float most = max(added.r, max(added.g, added.b)), few = min(added.r, min(added.g, added.b));
          glow += added * uEffects * smoothstep(0.12, 0.6, most) * tint(1.0 - few / (most + 1e-3));
        }
        float w = 1.0 / (1.0 + max(glow.r, max(glow.g, glow.b)));
        return vec4(glow * w, w);
      }
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        vec4 s = tap(uv) * 2.0;
        s += tap(uv + uOff * vec2(-2.0, -2.0)) + tap(uv + uOff * vec2(2.0, -2.0));
        s += tap(uv + uOff * vec2(-2.0, 2.0)) + tap(uv + uOff * vec2(2.0, 2.0));
        gl_FragColor = vec4(s.rgb / s.a, 1.0);
      }
      """;

    /** 13 bilinear taps (Jimenez 2014): halving without shimmer. */
    static final String DOWN = """
      #version 120
      uniform sampler2D uTex;
      uniform vec2 uOff;       // one source pixel
      vec3 s(vec2 uv, float x, float y) { return texture2D(uTex, uv + uOff * vec2(x, y)).rgb; }
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        vec3 c = s(uv, 0.0, 0.0) * 0.125;
        c += (s(uv, -1.0, -1.0) + s(uv, 1.0, -1.0) + s(uv, -1.0, 1.0) + s(uv, 1.0, 1.0)) * 0.125;
        c += (s(uv, -2.0, 0.0) + s(uv, 2.0, 0.0) + s(uv, 0.0, -2.0) + s(uv, 0.0, 2.0)) * 0.0625;
        c += (s(uv, -2.0, -2.0) + s(uv, 2.0, -2.0) + s(uv, -2.0, 2.0) + s(uv, 2.0, 2.0)) * 0.03125;
        gl_FragColor = vec4(c, 1.0);
      }
      """;

    /** The wider level through a 3x3 tent, added to this level. */
    static final String UP = """
      #version 120
      uniform sampler2D uTex, uWide;
      uniform vec2 uOff;       // one pixel of the wider level
      uniform float uKeep, uSpread;
      vec3 s(vec2 uv, float x, float y) { return texture2D(uWide, uv + uOff * vec2(x, y)).rgb; }
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        vec3 c = s(uv, 0.0, 0.0) * 0.25;
        c += (s(uv, -1.0, 0.0) + s(uv, 1.0, 0.0) + s(uv, 0.0, -1.0) + s(uv, 0.0, 1.0)) * 0.125;
        c += (s(uv, -1.0, -1.0) + s(uv, 1.0, -1.0) + s(uv, -1.0, 1.0) + s(uv, 1.0, 1.0)) * 0.0625;
        gl_FragColor = vec4(texture2D(uTex, uv).rgb * uKeep + c * uSpread, 1.0);
      }
      """;

    /** Glow smeared away from a sun above the screen; run twice, the second pass filling the gaps of the first. */
    static final String SHAFTS = """
      #version 120
      uniform sampler2D uTex, uDepth;
      uniform vec2 uSun;
      uniform float uReach, uSky;
      """ + VIEW + """
          void main() {
            vec2 uv = gl_TexCoord[0].st;
            vec2 to = (uSun - uv) * uReach / 10.0;
            vec3 c = vec3(0.0);
            float w = 1.0, total = 0.0;
            for (int i = 0; i < 10; i++) {
              vec2 at = uv + to * float(i);
              // From the sky alone: a fire would throw one hard streak across the floor.
              float open = uSky < 0.5 || sky(texture2D(uDepth, at).r) ? 1.0 : 0.0;
              c += texture2D(uTex, at).rgb * w * open * step(at.y, 1.0);
              total += w;
              w *= 0.9;
            }
            gl_FragColor = vec4(c / total, 1.0);
          }
          """;

    /** Golden-angle disc; a sharp sample does not leak into the blur. a is the blur amount. */
    static final String TILT = """
      #version 120
      uniform sampler2D uTex;
      uniform vec2 uOff;
      uniform float uAmount;
      float blur(vec2 uv) { return smoothstep(0.14, 0.5, abs(uv.y - 0.47)); }
      void main() {
        vec2 uv = gl_TexCoord[0].st;
        float b = blur(uv), radius = b * uAmount;
        vec3 sum = texture2D(uTex, uv).rgb;
        float total = 1.0;
        for (int i = 1; i < 28; i++) {
          float a = float(i) * 2.39996323, r = sqrt(float(i) / 27.0);
          vec2 at = uv + vec2(cos(a), sin(a)) * r * radius * uOff;
          vec3 c = texture2D(uTex, at).rgb;
          float w = (0.2 + blur(at)) * (1.0 + 2.0 * dot(c, c) / 3.0);
          sum += c * w;
          total += w;
        }
        gl_FragColor = vec4(sum / total, clamp(radius * 0.5, 0.0, 1.0));
      }
      """;

    /**
     * Haze, glow, local contrast, grade. The picture is painted for a plain display, so mid tones
     * are left alone and only what the lighting pushed near white is rolled off, by the brightest
     * channel to keep its hue.
     */
    static final String FINAL = """
      #version 120
      uniform sampler2D uScene, uBloomTex, uWideTex, uAirTex, uShaftTex, uTiltTex, uDepth;
      uniform float uBloom, uSaturation, uVibrance, uContrast, uVignette, uClarity, uHaze, uHazeStart, uShafts, uTilt, uGrain, uSpread;
      uniform vec3 uShadowTone, uLightTone, uGain;
      uniform float uLook;
      """ + VIEW + NOISE + """
          const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
          void main() {
            vec2 uv = gl_TexCoord[0].st;
            vec3 c = texture2D(uScene, uv).rgb;
            if (uTilt > 0.0) { vec4 b = texture2D(uTiltTex, uv); c = mix(c, b.rgb, b.a); }
            if (uClarity > 0.0) {
              // Large steps are edges of things: lifting those would draw halos.
              float solid = sky(texture2D(uDepth, uv).r) ? 0.0 : 1.0;
              float l = dot(c, LUMA), detail = l - dot(texture2D(uWideTex, uv).rgb, LUMA);
              float gain = solid * uClarity * detail * exp(-detail * detail * 22.0) * (1.0 - smoothstep(0.7, 1.0, l));
              c *= max(0.0, 1.0 + gain / (l + 0.08));
            }
            if (uHaze > 0.0) {
              float d = texture2D(uDepth, uv).r;
              float amount = 1.0 - exp(-max(lin(d) - uHazeStart, 0.0) * 0.09);
              if (sky(d)) amount = 0.35;
              vec3 air = texture2D(uAirTex, uv).rgb;
              air = mix(vec3(dot(air, LUMA)), air, 1.25) * 1.15 + vec3(0.012, 0.018, 0.03);
              c = mix(c, max(air, 0.0), amount * uHaze);
            }
            // Not where it is bright already: that would wash out, and flatten the source itself.
            float room = 1.0 - clamp(mix(dot(c, LUMA), max(c.r, max(c.g, c.b)), 0.75), 0.0, 1.0);
            // Glow in the air, and its light on whatever is near it.
            vec3 glow = texture2D(uBloomTex, uv).rgb * uBloom;
            c += (glow * 0.4 + c * glow * 1.8) * room;
            if (uShafts > 0.0) c += texture2D(uShaftTex, uv).rgb * uShafts * room;
            float peak = max(c.r, max(c.g, c.b));
            if (peak > 0.86) {
              c *= (0.86 + 0.14 * (1.0 - exp(-(peak - 0.86) / 0.14))) / peak;
              // What outshines the display goes white-hot, fire by way of yellow.
              vec3 hot = mix(vec3(1.0), vec3(1.0, 0.8, 0.3), smoothstep(0.1, 0.5, c.r - c.b));
              c = mix(c, hot, clamp((peak - 1.0) * 0.55, 0.0, 0.6));
            }

            // Around the brightness of the surroundings where it is known: a fixed middle grey sinks dark levels a little.
            float g = dot(c, LUMA);
            float middle = uSpread > 0.5 ? clamp(dot(texture2D(uAirTex, uv).rgb, LUMA), 0.08, 0.6) : 0.5;
            c *= pow((g + 0.004) / (middle + 0.004), uContrast - 1.0);
            g = dot(c, LUMA);
            if (uLook > 0.0) {
              vec3 toned = c * uGain + uShadowTone * (1.0 - smoothstep(0.0, 0.55, g)) * (0.25 + g) + uLightTone * smoothstep(0.35, 1.0, g) * g;
              c = max(mix(c, toned, uLook), 0.0);
              g = dot(c, LUMA);
            }
            float most = max(c.r, max(c.g, c.b)), least = min(c.r, min(c.g, c.b));
            float dull = 1.0 - (most - least) / (most + 1e-3);
            float strength = mix(uSaturation + uVibrance * dull * dull, 1.0, smoothstep(0.6, 1.0, g));
            c = max(mix(vec3(g), c, strength), 0.0);
            peak = max(c.r, max(c.g, c.b));
            if (peak > 1.0) c /= peak;
            c *= 1.0 - uVignette * smoothstep(0.35, 1.0, length(uv - 0.5) * 1.4142);
            // One step of an 8-bit display, always: haze and glow band without it.
            float n = noise(gl_FragCoord.xy) - 0.5;
            float speck = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453) - 0.5;
            c += n / 255.0 + speck * uGrain * 0.12 * (1.0 - g);
            gl_FragColor = vec4(c, 1.0);
          }
          """;

    /**
     * Smooths stair-stepped edges of the finished scene: finds the edge's direction, walks to both
     * ends and shifts the sample across the edge by how close the nearer end is (the idea of FXAA,
     * Lottes 2009; own code).
     */
    static final String EDGES = """
      #version 120
      uniform sampler2D uTex;
      uniform vec2 uOff;
      float l(vec2 uv) { return dot(texture2D(uTex, uv).rgb, vec3(0.299, 0.587, 0.114)); }
      vec4 pixel() {
        vec2 uv = gl_TexCoord[0].st;
        vec3 color = texture2D(uTex, uv).rgb;
        float m = dot(color, vec3(0.299, 0.587, 0.114));
        float n = l(uv + vec2(0.0, uOff.y)), s = l(uv - vec2(0.0, uOff.y));
        float e = l(uv + vec2(uOff.x, 0.0)), w = l(uv - vec2(uOff.x, 0.0));
        float high = max(m, max(max(n, s), max(e, w))), low = min(m, min(min(n, s), min(e, w)));
        float range = high - low;
        if (range < max(0.04, high * 0.1)) { return vec4(color, 1.0); }
        float ne = l(uv + uOff), sw = l(uv - uOff);
        float nw = l(uv + vec2(-uOff.x, uOff.y)), se = l(uv + vec2(uOff.x, -uOff.y));
        float across = abs(nw + ne - 2.0 * n) + 2.0 * abs(w + e - 2.0 * m) + abs(sw + se - 2.0 * s);
        float down = abs(nw + sw - 2.0 * w) + 2.0 * abs(n + s - 2.0 * m) + abs(ne + se - 2.0 * e);
        bool flat_ = down >= across;
        float a = flat_ ? s : w, b = flat_ ? n : e;
        float ga = abs(a - m), gb = abs(b - m);
        float pitch = flat_ ? uOff.y : uOff.x;
        if (ga >= gb) pitch = -pitch;
        float mean = 0.5 * ((ga >= gb ? a : b) + m), limit = 0.25 * max(ga, gb);
        vec2 normal = flat_ ? vec2(0.0, pitch) : vec2(pitch, 0.0);
        vec2 along = flat_ ? vec2(uOff.x, 0.0) : vec2(0.0, uOff.y);
        vec2 mid = uv + normal * 0.5;
        float dn = 0.0, dp = 0.0, en = 0.0, ep = 0.0;
        bool stopN = false, stopP = false;
        float reach = 1.0;
        for (int i = 0; i < 9; i++) {
          if (!stopN) { dn = reach; en = l(mid - along * reach) - mean; stopN = abs(en) >= limit; }
          if (!stopP) { dp = reach; ep = l(mid + along * reach) - mean; stopP = abs(ep) >= limit; }
          if (stopN && stopP) break;
          reach += i < 4 ? 1.0 : (i < 6 ? 2.0 : 4.0);
        }
        float shift = 0.0;
        float endSide = dn < dp ? en : ep;
        if ((endSide < 0.0) != (m - mean < 0.0)) shift = 0.5 - min(dn, dp) / (dn + dp);
        float soft = clamp(abs((2.0 * (n + s + e + w) + ne + nw + se + sw) / 12.0 - m) / range, 0.0, 1.0);
        soft = soft * soft * (3.0 - 2.0 * soft);
        shift = max(shift, soft * soft * 0.6);
        return vec4(texture2D(uTex, uv + normal * shift).rgb, 1.0);
      }
      void main() { gl_FragColor = pixel(); }
      """;

    private SkGfxFxShaders() {}
}
