package net.angw.mmcp.core;

import java.util.List;
import java.util.Map;
import org.bukkit.Location;

/**
 * Bridge from the core {@code /agent} command to the agent module, which knows the bodies.
 * All methods run on the main thread. Errors are {@link ToolError}s whose message is shown to the player.
 */
public interface AgentOrders {
    /** Permission a player needs to give the agent orders, in-game prompts included. */
    String PERMISSION = "mmcp.agent.order";

    /** Permission to switch the agent on or off for everyone ({@code /agent on|off}). */
    String MANAGE_PERMISSION = "mmcp.agent.manage";

    record Target(String body, String order) {}

    /**
     * Picks the body an order is for: a leading body name ("Agent come here") when several exist,
     * otherwise the only body. Returns the order text without that name.
     */
    Target resolve(String text);

    /** Stops the body's current action and follow mode. */
    void halt(String body);

    List<String> bodies();

    /** What an in-game LLM task starts with: the body's agent_observe view plus time and weather. */
    Map<String, Object> snapshot(String body, int radius);

    /**
     * The snapshot plus the situation around the player who gave the order: where they are from the body, what they
     * look at and hold, the named players, NPCs and mobs around either of them, and nearby sign text. Main thread.
     */
    default Map<String, Object> snapshot(String body, int radius, java.util.UUID askingPlayer) {
        return snapshot(body, radius);
    }

    /** Where the body is now, or null when it isn't spawned. */
    Location location(String body);

    /** The body's current form (entity type key, e.g. "player", "wolf"). */
    String form(String body);
}
