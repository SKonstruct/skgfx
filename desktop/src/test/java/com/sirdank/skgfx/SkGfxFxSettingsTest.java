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
    void optionBeatsPresetBeatsQualityBeatsDefault() {
        String schema = """
                {"options": {
                  "a": {"type": "float", "min": 0, "max": 9, "default": 1},
                  "b": {"type": "float", "min": 0, "max": 9, "default": 1},
                  "c": {"type": "float", "min": 0, "max": 9, "default": 1},
                  "d": {"type": "float", "min": 0, "max": 9, "default": 1}},
                 "qualities": {"ultra": {"values": {"a": 2, "b": 2, "c": 2}}},
                 "presets": {"look": {"values": {"a": 3, "b": 3}}}}""";
        SkGfxFxSettings s = SkGfxFxSettings.load(schema, Map.of("quality", "ultra", "preset", "look", "a", "4")::get);
        assertEquals(4f, s.get("a"), 1e-6, "the option itself");
        assertEquals(3f, s.get("b"), 1e-6, "the preset");
        assertEquals(2f, s.get("c"), 1e-6, "the quality");
        assertEquals(1f, s.get("d"), 1e-6, "the default");
    }

    @Test
    void aQualityIsANameInAnyCaseOrANumber() throws IOException {
        for (int i = 0; i < SkGfxFxSettings.QUALITIES.size(); i++) {
            String name = SkGfxFxSettings.QUALITIES.get(i);
            assertEquals(i, with(Map.of("quality", name)).get("aoQuality"), 1e-6, name);
            assertSameValues(with(Map.of("quality", name)), with(Map.of("quality", String.valueOf(i))));
            assertSameValues(with(Map.of("quality", name)), with(Map.of("quality", " " + name.toUpperCase() + " ")));
        }
    }

    @Test
    void withoutAKnownQualityTheDefaultsStay() throws IOException {
        for (String v : new String[] {"high", "", "4", "-1", "best", "1.5"})
            assertSameValues(with(Map.of()), with(Map.of("quality", v)));
        assertSameValues(with(Map.of()), with(Map.of("preset", "nope")));
    }

    @Test
    void everyPresetAndQualityOnlyNamesOptionsWithinTheirRange() throws IOException {
        SkGfxFxSettings s = with(Map.of());
        Map<?, ?> root = (Map<?, ?>) SkGfxJson.parse(schema());
        assertEquals(java.util.Set.copyOf(SkGfxFxSettings.QUALITIES), ((Map<?, ?>) root.get("qualities")).keySet());
        for (String group : new String[] {"qualities", "presets"}) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) root.get(group)).entrySet()) {
                Map<?, ?> values = (Map<?, ?>) ((Map<?, ?>) e.getValue()).get("values");
                for (Map.Entry<?, ?> v : values.entrySet()) {
                    SkGfxFxSettings.Option o = s.option((String) v.getKey());
                    assertNotNull(o, e.getKey() + " names " + v.getKey());
                    double value = ((Number) v.getValue()).doubleValue();
                    assertEquals(o.clamp(value), value, 1e-9, e.getKey() + "." + v.getKey());
                }
            }
        }
    }

    private static void assertSameValues(SkGfxFxSettings a, SkGfxFxSettings b) {
        for (String id : a.optionIds()) assertEquals(a.get(id), b.get(id), 1e-6, id);
    }

    @Test
    void anUnknownOptionIsAnError() throws IOException {
        assertThrows(IllegalArgumentException.class, () -> with(Map.of()).get("nope"));
    }

    @Test
    void withEveryEffectAtItsOffValueNothingChangesTheFrame() throws IOException {
        Map<String, String> off = new java.util.HashMap<>();
        for (String id : SkGfxFxSettings.effects()) off.put(id, String.valueOf(SkGfxFxSettings.off(id)));
        SkGfxFxSettings s = with(off);
        assertFalse(s.anything());
    }

    @Test
    void aSchemaWithoutNumbersIsRefused() {
        assertThrows(
                IllegalArgumentException.class,
                () -> SkGfxFxSettings.load("{\"options\":{\"a\":{\"type\":\"float\"}}}", id -> null));
    }
}
