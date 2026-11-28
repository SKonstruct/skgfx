package com.sirdank.skgfx;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SkGfxFxSettingsTest
{
  private static String schema () throws IOException
  {
    try (InputStream in = SkGfxFxSettings.class.getResourceAsStream(SkGfxFxSettings.RESOURCE)) {
      assertNotNull(in, "the schema ships inside the jar");
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static SkGfxFxSettings with (String preset, Map<String, String> overrides) throws IOException
  {
    return SkGfxFxSettings.load(schema(), preset, overrides::get);
  }

  @Test
  void everyPresetValueNamesAnOptionAndIsInRange () throws IOException
  {
    SkGfxFxSettings base = with(null, Map.of());
    assertEquals(java.util.List.of("off", "light", "balanced", "ultra"), base.presetNames());
    for (String name : base.presetNames()) {
      for (Map.Entry<String, Double> v : base.presetValues(name).entrySet()) {
        SkGfxFxSettings.Option o = base.option(v.getKey());
        assertNotNull(o, name + " names " + v.getKey());
        assertEquals(o.clamp(v.getValue()), v.getValue(), 1e-9, name + "." + v.getKey() + " is out of range");
      }
      assertDoesNotThrow(() -> with(name, Map.of()).get("ao"));
    }
  }

  @Test
  void aPresetOverridesTheDefaultsAndAPropertyOverridesThePreset () throws IOException
  {
    assertEquals(0.7f, with("balanced", Map.of()).get("ao"), 1e-6);
    assertEquals(0.9f, with("ultra", Map.of()).get("ao"), 1e-6);
    assertEquals(0.3f, with("ultra", Map.of("ao", "0.3")).get("ao"), 1e-6);
    // An option the preset does not mention keeps the schema's default.
    assertEquals(with(null, Map.of()).get("aoRadius"), with("light", Map.of()).get("aoRadius"), 1e-6);
  }

  @Test
  void valuesAreClampedAndBadOnesIgnored () throws IOException
  {
    SkGfxFxSettings s = with("balanced", Map.of("ao", "99", "bloom", "-4", "aoQuality", "1.4", "contrast", "abc"));
    assertEquals(2f, s.get("ao"), 1e-6, "clamped to the maximum");
    assertEquals(0f, s.get("bloom"), 1e-6, "clamped to the minimum");
    assertEquals(1f, s.get("aoQuality"), 1e-6, "an int option is rounded");
    assertEquals(1.04f, s.get("contrast"), 1e-6, "not a number: the preset's value stays");
  }

  @Test
  void anUnknownPresetOrOptionIsHarmless () throws IOException
  {
    assertNull(with("nonsense", Map.of()).preset());
    assertEquals("light", with("light", Map.of()).preset());
    assertThrows(IllegalArgumentException.class, () -> with(null, Map.of()).get("nope"));
  }

  @Test
  void theOffPresetChangesNothingAndTheOthersDo () throws IOException
  {
    assertFalse(with("off", Map.of()).anything());
    for (String name : new String[] {"light", "balanced", "ultra"}) assertTrue(with(name, Map.of()).anything(), name);
  }

  @Test
  void aSchemaWithAPresetNamingAnUnknownOptionIsRefused ()
  {
    String bad = """
      {"options":{"a":{"type":"float","min":0,"max":1,"default":0}},
       "presets":{"p":{"values":{"b":1}}}}""";
    assertThrows(IllegalArgumentException.class, () -> SkGfxFxSettings.load(bad, "p", id -> null));
  }
}
