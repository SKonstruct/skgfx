package com.sirdank.skgfx;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The post-processing options, read from {@code skgfx-settings.json} (the same file the launchers read to build their
 * settings screens). Post-processing is a switch ({@code -Dskgfx.fx=true}); a value is the option's default from the
 * schema unless a {@code skgfx.fx.<option>} system property overrides it, and every value is clamped to the option's
 * range, so a hand-edited property cannot make the shaders misbehave. Pure Java: no GL, so it is unit-tested.
 */
final class SkGfxFxSettings
{
  static final String RESOURCE = "/skgfx-settings.json";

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
  private final Map<String, Double> values = new LinkedHashMap<>();

  private SkGfxFxSettings (Map<String, Option> options)
  {
    this.options = options;
  }

  /** The schema's defaults with the {@code overrides} (option id to text, null for none) applied and clamped. */
  static SkGfxFxSettings load (String schemaJson, Function<String, String> overrides)
  {
    Map<String, Object> root = map(SkGfxJson.parse(schemaJson));
    Map<String, Option> options = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : map(root.get("options")).entrySet()) {
      Map<String, Object> o = map(e.getValue());
      options.put(e.getKey(), new Option(e.getKey(), "int".equals(o.get("type")), number(o, "min"), number(o, "max"),
        number(o, "default")));
    }
    SkGfxFxSettings s = new SkGfxFxSettings(options);
    for (Option o : options.values()) {
      double v = o.fallback();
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

  /** The settings the game was started with ({@code skgfx.fx.*} over the defaults); null when the schema cannot be read. */
  static SkGfxFxSettings fromSystem ()
  {
    try (InputStream in = SkGfxFxSettings.class.getResourceAsStream(RESOURCE)) {
      if (in == null) throw new IOException("missing " + RESOURCE);
      return load(new String(in.readAllBytes(), StandardCharsets.UTF_8), id -> System.getProperty("skgfx.fx." + id));
    } catch (IOException | RuntimeException e) {
      System.err.println("[skgfx] post-processing settings unreadable, it stays off: " + e);
      return null;
    }
  }

  /** Whether {@code -Dskgfx.fx=true} asked for post-processing at all (a cheap check, before any GL). */
  static boolean requested ()
  {
    return Boolean.getBoolean("skgfx.fx");
  }

  List<String> optionIds ()
  {
    return List.copyOf(options.keySet());
  }

  Option option (String id)
  {
    return options.get(id);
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
