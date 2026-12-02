package net.angw.mmcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolResult;
import org.junit.jupiter.api.Test;

class UriTemplatesTest {

    @Test
    void reservedExpansionCrossesSlashes() {
        var m = new UriTemplates().create("mmcp://docs/{addon}/{+page}");
        assertEquals(List.of("addon", "page"), m.getVariableNames());
        assertTrue(m.matches("mmcp://docs/denizen/commands/narrate"));
        assertEquals(Map.of("addon", "denizen", "page", "commands/narrate"), m.extractVariableValues("mmcp://docs/denizen/commands/narrate"));
        assertFalse(m.matches("mmcp://docs/denizen"), "page is required");
        assertFalse(m.matches("mmcp://skills/x/SKILL.md"));
        assertTrue(m.isUriTemplate("mmcp://docs/{addon}/{+page}"));
        var plain = new UriTemplates().create("mmcp://docs/example/index");
        assertTrue(plain.matches("mmcp://docs/example/index"));
        assertFalse(plain.matches("mmcp://docs/example/index2"));
    }

    @Test
    void toolSpecDiffIgnoresHandlersButNotDescriptions() {
        ToolDef a = ToolDef.builder("t").description("d").effect(Effect.READ).schema(Schema.object()).handler((x, c) -> ToolResult.ok(null));
        ToolDef b = ToolDef.builder("t").description("d").effect(Effect.READ).schema(Schema.object()).handler((x, c) -> ToolResult.ok("other"));
        ToolDef c = ToolDef.builder("t").description("changed").effect(Effect.READ).schema(Schema.object()).handler((x, y) -> null);
        assertTrue(McpHttpServer.sameSpec(a, b));
        assertFalse(McpHttpServer.sameSpec(a, c));
    }
}
