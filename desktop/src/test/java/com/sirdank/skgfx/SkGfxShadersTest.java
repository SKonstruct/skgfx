package com.sirdank.skgfx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Compiles the post-processing shaders with the reference GLSL compiler ({@code glslangValidator})
 * when it is installed (CI's Linux job installs it): a typo or an unsupported construct fails here,
 * not in a player's game. Skipped when the tool is missing.
 */
class SkGfxShadersTest {
    private static boolean available() {
        try {
            Process p = new ProcessBuilder("glslangValidator", "--version")
                    .redirectErrorStream(true)
                    .start();
            p.getInputStream().readAllBytes();
            return p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    @Test
    void everyFxShaderCompiles() throws Exception {
        assumeTrue(available(), "glslangValidator is not installed");
        Path dir = Files.createTempDirectory("skgfx-shaders");
        try {
            for (int samples : new int[] {8, 12, 20}) {
                for (Map.Entry<String, String> shader : SkGfxFx.sources(samples).entrySet()) {
                    Path file = dir.resolve(shader.getKey() + "-" + samples + ".frag");
                    Files.writeString(file, shader.getValue());
                    Process p = new ProcessBuilder("glslangValidator", file.toString())
                            .redirectErrorStream(true)
                            .start();
                    String out = new String(p.getInputStream().readAllBytes());
                    assertEquals(0, p.waitFor(), shader.getKey() + " (" + samples + " samples): " + out);
                }
            }
        } finally {
            try (var files = Files.list(dir)) {
                for (Path f : (Iterable<Path>) files::iterator) Files.deleteIfExists(f);
            }
            Files.deleteIfExists(dir);
        }
    }
}
