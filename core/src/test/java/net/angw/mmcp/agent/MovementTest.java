package net.angw.mmcp.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.angw.mmcp.MmcpConfig;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.ToolError;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.EntityType;
import org.junit.jupiter.api.Test;

class MovementTest {
    @Test
    void movementDefaultsAllowTeleportAndFlight() {
        MmcpConfig.Movement mv = MmcpConfig.from(new YamlConfiguration()).movement();
        assertTrue(mv.teleport());
        assertTrue(mv.flight());
        assertEquals(64, mv.teleportDistance());
        assertEquals(24, mv.followTeleportDistance());
    }

    @Test
    void movementSettingsAreReadAndClamped() throws Exception {
        YamlConfiguration y = new YamlConfiguration();
        y.loadFromString("""
                agent:
                  movement:
                    teleport: false
                    teleport-distance: 5
                    follow-teleport-distance: 9000
                    flight: false
                """);
        MmcpConfig.Movement mv = MmcpConfig.from(y).movement();
        assertFalse(mv.teleport());
        assertFalse(mv.flight());
        assertEquals(16, mv.teleportDistance(), "below the minimum");
        assertEquals(128, mv.followTeleportDistance(), "above the maximum");
    }

    @Test
    void gotoModeParsesAnyCaseAndRefusesUnknown() {
        assertEquals(GotoDriver.Mode.AUTO, GotoDriver.Mode.parse("auto"));
        assertEquals(GotoDriver.Mode.TELEPORT, GotoDriver.Mode.parse(" Teleport "));
        ToolError e = assertThrows(ToolError.class, () -> GotoDriver.Mode.parse("swim"));
        assertEquals(ErrorCode.INVALID_ARGUMENT, e.code());
    }

    @Test
    void formsTravelTheWayTheAnimalDoes() {
        assertTrue(Locomotion.flies(EntityType.BEE));
        assertTrue(Locomotion.flies(EntityType.PHANTOM));
        assertFalse(Locomotion.flies(EntityType.PLAYER));
        assertFalse(Locomotion.flies(EntityType.CHICKEN), "a chicken flutters but walks");
        assertTrue(Locomotion.swims(EntityType.COD));
        assertTrue(Locomotion.swims(EntityType.DOLPHIN));
        assertTrue(Locomotion.swims(EntityType.AXOLOTL));
        assertFalse(Locomotion.swims(EntityType.PLAYER));
        assertFalse(Locomotion.swims(EntityType.WOLF));
    }
}
