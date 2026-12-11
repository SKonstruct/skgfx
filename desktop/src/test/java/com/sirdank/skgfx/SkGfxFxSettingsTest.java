package com.sirdank.skgfx;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SkGfxFxSettingsTest {
    private static String schema() throws IOException {
        try (InputStream in = SkGfxFxSettings.class.getResourceAsStream(SkGfxFxSettings.RESOURCE)) {
            assertNotNull(in, "the schema ships inside the jar");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static SkGfxFxSettings with(Map<String, String> overrides) throws IOException {
        return SkGfxFxSettings.load(schema(), overrides::get);
    }

    @Test
    void everyDefaultIsInItsRangeAndTheSwitchChangesThePicture() throws IOException {
        SkGfxFxSettings s = with(Map.of());
        assertFalse(s.optionIds().isEmpty());
        for (String id : s.optionIds()) {
            SkGfxFxSettings.Option o = s.option(id);
            assertEquals(o.clamp(o.fallback()), o.fallback(), 1e-9, id + " default is out of range");
            assertEquals(o.fallback(), s.get(id), 1e-6, id);
        }
        assertTrue(s.anything(), "switched on, something changes");
        // The defaults are the strong look: occlusion, bloom, grading.
        assertTrue(s.get("ao") > 0f && s.get("bloom") > 0f);
    }

    @Test
    void aPropertyOverridesTheDefault() throws IOException {
        assertEquals(0.3f, with(Map.of("ao", "0.3")).get("ao"), 1e-6);
    }

    @Test
    void valuesAreClampedAndBadOnesIgnored() throws IOException {
        SkGfxFxSettings defaults = with(Map.of());
        SkGfxFxSettings s = with(Map.of("ao", "99", "bloom", "-4", "aoQuality", "1.4", "contrast", "abc"));
        assertEquals(2f, s.get("ao"), 1e-6, "clamped to the maximum");
        assertEquals(0f, s.get("bloom"), 1e-6, "clamped to the minimum");
        assertEquals(1f, s.get("aoQuality"), 1e-6, "an int option is rounded");
        assertEquals(defaults.get("contrast"), s.get("contrast"), 1e-6, "not a number: the default stays");
    }

    @Test
    void anUnknownOptionIsAnError() throws IOException {
        assertThrows(IllegalArgumentException.class, () -> with(Map.of()).get("nope"));
    }

    @Test
    void withEveryEffectAtItsOffValueNothingChangesTheFrame() throws IOException {
        SkGfxFxSettings s = with(Map.of("ao", "0", "bloom", "0", "vignette", "0", "saturation", "1", "contrast", "1"));
        assertFalse(s.anything());
    }

    @Test
    void aSchemaWithoutNumbersIsRefused() {
        assertThrows(
                IllegalArgumentException.class,
                () -> SkGfxFxSettings.load("{\"options\":{\"a\":{\"type\":\"float\"}}}", id -> null));
    }
}
