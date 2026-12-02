/**
 * MMCP's public API: what an addon or module uses to give MCP clients and the in-game agent typed tools for one
 * plugin.
 *
 * <p>Start with {@link net.angw.mmcp.api.Addon} (what you implement), {@link net.angw.mmcp.api.ToolDef} and
 * {@link net.angw.mmcp.api.Schema} (a tool), and {@link net.angw.mmcp.api.AddonServices} (what MMCP offers: the server
 * thread, events, two-step confirmation, backups, the command policy, entity, protection and block-logging hooks).
 * An addon that is its own plugin registers through {@link net.angw.mmcp.api.MmcpApi#register}.
 *
 * <p>Compatibility: {@link net.angw.mmcp.api.MmcpApi#VERSION} is {@code MAJOR.MINOR}. Minor versions only add; an
 * addon built against a newer minor than the running MMCP is refused with the reason in {@code mmcp_catalog}.
 */
package net.angw.mmcp.api;
