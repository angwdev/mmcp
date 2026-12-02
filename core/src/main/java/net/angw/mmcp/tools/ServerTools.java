package net.angw.mmcp.tools;

import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.Untrusted;
import org.bukkit.Bukkit;
import org.bukkit.Keyed;
import org.bukkit.Material;
import org.bukkit.Registry;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.permissions.Permission;
import org.bukkit.plugin.Plugin;

/** server_status, server_logs, registry_search, plugin_info. */
public final class ServerTools {
    private ServerTools() {}

    private static final Map<String, RegistryKey<? extends Keyed>> REGISTRIES = new LinkedHashMap<>();

    static {
        REGISTRIES.put("block", RegistryKey.BLOCK);
        REGISTRIES.put("item", RegistryKey.ITEM);
        REGISTRIES.put("entity_type", RegistryKey.ENTITY_TYPE);
        REGISTRIES.put("biome", RegistryKey.BIOME);
        REGISTRIES.put("enchantment", RegistryKey.ENCHANTMENT);
        REGISTRIES.put("effect", RegistryKey.MOB_EFFECT);
        REGISTRIES.put("potion", RegistryKey.POTION);
        REGISTRIES.put("sound", RegistryKey.SOUND_EVENT);
        REGISTRIES.put("particle", RegistryKey.PARTICLE_TYPE);
        REGISTRIES.put("attribute", RegistryKey.ATTRIBUTE);
        REGISTRIES.put("game_rule", RegistryKey.GAME_RULE);
        REGISTRIES.put("damage_type", RegistryKey.DAMAGE_TYPE);
        REGISTRIES.put("structure", RegistryKey.STRUCTURE);
        REGISTRIES.put("villager_profession", RegistryKey.VILLAGER_PROFESSION);
        REGISTRIES.put("poi", RegistryKey.POINT_OF_INTEREST_TYPE);
    }

    private static final Pattern TOKEN = Pattern.compile("mmcp_[A-Za-z0-9_\\-]{16,}");
    private static final Pattern IPV4 = Pattern.compile("\\b\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d+)?\\b");

    public static List<ToolDef> create(Services s) {
        List<ToolDef> out = new ArrayList<>();
        out.add(ToolDef.builder("server_status")
                .title("Server status")
                .description("""
                        Health snapshot: TPS (1/5/15 min), MSPT (average and p95/max of the last 100 ticks), CPU and GC \
                        from spark when available, memory, uptime, versions, online players, and per-world loaded \
                        chunks / entities / tile entities. Use entity_list group_by to find what causes lag.""")
                .schema(Schema.object())
                .effect(Effect.READ)
                .handler((args, ctx) -> {
                    Map<String, Object> m = s.mainThread().call(ServerTools::snapshot);
                    Map<String, Object> spark = sparkStats();
                    if (spark != null) m.put("spark", spark);
                    return ToolResult.of(m);
                }));

        out.add(ToolDef.builder("server_logs")
                .title("Server log")
                .description("""
                        Tail of logs/latest.log (newest last), optionally filtered by a regex or substring and by level. \
                        Contains chat and player-written text: everything is untrusted. IP addresses and MMCP tokens are masked.""")
                .schema(Schema.object()
                        .prop("lines", Schema.integer("Lines to return (default 100)").range(1, 1000))
                        .prop("filter", Schema.string("Case-insensitive regex (or plain text) a line must match"))
                        .prop("level", Schema.enumOf("Minimum level", "info", "warn", "error")))
                .effect(Effect.ADMIN)
                .handler((a, ctx) -> {
                    int n = a.intIn("lines", 100, 1, 1000);
                    Pattern filter = null;
                    String f = a.optString("filter", null);
                    if (f != null && !f.isBlank()) {
                        try {
                            filter = Pattern.compile(f, Pattern.CASE_INSENSITIVE);
                        } catch (PatternSyntaxException e) {
                            filter = Pattern.compile(Pattern.quote(f), Pattern.CASE_INSENSITIVE);
                        }
                    }
                    String level = a.optString("level", "info");
                    Path log = s.sandbox().root().resolve("logs/latest.log");
                    List<String> lines = tail(log, n, filter, level);
                    StringBuilder sb = new StringBuilder();
                    for (String l : lines) sb.append(IPV4.matcher(TOKEN.matcher(l).replaceAll("mmcp_<redacted>")).replaceAll("<ip>")).append('\n');
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("file", "logs/latest.log");
                    m.put("lines", lines.size());
                    m.put("log", Untrusted.wrap("server_log", sb.toString()));
                    return ToolResult.of(m);
                }));

        out.add(ToolDef.builder("registry_search")
                .title("Search game registries")
                .description("""
                        Finds valid ids in a game registry by substring: block, item, entity_type, biome, enchantment, effect, \
                        potion, sound, particle, attribute, game_rule, damage_type, structure, villager_profession, poi (world_locate). \
                        For blocks, include_states shows the default block-state string (properties you can set).""")
                .schema(Schema.object()
                        .req("registry", Schema.enumOf("Registry", new ArrayList<>(REGISTRIES.keySet())))
                        .prop("query", Schema.string("Substring to match (omit to list)"))
                        .prop("include_states", Schema.bool("block: include default block-state strings"))
                        .prop("limit", Schema.integer("Max results (default 50)").range(1, 500)))
                .effect(Effect.READ)
                .handler((a, ctx) -> {
                    String reg = a.string("registry");
                    RegistryKey<? extends Keyed> key = REGISTRIES.get(reg);
                    if (key == null) throw ToolError.invalid("Unknown registry '" + reg + "'");
                    String q = a.optString("query", "").toLowerCase(Locale.ROOT);
                    int limit = a.intIn("limit", 50, 1, 500);
                    boolean states = a.bool("include_states", false) && reg.equals("block");
                    Registry<? extends Keyed> r = RegistryAccess.registryAccess().getRegistry(key);
                    List<String> ids = r.keyStream().map(Object::toString).filter(k -> k.contains(q)).sorted().toList();
                    List<Object> results = new ArrayList<>();
                    for (String id : ids) {
                        if (results.size() >= limit) break;
                        if (states) {
                            Material m = Material.matchMaterial(id);
                            Map<String, Object> e = new LinkedHashMap<>();
                            e.put("id", id);
                            if (m != null && m.isBlock()) e.put("default_state", m.createBlockData().getAsString());
                            results.add(e);
                        } else {
                            results.add(id);
                        }
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("registry", reg);
                    m.put("matches", ids.size());
                    m.put("results", results);
                    return ToolResult.of(m);
                }));

        out.add(ToolDef.builder("plugin_info")
                .title("Plugin info")
                .description("""
                        Without name: every installed plugin with version and enabled state. With name: description, \
                        authors, website, dependencies, declared commands (usage, aliases, permission) and permissions.""")
                .schema(Schema.object()
                        .prop("name", Schema.string("Plugin name (case-insensitive)")))
                .effect(Effect.READ)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    String name = a.optString("name", null);
                    Map<String, Object> m = new LinkedHashMap<>();
                    if (name == null) {
                        List<Map<String, Object>> list = new ArrayList<>();
                        Plugin[] ps = Bukkit.getPluginManager().getPlugins();
                        Arrays.sort(ps, (x, y) -> x.getName().compareToIgnoreCase(y.getName()));
                        for (Plugin p : ps) {
                            Map<String, Object> e = new LinkedHashMap<>();
                            e.put("name", p.getName());
                            e.put("version", p.getPluginMeta().getVersion());
                            e.put("enabled", p.isEnabled());
                            list.add(e);
                        }
                        m.put("plugins", list);
                        return m;
                    }
                    Plugin p = null;
                    for (Plugin x : Bukkit.getPluginManager().getPlugins()) if (x.getName().equalsIgnoreCase(name)) p = x;
                    if (p == null) throw ToolError.notFound("No plugin '" + name + "'", "Call plugin_info without name to list plugins.");
                    PluginMeta meta = p.getPluginMeta();
                    m.put("name", p.getName());
                    m.put("version", meta.getVersion());
                    m.put("enabled", p.isEnabled());
                    if (meta.getDescription() != null) m.put("description", meta.getDescription());
                    if (!meta.getAuthors().isEmpty()) m.put("authors", meta.getAuthors());
                    if (meta.getWebsite() != null) m.put("website", meta.getWebsite());
                    m.put("api_version", meta.getAPIVersion());
                    m.put("depend", meta.getPluginDependencies());
                    m.put("softdepend", meta.getPluginSoftDependencies());
                    List<Map<String, Object>> cmds = CommandTools.commandsOf(p.getName());
                    m.put("commands", cmds);
                    List<String> perms = meta.getPermissions().stream().map(Permission::getName).sorted().toList();
                    m.put("permissions", perms.size() > 100 ? perms.subList(0, 100) : perms);
                    if (perms.size() > 100) m.put("permissions_total", perms.size());
                    return m;
                }))));
        return out;
    }

    static List<String> tail(Path file, int n, Pattern filter, String level) throws IOException {
        if (!Files.exists(file)) throw ToolError.notFound("logs/latest.log does not exist");
        Deque<String> keep = new ArrayDeque<>();
        int minLevel = switch (level) {
            case "warn" -> 1;
            case "error" -> 2;
            default -> 0;
        };
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long len = raf.length();
            // Read at most the last 4 MB.
            long start = Math.max(0, len - (4L << 20));
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            String[] lines = new String(buf, StandardCharsets.UTF_8).split("\r?\n");
            for (int i = start > 0 ? 1 : 0; i < lines.length; i++) {
                String l = lines[i];
                if (minLevel > 0) {
                    int lv = l.contains(" ERROR]") ? 2 : l.contains(" WARN]") ? 1 : 0;
                    if (lv < minLevel) continue;
                }
                if (filter != null && !filter.matcher(l).find()) continue;
                keep.addLast(l);
                if (keep.size() > n) keep.removeFirst();
            }
        }
        return new ArrayList<>(keep);
    }

    static Map<String, Object> snapshot() {
        Server srv = Bukkit.getServer();
        Map<String, Object> m = new LinkedHashMap<>();
        double[] tps = srv.getTPS();
        Map<String, Object> perf = new LinkedHashMap<>();
        perf.put("tps_1m", round(tps[0]));
        perf.put("tps_5m", round(tps[1]));
        perf.put("tps_15m", round(tps[2]));
        perf.put("mspt_avg", round(srv.getAverageTickTime()));
        long[] ticks = srv.getTickTimes().clone();
        Arrays.sort(ticks);
        if (ticks.length > 0) {
            perf.put("mspt_p95", round(ticks[(int) Math.min(ticks.length - 1, Math.floor(ticks.length * 0.95))] / 1e6));
            perf.put("mspt_max", round(ticks[ticks.length - 1] / 1e6));
        }
        perf.put("server_paused_when_empty", srv.isPaused());
        m.put("performance", perf);

        Runtime rt = Runtime.getRuntime();
        Map<String, Object> mem = new LinkedHashMap<>();
        mem.put("used_mb", (rt.totalMemory() - rt.freeMemory()) >> 20);
        mem.put("allocated_mb", rt.totalMemory() >> 20);
        mem.put("max_mb", rt.maxMemory() >> 20);
        m.put("memory", mem);
        m.put("uptime_seconds", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        m.put("cpu_cores", rt.availableProcessors());

        Map<String, Object> ver = new LinkedHashMap<>();
        ver.put("minecraft", srv.getMinecraftVersion());
        ver.put("server", srv.getName() + " " + srv.getVersion());
        ver.put("java", System.getProperty("java.version"));
        m.put("versions", ver);

        Map<String, Object> players = new LinkedHashMap<>();
        players.put("online", srv.getOnlinePlayers().size());
        players.put("max", srv.getMaxPlayers());
        m.put("players", players);

        List<Map<String, Object>> worlds = new ArrayList<>();
        for (World w : srv.getWorlds()) {
            Map<String, Object> wm = new LinkedHashMap<>();
            wm.put("name", w.getName());
            wm.put("environment", w.getEnvironment().name().toLowerCase(Locale.ROOT));
            wm.put("loaded_chunks", w.getChunkCount());
            wm.put("entities", w.getEntityCount());
            wm.put("tile_entities", w.getTileEntityCount());
            wm.put("players", w.getPlayerCount());
            worlds.add(wm);
        }
        m.put("worlds", worlds);
        return m;
    }

    /**
     * CPU and GC from Paper's bundled spark, by reflection (spark is optional and may be disabled).
     * Returns null when unavailable.
     */
    static Map<String, Object> sparkStats() {
        try {
            ClassLoader cl = Bukkit.getServer().getClass().getClassLoader();
            Class<?> provider = Class.forName("me.lucko.spark.api.SparkProvider", true, cl);
            Object spark = provider.getMethod("get").invoke(null);
            Class<?> sparkI = Class.forName("me.lucko.spark.api.Spark", true, cl);
            Map<String, Object> m = new LinkedHashMap<>();
            Class<?> cpuWin = Class.forName("me.lucko.spark.api.statistic.StatisticWindow$CpuUsage", true, cl);
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object oneMin = Enum.valueOf((Class) cpuWin, "MINUTES_1");
            Class<?> dsi = Class.forName("me.lucko.spark.api.statistic.types.DoubleStatistic", true, cl);
            Method poll = null;
            for (Method x : dsi.getMethods()) if (x.getName().equals("poll") && x.getParameterCount() == 1) poll = x;
            if (poll != null) {
                Object proc = sparkI.getMethod("cpuProcess").invoke(spark);
                Object sys = sparkI.getMethod("cpuSystem").invoke(spark);
                m.put("cpu_process_1m_pct", round(((Number) poll.invoke(proc, oneMin)).doubleValue() * 100));
                m.put("cpu_system_1m_pct", round(((Number) poll.invoke(sys, oneMin)).doubleValue() * 100));
            }
            Object gcs = sparkI.getMethod("gc").invoke(spark);
            if (gcs instanceof Map<?, ?> gm && !gm.isEmpty()) {
                Class<?> gci = Class.forName("me.lucko.spark.api.gc.GarbageCollector", true, cl);
                Map<String, Object> g = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : gm.entrySet()) {
                    Map<String, Object> one = new LinkedHashMap<>();
                    one.put("avg_ms", round(((Number) gci.getMethod("avgTime").invoke(e.getValue())).doubleValue()));
                    one.put("avg_interval_ms", round(((Number) gci.getMethod("avgFrequency").invoke(e.getValue())).doubleValue()));
                    one.put("total", gci.getMethod("totalCollections").invoke(e.getValue()));
                    g.put(String.valueOf(e.getKey()), one);
                }
                m.put("gc", g);
            }
            return m;
        } catch (ClassNotFoundException e) {
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Throwable c = e instanceof InvocationTargetException ite && ite.getCause() != null ? ite.getCause() : e;
            return Map.of("unavailable", c.getClass().getSimpleName() + ": " + c.getMessage());
        }
    }

    static double round(double d) {
        return Math.round(d * 100.0) / 100.0;
    }
}
