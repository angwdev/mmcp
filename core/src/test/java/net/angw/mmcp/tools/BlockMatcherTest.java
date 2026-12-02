package net.angw.mmcp.tools;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.function.Predicate;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

class BlockMatcherTest {
    @Test
    void matchesNamesAndGlobs() {
        Predicate<Material> m = BlockMatcher.of(List.of("minecraft:stone", "*_log", "OAK_*"));
        assertTrue(m.test(Material.STONE));
        assertTrue(m.test(Material.SPRUCE_LOG));
        assertTrue(m.test(Material.OAK_PLANKS));
        assertFalse(m.test(Material.STONE_BRICKS), "a name is exact, not a prefix");
        assertFalse(m.test(Material.DIRT));
        assertTrue(m.test(Material.STONE), "asking again gives the same answer");
    }

    @Test
    void regexCharactersInAPatternAreLiteral() {
        Predicate<Material> m = BlockMatcher.of(List.of("sto.e", "(*", "[a-z]+"));
        assertFalse(m.test(Material.STONE));
        assertFalse(m.test(Material.DIRT));
    }

    @Test
    void manyStarsNeverBacktrack() {
        String id = "waxed_weathered_cut_copper_stairs";
        assertFalse(BlockMatcher.glob("*".repeat(40) + "!", id), "40 stars and a miss must return at once");
        assertFalse(BlockMatcher.glob("*a*a*a*a*a*a*a*a*a*a*a*a!", id));
        assertTrue(BlockMatcher.glob("**_c*_*s", id));
        assertTrue(BlockMatcher.glob("waxed*stairs", id));
        assertFalse(BlockMatcher.glob("waxed*stair", id), "the end is anchored");
        assertFalse(BlockMatcher.glob("axed*", id), "the start is anchored");
        assertTrue(BlockMatcher.glob("*", ""));
        assertFalse(BlockMatcher.glob("a*", ""));
    }
}
