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
        assertTrue(off.contains("not a log.\n\nWho you work for"), "layout stays tidy without memory");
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
}
