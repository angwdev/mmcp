package net.angw.mmcp.tools;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.GameRule;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldBorder;

/** world_get / world_set. */
public final class WorldTools {
    private WorldTools() {}

    public static List<ToolDef> create(Services s) {
        List<ToolDef> out = new ArrayList<>();
        out.add(ToolDef.builder("world_get")
                .title("World info")
                .description("""
                        Without world: all worlds with environment, players, loaded chunks, time and weather. With world: \
                        details — time of day (0-24000, 0 = sunrise, 6000 noon, 13000 night), day count, weather and its \
                        remaining duration, difficulty, spawn point, world border, height range and all game rules (including pvp).""")
                .schema(Schema.object().prop("world", Schema.string("World name")))
                .effect(Effect.READ)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    String name = a.optString("world", null);
                    Map<String, Object> m = new LinkedHashMap<>();
                    if (name == null) {
                        List<Map<String, Object>> list = new ArrayList<>();
                        for (World w : Bukkit.getWorlds()) list.add(brief(w));
                        m.put("worlds", list);
                        return m;
                    }
                    World w = Worlds.world(name);
                    m.putAll(brief(w));
                    m.put("day", w.getFullTime() / 24000);
                    m.put("weather_duration_ticks", w.isClearWeather() ? w.getClearWeatherDuration() : w.getWeatherDuration());
                    m.put("difficulty", w.getDifficulty().name().toLowerCase(Locale.ROOT));
                    m.put("spawn", Serializers.pos(w.getSpawnLocation()));
                    WorldBorder b = w.getWorldBorder();
                    m.put("border", Map.of("center", Map.of("x", b.getCenter().getX(), "z", b.getCenter().getZ()), "size", b.getSize()));
                    m.put("min_y", w.getMinHeight());
                    m.put("max_y", w.getMaxHeight() - 1);
                    Map<String, Object> rules = new TreeMap<>();
                    for (GameRule<?> r : RegistryAccess.registryAccess().getRegistry(RegistryKey.GAME_RULE)) {
                        try {
                            rules.put(r.getKey().getKey(), w.getGameRuleValue(r));
                        } catch (IllegalArgumentException ignored) {
                            // experimental rule not enabled in this world
                        }
                    }
                    m.put("game_rules", rules);
                    return m;
                }))));

        out.add(ToolDef.builder("world_set")
                .title("Change world settings")
                .description("""
                        Changes any of: time (ticks 0-24000 or day/noon/night/midnight), weather (clear/rain/thunder, \
                        optional weather_seconds), difficulty, game_rules ({"keep_inventory": true, ...} using the ids \
                        from world_get), spawn {x,y,z}, border {size, center_x, center_z, seconds}. PVP is the 'pvp' game rule.""")
                .schema(Schema.object()
                        .prop("world", Worlds.worldArg())
                        .prop("time", Schema.string("Ticks (0-24000) or day | noon | sunset | night | midnight | sunrise"))
                        .prop("weather", Schema.enumOf("Weather", "clear", "rain", "thunder"))
                        .prop("weather_seconds", Schema.integer("How long the weather lasts").range(1, 1_000_000))
                        .prop("difficulty", Schema.enumOf("Difficulty", "peaceful", "easy", "normal", "hard"))
                        .prop("game_rules", Schema.anyObject("Game rule id -> value"))
                        .prop("spawn", Schema.blockPos("New world spawn"))
                        .prop("border", Schema.object()
                                .prop("size", Schema.number("Diameter in blocks").range(1, 59_999_968))
                                .prop("center_x", Schema.number(null)).prop("center_z", Schema.number(null))
                                .prop("seconds", Schema.integer("Resize over this many seconds").range(0, 86_400)).asSchema()))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    World w = Worlds.world(a);
                    Map<String, Object> changed = new LinkedHashMap<>();
                    // Time, difficulty and game rules are validated before anything is applied.
                    Long time = a.has("time") ? parseTime(a.string("time")) : null;
                    Difficulty diff = a.has("difficulty") ? a.enumValue("difficulty", Difficulty.class, Difficulty.NORMAL) : null;
                    Map<GameRule<?>, Object> rules = new LinkedHashMap<>();
                    Args gr = a.optObject("game_rules");
                    if (gr != null) {
                        for (var e : gr.raw().entrySet()) {
                            GameRule<?> rule = RegistryAccess.registryAccess().getRegistry(RegistryKey.GAME_RULE)
                                    .get(NamespacedKey.minecraft(e.getKey().toLowerCase(Locale.ROOT)));
                            if (rule == null) throw ToolError.invalid("Unknown game rule '" + e.getKey() + "'");
                            rules.put(rule, coerce(rule, e.getValue()));
                        }
                    }
                    if (time != null) {
                        w.setTime(time);
                        changed.put("time", w.getTime());
                    }
                    if (a.has("weather")) {
                        String wt = a.string("weather");
                        int ticks = a.has("weather_seconds") ? a.integer("weather_seconds") * 20 : 6000;
                        switch (wt) {
                            case "clear" -> {
                                w.setStorm(false);
                                w.setThundering(false);
                                w.setClearWeatherDuration(ticks);
                            }
                            case "rain" -> {
                                w.setStorm(true);
                                w.setThundering(false);
                                w.setWeatherDuration(ticks);
                            }
                            case "thunder" -> {
                                w.setStorm(true);
                                w.setThundering(true);
                                w.setWeatherDuration(ticks);
                                w.setThunderDuration(ticks);
                            }
                            default -> throw ToolError.invalid("weather must be clear, rain or thunder");
                        }
                        changed.put("weather", wt);
                    }
                    if (diff != null) {
                        w.setDifficulty(diff);
                        changed.put("difficulty", diff.name().toLowerCase(Locale.ROOT));
                    }
                    for (var e : rules.entrySet()) {
                        setRule(w, e.getKey(), e.getValue());
                        changed.put("game_rule." + e.getKey().getKey().getKey(), w.getGameRuleValue(e.getKey()));
                    }
                    Args sp = a.optObject("spawn");
                    if (sp != null) {
                        w.setSpawnLocation(new Location(w, sp.integer("x"), sp.integer("y"), sp.integer("z")));
                        changed.put("spawn", Serializers.pos(w.getSpawnLocation()));
                    }
                    Args b = a.optObject("border");
                    if (b != null) {
                        WorldBorder wb = w.getWorldBorder();
                        if (b.has("center_x") || b.has("center_z")) {
                            wb.setCenter(b.optDouble("center_x", wb.getCenter().getX()), b.optDouble("center_z", wb.getCenter().getZ()));
                        }
                        if (b.has("size")) {
                            int secs = b.optInt("seconds", 0);
                            if (secs > 0) wb.changeSize(b.number("size"), secs * 20L);
                            else wb.setSize(b.number("size"));
                        }
                        changed.put("border", Map.of("size", wb.getSize(), "center_x", wb.getCenter().getX(), "center_z", wb.getCenter().getZ()));
                    }
                    if (changed.isEmpty()) throw ToolError.invalid("Nothing to change");
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("world", w.getName());
                    m.put("changed", changed);
                    return m;
                }))));
        return out;
    }

    private static Map<String, Object> brief(World w) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", w.getName());
        m.put("environment", w.getEnvironment().name().toLowerCase(Locale.ROOT));
        m.put("players", w.getPlayerCount());
        m.put("loaded_chunks", w.getChunkCount());
        m.put("time", w.getTime());
        m.put("weather", w.isThundering() ? "thunder" : w.hasStorm() ? "rain" : "clear");
        return m;
    }

    static long parseTime(String t) {
        return switch (t.trim().toLowerCase(Locale.ROOT)) {
            case "sunrise" -> 23000;
            case "day" -> 1000;
            case "noon" -> 6000;
            case "sunset" -> 12000;
            case "night" -> 13000;
            case "midnight" -> 18000;
            default -> {
                try {
                    long v = Long.parseLong(t.trim());
                    if (v < 0 || v > 24000) throw ToolError.invalid("time must be 0-24000");
                    yield v;
                } catch (NumberFormatException e) {
                    throw ToolError.invalid("time must be ticks or day/noon/sunset/night/midnight/sunrise");
                }
            }
        };
    }

    private static Object coerce(GameRule<?> rule, Object v) {
        Class<?> t = rule.getType();
        if (t == Boolean.class) {
            if (v instanceof Boolean b) return b;
            if (v instanceof String s && (s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false"))) return Boolean.parseBoolean(s);
        } else if (t == Integer.class) {
            if (v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())) return n.intValue();
            if (v instanceof String s) {
                try {
                    return Integer.parseInt(s.trim());
                } catch (NumberFormatException ignored) {
                    // fall through
                }
            }
        }
        throw ToolError.invalid("Game rule " + rule.getKey().getKey() + " expects " + t.getSimpleName().toLowerCase(Locale.ROOT));
    }

    @SuppressWarnings("unchecked")
    private static <T> void setRule(World w, GameRule<T> rule, Object v) {
        w.setGameRule(rule, (T) v);
    }
}
