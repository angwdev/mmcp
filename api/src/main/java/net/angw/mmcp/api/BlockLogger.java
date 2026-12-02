package net.angw.mmcp.api;

import org.bukkit.Location;
import org.bukkit.block.BlockState;

/**
 * Block logging for changes MMCP makes that fire no Bukkit event (bulk edits, the agent body's container use), so a
 * logging plugin (CoreProtect's module) can record and roll them back. Register with {@link AddonServices#blockLogger};
 * it is removed when the addon unloads. All methods run on the main thread and are best effort: an exception is
 * ignored. {@code user} follows CoreProtect's convention: non-player actors start with {@code #} ({@link #MMCP_USER}).
 *
 * @since API 1.3
 */
public interface BlockLogger {

    /** The user MMCP's own changes are logged as. */
    String MMCP_USER = "#mmcp";

    void logRemoval(String user, BlockState before);

    void logPlacement(String user, BlockState after);

    /** Called immediately before the container's contents change. */
    void logContainerTransaction(String user, Location at);

    void logInteraction(String user, Location at);
}
