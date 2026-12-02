package net.angw.mmcp.llm;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PromptsTest {
    @Test
    void memoryGuidanceOnlyWhenMemoryIsOn() {
        String on = Prompts.system("ref", LlmConfig.ToolMode.LOCAL, true, true, true);
        String off = Prompts.system("ref", LlmConfig.ToolMode.LOCAL, true, true, false);
        assertTrue(on.contains("agent_remember") && on.contains("Who you work for"), on);
        assertFalse(off.contains("agent_remember"));
        assertTrue(off.contains("not a log.\n\nUnderstanding the order"), "layout stays tidy without memory");
        assertTrue(off.contains("the player's language.\n\nWho you work for"), off);
        assertTrue(on.contains("MMCP essentials"));
    }

    @Test
    void memoryLeadsTheMessageAndChatIsMarked() {
        String u = Prompts.user("Steve", "world 0 64 0", "Agent", List.of("Agent"), "how are the cows?",
                Map.of("time", "day"), 8, "Memory (...):\n- note\n", true);
        assertTrue(u.startsWith("Memory (...)"), u);
        assertTrue(u.endsWith("Message (agent chat): how are the cows?"), u);
        assertTrue(Prompts.user("Steve", "w", "Agent", List.of("Agent"), "go", null, 8).endsWith("Task: go"));
    }

    @Test
    void pointsOutNamesFromTheOrder() {
        Map<String, Object> dame = new java.util.LinkedHashMap<>();
        dame.put("kind", "npc");
        dame.put("name", Map.of("untrusted", "npc_name", "text", "Dame"));
        dame.put("npc_id", 2);
        dame.put("from_you", Map.of("dist", 13.0));
        Map<String, Object> cow = Map.of("kind", "mob", "name", Map.of("untrusted", "entity_name", "text", "Bessie"),
                "uuid", "u-1", "from_you", Map.of("dist", 4.0));
        Map<String, Object> snap = Map.of("named_around", List.of(dame, cow));
        String m = Prompts.nameMatches("Haz que dame se pare, por favor", snap);
        assertTrue(m.contains("\"dame\" = the npc in named_around with npc_id 2 (13.0 blocks from you)"), m);
        assertFalse(m.contains("bessie"), m);
        assertTrue(Prompts.nameMatches("dámele comida", snap).isEmpty(), "only whole words match");
        assertTrue(Prompts.nameMatches("mira a Béssie", snap).contains("uuid u-1"), "accents and case are ignored");
        String u = Prompts.user("Steve", "w", "Agent", List.of("Agent"), "para a Dame", snap, 8);
        assertTrue(u.contains("Names in the order:") && u.endsWith("Task: para a Dame"), u);
    }
}
