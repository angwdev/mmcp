package net.angw.mmcp.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ActivityTest {

    private static ToolBridge.Call place(int x, int y, int z, String now) {
        return new ToolBridge.Call("agent_place", Map.of("name", "Agent", "x", x, "y", y, "z", z),
                Map.of("block", Map.of("world", "world", "x", x, "y", y, "z", z), "now", now, "placed", true), false);
    }

    @Test
    void walkingAndLookingIsNotActivity() {
        assertNull(Activity.summarize(List.of(
                new ToolBridge.Call("agent_goto", Map.of("x", 1), Map.of("arrived", true), false),
                new ToolBridge.Call("agent_observe", Map.of(), Map.of(), false)), "world"));
    }

    @Test
    void buildsAnimalsAndContainersAreSummarised() {
        Activity.Summary s = Activity.summarize(List.of(
                place(10, 64, 0, "minecraft:oak_fence[east=true]"),
                place(12, 64, 0, "minecraft:oak_fence"),
                place(14, 65, 4, "minecraft:oak_fence_gate[facing=north]"),
                new ToolBridge.Call("agent_place", Map.of("x", 1, "y", 1, "z", 1), null, true), // failed: ignored
                new ToolBridge.Call("agent_use", Map.of("entity", "u"), Map.of("entity",
                        Map.of("uuid", "0000-1", "type", "cow", "name", Map.of("untrusted", "entity_name", "text", "Bessie")),
                        "item", "wheat", "result", "success"), false),
                new ToolBridge.Call("agent_use", Map.of("entity", "u"), Map.of("entity",
                        Map.of("uuid", "0000-1", "type", "cow", "name", Map.of("untrusted", "entity_name", "text", "Bessie")),
                        "item", "wheat", "result", "success"), false),
                new ToolBridge.Call("agent_inventory", Map.of("action", "put", "item", "wheat", "x", 5, "y", 64, "z", 3), Map.of(), false),
                new ToolBridge.Call("agent_attack", Map.of(), Map.of("type", "zombie", "dead", true), false)), "world");
        String t = s.text();
        assertTrue(t.startsWith("placed 3 blocks (oak_fence ×2, oak_fence_gate) in x 10..14 y 64..65 z 0..4"), t);
        assertTrue(t.contains("used wheat on a cow named \"Bessie\" [0000-1] ×2"), t);
        assertTrue(t.contains("put wheat into the container at 5 64 3"), t);
        assertTrue(t.contains("killed a zombie"), t);
        assertEquals("world", s.world());
        assertEquals(12, s.x());
        assertEquals(64, s.y());
        assertEquals(2, s.z());
    }

    @Test
    void blockNamesLoseNamespaceAndState() {
        assertEquals("oak_stairs", Activity.blockName("minecraft:oak_stairs[facing=east]"));
        assertNull(Activity.blockName(null));
    }
}
