package net.angw.mmcp.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

class BuildPlanTest {
    private static BuildPlan.Cell<String> c(int x, int y, int z, String b) {
        return new BuildPlan.Cell<>(x, y, z, b);
    }

    /** Test phases from ids: air, a few non-solid ones, everything else solid. */
    private static int phase(String id) {
        boolean air = id.equals("minecraft:air");
        boolean solid = !air && !Set.of("minecraft:poppy", "minecraft:wheat").contains(id);
        return BuildPlan.phaseOf(id, air, solid);
    }

    @Test
    void quarterTurnsAreClockwiseSeenFromAbove() {
        // North (-z) turns to east (+x), east to south, and so on.
        assertArrayEquals(new int[]{1, 0, 0}, BuildPlan.turn(0, 0, -1, 90, BuildPlan.Mirror.NONE));
        assertArrayEquals(new int[]{0, 0, 1}, BuildPlan.turn(1, 0, 0, 90, BuildPlan.Mirror.NONE));
        assertArrayEquals(new int[]{-2, 5, -3}, BuildPlan.turn(2, 5, 3, 180, BuildPlan.Mirror.NONE));
        assertArrayEquals(new int[]{3, 5, -2}, BuildPlan.turn(2, 5, 3, 270, BuildPlan.Mirror.NONE));
        assertArrayEquals(new int[]{2, 5, -3}, BuildPlan.turn(2, 5, 3, 0, BuildPlan.Mirror.LEFT_RIGHT));
        assertArrayEquals(new int[]{-2, 5, 3}, BuildPlan.turn(2, 5, 3, 0, BuildPlan.Mirror.FRONT_BACK));
        assertThrows(IllegalArgumentException.class, () -> BuildPlan.turn(0, 0, 0, 45, BuildPlan.Mirror.NONE));
    }

    @Test
    void turnedBuildStartsAtTheOriginAndKeepsItsShape() {
        // An L of a 3 (x) by 2 (z) template.
        List<BuildPlan.Cell<String>> l = List.of(c(0, 0, 0, "a"), c(1, 0, 0, "b"), c(2, 0, 0, "c"), c(0, 0, 1, "d"));
        int[] size = {3, 1, 2};
        for (int rot : new int[]{0, 90, 180, 270}) {
            for (BuildPlan.Mirror mir : BuildPlan.Mirror.values()) {
                List<BuildPlan.Cell<String>> t = BuildPlan.transform(l, size, rot, mir, UnaryOperator.identity());
                int[] ts = BuildPlan.turnedSize(3, 1, 2, rot);
                Set<String> seen = new HashSet<>();
                for (BuildPlan.Cell<String> x : t) {
                    assertTrue(x.x() >= 0 && x.x() < ts[0] && x.z() >= 0 && x.z() < ts[2], rot + " " + mir + " " + x);
                    assertTrue(seen.add(x.x() + "," + x.z()), "no two blocks on one spot");
                }
                assertEquals(4, t.size());
            }
        }
        List<BuildPlan.Cell<String>> r90 = BuildPlan.transform(l, size, 90, BuildPlan.Mirror.NONE, UnaryOperator.identity());
        // (x,z) -> (-z,x) shifted by the template depth - 1: the row along x becomes a column along z.
        assertEquals(List.of(c(1, 0, 0, "a"), c(1, 0, 1, "b"), c(1, 0, 2, "c"), c(0, 0, 0, "d")), r90);
        assertArrayEquals(new int[]{2, 1, 3}, BuildPlan.turnedSize(3, 1, 2, 90));
        List<BuildPlan.Cell<String>> r180 = BuildPlan.transform(l, size, 180, BuildPlan.Mirror.NONE, UnaryOperator.identity());
        assertEquals(c(2, 0, 1, "a"), r180.getFirst());
        assertEquals(c(2, 0, 0, "d"), r180.get(3));
        List<BuildPlan.Cell<String>> flipped = BuildPlan.transform(l, size, 0, BuildPlan.Mirror.FRONT_BACK, s -> s + "'");
        assertEquals(c(2, 0, 0, "a'"), flipped.getFirst(), "the block function turns each block too");
    }

    @Test
    void inlineCellsAreShiftedToTheirLowestCorner() {
        List<BuildPlan.Cell<String>> n = BuildPlan.normalize(List.of(c(-2, 3, 5, "a"), c(1, 4, 5, "b")));
        assertEquals(List.of(c(0, 0, 0, "a"), c(3, 1, 0, "b")), n);
        assertArrayEquals(new int[]{4, 2, 1}, BuildPlan.extent(n));
    }

    @Test
    void attachablesAndFluidsComeAfterSolidBlocks() {
        assertEquals(BuildPlan.SOLID, BuildPlan.phaseOf("minecraft:oak_planks", false, true));
        assertEquals(BuildPlan.SOLID, BuildPlan.phaseOf("minecraft:redstone_block", false, true));
        assertEquals(BuildPlan.SOLID, BuildPlan.phaseOf("minecraft:sea_lantern", false, true));
        assertEquals(BuildPlan.SOLID, BuildPlan.phaseOf("minecraft:jack_o_lantern", false, true));
        assertEquals(BuildPlan.SOLID, BuildPlan.phaseOf("minecraft:bedrock", false, true));
        for (String id : List.of("minecraft:wall_torch", "minecraft:oak_door", "minecraft:spruce_trapdoor", "minecraft:rail",
                "minecraft:powered_rail", "minecraft:redstone_wire", "minecraft:repeater", "minecraft:oak_sign",
                "minecraft:oak_wall_hanging_sign", "minecraft:lever", "minecraft:stone_button", "minecraft:ladder",
                "minecraft:red_carpet", "minecraft:red_bed", "minecraft:lantern", "minecraft:vine", "minecraft:oak_sapling")) {
            assertEquals(BuildPlan.ATTACHED, BuildPlan.phaseOf(id, false, true), id);
        }
        assertEquals(BuildPlan.ATTACHED, BuildPlan.phaseOf("minecraft:poppy", false, false), "anything not solid hangs on something");
        assertEquals(BuildPlan.FLUID, BuildPlan.phaseOf("minecraft:water", false, false));
        assertEquals(BuildPlan.CLEAR, BuildPlan.phaseOf("minecraft:air", true, false));
    }

    @Test
    void ordersClearingTopDownThenLayersBottomUpThenAttachables() {
        List<BuildPlan.Cell<String>> cells = new ArrayList<>(List.of(
                c(0, 1, 0, "minecraft:wall_torch"),
                c(1, 1, 0, "minecraft:stone"),
                c(0, 0, 0, "minecraft:stone"),
                c(0, 2, 0, "minecraft:air"),
                c(0, 0, 1, "minecraft:water"),
                c(1, 0, 0, "minecraft:stone"),
                c(1, 0, 1, "minecraft:stone"),
                c(0, 0, 1, "minecraft:stone"),
                c(1, 3, 0, "minecraft:air")));
        List<BuildPlan.Cell<String>> o = BuildPlan.order(cells, BuildPlanTest::phase);
        assertEquals(c(1, 3, 0, "minecraft:air"), o.get(0), "clearing goes from the top down");
        assertEquals(c(0, 2, 0, "minecraft:air"), o.get(1));
        // Layer 0: row z=0 west to east, row z=1 east to west.
        assertEquals(c(0, 0, 0, "minecraft:stone"), o.get(2));
        assertEquals(c(1, 0, 0, "minecraft:stone"), o.get(3));
        assertEquals(c(1, 0, 1, "minecraft:stone"), o.get(4));
        assertEquals(c(0, 0, 1, "minecraft:stone"), o.get(5));
        assertEquals(c(1, 1, 0, "minecraft:stone"), o.get(6), "then the layer above");
        assertEquals(c(0, 1, 0, "minecraft:wall_torch"), o.get(7), "the torch after every solid block");
        assertEquals(c(0, 0, 1, "minecraft:water"), o.get(8), "fluids last");
    }

    @Test
    void countsMaterialsAndWhatIsMissing() {
        Map<String, Integer> need = BuildPlan.tally(List.of(new SimpleEntry<>("oak_planks", 1), new SimpleEntry<>("torch", 1),
                new SimpleEntry<>("oak_planks", 1), new SimpleEntry<>("oak_slab", 2), new SimpleEntry<>("oak_planks", 1)));
        assertEquals(List.of("oak_planks", "oak_slab", "torch"), List.copyOf(need.keySet()), "most needed first, ties by id");
        assertEquals(3, need.get("oak_planks"));
        assertEquals(2, need.get("oak_slab"));
        Map<String, Integer> have = Map.of("oak_planks", 64, "torch", 0, "dirt", 5);
        assertEquals(Map.of("oak_slab", 2, "torch", 1), BuildPlan.missing(need, have));
        assertTrue(BuildPlan.missing(Map.of("a", 2), Map.of("a", 2)).isEmpty());
        Map<String, Object> top = BuildPlan.top(need, 1);
        assertEquals(3, top.get("oak_planks"));
        assertEquals(3, top.get("+2 more kinds"));
    }

    @Test
    void positionKeysRoundTrip() {
        int[][] ps = {{0, 0, 0}, {-1, -64, -1}, {29_999_999, 319, -29_999_999}, {-30_000_000, -2048, 30_000_000 - 1}, {123, 2047, -456}};
        Set<Long> keys = new HashSet<>();
        for (int[] p : ps) {
            long k = BuildPlan.key(p[0], p[1], p[2]);
            assertEquals(p[0], BuildPlan.keyX(k));
            assertEquals(p[1], BuildPlan.keyY(k));
            assertEquals(p[2], BuildPlan.keyZ(k));
            keys.add(k);
        }
        assertEquals(ps.length, keys.size());
        assertEquals(50.0, BuildPlan.percent(1, 2));
        assertEquals(100.0, BuildPlan.percent(0, 0));
    }
}
