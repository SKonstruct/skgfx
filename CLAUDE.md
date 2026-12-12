# CLAUDE.md

Instructions for AI coding agents working in this repo. Keep changes the same size and style as the surrounding code, and stop and ask if a request conflicts with anything below.

@.claude/memory.md

## What this is

skgfx is a graphics layer for Spiral Knights: a desktop Java agent (`desktop/`, Maven, JDK 25, LWJGL call-site rewriting) and one C present pass (`mobile/skgfx.c`, shared by SKapsule and SKapsule-iOS as a submodule).

## Build and verify

- Desktop: `cd desktop && ./mvnw test`. CI is `.github/workflows/ci.yml` (3 OSes); `SkGfxShadersTest` compiles the shaders with glslang when it is installed.
- Format before committing: `cd desktop && ./mvnw spotless:apply` (Palantir Java Format, 120 columns) and `clang-format -i mobile/skgfx.c mobile/skgfx.h` (`mobile/.clang-format`).
- `mobile/skgfx.c` has no local build; it is compiled by the apps' CMake. Say so when a change to it is unbuilt.
- Do not claim a change works in the real game unless it ran there (see the memory file).

## Conventions

- Comments only for non-obvious why, toolchain or provenance. No narration of what the code does.
- No version numbers or per-change history in comments or docs; git holds that.
- Commit as the repo owner, plain conventional messages, no co-author trailer. Never auto-commit or push.
