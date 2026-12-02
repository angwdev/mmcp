package net.angw.mmcp.module;

import java.util.List;
import java.util.Map;
import net.angw.mmcp.api.ToolDef;

/**
 * An optional-plugin integration. Implementations live in the {@code modules} source set, are
 * loaded by class-name string only when their plugin is enabled, take a single
 * {@link net.angw.mmcp.Services} constructor argument and keep their static initialisers empty.
 * Optional-plugin types may appear only inside the module's own classes.
 */
public interface Module {
    /** Stable id, e.g. "luckperms". Used in config and in tool ownership. */
    String id();

    /** Exercise the plugin's API entry points; throw if anything needed is missing. */
    void probe() throws Exception;

    /** Tools this module contributes (owner is set by the manager). */
    List<ToolDef> tools();

    /** Called after a successful probe, on the main thread. */
    default void enable() throws Exception {}

    /** Called when the module is unloaded, on the main thread. Drop cached API handles here. */
    default void disable() {}

    /** Free-form status details shown in mmcp_catalog. */
    default Map<String, Object> status() {
        return Map.of();
    }
}
