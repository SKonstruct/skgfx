package com.sirdank.skgfx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The mobile pass (mobile/skgfx.c) has the shader-effect values of skgfx-settings.json written into
 * it as constants; this keeps the two in step, so changing a default in the schema without the C
 * source fails the build.
 */
class SkGfxMobileDefaultsTest {
    private static final Map<String, String> CONSTANTS = Map.ofEntries(
            Map.entry("FX_AO", "ao"),
            Map.entry("FX_AO_RADIUS", "aoRadius"),
            Map.entry("FX_GI", "gi"),
            Map.entry("FX_SHADOWS", "shadows"),
            Map.entry("FX_SHADOW_LENGTH", "shadowLength"),
            Map.entry("FX_LAMPS", "lamps"),
            Map.entry("FX_LAMP_GLOW", "lampGlow"),
            Map.entry("FX_RELIEF", "relief"),
            Map.entry("FX_BLOOM", "bloom"),
            Map.entry("FX_BLOOM_THRESHOLD", "bloomThreshold"),
            Map.entry("FX_SATURATION", "saturation"),
            Map.entry("FX_CONTRAST", "contrast"),
            Map.entry("FX_VIGNETTE", "vignette"));

    @Test
    void theMobileConstantsAreTheSchemasDefaults() throws IOException {
        Path source = Path.of("..", "mobile", "skgfx.c");
        assumeTrue(Files.isRegularFile(source), "the mobile source is not next to the desktop project");
        String c = Files.readString(source);
        SkGfxFxSettings settings;
        try (InputStream in = SkGfxFxSettings.class.getResourceAsStream(SkGfxFxSettings.RESOURCE)) {
            settings = SkGfxFxSettings.load(new String(in.readAllBytes(), StandardCharsets.UTF_8), id -> null);
        }
        for (Map.Entry<String, String> e : CONSTANTS.entrySet()) {
            Matcher m = Pattern.compile("#define " + e.getKey() + " ([0-9.]+)f").matcher(c);
            assertTrue(m.find(), e.getKey() + " is defined in skgfx.c");
            assertEquals(
                    settings.get(e.getValue()), Float.parseFloat(m.group(1)), 1e-6, e.getKey() + " vs " + e.getValue());
        }
    }
}
