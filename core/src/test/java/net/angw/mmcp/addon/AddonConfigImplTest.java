package net.angw.mmcp.addon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AddonConfigImplTest {
    private static final Logger LOG = Logger.getLogger("test");
    private static final String V1 = "# Example addon\nconfig-version: 1\nlimits:\n  # Most items\n  max-items: 64\n  names: [a, b]\n";

    @Test
    void writesTheBundledFileThenReadsIt(@TempDir Path dir) throws Exception {
        AddonConfigImpl c = new AddonConfigImpl(dir, LOG, () -> V1);
        c.load();
        assertTrue(Files.readString(dir.resolve("config.yml")).contains("# Most items"), "comments are kept");
        assertEquals(64, c.getInt("limits.max-items", 1, 1, 1000));
        assertEquals(List.of("a", "b"), c.getStringList("limits.names", List.of()));
        assertEquals(List.of("max-items", "names"), c.keys("limits"));
    }

    @Test
    void clampsAndFallsBack(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("config.yml"), "limits:\n  max-items: 999999\n  ratio: nope\n  on: 'yes'\n");
        AddonConfigImpl c = new AddonConfigImpl(dir, LOG, () -> null);
        c.load();
        assertEquals(1000, c.getInt("limits.max-items", 1, 1, 1000));
        assertEquals(0.5, c.getDouble("limits.ratio", 0.5, 0, 1));
        assertFalse(c.getBoolean("limits.on", false), "a string is not a boolean");
        assertEquals(7, c.getInt("missing", 7, 0, 10));
        assertEquals("x", c.getString("missing", "x"));
    }

    @Test
    void upgradeAddsNewKeysAndKeepsValues(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("config.yml"), "config-version: 1\nlimits:\n  max-items: 10\n");
        String v2 = "config-version: 2\nlimits:\n  max-items: 64\n  # New in 2\n  max-pages: 5\n";
        AddonConfigImpl c = new AddonConfigImpl(dir, LOG, () -> v2);
        c.load();
        assertEquals(10, c.getInt("limits.max-items", 1, 1, 1000));
        assertEquals(5, c.getInt("limits.max-pages", 1, 1, 1000));
        assertTrue(Files.readString(dir.resolve("config.yml")).contains("max-pages: 5"));
        try (var s = Files.list(dir)) {
            assertTrue(s.anyMatch(p -> p.getFileName().toString().startsWith("config.yml.bak-")), "the old file is backed up");
        }
    }

    @Test
    void reloadAppliesAndABrokenFileKeepsThePreviousSettings(@TempDir Path dir) throws Exception {
        AddonConfigImpl c = new AddonConfigImpl(dir, LOG, () -> V1);
        c.load();
        Files.writeString(dir.resolve("config.yml"), "config-version: 1\nlimits:\n  max-items: 12\n");
        c.load();
        assertEquals(12, c.getInt("limits.max-items", 1, 1, 1000));
        Files.writeString(dir.resolve("config.yml"), "limits: [unclosed\n");
        c.load();
        assertEquals(12, c.getInt("limits.max-items", 1, 1, 1000));
    }
}
