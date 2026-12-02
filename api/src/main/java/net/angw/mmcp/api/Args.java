package net.angw.mmcp.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Typed, validating view over tool-call arguments. Every failure is {@code INVALID_ARGUMENT}. */
public final class Args {
    private final Map<String, Object> raw;

    public Args(Map<String, Object> raw) {
        this.raw = raw == null ? Collections.emptyMap() : raw;
    }

    public Map<String, Object> raw() {
        return raw;
    }

    public boolean has(String name) {
        return raw.get(name) != null;
    }

    public String string(String name) {
        String s = optString(name, null);
        if (s == null) throw ToolError.invalid("'" + name + "' is required");
        return s;
    }

    public String optString(String name, String def) {
        Object v = raw.get(name);
        if (v == null) return def;
        if (v instanceof String s) return s;
        if (v instanceof Number || v instanceof Boolean) return String.valueOf(v);
        throw ToolError.invalid("'" + name + "' must be a string");
    }

    public String nonBlank(String name) {
        String s = string(name).trim();
        if (s.isEmpty()) throw ToolError.invalid("'" + name + "' must not be blank");
        return s;
    }

    public int integer(String name) {
        if (!has(name)) throw ToolError.invalid("'" + name + "' is required");
        return toInt(name, raw.get(name));
    }

    public int optInt(String name, int def) {
        return has(name) ? toInt(name, raw.get(name)) : def;
    }

    public int intIn(String name, int def, int min, int max) {
        int v = optInt(name, def);
        if (v < min || v > max) {
            throw ToolError.invalid("'" + name + "' must be between " + min + " and " + max + " (got " + v + ")");
        }
        return v;
    }

    public double number(String name) {
        if (!has(name)) throw ToolError.invalid("'" + name + "' is required");
        return toDouble(name, raw.get(name));
    }

    public double optDouble(String name, double def) {
        return has(name) ? toDouble(name, raw.get(name)) : def;
    }

    public Double optDouble(String name) {
        return has(name) ? toDouble(name, raw.get(name)) : null;
    }

    public boolean bool(String name, boolean def) {
        Object v = raw.get(name);
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) {
            if (s.equalsIgnoreCase("true")) return true;
            if (s.equalsIgnoreCase("false")) return false;
        }
        throw ToolError.invalid("'" + name + "' must be a boolean");
    }

    public <E extends Enum<E>> E enumValue(String name, Class<E> type, E def) {
        String s = optString(name, null);
        if (s == null) {
            if (def == null) throw ToolError.invalid("'" + name + "' is required");
            return def;
        }
        try {
            return Enum.valueOf(type, s.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            List<String> names = new ArrayList<>();
            for (E c : type.getEnumConstants()) names.add(c.name().toLowerCase(Locale.ROOT));
            throw ToolError.invalid("'" + name + "' must be one of " + names + " (got '" + s + "')");
        }
    }

    /** Lower-cased action string validated against an allowed list. */
    public String action(String name, List<String> allowed) {
        String s = nonBlank(name).toLowerCase(Locale.ROOT);
        if (!allowed.contains(s)) throw ToolError.invalid("'" + name + "' must be one of " + allowed + " (got '" + s + "')");
        return s;
    }

    @SuppressWarnings("unchecked")
    public List<Object> list(String name) {
        Object v = raw.get(name);
        if (v == null) return List.of();
        if (v instanceof List<?> l) return (List<Object>) l;
        throw ToolError.invalid("'" + name + "' must be an array");
    }

    public List<String> stringList(String name) {
        List<String> out = new ArrayList<>();
        for (Object o : list(name)) {
            if (!(o instanceof String s)) throw ToolError.invalid("'" + name + "' must be an array of strings");
            out.add(s);
        }
        return out;
    }

    public List<Args> objectList(String name) {
        List<Args> out = new ArrayList<>();
        for (Object o : list(name)) {
            if (!(o instanceof Map<?, ?>)) throw ToolError.invalid("'" + name + "' must be an array of objects");
            out.add(of(o));
        }
        return out;
    }

    public Args object(String name) {
        Object v = raw.get(name);
        if (v == null) throw ToolError.invalid("'" + name + "' is required");
        if (!(v instanceof Map<?, ?>)) throw ToolError.invalid("'" + name + "' must be an object");
        return of(v);
    }

    public Args optObject(String name) {
        return has(name) ? object(name) : null;
    }

    public UUID optUuid(String name) {
        String s = optString(name, null);
        if (s == null) return null;
        try {
            return UUID.fromString(s.trim());
        } catch (IllegalArgumentException e) {
            throw ToolError.invalid("'" + name + "' is not a UUID");
        }
    }

    @SuppressWarnings("unchecked")
    private static Args of(Object map) {
        return new Args((Map<String, Object>) map);
    }

    private static int toInt(String name, Object v) {
        if (v instanceof Number n) {
            double d = n.doubleValue();
            if (d != Math.rint(d) || d > Integer.MAX_VALUE || d < Integer.MIN_VALUE) {
                throw ToolError.invalid("'" + name + "' must be an integer");
            }
            return n.intValue();
        }
        if (v instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        throw ToolError.invalid("'" + name + "' must be an integer");
    }

    private static double toDouble(String name, Object v) {
        if (v instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d)) throw ToolError.invalid("'" + name + "' must be finite");
            return d;
        }
        if (v instanceof String s) {
            try {
                double d = Double.parseDouble(s.trim());
                if (Double.isFinite(d)) return d;
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        throw ToolError.invalid("'" + name + "' must be a number");
    }
}
