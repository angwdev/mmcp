package net.angw.mmcp.tools;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.core.Directions;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.core.Hooks;
import net.angw.mmcp.core.JobManager;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.core.TwoStep;
import org.bukkit.Bukkit;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

/** block_scan (READ) and block_fill (DESTRUCTIVE job). */
final class BlockScanFill {
    private BlockScanFill() {}

    /** Vanilla's world border limit; also keeps {@code center ± radius} from wrapping. */
    private static final int MAX_COORD = 30_000_000;

    private static final String LEGEND_CHARS = "#=+%@&$*ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

    /** Inclusive integer box in one world, plus the observer it was built around (if any). */
    record Box(World world, int x0, int y0, int z0, int x1, int y1, int z1, Location observer) {
        long volume() {
            // Long arithmetic throughout: an int difference of far-apart corners would wrap and pass the limit.
            return ((long) x1 - x0 + 1) * ((long) y1 - y0 + 1) * ((long) z1 - z0 + 1);
        }

        int[][] columns() {
            List<int[]> cols = new ArrayList<>();
            for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) cols.add(new int[]{cx << 4, cz << 4});
            return cols.toArray(new int[0][]);
        }

        Map<String, Object> describe() {
            return Map.of("world", world.getName(), "min", Map.of("x", x0, "y", y0, "z", z0), "max", Map.of("x", x1, "y", y1, "z", z1));
        }
    }

    static Schema.ObjectSchema boxSchema(Schema.ObjectSchema s) {
        return s.prop("world", Worlds.worldArg())
                .prop("min", Schema.blockPos("Box corner (with max)"))
                .prop("max", Schema.blockPos("Opposite box corner"))
                .prop("around", Schema.blockPos("Center point (with radius), instead of min/max"))
                .prop("around_entity", Schema.string("Center on this online player or agent body (by name), instead of min/max"))
                .prop("radius", Schema.integer("Half-size of the box around the center (default 8)").range(1, 64))
                .prop("load_chunks", Worlds.loadChunksArg());
    }

    /** Main thread. */
    static Box box(Args a, long maxVolume) {
        World w;
        int x0, y0, z0, x1, y1, z1;
        Location observer = null;
        if (a.has("min") || a.has("max")) {
            Args mn = a.object("min"), mx = a.object("max");
            w = Worlds.world(a);
            x0 = Math.min(mn.integer("x"), mx.integer("x"));
            x1 = Math.max(mn.integer("x"), mx.integer("x"));
            y0 = Math.min(mn.integer("y"), mx.integer("y"));
            y1 = Math.max(mn.integer("y"), mx.integer("y"));
            z0 = Math.min(mn.integer("z"), mx.integer("z"));
            z1 = Math.max(mn.integer("z"), mx.integer("z"));
        } else {
            int r = a.intIn("radius", 8, 1, 64);
            int cx, cy, cz;
            if (a.has("around_entity")) {
                Player p = findPlayerOrBody(a.string("around_entity"));
                observer = p.getLocation();
                w = p.getWorld();
                cx = observer.getBlockX();
                cy = observer.getBlockY();
                cz = observer.getBlockZ();
            } else if (a.has("around")) {
                Args c = a.object("around");
                w = Worlds.world(a);
                cx = c.integer("x");
                cy = c.integer("y");
                cz = c.integer("z");
                observer = new Location(w, cx + 0.5, cy, cz + 0.5);
            } else {
                throw ToolError.invalid("Give min+max, around+radius or around_entity+radius");
            }
            x0 = cx - r;
            x1 = cx + r;
            z0 = cz - r;
            z1 = cz + r;
            y0 = cy - r;
            y1 = cy + r;
        }
        if (Math.min(x0, z0) < -MAX_COORD || Math.max(x1, z1) > MAX_COORD || x0 > x1 || z0 > z1) {
            throw ToolError.invalid("The box is outside the world (x and z must stay within ±" + MAX_COORD + ")");
        }
        y0 = Math.max(y0, w.getMinHeight());
        y1 = Math.min(y1, w.getMaxHeight() - 1);
        if (y0 > y1) throw ToolError.invalid("The box is outside the world's height range");
        Box b = new Box(w, x0, y0, z0, x1, y1, z1, observer);
        if (b.volume() > maxVolume) {
            int fits = (int) Math.max(0, Math.floor((Math.cbrt(maxVolume) - 1) / 2));
            throw new ToolError(ErrorCode.LIMIT_EXCEEDED, "Box volume " + b.volume() + " exceeds the limit " + maxVolume + ".",
                    "Use a smaller box: around+radius fits up to radius " + fits + " (a full-height cube), or narrow min/max y.");
        }
        return b;
    }

    /** Online player or MMCP/Citizens player-NPC in any world, by exact name. Main thread. */
    static Player findPlayerOrBody(String name) {
        Player p = Bukkit.getPlayerExact(name);
        if (p != null) return p;
        for (World w : Bukkit.getWorlds()) {
            for (Player x : w.getPlayers()) if (x.getName().equalsIgnoreCase(name)) return x;
            for (Entity e : w.getEntitiesByClass(Player.class)) if (((Player) e).getName().equalsIgnoreCase(name)) return (Player) e;
        }
        throw ToolError.notFound("No online player or body named '" + name + "'");
    }

    /** Takes snapshots on the main thread; callers iterate them off-thread. */
    static Map<Long, ChunkSnapshot> snapshots(Services s, Box b) {
        return s.mainThread().call(() -> {
            Map<Long, ChunkSnapshot> m = new HashMap<>();
            for (int cx = b.x0 >> 4; cx <= b.x1 >> 4; cx++) {
                for (int cz = b.z0 >> 4; cz <= b.z1 >> 4; cz++) {
                    if (!b.world.isChunkLoaded(cx, cz)) throw Worlds.notLoaded(b.world, cx << 4, cz << 4);
                    m.put(key(cx, cz), b.world.getChunkAt(cx, cz).getChunkSnapshot(false, false, false));
                }
            }
            return m;
        }, 15_000);
    }

    static long key(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xffffffffL);
    }

    static Material type(Map<Long, ChunkSnapshot> snaps, int x, int y, int z) {
        return snaps.get(key(x >> 4, z >> 4)).getBlockType(x & 15, y, z & 15);
    }

    static Predicate<Material> matcher(List<String> patterns) {
        return BlockMatcher.of(patterns);
    }

    // ------------------------------------------------------------------ tools

    static List<ToolDef> create(Services s) {
        List<ToolDef> out = new ArrayList<>();
        out.add(ToolDef.builder("block_scan")
                .title("Scan an area")
                .description("""
                        Finds blocks by type, counts blocks, or maps an area as top-down layers. Box: min+max, around+radius, or around_entity (player or agent body) + radius.
                        - histogram: block counts in the box
                        - find {types}: nearest blocks matching ids or globs (e.g. ["diamond_ore", "*_log"]), with distance and direction
                        - layers: ASCII top-down slices (rows north→south = z increasing, columns west→east = x increasing; \
                        max 48×48, 16 layers), with a legend
                        Never loads chunks unless load_chunks is true.""")
                .schema(boxSchema(Schema.object()
                        .req("mode", Schema.enumOf("What to compute", "histogram", "find", "layers"))
                        .prop("types", Schema.array(Schema.string(null), "find: block ids or globs"))
                        .prop("limit", Schema.integer("find: max results (default 20)").range(1, 200))))
                .effect(Effect.READ)
                .handler((a, ctx) -> scan(s, a)));

        out.add(ToolDef.builder("block_fill")
                .title("Fill a region")
                .description("""
                        Fills a box with one block. Modes: replace_all (default), replace (only blocks matching 'replace' \
                        ids/globs), keep (only air), hollow (shell, interior cleared to air), outline (shell only). \
                        DESTRUCTIVE and two-step: the first call previews (volume, blocks that would change, what is there \
                        now) and returns a confirm_token. Runs as a job at a limited blocks-per-tick rate; logged to \
                        CoreProtect as #mmcp. Command blocks are refused.""")
                .schema(TwoStep.schema(Schema.object()
                        .req("min", Schema.blockPos("Box corner"))
                        .req("max", Schema.blockPos("Opposite corner"))
                        .req("block", Schema.string("Block string, e.g. minecraft:stone_bricks"))
                        .prop("world", Worlds.worldArg())
                        .prop("mode", Schema.enumOf("Fill mode", "replace_all", "replace", "keep", "hollow", "outline"))
                        .prop("replace", Schema.array(Schema.string(null), "mode=replace: block ids or globs to replace"))
                        .prop("physics", Schema.bool("Apply physics (default false)"))
                        .prop("load_chunks", Worlds.loadChunksArg())
                        .prop("wait_seconds", JobTools.waitSchema())))
                .effect(Effect.DESTRUCTIVE)
                .longRunning()
                .handler(TwoStep.handler(s, "block_fill", (a, ctx) -> fillPreview(s, a), (a, ctx) -> fill(s, a, ctx))));
        return out;
    }

    private static ToolResult scan(Services s, Args a) throws Exception {
        String mode = a.action("mode", List.of("histogram", "find", "layers"));
        Box b = s.mainThread().call(() -> box(a, s.config().scanMaxVolume()));
        Worlds.ensureLoaded(s, b.world, b.columns(), a.bool("load_chunks", false));
        Map<Long, ChunkSnapshot> snaps = snapshots(s, b);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("box", b.describe());
        switch (mode) {
            case "histogram" -> {
                Map<Material, Integer> counts = new HashMap<>();
                for (int x = b.x0; x <= b.x1; x++) for (int y = b.y0; y <= b.y1; y++) for (int z = b.z0; z <= b.z1; z++) {
                    counts.merge(type(snaps, x, y, z), 1, Integer::sum);
                }
                Map<String, Integer> top = new LinkedHashMap<>();
                counts.entrySet().stream().sorted(Map.Entry.<Material, Integer>comparingByValue().reversed()).limit(60)
                        .forEach(e -> top.put(e.getKey().getKey().toString(), e.getValue()));
                out.put("volume", b.volume());
                out.put("counts", top);
                if (counts.size() > 60) out.put("other_types", counts.size() - 60);
            }
            case "find" -> {
                List<String> types = a.stringList("types");
                if (types.isEmpty()) throw ToolError.invalid("find needs 'types'");
                Predicate<Material> match = matcher(types);
                int limit = a.intIn("limit", 20, 1, 200);
                double ox = b.observer != null ? b.observer.getX() : (b.x0 + b.x1) / 2.0 + 0.5;
                double oy = b.observer != null ? b.observer.getY() : (b.y0 + b.y1) / 2.0;
                double oz = b.observer != null ? b.observer.getZ() : (b.z0 + b.z1) / 2.0 + 0.5;
                float yaw = b.observer != null ? b.observer.getYaw() : 0f;
                // Only the nearest `limit` are kept (farthest on top, dropped first); ties keep scan order.
                Comparator<double[]> nearer = Comparator.<double[]>comparingDouble(h -> h[0]).thenComparingDouble(h -> h[4]);
                PriorityQueue<double[]> kept = new PriorityQueue<>(limit + 1, nearer.reversed());
                int total = 0;
                for (int x = b.x0; x <= b.x1; x++) for (int y = b.y0; y <= b.y1; y++) for (int z = b.z0; z <= b.z1; z++) {
                    if (match.test(type(snaps, x, y, z))) {
                        total++;
                        double dx = x + 0.5 - ox, dy = y + 0.5 - oy, dz = z + 0.5 - oz;
                        kept.add(new double[]{dx * dx + dy * dy + dz * dz, x, y, z, total});
                        if (kept.size() > limit) kept.poll();
                    }
                }
                List<double[]> hits = new ArrayList<>(kept);
                hits.sort(nearer);
                List<Map<String, Object>> res = new ArrayList<>();
                for (double[] h : hits) {
                    int x = (int) h[1], y = (int) h[2], z = (int) h[3];
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("type", type(snaps, x, y, z).getKey().toString());
                    e.put("x", x);
                    e.put("y", y);
                    e.put("z", z);
                    e.putAll(Directions.describe(ox, oy, oz, yaw, x + 0.5, y + 0.5, z + 0.5));
                    if (b.observer == null) e.remove("dir");
                    res.add(e);
                }
                out.put("matches", total);
                out.put("nearest", res);
            }
            case "layers" -> {
                if (b.x1 - b.x0 + 1 > 48 || b.z1 - b.z0 + 1 > 48 || b.y1 - b.y0 + 1 > 16) {
                    throw new ToolError(ErrorCode.LIMIT_EXCEEDED, "layers is limited to 48×48 columns and 16 layers");
                }
                Map<Material, Integer> freq = new HashMap<>();
                for (int x = b.x0; x <= b.x1; x++) for (int y = b.y0; y <= b.y1; y++) for (int z = b.z0; z <= b.z1; z++) {
                    Material m = type(snaps, x, y, z);
                    if (!m.isAir()) freq.merge(m, 1, Integer::sum);
                }
                Map<Material, Character> chars = new HashMap<>();
                List<Material> order = freq.entrySet().stream().sorted(Map.Entry.<Material, Integer>comparingByValue().reversed())
                        .map(Map.Entry::getKey).toList();
                Map<String, String> legend = new LinkedHashMap<>();
                legend.put(".", "air");
                for (int i = 0; i < order.size(); i++) {
                    char c = i < LEGEND_CHARS.length() ? LEGEND_CHARS.charAt(i) : '?';
                    chars.put(order.get(i), c);
                    legend.merge(String.valueOf(c), order.get(i).getKey().getKey(), (o, n) -> o + "," + n);
                }
                List<Map<String, Object>> layers = new ArrayList<>();
                for (int y = b.y1; y >= b.y0; y--) {
                    List<String> rows = new ArrayList<>();
                    for (int z = b.z0; z <= b.z1; z++) {
                        StringBuilder row = new StringBuilder();
                        for (int x = b.x0; x <= b.x1; x++) {
                            Material m = type(snaps, x, y, z);
                            row.append(m.isAir() ? '.' : chars.get(m));
                        }
                        rows.add(row.toString());
                    }
                    layers.add(Map.of("y", y, "rows", rows));
                }
                out.put("orientation", "rows: z " + b.z0 + "→" + b.z1 + " (north→south); columns: x " + b.x0 + "→" + b.x1 + " (west→east); layers top→bottom");
                out.put("legend", legend);
                out.put("layers", layers);
            }
            default -> throw new IllegalStateException();
        }
        return ToolResult.of(out);
    }

    // ------------------------------------------------------------------ fill

    private record FillPlan(Box box, BlockData data, String mode, Predicate<Material> replace, boolean physics) {
        /** Whether (x,y,z) is targeted and what it becomes (null = untouched). */
        BlockData target(int x, int y, int z, Material current) {
            boolean shell = x == box.x0 || x == box.x1 || y == box.y0 || y == box.y1 || z == box.z0 || z == box.z1;
            return switch (mode) {
                case "replace_all" -> data;
                case "replace" -> replace.test(current) ? data : null;
                case "keep" -> current.isAir() ? data : null;
                case "hollow" -> shell ? data : AIR;
                case "outline" -> shell ? data : null;
                default -> null;
            };
        }
    }

    private static final BlockData AIR = Bukkit.createBlockData(Material.AIR);

    private static FillPlan plan(Services s, Args a) {
        BlockData data = BlockTools.parseBlock(a.string("block"));
        String mode = a.optString("mode", "replace_all");
        if (!List.of("replace_all", "replace", "keep", "hollow", "outline").contains(mode)) throw ToolError.invalid("Unknown mode " + mode);
        List<String> rep = a.stringList("replace");
        if (mode.equals("replace") && rep.isEmpty()) throw ToolError.invalid("mode=replace needs 'replace'");
        Box b = s.mainThread().call(() -> box(a, s.config().blockFillMax()));
        return new FillPlan(b, data, mode, rep.isEmpty() ? m -> false : matcher(rep), a.bool("physics", false));
    }

    private static Map<String, Object> fillPreview(Services s, Args a) throws Exception {
        FillPlan p = plan(s, a);
        Worlds.ensureLoaded(s, p.box.world, p.box.columns(), a.bool("load_chunks", false));
        Map<Long, ChunkSnapshot> snaps = snapshots(s, p.box);
        Map<Material, Integer> replaced = new HashMap<>();
        long changes = 0;
        Material newType = p.data.getMaterial();
        for (int x = p.box.x0; x <= p.box.x1; x++) for (int y = p.box.y0; y <= p.box.y1; y++) for (int z = p.box.z0; z <= p.box.z1; z++) {
            Material cur = type(snaps, x, y, z);
            BlockData t = p.target(x, y, z, cur);
            if (t != null && t.getMaterial() != cur) {
                changes++;
                replaced.merge(cur, 1, Integer::sum);
            } else if (t != null && t.getMaterial() == newType && cur == newType) {
                changes++; // block state may still differ
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("box", p.box.describe());
        m.put("volume", p.box.volume());
        m.put("mode", p.mode);
        m.put("block", p.data.getAsString());
        m.put("blocks_changing", changes);
        m.put("replacing", replaced.entrySet().stream().sorted(Map.Entry.<Material, Integer>comparingByValue().reversed()).limit(15)
                .collect(Collectors.toMap(e -> e.getKey().getKey().toString(), Map.Entry::getValue, (x, y) -> x, LinkedHashMap::new)));
        int perTick = s.config().fillBlocksPerTick();
        m.put("estimated_seconds", Math.round(p.box.volume() / (double) perTick / 20.0 * 10) / 10.0);
        return m;
    }

    private static ToolResult fill(Services s, Args a, CallContext ctx) throws Exception {
        FillPlan p = plan(s, a);
        Box b = p.box;
        Worlds.ensureLoaded(s, b.world, b.columns(), a.bool("load_chunks", false));
        int perTick = s.config().fillBlocksPerTick();
        long timeout = Math.max(60_000, b.volume() / perTick * 50 * 3);
        BukkitTask[] task = new BukkitTask[1];
        boolean[] released = {false};
        JobManager.Job job = s.mainThread().call(() -> {
            JobManager.Job j = s.jobs().start("block_fill", null, JobManager.starter(ctx), timeout, 15_000, st -> Bukkit.getScheduler().runTask(s.plugin(), () -> {
                if (task[0] != null) task[0].cancel();
                releaseTickets(s, b, released);
            }));
            // Hold the box loaded for the job's lifetime. Only once the job exists: its stop hook is what releases
            // them, so a refused job (too many running) must not leave chunks force-loaded.
            for (int cx = b.x0 >> 4; cx <= b.x1 >> 4; cx++) for (int cz = b.z0 >> 4; cz <= b.z1 >> 4; cz++) {
                s.tickets().acquire(b.world, cx, cz);
            }
            long[] cursor = {0};
            long[] changed = {0};
            long total = b.volume();
            int sx = b.x1 - b.x0 + 1, sz = b.z1 - b.z0 + 1;
            task[0] = Bukkit.getScheduler().runTaskTimer(s.plugin(), () -> {
                if (!j.isRunning()) {
                    task[0].cancel();
                    return;
                }
                long budgetEnd = System.nanoTime() + 25_000_000L; // never more than ~25 ms per tick
                int n = 0;
                while (cursor[0] < total && n < perTick && (n % 256 != 0 || System.nanoTime() < budgetEnd)) {
                    long i = cursor[0]++;
                    int x = b.x0 + (int) (i % sx);
                    int z = b.z0 + (int) ((i / sx) % sz);
                    int y = b.y0 + (int) (i / ((long) sx * sz));
                    Block blk = b.world.getBlockAt(x, y, z);
                    BlockData t = p.target(x, y, z, blk.getType());
                    n++;
                    if (t == null || blk.getBlockData().matches(t)) continue;
                    // A BlockState is a snapshot (tile entities copy their data): only taken when someone logs.
                    boolean log = s.hooks().hasBlockLoggers();
                    if (log) s.hooks().logRemoval(Hooks.MMCP_USER, blk.getState());
                    blk.setBlockData(t, p.physics);
                    if (log) s.hooks().logPlacement(Hooks.MMCP_USER, blk.getState());
                    changed[0]++;
                }
                Map<String, Object> pr = new LinkedHashMap<>();
                pr.put("processed", cursor[0]);
                pr.put("total", total);
                pr.put("changed", changed[0]);
                j.progress(pr);
                if (cursor[0] >= total) {
                    task[0].cancel();
                    releaseTickets(s, b, released);
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("box", b.describe());
                    r.put("changed", changed[0]);
                    r.put("volume", total);
                    j.complete(r);
                }
            }, 1L, 1L);
            return j;
        });
        return JobTools.respond(s, job, a);
    }

    private static void releaseTickets(Services s, Box b, boolean[] released) {
        if (released[0]) return;
        released[0] = true;
        for (int cx = b.x0 >> 4; cx <= b.x1 >> 4; cx++) for (int cz = b.z0 >> 4; cz <= b.z1 >> 4; cz++) {
            s.tickets().release(b.world, cx, cz);
        }
    }
}
