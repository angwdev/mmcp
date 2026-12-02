package net.angw.mmcp.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.bukkit.configuration.MemoryConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

class TunablesTest {

    @Test
    void bundledConfigMatchesTheDefaults() throws Exception {
        YamlConfiguration bundled;
        try (InputStream in = getClass().getResourceAsStream("/config.yml")) {
            bundled = YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
        }
        assertEquals(Tunables.from(new MemoryConfiguration()), Tunables.from(bundled),
                "every key in config.yml must have the same default as the Java code");
    }

    @Test
    void defaultsAreTheValuesUsedBeforeTheSettingsExisted() {
        Tunables t = Tunables.from(new MemoryConfiguration());
        assertEquals(500, t.orderMaxChars());
        assertEquals(3000, t.orderCooldownMs());
        assertEquals(120_000L, t.staleSessionMs());
        assertEquals(60, t.jobMaxWaitSeconds());
        assertEquals(20, t.jobDefaultWaitSeconds());
        assertEquals(600_000L, t.jobRetainMs());
        assertEquals(512 * 1024, t.fileReadBytes());
        assertEquals(8000, t.llmResultChars());
        assertEquals(32, t.motion().legLength());
        assertEquals(0.9f, t.motion().flightGain());
        assertEquals(1.3f, t.motion().sprintSpeed());
    }

    @Test
    void valuesAreClampedAndWrongTypesFallBack() {
        MemoryConfiguration c = new MemoryConfiguration();
        c.set("agent.orders.max-chars", 1);
        c.set("agent.movement.tuning.flight-gain", 1.5);
        c.set("jobs.max-wait-seconds", 30);
        c.set("jobs.default-wait-seconds", 45);
        c.set("limits.doc-chars", "lots");
        Tunables t = Tunables.from(c);
        assertEquals(20, t.orderMaxChars());
        assertEquals(0.95f, t.motion().flightGain(), "flight gain stays below 1");
        assertEquals(30, t.jobDefaultWaitSeconds(), "the default wait never exceeds the max");
        assertEquals(24_000, t.docChars());
    }
}
