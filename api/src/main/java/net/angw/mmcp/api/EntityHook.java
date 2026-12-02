package net.angw.mmcp.api;

import java.util.Map;
import org.bukkit.entity.Entity;

/**
 * What an addon knows about entities that belong to its plugin (a pet, a vehicle, a guard): facts the agent body
 * shows, and actions on them MMCP must refuse. Registered with {@link AddonServices#entityHook}; both methods run on
 * the server thread for every entity MMCP looks at, so keep them cheap and return null for entities you don't know.
 *
 * @since API 1.2
 */
public interface EntityHook {

    /** What is about to happen to an entity. */
    enum Action {
        /** The agent body hits it ({@code agent_attack}). */
        ATTACK,
        /** The agent body right-clicks it ({@code agent_use} with an entity). */
        USE,
        /** A tool changes its health, position, AI or name ({@code entity_modify}). */
        CHANGE,
        /** A tool deletes it ({@code entity_remove}). */
        REMOVE
    }

    /**
     * Facts merged into the body's view of {@code entity} ({@code agent_observe}'s nearby entities, {@code agent_use}'s
     * result), e.g. {@code pet: {owner, name, level}}. Keys MMCP already sets ({@code type}, {@code uuid}, ...) are
     * not overwritten. Wrap player-chosen text with {@link Untrusted}. Null or empty: nothing to add.
     */
    default Map<String, Object> describe(Entity entity) {
        return null;
    }

    /**
     * Why {@code ctx}'s caller may not do {@code action} to {@code entity}, or null to allow it. {@code ctx.actor()}
     * is the player an in-game task runs for (null for MCP clients); {@code ctx.scope()} is the caller's tier. A
     * refusal becomes a FORBIDDEN error (for {@code entity_remove}: the entity is skipped with this reason).
     */
    default String refuse(Entity entity, Action action, CallContext ctx) {
        return null;
    }
}
