package net.angw.mmcp.agent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * The arithmetic of agent_build, free of the server so it can be tested: where each block of a template lands after
 * rotation and mirroring, in which order a body builds them, and how many items that takes. Block payloads are generic
 * ({@code T}): the server code uses BlockData, the tests use strings.
 */
final class BuildPlan {
    private BuildPlan() {}

    /** Build order groups: clearing first, then solid blocks, then what hangs on them, fluids last. */
    static final int CLEAR = 0, SOLID = 1, ATTACHED = 2, FLUID = 3;

    /** Mirroring as vanilla structures do it: left_right flips north-south (z), front_back flips east-west (x). */
    enum Mirror {
        NONE, LEFT_RIGHT, FRONT_BACK;

        static Mirror parse(String raw) {
            return raw == null ? NONE : valueOf(raw.strip().toUpperCase(Locale.ROOT));
        }
    }

    /** One block of a template or a build, at a position relative to the build's lowest corner. */
    record Cell<T>(int x, int y, int z, T block) {}

    /**
     * Where the relative position lands: mirrored first, then turned {@code rotation} degrees clockwise seen from
     * above (east → south → west → north), around the origin. Same convention as vanilla structure placement.
     */
    static int[] turn(int x, int y, int z, int rotation, Mirror mirror) {
        if (mirror == Mirror.LEFT_RIGHT) z = -z;
        else if (mirror == Mirror.FRONT_BACK) x = -x;
        return switch (Math.floorMod(rotation, 360)) {
            case 0 -> new int[]{x, y, z};
            case 90 -> new int[]{-z, y, x};
            case 180 -> new int[]{-x, y, -z};
            case 270 -> new int[]{z, y, -x};
            default -> throw new IllegalArgumentException("rotation must be 0, 90, 180 or 270");
        };
    }

    /** The size of a {@code sx * sy * sz} box after turning it: x and z swap for a quarter turn. */
    static int[] turnedSize(int sx, int sy, int sz, int rotation) {
        int r = Math.floorMod(rotation, 360);
        return r == 90 || r == 270 ? new int[]{sz, sy, sx} : new int[]{sx, sy, sz};
    }

    /**
     * Turns a template of size {@code size} (cells inside 0..size-1) and shifts it so the turned box starts at 0 again:
     * the build's lowest corner is always the origin it is built at, whatever the rotation. {@code blockFn} turns
     * each block's own facing the same way.
     */
    static <T> List<Cell<T>> transform(List<Cell<T>> cells, int[] size, int rotation, Mirror mirror, UnaryOperator<T> blockFn) {
        int[] a = turn(0, 0, 0, rotation, mirror);
        int[] b = turn(size[0] - 1, size[1] - 1, size[2] - 1, rotation, mirror);
        int ox = Math.min(a[0], b[0]), oz = Math.min(a[2], b[2]);
        List<Cell<T>> out = new ArrayList<>(cells.size());
        for (Cell<T> c : cells) {
            int[] p = turn(c.x(), c.y(), c.z(), rotation, mirror);
            out.add(new Cell<>(p[0] - ox, p[1], p[2] - oz, blockFn.apply(c.block())));
        }
        return out;
    }

    /** Shifts free-form cells (an inline list, offsets may be negative) so their lowest corner is 0,0,0. */
    static <T> List<Cell<T>> normalize(List<Cell<T>> cells) {
        if (cells.isEmpty()) return cells;
        int mx = Integer.MAX_VALUE, my = Integer.MAX_VALUE, mz = Integer.MAX_VALUE;
        for (Cell<T> c : cells) {
            mx = Math.min(mx, c.x());
            my = Math.min(my, c.y());
            mz = Math.min(mz, c.z());
        }
        List<Cell<T>> out = new ArrayList<>(cells.size());
        for (Cell<T> c : cells) out.add(new Cell<>(c.x() - mx, c.y() - my, c.z() - mz, c.block()));
        return out;
    }

    /** The size of the box that holds every cell (cells start at 0). */
    static int[] extent(List<? extends Cell<?>> cells) {
        int sx = 0, sy = 0, sz = 0;
        for (Cell<?> c : cells) {
            sx = Math.max(sx, c.x() + 1);
            sy = Math.max(sy, c.y() + 1);
            sz = Math.max(sz, c.z() + 1);
        }
        return new int[]{sx, sy, sz};
    }

    /**
     * Which group a block is built in, from its id (minecraft:oak_door) and whether it is solid. Things that need a
     * block to stand on or hang from (torches, doors, rails, redstone, plants, signs, carpets, ladders, beds) come
     * after every solid block, so their support is there first.
     */
    static int phaseOf(String id, boolean air, boolean solid) {
        if (air) return CLEAR;
        String p = id.substring(id.indexOf(':') + 1).toLowerCase(Locale.ROOT);
        if (p.equals("water") || p.equals("lava") || p.equals("bubble_column")) return FLUID;
        if (p.endsWith("torch") || p.contains("door") || p.endsWith("rail") || p.endsWith("sign")
                || p.endsWith("banner") || p.endsWith("button") || p.equals("lever") || p.endsWith("pressure_plate")
                || p.equals("ladder") || p.endsWith("carpet") || p.endsWith("_bed") || p.equals("repeater")
                || p.equals("comparator") || p.equals("redstone_wire") || p.startsWith("tripwire")
                || p.endsWith("vine") || p.endsWith("vines") || p.endsWith("candle") || p.startsWith("potted_")
                || p.equals("flower_pot") || p.endsWith("sapling") || p.endsWith("_head") || p.endsWith("_skull")
                || (p.endsWith("lantern") && !p.equals("sea_lantern") && !p.equals("jack_o_lantern"))) {
            return ATTACHED;
        }
        return solid ? SOLID : ATTACHED;
    }

    /**
     * Build order: by group; clearing from the top down, everything else bottom layer first; within a layer row by
     * row (z), each row walked the other way than the last (x), so the body moves along instead of back and forth.
     */
    static <T> List<Cell<T>> order(List<Cell<T>> cells, java.util.function.ToIntFunction<T> phase) {
        Map<Cell<T>, Integer> ph = new HashMap<>();
        for (Cell<T> c : cells) ph.put(c, phase.applyAsInt(c.block()));
        Comparator<Cell<T>> cmp = Comparator.comparingInt(ph::get);
        cmp = cmp.thenComparingInt(c -> ph.get(c) == CLEAR ? -c.y() : c.y())
                .thenComparingInt(Cell::z)
                .thenComparingInt(c -> (c.z() & 1) == 0 ? c.x() : -c.x());
        List<Cell<T>> out = new ArrayList<>(cells);
        out.sort(cmp);
        return out;
    }

    /** Counts items by id, the most needed first (ties by id). */
    static Map<String, Integer> tally(Iterable<Map.Entry<String, Integer>> items) {
        Map<String, Integer> m = new HashMap<>();
        for (Map.Entry<String, Integer> e : items) {
            if (e.getKey() != null && e.getValue() > 0) m.merge(e.getKey(), e.getValue(), Integer::sum);
        }
        Map<String, Integer> out = new LinkedHashMap<>();
        m.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .forEach(e -> out.put(e.getKey(), e.getValue()));
        return out;
    }

    /** What is still short: needed minus held, for each item where that is positive, in {@code need}'s order. */
    static Map<String, Integer> missing(Map<String, Integer> need, Map<String, Integer> have) {
        Map<String, Integer> out = new LinkedHashMap<>();
        need.forEach((k, n) -> {
            int shortBy = n - have.getOrDefault(k, 0);
            if (shortBy > 0) out.put(k, shortBy);
        });
        return out;
    }

    /** A map with at most {@code max} entries; the rest folded into "+N more" with their total. */
    static Map<String, Object> top(Map<String, Integer> m, int max) {
        Map<String, Object> out = new LinkedHashMap<>();
        int i = 0, restKinds = 0, restCount = 0;
        for (Map.Entry<String, Integer> e : m.entrySet()) {
            if (i++ < max) {
                out.put(e.getKey(), e.getValue());
            } else {
                restKinds++;
                restCount += e.getValue();
            }
        }
        if (restKinds > 0) out.put("+" + restKinds + " more kinds", restCount);
        return out;
    }

    /** A position packed into one long (26 bits x, 26 bits z, 12 bits y), for sets and maps of positions. */
    static long key(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | (y & 0xFFFL);
    }

    static int keyX(long k) {
        return (int) (k >> 38);
    }

    static int keyY(long k) {
        return (int) (k << 52 >> 52);
    }

    static int keyZ(long k) {
        return (int) (k << 26 >> 38);
    }

    /** Percent done, one decimal. */
    static double percent(int done, int total) {
        return total == 0 ? 100.0 : Math.round(done * 1000.0 / total) / 10.0;
    }
}
