package net.angw.mmcp.api;

import java.util.List;
import java.util.Map;

/**
 * An MMCP addon: typed tools for one plugin, plus skills and docs found in the addon's jar.
 *
 * <p>Lifecycle (all on the server thread): once every plugin in {@link #targetPlugins()} is enabled (and
 * {@link #readyEvent()} has fired, if set), MMCP calls {@link #probe()}, then {@link #enable(AddonServices)}, then
 * registers {@link #tools()}. {@link #disable()} runs when
 * a target plugin or the addon's plugin disables, on {@code /mmcp reload}, and when MMCP stops. A failure in probe
 * or enable leaves the addon listed as {@code INCOMPATIBLE} with the reason.
 *
 * <p>An addon is its own plugin that calls {@link MmcpApi#register} in {@code onEnable}. MMCP's own integrations
 * (the {@code mmcp-modules} repository) are addons too, one plugin per integration. Skills and docs need no code:
 * MMCP reads {@code mmcp/skills/} and {@code mmcp/docs/} from the addon jar (see docs/ADDONS.md).
 *
 * <p>Tools pass through MMCP's registry like built-in ones: tier caps, pause, disabled-tools, audit. Their
 * {@code ToolDef.module} is set by MMCP. Text from players or plugins goes back wrapped with {@link Untrusted}.
 */
public interface Addon {

    /** Stable id: lower case letters, digits, '-' and '_' (e.g. {@code citizens}). */
    String id();

    /** Return {@link MmcpApi#VERSION}: it is inlined at compile time and records the API the addon was built with. */
    String apiVersion();

    /** Plugin names that must be enabled before this addon loads; it unloads when one of them disables. */
    default List<String> targetPlugins() {
        return List.of();
    }

    /**
     * A fully qualified event class of the first target plugin that must fire before the addon loads, for plugins
     * that are enabled before their data is (Citizens: {@code net.citizensnpcs.api.event.CitizensEnableEvent}).
     * Null (the default) loads as soon as the target plugins are enabled. Since API 1.3.
     */
    default String readyEvent() {
        return null;
    }

    /**
     * Ids of MMCP modules this addon supersedes; they unload while the addon is active, so the addon may register
     * their tool names.
     */
    default List<String> replaces() {
        return List.of();
    }

    /** Touch the target plugin's API entry points; throw if anything needed is missing or incompatible. */
    default void probe() throws Exception {}

    /** Called after a successful probe; keep {@code services} for the tools. */
    default void enable(AddonServices services) throws Exception {}

    /** The tools, called once after {@link #enable}. */
    List<ToolDef> tools();

    /** Drop cached API handles. Event handlers registered through {@link AddonServices#on} are removed by MMCP. */
    default void disable() {}

    /** Free-form status for {@code mmcp_catalog}. */
    default Map<String, Object> status() {
        return Map.of();
    }
}
