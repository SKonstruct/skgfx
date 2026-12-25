package com.sirdank.skgfx;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * Post-processing options from {@code skgfx-settings.json} (also what the launchers build their
 * settings screens from). Switched on by -Dskgfx.fx=true. Each value is the first of: {@code
 * skgfx.fx.<option>}, the {@code skgfx.fx.preset} (the look), the {@code skgfx.fx.quality} (GPU cost
 * and richness), the schema default; clamped to the option's range so a hand-edited property cannot
 * break the shaders. Pure Java, so unit-tested.
 */
final class SkGfxFxSettings {
    static final String RESOURCE = "/skgfx-settings.json";

    /** Mobile's names and numbers (0 to 3). */
    static final List<String> QUALITIES = List.of("low", "medium", "high", "ultra");

    record Option(String id, boolean integer, double min, double max, double fallback) {
        double clamp(double v) {
            if (Double.isNaN(v)) return fallback;
            double c = Math.max(min, Math.min(max, v));
            return integer ? Math.rint(c) : c;
        }
    }

    private final Map<String, Option> options;
    private final Map<String, Double> values = new LinkedHashMap<>();

    private SkGfxFxSettings(Map<String, Option> options) {
        this.options = options;
    }

    static SkGfxFxSettings load(String schemaJson, Function<String, String> overrides) {
        Map<String, Object> root = map(SkGfxJson.parse(schemaJson));
        Map<String, Option> options = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : map(root.get("options")).entrySet()) {
            Map<String, Object> o = map(e.getValue());
            options.put(
                    e.getKey(),
                    new Option(
                            e.getKey(),
                            "int".equals(o.get("type")),
                            number(o, "min"),
                            number(o, "max"),
                            number(o, "default")));
        }
        SkGfxFxSettings s = new SkGfxFxSettings(options);
        Map<String, Object> quality = named(root, "qualities", "quality", qualityName(overrides.apply("quality")));
        Map<String, Object> preset = named(root, "presets", "preset", overrides.apply("preset"));
        for (Option o : options.values()) {
            Object chosen = preset.getOrDefault(o.id(), quality.get(o.id()));
            double v = chosen instanceof Number n ? n.doubleValue() : o.fallback();
            String override = overrides.apply(o.id());
            if (override != null) {
                try {
                    v = Double.parseDouble(override.trim());
                } catch (NumberFormatException ex) {
                    System.err.println(
                            "[skgfx] ignoring skgfx.fx." + o.id() + ": \"" + override + "\" is not a number");
                }
            }
            s.values.put(o.id(), o.clamp(v));
        }
        return s;
    }

    private static String qualityName(String value) {
        if (value == null) return null;
        String v = value.trim();
        return v.length() == 1 && v.charAt(0) >= '0' && v.charAt(0) < '0' + QUALITIES.size()
                ? QUALITIES.get(v.charAt(0) - '0')
                : value;
    }

    /** The values a preset or quality changes from the defaults; none for an unknown name. */
    private static Map<String, Object> named(Map<String, Object> root, String group, String property, String name) {
        if (name == null || name.isBlank()) return Map.of();
        Object found =
                root.get(group) instanceof Map<?, ?> all ? all.get(name.trim().toLowerCase(Locale.ROOT)) : null;
        if (found == null) {
            System.err.println("[skgfx] ignoring skgfx.fx." + property + ": unknown value \"" + name + "\"");
            return Map.of();
        }
        return map(map(found).get("values"));
    }

    /** Null when the schema cannot be read. */
    static SkGfxFxSettings fromSystem() {
        try (InputStream in = SkGfxFxSettings.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("missing " + RESOURCE);
            return load(
                    new String(in.readAllBytes(), StandardCharsets.UTF_8), id -> System.getProperty("skgfx.fx." + id));
        } catch (IOException | RuntimeException e) {
            System.err.println("[skgfx] post-processing settings unreadable, it stays off: " + e);
            return null;
        }
    }

    /** Cheap check before any GL. */
    static boolean requested() {
        return Boolean.getBoolean("skgfx.fx");
    }

    List<String> optionIds() {
        return List.copyOf(options.keySet());
    }

    Option option(String id) {
        return options.get(id);
    }

    float get(String id) {
        Double v = values.get(id);
        if (v == null) throw new IllegalArgumentException("unknown option " + id);
        return v.floatValue();
    }

    /** The value at which an option does nothing; an option not listed only shapes another. */
    private static final Map<String, Float> OFF = Map.ofEntries(
            Map.entry("ao", 0f),
            Map.entry("gi", 0f),
            Map.entry("shadows", 0f),
            Map.entry("lamps", 0f),
            Map.entry("lampGlow", 0f),
            Map.entry("rim", 0f),
            Map.entry("relief", 0f),
            Map.entry("outline", 0f),
            Map.entry("reflections", 0f),
            Map.entry("bloom", 0f),
            Map.entry("shafts", 0f),
            Map.entry("haze", 0f),
            Map.entry("tiltShift", 0f),
            Map.entry("clarity", 0f),
            Map.entry("saturation", 1f),
            Map.entry("vibrance", 0f),
            Map.entry("contrast", 1f),
            Map.entry("look", 0f),
            Map.entry("vignette", 0f),
            Map.entry("grain", 0f),
            Map.entry("antialias", 0f));

    static java.util.Set<String> effects() {
        return OFF.keySet();
    }

    static float off(String id) {
        return OFF.get(id);
    }

    /** All strengths at "off" means the chain can be skipped. */
    boolean anything() {
        for (Map.Entry<String, Float> e : OFF.entrySet()) if (get(e.getKey()) != e.getValue()) return true;
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        if (!(o instanceof Map)) throw new IllegalArgumentException("expected an object");
        return (Map<String, Object>) o;
    }

    private static double number(Map<String, Object> o, String key) {
        Object v = o.get(key);
        if (!(v instanceof Number n)) throw new IllegalArgumentException("missing number " + key);
        return n.doubleValue();
    }
}
