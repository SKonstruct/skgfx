# skgfx

Graphics enhancements for Spiral Knights, shared by the SKonstruct launchers: render scale, contrast-adaptive
sharpening, a sharp HUD layer, an FPS counter and (experimental) frame generation.

> Unofficial fan project. Not affiliated with Grey Havens. Spiral Knights © Grey Havens, LLC.

## Layout

- `mobile/`: `skgfx.c` and `skgfx.h`, the present pass used by the Android and iOS apps (OpenGL ES through gl4es): render
  scale, sharpening, the Sharp HUD layer and the shader effects (`skgfx_set_fx`: ambient occlusion, bloom and colour grading
  in GLSL ES 1.00, the desktop agent's look with 6 occlusion samples and a quarter-size bloom; they need ES 3 or the depth
  texture extensions and are off without them). This is the single source for both apps. `mobile/tools/validate_shaders.py`
  compiles the embedded shaders with glslangValidator.
- `desktop/`: the Java agent for desktop Spiral Knights (see below). An independent Maven project.

## Desktop agent

`desktop/` builds `skgfx-agent.jar`, a Java agent that runs inside the game's JVM. It never touches the game's own
classes by name: it rewrites call sites of a few stable LWJGL methods (`glfwSwapBuffers`, `glBindFramebuffer`,
`glViewport`, `glScissor`, ...) so the game renders into an offscreen target that is scaled, optionally sharpened and
then presented. It keeps working across game updates and falls back to the plain calls if anything fails.

**Requires Java 24 or newer** (it rewrites classes with `java.lang.classfile`, final in Java 24; the jar is built for
Java 24). LWJGL is a compile-time (`provided`) dependency only: the agent uses the LWJGL 3 already on the game's
class path (built against 3.4.3).

### Build

```
cd desktop
./mvnw -B verify
```

This uses the bundled Apache Maven Wrapper (`mvnw.cmd` on Windows) and needs only a JDK 24 or newer on `JAVA_HOME` or `PATH` (CI builds with 25).
The jar is written to `desktop/target/skgfx-agent.jar`.

### Release

Pushing a tag `v<version>` (the version in `desktop/pom.xml`) runs the tests on all three systems, then publishes
`skgfx-agent.jar` and `SHA256SUMS.txt` as a GitHub Release. A published release is never replaced: SKradle's signed
module index pins the jar's URL and SHA-256, so a fix gets a new version and tag.

### Use

Add the agent and the properties you want to the game's JVM arguments:

```
-javaagent:/path/to/skgfx-agent.jar -Dskgfx.scale=1.5 -Dskgfx.sharpen=0.4
```

### Settings schema

The post-processing options are described in `desktop/src/main/resources/skgfx-settings.json`: each option's type, range,
default, label and description. The defaults are the look the `skgfx.fx` switch gives. The launchers can build settings
screens from it, so a new option needs no launcher release. Every release publishes it next to the jar as
`skgfx-settings.json`.

### Properties

With no properties set the agent does nothing visible except the FPS counter.

| Property | Values | Effect |
| --- | --- | --- |
| `skgfx.scale` | 0.25 to 4.0, default 1 | Render scale. Above 1 supersamples, below 1 renders smaller and upscales. |
| `skgfx.sharpen` | 0 to 1, default 0 | Contrast-adaptive sharpening strength (0 is a plain bilinear fetch). |
| `skgfx.hudsplit` | `true`/`false` | Draw the HUD in its own transparent layer at full resolution and composite it over the (scaled) scene. |
| `skgfx.counter` | `false` to disable | FPS counter at the top middle of the window; on by default. |
| `skgfx.fg` | `true`/`false` | Frame generation (experimental): shows a generated frame between real frames, made by following per-pixel motion (optical flow) and, without it, the camera's motion or a plain blend. Implies `skgfx.hudsplit` and `skgfx.stats`. |
| `skgfx.fg.flow` | `true` (default)/`false` | Optical flow for generated frames (fragment shaders, GL 2.1). `false` keeps camera reprojection only. Turns itself off for the session if the GPU or driver rejects it. |
| `skgfx.fg.multiplier` | 1.1 to 6.0 | Fixed mode: frames shown per real frame. When unset, frame generation is adaptive. |
| `skgfx.fg.target` | fps, default 0 | Adaptive mode: the frame rate to reach; 0 means the screen's refresh rate. |
| `skgfx.fg.swapinterval0` | `true` (default)/`false` | Whether frame generation forces `glfwSwapInterval(0)`. |
| `skgfx.fx` | `true`/`false` | Post-processing of the 3D scene (experimental): ambient occlusion, bloom, colour grading and vignette from the scene's depth, drawn before the HUD so the HUD is never touched. Reads the projection the game itself sets, so it needs no game classes. Implies `skgfx.hudsplit`. |
| `skgfx.fx.<option>` | per option | Overrides one option's default: `ao` (0 to 2), `aoRadius` (world units), `aoQuality` (0 to 2), `bloom` (0 to 3), `bloomThreshold`, `saturation`, `contrast`, `vignette` (0 to 1). Values are clamped to their range. |
| `skgfx.stats` | `true`/`false` | Log real fps and swap-to-swap spacing every few seconds. |
| `skgfx.debugTint` | `true`/`false` | Corner marker, for testing. |
| `skgfx.gpuTime` | `true`/`false` | Test aid: measure the GPU time of the agent's passes (stalls the pipeline). |
| `skgfx.fg.nowait` | `true`/`false` | Test aid: skip the waits between frames. |
| `skgfx.fg.debugHold` | `true`/`false` | Test aid: show a generated frame in place of the real one. |
| `skgfx.fg.debugShift` | `dx,dy,dz` | Test aid: replace the camera delta with a fixed eye-space translation. |
| `skgfx.trace` | `true`/`false` | Developer tool: record every GL/GLFW call of one or two frames to `skgfx-trace-<n>.txt`. |
| `skgfx.trace.frame` | frame number (counting from 1) | Start the capture at this frame (otherwise create `skgfx-trace.trigger` in the working directory). |
| `skgfx.trace.frames` | count, default 2 | Number of frames a capture covers. |

## License

Copyright (c) 2026 SirDank.

This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not
distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/. See [LICENSE](LICENSE). The sharpening shader follows AMD FidelityFX CAS; see [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
Versions published before this change stay under the MIT License.
