package net.angw.mmcp.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.UUID;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.core.EventBus;
import org.junit.jupiter.api.Test;

class ObserveEventsTest {
    private static final UUID ALEX = UUID.randomUUID();
    private static final UUID STEVE = UUID.randomUUID();

    private static CallContext task(String player, UUID id) {
        return new CallContext("llm:t1", "llm:" + player, Effect.WRITE, "mmcp-llm", CallContext.Progress.NONE, id, null);
    }

    private static EventBus.Event order(String from, UUID id) {
        return new EventBus.Event(1, 0, "agent.order", Map.of("from", from, "from_uuid", id.toString(), "order", "come to my base", "via", "chat"));
    }

    @Test
    void anInGameTaskSeesItsOwnOrdersOnly() {
        assertTrue(AgentModule.visibleTo(task("Alex", ALEX), order("Alex", ALEX)));
        assertFalse(AgentModule.visibleTo(task("Alex", ALEX), order("Steve", STEVE)));
        EventBus.Event done = new EventBus.Event(2, 0, "agent.task_done", Map.of("from", "Steve", "task", "t9"));
        assertFalse(AgentModule.visibleTo(task("Alex", ALEX), done));
        assertTrue(AgentModule.visibleTo(task("Steve", STEVE), done));
    }

    @Test
    void otherEventsAndMcpClientsAreNotFiltered() {
        EventBus.Event chat = new EventBus.Event(3, 0, "chat", Map.of("player", "Steve", "message", "hi"));
        assertTrue(AgentModule.visibleTo(task("Alex", ALEX), chat));
        CallContext client = new CallContext("s1", "token-1", Effect.WRITE, "client", CallContext.Progress.NONE);
        assertTrue(AgentModule.visibleTo(client, order("Steve", STEVE)));
        assertTrue(AgentModule.visibleTo(null, order("Steve", STEVE)));
    }
}
