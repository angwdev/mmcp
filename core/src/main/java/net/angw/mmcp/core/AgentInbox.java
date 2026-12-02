package net.angw.mmcp.core;

import org.bukkit.entity.Player;

/**
 * Where a player's message to the agent goes, whichever way it came in: {@code /agent} or the private
 * agent chat channel (ChatControl). Set by the plugin; chat integrations call it. Main thread.
 */
public interface AgentInbox {
    /** How the message arrived; replies go back the same way. */
    enum Via { COMMAND, CHAT }

    /** Handles the message exactly as {@code /agent <text>} would, answering the player through {@code via}. */
    void submit(Player player, String text, Via via);
}
