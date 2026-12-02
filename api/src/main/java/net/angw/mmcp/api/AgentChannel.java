package net.angw.mmcp.api;

import org.bukkit.entity.Player;

/**
 * The in-game agent's chat channel ({@code agent.chat} in MMCP's config.yml), for a chat plugin's module that lets
 * players talk to the agent in a channel instead of {@code /agent} (ChatControl's module is one).
 *
 * @since API 1.3
 */
public interface AgentChannel {

    /** Whether the channel is turned on ({@code agent.chat.enabled}). */
    boolean enabled();

    /** The channel's name in the chat plugin ({@code agent.chat.channel}). */
    String channel();

    /** Whether a player's lines in the channel are shown to that player only ({@code agent.chat.private}). */
    boolean hideOthers();

    /**
     * Main thread. Hands a player's line to the agent as a task, as if typed after {@code /agent}. Returns false (and
     * tells the player) when the agent cannot take it: no LLM configured, or the agent body module is not loaded.
     */
    boolean submit(Player player, String text);
}
