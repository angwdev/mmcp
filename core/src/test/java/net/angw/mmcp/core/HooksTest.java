package net.angw.mmcp.core;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.EntityHook;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.ToolError;
import org.bukkit.entity.Entity;
import org.junit.jupiter.api.Test;

/** The entity hooks addons register (API 1.2): merging descriptions, refusing actions, removal on unload. */
class HooksTest {
    private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final CallContext CTX = new CallContext("s", "t", Effect.WRITE, "c", CallContext.Progress.NONE);

    private static Entity entity() {
        return (Entity) Proxy.newProxyInstance(HooksTest.class.getClassLoader(), new Class<?>[]{Entity.class}, (p, m, a) -> switch (m.getName()) {
            case "getUniqueId" -> ID;
            case "hashCode" -> 1;
            case "equals" -> p == a[0];
            case "toString" -> "entity";
            default -> null;
        });
    }

    private static EntityHook describing(Map<String, Object> facts) {
        return new EntityHook() {
            @Override
            public Map<String, Object> describe(Entity e) {
                return facts;
            }
        };
    }

    @Test
    void descriptionsMergeWithoutOverwritingCoreKeys() {
        Hooks h = new Hooks();
        h.addEntityHook("a", describing(Map.of("pet", Map.of("owner", "Alice"), "type", "fake")));
        h.addEntityHook("b", describing(null));
        h.addEntityHook("c", new EntityHook() {
            @Override
            public Map<String, Object> describe(Entity e) {
                throw new IllegalStateException("broken");
            }
        });
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "wolf");
        h.describeEntity(entity(), m);
        assertEquals("wolf", m.get("type"), "a hook cannot overwrite what MMCP set");
        assertEquals(Map.of("owner", "Alice"), m.get("pet"));
    }

    @Test
    void refusalBecomesForbiddenAndAFailingHookRefuses() {
        Hooks h = new Hooks();
        assertNull(h.entityRefusal(entity(), EntityHook.Action.ATTACK, CTX));
        h.addEntityHook("pets", new EntityHook() {
            @Override
            public String refuse(Entity e, Action action, CallContext ctx) {
                return action == Action.ATTACK ? "it is a pet" : null;
            }
        });
        ToolError e = assertThrows(ToolError.class, () -> h.requireEntityAllowed(entity(), EntityHook.Action.ATTACK, CTX));
        assertEquals(ErrorCode.FORBIDDEN, e.code());
        assertTrue(e.getMessage().contains("it is a pet"), e.getMessage());
        assertDoesNotThrow(() -> h.requireEntityAllowed(entity(), EntityHook.Action.USE, CTX));

        h.addEntityHook("broken", new EntityHook() {
            @Override
            public String refuse(Entity e, Action action, CallContext ctx) {
                throw new NoSuchMethodError("plugin changed");
            }
        });
        assertTrue(h.entityRefusal(entity(), EntityHook.Action.USE, CTX).contains("could not be checked"));
    }

    @Test
    void hooksAreRemovedWithTheirOwner() {
        Hooks h = new Hooks();
        h.addEntityHook("mypet", describing(Map.of("pet", "x")));
        h.addEntityHook("other", describing(Map.of("guard", "y")));
        h.removeOwned("mypet");
        assertEquals(Map.of("guard", "y"), h.describeEntity(entity()));
    }
}
