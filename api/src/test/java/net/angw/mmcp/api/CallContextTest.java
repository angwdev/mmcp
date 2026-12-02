package net.angw.mmcp.api;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class CallContextTest {
    private static final UUID ASKER = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();

    private static CallContext task(Effect scope) {
        return new CallContext("llm:t1", "llm:Alex", scope, "mmcp-llm", CallContext.Progress.NONE, ASKER, null);
    }

    @Test
    void anInGameTaskChangesOnlyTheAskersThings() {
        assertDoesNotThrow(() -> task(Effect.WRITE).requireOwner(ASKER, "pets"));
        ToolError e = assertThrows(ToolError.class, () -> task(Effect.WRITE).requireOwner(OTHER, "pets"));
        assertEquals(ErrorCode.FORBIDDEN, e.code());
        assertThrows(ToolError.class, () -> task(Effect.DESTRUCTIVE).requireOwner(OTHER, "backpack"));
        assertTrue(task(Effect.WRITE).limitedInGame());
    }

    @Test
    void mcpClientsAndAdminTasksAreNotLimited() {
        CallContext client = new CallContext("s1", "token-1", Effect.WRITE, "client", CallContext.Progress.NONE);
        assertDoesNotThrow(() -> client.requireOwner(OTHER, "pets"));
        assertDoesNotThrow(() -> task(Effect.ADMIN).requireOwner(OTHER, "pets"));
        assertFalse(client.limitedInGame());
        assertFalse(task(Effect.ADMIN).limitedInGame());
    }

    @Test
    void verdictsCopyTheirRegions() {
        assertEquals(java.util.List.of(), new Protection.Verdict(false, "x", null).regions());
        assertTrue(Protection.Verdict.ALLOW.allowed());
    }
}
