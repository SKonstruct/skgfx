// SKapsule's graphics present pass: render the game offscreen, sharpen it (CAS) on the way to the
// window, and optionally keep the HUD in its own full-resolution layer ("Sharp HUD").
//
// The single source for SKapsule (Android) and SKapsule-iOS. Everything runs on
// the game's render thread with its GL context current, except skgfx_set_config(). It talks to gl4es
// through the hook table in gl4es' framebuffers.h, and fails open: any trouble leaves the game
// drawing straight into the window as before.
#ifndef SKGFX_H
#define SKGFX_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Any thread. enabled = draw offscreen at all (scale / sharpening / Sharp HUD wanted); scale is the
// scene's share of the window size (0.25..1); sharpen 0..1; hud = Sharp HUD.
void skgfx_set_config(int enabled, float scale, float sharpen, int hud);

// Any thread. Shader effects (ambient occlusion, bloom, colour grading on the 3D scene): on or off. Turning them on
// also engages the offscreen path (skgfx_set_config's enabled need not be set), and they need ES 3 or the depth-texture
// extensions; without them this does nothing.
void skgfx_set_fx(int on);

// Any thread, any time. How much the shader effects do; without this call SKGFX_FX_LOW, the look skgfx_set_fx alone has
// always given. Medium and up run another chain (ES 3): horizon-based occlusion, shadows away from the area's own
// light, the light and glow of its lamps, a wide multi-level bloom, edge anti-aliasing, local contrast, split toning
// and dithering. High adds light bounced between surfaces, relief on textures, a rim light, keeps smoke and fire out of
// the shading and, when the scene is smaller than the window, upscales along edges. Ultra adds floor reflections, haze
// and more samples. A quality the GPU refuses falls back to low. Never changes the size the game is told. Values
// outside the range are clamped.
enum { SKGFX_FX_LOW, SKGFX_FX_MEDIUM, SKGFX_FX_HIGH, SKGFX_FX_ULTRA };
void skgfx_set_fx_quality(int quality);

// The size the game should believe its window is, for a native window of nw x nh. With the offscreen
// path off the platform reports its own surface size, so this returns the input unchanged. Any thread.
//
// THE SIZE RULE (the apps mirror it: Android GfxSettings.gameSize/usesOffscreen, iOS SKGfxSettings.h). It depends ONLY
// on the Resolution scale and Sharp HUD, never on the shader effects:
//   - the offscreen path is on when sharpening > 0, or Sharp HUD is on and scale < 1, or the shader effects are on;
//   - the game believes the window is nw x nh when Sharp HUD is on and scale < 1 (the HUD gets its own full-size
//   layer),
//     otherwise round(scale * nw) x round(scale * nh) (scene and HUD at the scene's size; scale 1 is the window
//     itself).
// The effects only decide WHERE the chain runs: with a HUD layer, at present time on the scene target; without one,
// once per frame at the HUD start (the first full-window glOrtho after 20 depth-tested draws), and the game draws the
// HUD over the result; the scene itself is never written. Either way the HUD is never inside the effects.
void skgfx_believed_size(int nw, int nh, int *bw, int *bh);

// Whether the offscreen path is wanted and has not failed. Any thread.
int skgfx_wanted(void);

// Render thread, once, after gl4es is initialised (handle = dlopen of libgl4es). Returns 0 and stays
// inert if the pass cannot be set up.
int skgfx_init(void *gl4es);

// Render thread, every frame, just before the platform's buffer swap. window_fbo is the framebuffer
// the window shows (0 on Android). Returns 1 if the frame was composed onto it.
int skgfx_present(unsigned window_fbo, int nw, int nh);

// Render thread, every frame, right after the platform's buffer swap.
void skgfx_after_swap(unsigned window_fbo, int nw, int nh);

// Frames presented since start (any thread): the FPS counter reads this.
uint64_t skgfx_frames(void);

#ifdef __cplusplus
}
#endif
#endif
