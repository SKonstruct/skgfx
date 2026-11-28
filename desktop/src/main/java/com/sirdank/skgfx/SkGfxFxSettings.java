package com.sirdank.skgfx;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The post-processing options and presets, read from {@code skgfx-settings.json} (the same file the launchers read to
 * build their settings screens). A value comes from, in order: the option's default, the chosen preset, then a
 * {@code skgfx.fx.<option>} system property; every value is clamped to the option's range, so a hand-edited property
 * cannot make the shaders misbehave. Pure Java: no GL, so it is unit-tested.
 */
final class SkGfxFxSettings
{
  static final String RESOURCE = "/skgfx-settings.json";
  /** What {@code -Dskgfx.fx=true} without a preset means. */
  static final String DEFAULT_PRESET = "balanced";

  /** One tunable option of the schema. */
  record Option (String id, boolean integer, double min, double max, double fallback)
  {
    double clamp (double v)
    {
      if (Double.isNaN(v)) return fallback;
      double c = Math.max(min, Math.min(max, v));
      return integer ? Math.rint(c) : c;
    }
  }

  private final Map<String, Option> options;
  private final Map<String, Map<String, Double>> presets;
  private final Map<String, Double> values = new LinkedHashMap<>();
  private final String preset;

  private SkGfxFxSettings (Map<String, Option> options, Map<String, Map<String, Double>> presets, String preset)
  {
    this.options = options;
    this.presets = presets;
    this.preset = preset;
  }

  /** The values {@code preset} (null or unknown: none) and the {@code overrides} give, over the schema's defaults. */
  static SkGfxFxSettings load (String schemaJson, String preset, Function<String, String> overrides)
  {
    Map<String, Object> root = map(SkGfxJson.parse(schemaJson));
    Map<String, Option> options = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : map(root.get("options")).entrySet()) {
      Map<String, Object> o = map(e.getValue());
      options.put(e.getKey(), new Option(e.getKey(), "int".equals(o.get("type")), number(o, "min"), number(o, "max"),
        number(o, "default")));
    }
    Map<String, Map<String, Double>> presets = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : map(root.get("presets")).entrySet()) {
      Map<String, Double> values = new LinkedHashMap<>();
      for (Map.Entry<String, Object> v : map(map(e.getValue()).get("values")).entrySet()) {
        if (!options.containsKey(v.getKey())) throw new IllegalArgumentException("preset " + e.getKey() + " names unknown option " + v.getKey());
        values.put(v.getKey(), ((Number) v.getValue()).doubleValue());
      }
      presets.put(e.getKey(), values);
    }
    SkGfxFxSettings s = new SkGfxFxSettings(options, presets, preset != null && presets.containsKey(preset) ? preset : null);
    for (Option o : options.values()) {
      double v = o.fallback();
      if (s.preset != null && presets.get(s.preset).containsKey(o.id())) v = presets.get(s.preset).get(o.id());
      String override = overrides.apply(o.id());
      if (override != null) {
        try {
          v = Double.parseDouble(override.trim());
        } catch (NumberFormatException ex) {
          System.err.println("[skgfx] ignoring skgfx.fx." + o.id() + ": \"" + override + "\" is not a number");
        }
      }
      s.values.put(o.id(), o.clamp(v));
    }
    return s;
  }

  /** The settings the game was started with: {@code skgfx.preset} and {@code skgfx.fx.*}; null when the schema cannot be read. */
  static SkGfxFxSettings fromSystem ()
  {
    try (InputStream in = SkGfxFxSettings.class.getResourceAsStream(RESOURCE)) {
      if (in == null) throw new IOException("missing " + RESOURCE);
      String schema = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      String preset = System.getProperty("skgfx.preset");
      if (preset == null && Boolean.getBoolean("skgfx.fx")) preset = DEFAULT_PRESET;
      SkGfxFxSettings s = load(schema, preset, id -> System.getProperty("skgfx.fx." + id));
      if (preset != null && s.preset == null) {
        System.err.println("[skgfx] unknown preset \"" + preset + "\"; post-processing stays off (known: "
          + String.join(", ", s.presetNames()) + ")");
      }
      return s;
    } catch (IOException | RuntimeException e) {
      System.err.println("[skgfx] post-processing settings unreadable, it stays off: " + e);
      return null;
    }
  }

  /** Whether {@code skgfx.preset} or {@code skgfx.fx} asked for post-processing at all (a cheap check, before any GL). */
  static boolean requested ()
  {
    String preset = System.getProperty("skgfx.preset");
    if (Boolean.getBoolean("skgfx.fx")) return true;
    return preset != null && !preset.isBlank() && !"off".equalsIgnoreCase(preset.trim());
  }

  List<String> presetNames ()
  {
    return List.copyOf(presets.keySet());
  }

  List<String> optionIds ()
  {
    return List.copyOf(options.keySet());
  }

  Option option (String id)
  {
    return options.get(id);
  }

  Map<String, Double> presetValues (String name)
  {
    return presets.get(name);
  }

  /** The chosen preset's name, or null when none (or an unknown one) was asked for. */
  String preset ()
  {
    return preset;
  }

  float get (String id)
  {
    Double v = values.get(id);
    if (v == null) throw new IllegalArgumentException("unknown option " + id);
    return v.floatValue();
  }

  /** Whether any effect would change the picture: all strengths at their "off" value means the chain can be skipped. */
  boolean anything ()
  {
    return get("ao") > 0f || get("bloom") > 0f || get("vignette") > 0f || get("saturation") != 1f || get("contrast") != 1f;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map (Object o)
  {
    if (!(o instanceof Map)) throw new IllegalArgumentException("expected an object");
    return (Map<String, Object>) o;
  }

  private static double number (Map<String, Object> o, String key)
  {
    Object v = o.get(key);
    if (!(v instanceof Number n)) throw new IllegalArgumentException("missing number " + key);
    return n.doubleValue();
  }
}
