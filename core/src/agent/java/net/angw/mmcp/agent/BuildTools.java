package net.angw.mmcp.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.core.JobManager;
import net.angw.mmcp.core.Tunables;
import net.angw.mmcp.tools.JobTools;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Candle;
import org.bukkit.block.data.type.SeaPickle;
import org.bukkit.block.data.type.Slab;
import org.bukkit.block.data.type.Stairs;
import org.bukkit.block.data.type.TrapDoor;
import org.bukkit.block.structure.Mirror;
import org.bukkit.block.structure.StructureRotation;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.structure.Palette;
import org.bukkit.structure.Structure;
import org.bukkit.structure.StructureManager;
import org.bukkit.util.BlockVector;

/**
 * agent_build: the body builds a structure file, a copy of an area, or a short block list, block by block, as a job
 * ({@link BuildDriver}). Each body keeps its last run (to pause, resume, or ask about) and the record of its latest
 * build (what every touched position held before), which {@code undo} puts back. Main thread for all state.
 */
final class BuildTools {
    private static final List<String> ACTIONS = List.of("list", "survey", "mark", "start", "pause", "resume", "cancel", "status", "undo");
    private static final Pattern FILE_NAME = Pattern.compile("[a-z0-9_.\\-]+(/[a-z0-9_.\\-]+)*");
    private static final int LIST_MAX = 100;

    private final AgentModule m;
    private final Services s;
    /** Per body (lower-case name): the last run, build or undo. */
    private final Map<String, BuildDriver.Run> runs = new HashMap<>();
    /** Per body: the latest build, whose record {@code undo} replays. */
    private final Map<String, BuildDriver.Run> builds = new HashMap<>();
    private final Map<String, BukkitTask> marks = new HashMap<>();

    BuildTools(AgentModule m, Services s) {
        this.m = m;
        this.s = s;
    }

    /** A template: blocks relative to its lowest corner (air included: it marks what clear empties). */
    private record Template(String source, List<BuildPlan.Cell<BlockData>> cells, int[] size) {}

    List<ToolDef> tools() {
        Schema pos = Schema.blockPos(null);
        return List.of(ToolDef.builder("agent_build")
                .title("Agent: build")
                .description("""
                        The body builds a structure, a copy of an area, or a block list. One source:
                        - structure: a structure file name: "house" = plugins/MMCP/structures/house.nbt; with a \
                        namespace ("minecraft:igloo/top", "mypack:tower") from the world's generated structures \
                        (/structure save) or data packs.
                        - from {min, max}: copy that area (as it is now) to rebuild it elsewhere.
                        - blocks: [{x,y,z,block}] offsets (block = id with optional states, "oak_stairs[facing=east]").
                        at = where the build's lowest north-west corner goes; rotation (clockwise 0/90/180/270) and \
                        mirror turn it.
                        Actions: list (structure files); survey (size, block count, materials needed vs the body's \
                        inventory; with at: how much is already there or in the way); mark (outlines the box with \
                        particles for a while, places nothing); start (a job: the body walks to each block, faces it \
                        and places it, bottom layer first, torches/doors/redstone/plants after the solid blocks, \
                        skipping blocks already right; clear: true removes blocks in the way and empties the copied \
                        air; use_inventory: true pays with the body's items, refused if any are short); pause / \
                        resume / cancel / status (progress, layer, missing items); undo (a job: puts back what the \
                        latest build changed, where nobody changed it since).""")
                .schema(AgentActions.named()
                        .req("action", Schema.enumOf("What to do", ACTIONS))
                        .prop("structure", Schema.string("Structure name: file in the structures folder, or namespace:path"))
                        .prop("from", Schema.object().req("min", pos).req("max", pos))
                        .prop("blocks", Schema.array(Schema.object().req("x", Schema.integer(null)).req("y", Schema.integer(null))
                                .req("z", Schema.integer(null)).req("block", Schema.string(null)).asSchema(), "Inline blocks, offsets from at"))
                        .prop("at", Schema.blockPos("Lowest north-west corner of the build (start, mark; survey optional)"))
                        .prop("rotation", Schema.integer("Clockwise degrees: 0, 90, 180 or 270 (default 0)").range(0, 270))
                        .prop("mirror", Schema.enumOf("Flip before turning: left_right (north-south) or front_back (east-west)",
                                "none", "left_right", "front_back"))
                        .prop("clear", Schema.bool("start: remove blocks in the way and empty the source's air (default false)"))
                        .prop("use_inventory", Schema.bool("start: use and require the body's items (default false: free)"))
                        .prop("replace", Schema.bool("Replace the body's current action"))
                        .prop("wait_seconds", JobTools.waitSchema()))
                .effect(Effect.WRITE)
                .longRunning()
                .handler(this::handle));
    }

    private ToolResult handle(Args a, CallContext ctx) throws Exception {
        String action = a.action("action", ACTIONS);
        return switch (action) {
            case "start", "resume", "undo" -> JobTools.respond(s, s.mainThread().call(() -> switch (action) {
                case "start" -> start(a);
                case "resume" -> resume(a);
                default -> undo(a);
            }), a);
            default -> ToolResult.of(s.mainThread().call(() -> switch (action) {
                case "list" -> list();
                case "survey" -> survey(a);
                case "mark" -> mark(a);
                case "pause" -> pause(a);
                case "cancel" -> cancel(a);
                default -> status(a);
            }));
        };
    }

    private static String key(Body b) {
        return b.name.toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ sources

    private Path folder() {
        Path f = Path.of(Tunables.get().build().structuresFolder());
        return (f.isAbsolute() ? f : s.plugin().getDataPath().resolve(f)).normalize();
    }

    private Template template(Player e, Args a) {
        int given = (a.has("structure") ? 1 : 0) + (a.has("from") ? 1 : 0) + (a.has("blocks") ? 1 : 0);
        if (given != 1) throw ToolError.invalid("Give exactly one source: structure, from, or blocks");
        Template t;
        if (a.has("structure")) {
            String name = a.nonBlank("structure").strip();
            t = fromStructure(name, load(name));
        } else if (a.has("from")) {
            t = copy(e.getWorld(), a.object("from"));
        } else {
            t = inline(a.objectList("blocks"));
        }
        if (t.cells().stream().allMatch(c -> c.block().getMaterial().isAir())) throw ToolError.invalid("The source has no blocks");
        int rotation = a.optInt("rotation", 0);
        if (rotation % 90 != 0) throw ToolError.invalid("rotation must be 0, 90, 180 or 270");
        BuildPlan.Mirror mirror = BuildPlan.Mirror.parse(a.optString("mirror", "none"));
        if (rotation == 0 && mirror == BuildPlan.Mirror.NONE) return t;
        StructureRotation sr = switch (rotation) {
            case 90 -> StructureRotation.CLOCKWISE_90;
            case 180 -> StructureRotation.CLOCKWISE_180;
            case 270 -> StructureRotation.COUNTERCLOCKWISE_90;
            default -> StructureRotation.NONE;
        };
        Mirror bm = Mirror.valueOf(mirror.name());
        Map<BlockData, BlockData> turned = new HashMap<>();
        List<BuildPlan.Cell<BlockData>> cells = BuildPlan.transform(t.cells(), t.size(), rotation, mirror,
                d -> turned.computeIfAbsent(d, x -> {
                    BlockData c = x.clone();
                    c.mirror(bm);
                    c.rotate(sr);
                    return c;
                }));
        return new Template(t.source() + (rotation != 0 ? " rotated " + rotation : "") + (mirror != BuildPlan.Mirror.NONE
                ? " mirrored " + mirror.name().toLowerCase(Locale.ROOT) : ""), cells, BuildPlan.turnedSize(t.size()[0], t.size()[1], t.size()[2], rotation));
    }

    private Structure load(String name) {
        StructureManager sm = Bukkit.getStructureManager();
        try {
            if (name.contains(":")) {
                NamespacedKey k = NamespacedKey.fromString(name.toLowerCase(Locale.ROOT));
                if (k == null) throw ToolError.invalid("Not a structure id: " + name);
                Structure st = sm.loadStructure(k, false);
                if (st == null) throw ToolError.notFound("No structure " + k, "agent_build list shows the structure files.");
                return st;
            }
            String n = name.toLowerCase(Locale.ROOT).replaceFirst("\\.nbt$", "");
            if (!FILE_NAME.matcher(n).matches() || n.contains("..")) throw ToolError.invalid("Structure names use a-z, 0-9, _ . - and /");
            Path dir = folder();
            Path f = dir.resolve(n + ".nbt").normalize();
            if (!f.startsWith(dir)) throw ToolError.invalid("Structure names stay inside the structures folder");
            if (Files.isRegularFile(f)) return sm.loadStructure(f.toFile());
            Structure st = sm.loadStructure(NamespacedKey.minecraft(n), false);
            if (st == null) {
                throw ToolError.notFound("No structure '" + n + "' (looked for " + s.plugin().getDataPath().getParent().relativize(f)
                        + " and minecraft:" + n + ")", "agent_build list shows the structure files.");
            }
            return st;
        } catch (IOException | RuntimeException ex) {
            if (ex instanceof ToolError te) throw te;
            throw ToolError.invalid("Could not read structure '" + name + "': " + ex.getMessage());
        }
    }

    private Template fromStructure(String source, Structure st) {
        List<Palette> pals = st.getPalettes();
        if (pals.isEmpty()) throw ToolError.invalid("The structure is empty");
        BlockVector size = st.getSize();
        long volume = (long) size.getBlockX() * size.getBlockY() * size.getBlockZ();
        int max = Tunables.get().build().maxBlocks();
        if (volume > max) {
            throw new ToolError(ErrorCode.LIMIT_EXCEEDED, "The structure covers " + volume + " positions; agent.build.max-blocks is " + max + ".");
        }
        List<BuildPlan.Cell<BlockData>> cells = new ArrayList<>();
        BlockData air = Material.AIR.createBlockData();
        for (BlockState bs : pals.getFirst().getBlocks()) {
            Material t = bs.getType();
            if (t == Material.STRUCTURE_VOID || t == Material.STRUCTURE_BLOCK) continue;
            // Jigsaw blocks become their final state when a structure is generated, air by default.
            cells.add(new BuildPlan.Cell<>(bs.getX(), bs.getY(), bs.getZ(), t == Material.JIGSAW ? air : bs.getBlockData()));
        }
        return new Template(source, cells, new int[]{size.getBlockX(), size.getBlockY(), size.getBlockZ()});
    }

    private Template copy(World w, Args from) {
        Args lo = from.object("min"), hi = from.object("max");
        int x0 = Math.min(lo.integer("x"), hi.integer("x")), x1 = Math.max(lo.integer("x"), hi.integer("x"));
        int y0 = Math.min(lo.integer("y"), hi.integer("y")), y1 = Math.max(lo.integer("y"), hi.integer("y"));
        int z0 = Math.min(lo.integer("z"), hi.integer("z")), z1 = Math.max(lo.integer("z"), hi.integer("z"));
        if (y0 < w.getMinHeight() || y1 >= w.getMaxHeight()) throw ToolError.invalid("The area is outside the world's height");
        long volume = (long) (x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1);
        int max = Tunables.get().build().maxBlocks();
        if (volume > max) {
            throw new ToolError(ErrorCode.LIMIT_EXCEEDED, "The area holds " + volume + " positions; agent.build.max-blocks is " + max + ".");
        }
        for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) {
            for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) {
                if (!w.isChunkLoaded(cx, cz)) throw new ToolError(ErrorCode.CHUNK_NOT_LOADED, "Part of the area is not loaded (chunk " + cx + "," + cz + ")");
            }
        }
        Structure st = Bukkit.getStructureManager().createStructure();
        st.fill(new Location(w, x0, y0, z0), new BlockVector(x1 - x0 + 1, y1 - y0 + 1, z1 - z0 + 1), false);
        return fromStructure("copy of " + x0 + " " + y0 + " " + z0 + " .. " + x1 + " " + y1 + " " + z1, st);
    }

    private static Template inline(List<Args> list) {
        int max = Tunables.get().build().maxInline();
        if (list.size() > max) throw new ToolError(ErrorCode.LIMIT_EXCEEDED, "At most " + max + " inline blocks (agent.build.max-inline-blocks)");
        List<BuildPlan.Cell<BlockData>> cells = new ArrayList<>();
        Map<String, BlockData> parsed = new HashMap<>();
        for (Args b : list) {
            String id = b.nonBlank("block").strip().toLowerCase(Locale.ROOT);
            BlockData d = parsed.computeIfAbsent(id, k -> {
                try {
                    return Bukkit.createBlockData(k);
                } catch (IllegalArgumentException ex) {
                    throw ToolError.invalid("Unknown block '" + k + "'");
                }
            });
            cells.add(new BuildPlan.Cell<>(b.integer("x"), b.integer("y"), b.integer("z"), d));
        }
        cells = BuildPlan.normalize(cells);
        // A later entry for the same position wins.
        Map<Long, BuildPlan.Cell<BlockData>> unique = new LinkedHashMap<>();
        for (BuildPlan.Cell<BlockData> c : cells) unique.put(BuildPlan.key(c.x(), c.y(), c.z()), c);
        cells = new ArrayList<>(unique.values());
        return new Template("inline " + cells.size() + " blocks", cells, BuildPlan.extent(cells));
    }

    // ------------------------------------------------------------------ items

    /** The item a player places to make this block; null for an upper half, a bed's head, fluids and the like. */
    static Material itemFor(BlockData d) {
        Material t = d.getMaterial();
        if (t.isAir() || t == Material.WATER || t == Material.LAVA || t == Material.BUBBLE_COLUMN) return null;
        if (d instanceof Bisected bi && bi.getHalf() == Bisected.Half.TOP && !(d instanceof Stairs) && !(d instanceof TrapDoor)) return null;
        if (d instanceof Bed bed && bed.getPart() == Bed.Part.HEAD) return null;
        Material it = d.getPlacementMaterial();
        return it.isAir() || !it.isItem() ? null : it;
    }

    /** How many of {@link #itemFor} this block takes. */
    static int itemCount(BlockData d) {
        if (d instanceof Slab sl && sl.getType() == Slab.Type.DOUBLE) return 2;
        if (d instanceof Candle c) return c.getCandles();
        if (d instanceof SeaPickle p) return p.getPickles();
        return 1;
    }

    private static Map<String, Integer> materials(List<BuildPlan.Cell<BlockData>> cells) {
        List<Map.Entry<String, Integer>> items = new ArrayList<>();
        for (BuildPlan.Cell<BlockData> c : cells) {
            Material it = itemFor(c.block());
            if (it != null) items.add(new AbstractMap.SimpleEntry<>(it.getKey().getKey(), itemCount(c.block())));
        }
        return BuildPlan.tally(items);
    }

    private static Map<String, Integer> inventory(Player e) {
        List<Map.Entry<String, Integer>> items = new ArrayList<>();
        for (ItemStack it : e.getInventory().getStorageContents()) {
            if (it != null && !it.isEmpty()) items.add(new AbstractMap.SimpleEntry<>(it.getType().getKey().getKey(), it.getAmount()));
        }
        return BuildPlan.tally(items);
    }

    // ------------------------------------------------------------------ placement

    /** The build's box in the world: {min, max}. Checks height, geofence. */
    private int[][] box(World w, Args at, int[] size) {
        int x = at.integer("x"), y = at.integer("y"), z = at.integer("z");
        int[] min = {x, y, z}, max = {x + size[0] - 1, y + size[1] - 1, z + size[2] - 1};
        if (min[1] < w.getMinHeight() || max[1] >= w.getMaxHeight()) {
            throw ToolError.invalid("The build would reach outside the world's height (" + w.getMinHeight() + ".." + (w.getMaxHeight() - 1) + ")");
        }
        m.requireGeofence(new Location(w, min[0], min[1], min[2]));
        m.requireGeofence(new Location(w, max[0], max[1], max[2]));
        return new int[][]{min, max};
    }

    private static int phase(BlockData d) {
        Material t = d.getMaterial();
        return BuildPlan.phaseOf(t.getKey().toString(), t.isAir(), t.isSolid());
    }

    // ------------------------------------------------------------------ actions

    private Map<String, Object> list() {
        Map<String, Object> r = new LinkedHashMap<>();
        Path dir = folder();
        TreeSet<String> files = new TreeSet<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> st = Files.walk(dir, 6)) {
                st.filter(p -> p.toString().endsWith(".nbt")).limit(LIST_MAX)
                        .forEach(p -> files.add(dir.relativize(p).toString().replace('\\', '/').replaceFirst("\\.nbt$", "")));
            } catch (IOException ex) {
                r.put("folder_error", ex.getMessage());
            }
        }
        r.put("folder", s.plugin().getDataPath().getParent().relativize(dir).toString());
        r.put("files", List.copyOf(files));
        TreeSet<String> generated = new TreeSet<>();
        for (World w : Bukkit.getWorlds()) {
            Path gen = w.getWorldFolder().toPath().resolve("generated");
            if (!Files.isDirectory(gen)) continue;
            try (Stream<Path> ns = Files.list(gen)) {
                for (Path n : ns.toList()) {
                    Path sd = n.resolve("structures");
                    if (!Files.isDirectory(sd)) continue;
                    try (Stream<Path> st = Files.walk(sd, 6)) {
                        st.filter(p -> p.toString().endsWith(".nbt")).limit(LIST_MAX).forEach(p -> generated.add(n.getFileName() + ":"
                                + sd.relativize(p).toString().replace('\\', '/').replaceFirst("\\.nbt$", "")));
                    }
                }
            } catch (IOException ex) {
                r.put("generated_error", ex.getMessage());
            }
        }
        r.put("generated", generated.stream().limit(LIST_MAX).toList());
        r.put("note", "Vanilla structures load by id too, e.g. minecraft:igloo/top, minecraft:village/plains/houses/plains_small_house_1.");
        return r;
    }

    private Map<String, Object> survey(Args a) {
        Body b = m.body(a.nonBlank("name"));
        Player e = AgentModule.requireSpawned(b);
        Template t = template(e, a);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("source", t.source());
        r.put("size", List.of(t.size()[0], t.size()[1], t.size()[2]));
        List<BuildPlan.Cell<BlockData>> solid = t.cells().stream().filter(c -> !c.block().getMaterial().isAir()).toList();
        r.put("blocks", solid.size());
        int air = t.cells().size() - solid.size();
        if (air > 0) r.put("air", air);
        Map<String, Integer> need = materials(solid);
        r.put("materials", BuildPlan.top(need, 30));
        Map<String, Integer> missing = BuildPlan.missing(need, inventory(e));
        r.put("missing_from_inventory", missing.isEmpty() ? "nothing" : BuildPlan.top(missing, 30));
        if (a.has("at")) {
            World w = e.getWorld();
            int[][] box = box(w, a.object("at"), t.size());
            r.put("min", List.of(box[0][0], box[0][1], box[0][2]));
            r.put("max", List.of(box[1][0], box[1][1], box[1][2]));
            int right = 0, inWay = 0, unloaded = 0, toClear = 0;
            for (BuildPlan.Cell<BlockData> c : t.cells()) {
                int x = box[0][0] + c.x(), y = box[0][1] + c.y(), z = box[0][2] + c.z();
                if (!w.isChunkLoaded(x >> 4, z >> 4)) {
                    unloaded++;
                    continue;
                }
                Block blk = w.getBlockAt(x, y, z);
                boolean wantAir = c.block().getMaterial().isAir();
                if (blk.getBlockData().matches(c.block())) {
                    if (!wantAir) right++;
                } else if (wantAir) {
                    toClear++;
                } else if (!blk.isEmpty() && !blk.isReplaceable() && !blk.isLiquid()) {
                    inWay++;
                }
            }
            r.put("already_right", right);
            r.put("in_the_way", inWay);
            if (toClear > 0) r.put("clear_would_empty", toClear);
            if (unloaded > 0) r.put("not_loaded", unloaded);
            r.put("distance", Math.round(e.getLocation().distance(new Location(w, box[0][0], box[0][1], box[0][2]))));
        }
        return r;
    }

    private Map<String, Object> mark(Args a) {
        Body b = m.body(a.nonBlank("name"));
        Player e = AgentModule.requireSpawned(b);
        if (!a.has("at")) throw ToolError.invalid("mark needs at");
        Template t = template(e, a);
        World w = e.getWorld();
        int[][] box = box(w, a.object("at"), t.size());
        BukkitTask old = marks.remove(key(b));
        if (old != null) old.cancel();
        int seconds = Tunables.get().build().markSeconds();
        double x0 = box[0][0], y0 = box[0][1], z0 = box[0][2], x1 = box[1][0] + 1, y1 = box[1][1] + 1, z1 = box[1][2] + 1;
        double edges = 4 * ((x1 - x0) + (y1 - y0) + (z1 - z0));
        double step = Math.max(0.5, edges / 600);
        BukkitTask task = Bukkit.getScheduler().runTaskTimer(s.plugin(), () -> {
            for (double[] ln : new double[][]{
                    {x0, y0, z0, x1, y0, z0}, {x0, y0, z1, x1, y0, z1}, {x0, y1, z0, x1, y1, z0}, {x0, y1, z1, x1, y1, z1},
                    {x0, y0, z0, x0, y0, z1}, {x1, y0, z0, x1, y0, z1}, {x0, y1, z0, x0, y1, z1}, {x1, y1, z0, x1, y1, z1},
                    {x0, y0, z0, x0, y1, z0}, {x1, y0, z0, x1, y1, z0}, {x0, y0, z1, x0, y1, z1}, {x1, y0, z1, x1, y1, z1}}) {
                double len = Math.abs(ln[3] - ln[0]) + Math.abs(ln[4] - ln[1]) + Math.abs(ln[5] - ln[2]);
                int n = (int) Math.max(1, Math.round(len / step));
                for (int i = 0; i <= n; i++) {
                    double f = (double) i / n;
                    w.spawnParticle(Particle.HAPPY_VILLAGER, ln[0] + (ln[3] - ln[0]) * f, ln[1] + (ln[4] - ln[1]) * f,
                            ln[2] + (ln[5] - ln[2]) * f, 1, 0, 0, 0, 0);
                }
            }
        }, 0, 10);
        marks.put(key(b), task);
        Bukkit.getScheduler().runTaskLater(s.plugin(), () -> {
            task.cancel();
            marks.remove(key(b), task);
        }, seconds * 20L);
        Look.at(b, new Location(w, (x0 + x1) / 2, y0, (z0 + z1) / 2));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("source", t.source());
        r.put("min", List.of(box[0][0], box[0][1], box[0][2]));
        r.put("max", List.of(box[1][0], box[1][1], box[1][2]));
        r.put("corners", List.of(List.of(box[0][0], box[0][2]), List.of(box[1][0], box[0][2]),
                List.of(box[1][0], box[1][2]), List.of(box[0][0], box[1][2])));
        r.put("marked_seconds", seconds);
        r.put("note", "particles only; nothing was placed");
        return r;
    }

    private JobManager.Job start(Args a) {
        Body b = m.body(a.nonBlank("name"));
        Player e = AgentModule.requireSpawned(b);
        if (!a.has("at")) throw ToolError.invalid("start needs at (the build's lowest north-west corner)");
        Template t = template(e, a);
        World w = e.getWorld();
        int[][] box = box(w, a.object("at"), t.size());
        boolean clear = a.bool("clear", false);
        boolean useInv = a.bool("use_inventory", false);
        List<BuildPlan.Cell<BlockData>> cells = clear ? t.cells()
                : t.cells().stream().filter(c -> !c.block().getMaterial().isAir()).toList();
        if (useInv) {
            Map<String, Integer> missing = BuildPlan.missing(materials(cells), inventory(e));
            if (!missing.isEmpty()) {
                throw new ToolError(ErrorCode.NOT_FOUND, "The body lacks materials: " + BuildPlan.top(missing, 12),
                        "Give it the items (inventory_edit, player = body name), or start without use_inventory.");
            }
        }
        List<BuildDriver.Step> steps = new ArrayList<>(cells.size());
        for (BuildPlan.Cell<BlockData> c : BuildPlan.order(cells, BuildTools::phase)) {
            steps.add(new BuildDriver.Step(box[0][0] + c.x(), box[0][1] + c.y(), box[0][2] + c.z(), c.block(), null, null));
        }
        BuildDriver.Run run = new BuildDriver.Run(false, t.source(), w, box[0], box[1], steps, clear, useInv);
        JobManager.Job j = launch(b, run, a);
        runs.put(key(b), run);
        builds.put(key(b), run);
        return j;
    }

    private JobManager.Job launch(Body b, BuildDriver.Run run, Args a) {
        double bps = Tunables.get().build().blocksPerSecond();
        long timeout = Math.min(6 * 3_600_000L, 180_000L + (long) ((run.steps.size() - run.index) * (3000 / bps + 1500)));
        b.stopFollowing();
        return m.startAction(b, "agent_build", a.bool("replace", false), timeout, 60_000,
                j -> new BuildDriver(m, s, b, j, run));
    }

    private JobManager.Job resume(Args a) {
        Body b = m.body(a.nonBlank("name"));
        AgentModule.requireSpawned(b);
        BuildDriver.Run run = runs.get(key(b));
        if (run == null) throw ToolError.notFound("This body has no build to resume");
        if (run.state == BuildDriver.State.RUNNING && run.job != null && run.job.isRunning()) {
            throw new ToolError(ErrorCode.BUSY, "The build is running (" + run.job.id() + ")", "job_status " + run.job.id());
        }
        if (run.state != BuildDriver.State.PAUSED) throw ToolError.invalid("The last " + (run.undo ? "undo" : "build") + " is " + run.state.name().toLowerCase(Locale.ROOT) + ", not paused");
        return launch(b, run, a);
    }

    private JobManager.Job undo(Args a) {
        Body b = m.body(a.nonBlank("name"));
        AgentModule.requireSpawned(b);
        BuildDriver.Run build = builds.get(key(b));
        if (build == null || build.touched.isEmpty()) throw ToolError.notFound("Nothing to undo: this body's latest build changed no blocks (or was undone)");
        if (build.state == BuildDriver.State.RUNNING && build.job != null && build.job.isRunning() && !a.bool("replace", false)) {
            throw new ToolError(ErrorCode.BUSY, "The build is still running (" + build.job.id() + ")", "agent_build cancel first, or pass replace: true.");
        }
        List<Map.Entry<Long, BuildDriver.Prev>> touched = new ArrayList<>(build.touched.entrySet());
        List<BuildDriver.Step> steps = new ArrayList<>(touched.size());
        for (int i = touched.size() - 1; i >= 0; i--) {
            long k = touched.get(i).getKey();
            BuildDriver.Prev p = touched.get(i).getValue();
            steps.add(new BuildDriver.Step(BuildPlan.keyX(k), BuildPlan.keyY(k), BuildPlan.keyZ(k), p.before(), p.placed(), p.tile()));
        }
        BuildDriver.Run run = new BuildDriver.Run(true, "undo of " + build.source, build.world, build.min, build.max, steps, false, build.useInventory);
        if (build.state != BuildDriver.State.DONE) build.state = BuildDriver.State.CANCELLED;
        JobManager.Job j = launch(b, run, a);
        runs.put(key(b), run);
        builds.remove(key(b));
        return j;
    }

    private Map<String, Object> pause(Args a) {
        Body b = m.body(a.nonBlank("name"));
        BuildDriver.Run run = runs.get(key(b));
        if (run == null || run.state != BuildDriver.State.RUNNING || run.job == null || !run.job.isRunning()) {
            throw ToolError.invalid("No build is running for this body");
        }
        run.state = BuildDriver.State.PAUSED;
        run.note = "paused; agent_build resume continues";
        Map<String, Object> r = run.describe();
        run.job.complete(r);
        m.standStill(b);
        return r;
    }

    private Map<String, Object> cancel(Args a) {
        Body b = m.body(a.nonBlank("name"));
        BuildDriver.Run run = runs.get(key(b));
        if (run == null || run.state == BuildDriver.State.DONE || run.state == BuildDriver.State.CANCELLED) {
            throw ToolError.invalid("No build is running or paused for this body");
        }
        run.state = BuildDriver.State.CANCELLED;
        run.note = run.undo ? "cancelled" : "cancelled; agent_build undo takes back what was placed";
        if (run.job != null && run.job.isRunning()) s.jobs().cancel(run.job.id());
        m.standStill(b);
        Map<String, Object> r = run.describe();
        BuildDriver.Run build = builds.get(key(b));
        if (build != null && !build.touched.isEmpty()) r.put("undo_available", build.touched.size());
        return r;
    }

    private Map<String, Object> status(Args a) {
        Body b = m.body(a.nonBlank("name"));
        BuildDriver.Run run = runs.get(key(b));
        Map<String, Object> r = new LinkedHashMap<>();
        if (run == null) {
            r.put("state", "none");
            return r;
        }
        r.putAll(run.describe());
        if (run.job != null) r.put("job_id", run.job.id());
        BuildDriver.Run build = builds.get(key(b));
        if (build != null && !build.touched.isEmpty()) r.put("undo_available", build.touched.size());
        return r;
    }
}
