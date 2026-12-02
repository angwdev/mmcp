package net.angw.mmcp.api;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.logging.Logger;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

/** What MMCP offers an addon's tools. One instance per addon; obtained in {@link Addon#enable}. */
public interface AddonServices {

    /** The addon's logger (messages are prefixed with MMCP and the addon id). */
    Logger logger();

    /**
     * The plugin the addon runs under, for Bukkit's scheduler: the addon's own plugin, or MMCP for a module packed
     * into MMCP.jar. Since API 1.3.
     */
    Plugin plugin();

    /**
     * A folder for the addon's own files, created on first call: {@code plugins/MMCP/modules/<id>/} for a module packed
     * into MMCP.jar, the plugin's data folder for an addon with its own plugin. Since API 1.3.
     */
    Path dataDir();

    /**
     * Runs {@code task} on the server thread and waits for it, with MMCP's main-thread timeout. Calling it from the
     * server thread runs the task inline. Failures: {@link ErrorCode#TIMEOUT_NOT_STARTED} (nothing happened),
     * {@link ErrorCode#TIMEOUT_MAY_COMPLETE} (it may still finish), {@link ErrorCode#SERVER_STOPPING}.
     */
    <T> T sync(Callable<T> task) throws Exception;

    /** {@link #sync(Callable)} with its own timeout, for work known to take longer. Since API 1.3. */
    <T> T sync(Callable<T> task, long timeoutMs) throws Exception;

    /**
     * Runs {@code task} on MMCP's worker pool and waits up to {@code timeoutMs}, for blocking calls into a plugin
     * (database lookups) that must not hold the server thread. Failures as for {@link #sync}. Since API 1.3.
     */
    <T> T async(Callable<T> task, long timeoutMs) throws Exception;

    /** Publishes an event on MMCP's bus ({@code events_poll}/{@code events_wait}); type like {@code citizens.shop_bought}. */
    void publish(String type, Map<String, Object> data);

    /** Listens to a Bukkit event at MONITOR priority (cancelled events included); removed when the addon unloads. */
    <E extends Event> void on(Class<E> type, Consumer<E> handler);

    /** Listens to a Bukkit event at {@code priority}; removed when the addon unloads. Since API 1.3. */
    <E extends Event> void on(Class<E> type, EventPriority priority, boolean ignoreCancelled, Consumer<E> handler);

    /** Adds the {@code confirm_token} argument a two-step tool needs. */
    Schema.ObjectSchema withConfirm(Schema.ObjectSchema schema);

    /**
     * A DESTRUCTIVE tool's handler: without {@code confirm_token} it returns {@code preview}'s result and a token
     * bound to the exact arguments; with the token it runs {@code execute}. Confirm tokens and the destructive rate
     * limit are MMCP's.
     */
    ToolDef.Handler twoStep(String tool, Preview preview, ToolDef.Handler execute);

    @FunctionalInterface
    interface Preview {
        Map<String, Object> preview(Args args, CallContext ctx) throws Exception;
    }

    /** Backups under {@code plugins/MMCP/backups/<addon>/}. */
    Backups backups();

    /** MMCP's command policy and a capturing runner for ADMIN tools. */
    Commands commands();

    /** An online player by name or UUID; {@link ErrorCode#NOT_FOUND} otherwise. Any thread. */
    Player onlinePlayer(String nameOrUuid);

    /**
     * A player by name or UUID, online or not: online by exact name, else one the server has seen (name cache, or a
     * UUID that played, is banned or whitelisted); {@link ErrorCode#NOT_FOUND} otherwise. Never asks Mojang. Main
     * thread. Since API 1.3.
     */
    OfflinePlayer player(String nameOrUuid);

    /** A loaded world by name, the main world for null or blank; {@link ErrorCode#NOT_FOUND} otherwise. Any thread. */
    World world(String name);

    /** Parses item syntax such as {@code minecraft:diamond_sword[enchantments={sharpness:3}]}; INVALID_ARGUMENT if bad. */
    ItemStack parseItem(String spec, int amount);

    /** The same compact item description MMCP's own tools return (names wrapped as untrusted). */
    Map<String, Object> describeItem(ItemStack item);

    /**
     * Tells MMCP about entities of the addon's plugin: what the agent body should know about them and what it and
     * MMCP's entity tools must not do to them. Removed when the addon unloads. Main thread.
     *
     * @since API 1.2
     */
    void entityHook(EntityHook hook);

    /** Adds a protection check the agent body must pass (see {@link Protection}). Since API 1.3. */
    void protection(Protection check);

    /** Adds a block logger for changes that fire no Bukkit event (see {@link BlockLogger}). Since API 1.3. */
    void blockLogger(BlockLogger logger);

    /** {@code limits.block-fill-max}: the most blocks one block-editing tool call may change. Since API 1.3. */
    int blockFillMax();

    /** The in-game agent's chat channel (see {@link AgentChannel}). Since API 1.3. */
    AgentChannel agentChannel();

    /**
     * The addon's settings ({@code config.yml} in {@link #plugin()}'s data folder, created from the jar's bundled
     * {@code config.yml}). Reloaded with {@code /mmcp reload}. See {@link AddonConfig}.
     *
     * @since API 1.4
     */
    AddonConfig config();
}
