# Project memory: skgfx

Durable decisions and gotchas that the code, README and git history do not carry. Conclusions only; update in the same pass as the change.

## Direction (as of 2026-11-28)
- Frame generation is desktop only; mobile (`mobile/skgfx.c`) stays scale, CAS, HUD and shader effects. Desktop target order: Windows, then Linux, then macOS; the goal is stable and fast, not just working. Reusing code from elsewhere is allowed after a licence check (FidelityFX SDK is MIT; lsfg-vk is not reusable).
- Existing frame generation: depth and camera-delta reprojection (`SkGfxCamera`, `SkGfxPipeline.REPROJECT_SOURCE`, `#version 120`) with a blend fallback, paced by `SkGfxPacer`. Camera motion only, no per-object motion.
- macOS GL is capped at 4.1 with no compute, so any flow or warp pass must be a fragment shader (GLSL 120 compatible) to stay cross-platform.

## Shader effects (as of 2026-11-30)
- Ambient occlusion, bloom, grading and vignette are one switch with no presets (frame rate was identical across presets). Desktop: `-Dskgfx.fx=true`, defaults in `desktop/src/main/resources/skgfx-settings.json`, overridable with `-Dskgfx.fx.<option>`. Keep the `FX_*` constants in `mobile/skgfx.c` equal to the schema defaults (`SkGfxMobileDefaultsTest`).
- Write-back bug (fixed in 1.1.1, same on iOS): applying the grade overwrote the scene colour, and pixels the game does not redraw were regraded every frame until black. Fix: keep a raw copy and restore it after present (`SkGfxFx.restoreRaw` from `SkGfxPipeline.afterSwap`, skipped under MSAA).
- Bright-area retune: bright pass on luminance with a soft knee, bloom scaled by `1 - scene luminance`, no shoulder, saturation eased above luma 0.6. Defaults bloom 0.5, threshold 0.8, saturation 1.05; the thresholds are the knobs. Not yet seen on a phone GPU.

## Effects and Sharp HUD on mobile (as of 2026-12-24)
- `skgfx_present` runs the effects only over a frame whose HUD start was found. Without one the game's windows are already in the scene, so occlusion would be drawn over them. A host must also keep the surface the size it told the game, or the HUD start never matches.
- The world's projection is taken only before the HUD start: the HUD's 3D pictures (about 5 depth-tested draws, near 1, far 100; the world is near 1, far 50) have their own, and with a HUD layer the effects run after them. Taking it later switched the occlusion off in about a third of the frames. Desktop runs the effects at the HUD start, so it never had this.

## Testing in the real game (macOS)
- Run the game directly with Zulu 25 `java -javaagent:desktop/target/skgfx-agent.jar -Dskgfx.fx=true`, env `SteamAppId=99900 SteamGameId=99900`, the Steam client running, no `-XstartOnFirstThread` (the game's GLFW deadlocks). The classpath comes from the `code =` lines of `getdown.txt`.
- The agent logs to the game's `projectx.log`, not the console. The frame rate is CPU-bound (about 110 fps), so measure GPU cost with `-Dskgfx.gpuTime=true`.
- Without the game: `SkGfxFxHarness 1920 1200` (GL 2.1 on Metal) renders the chain offscreen; classpath from `./mvnw dependency:build-classpath` plus the three lwjgl `natives-macos-arm64` jars, with `-XstartOnFirstThread`.
- A real mouse click (CGEvent) is needed to pick the first knight; then type `/training` in chat. Focus the game before each synthetic key.

## Releases
- The pom version and a `v*` tag publish a release through CI; SKradle picks up the newest release by itself, so check the run went green.
- Licence: MPL-2.0, because the GPL-3.0 iOS app compiles `mobile/` in. It must stay GPL-compatible: no non-commercial licence and never MPL Exhibit B.
