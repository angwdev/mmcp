package net.angw.mmcp.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.core.Permissions;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.module.ModuleManager;
import net.angw.mmcp.server.McpTransport;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

/** mmcp_catalog: what is available, what is not and why. */
public final class MetaTools {
    private MetaTools() {}

    public static List<ToolDef> create(Services s, ModuleManager modules, Supplier<McpTransport> transport) {
        return List.of(ToolDef.builder("mmcp_catalog")
                .title("MMCP catalog")
                .description("""
                        Lists what MMCP can do on this server: status (paused, tier limit, your token's scope), \
                        plugin modules with their state (ACTIVE, DEGRADED, PLUGIN_MISSING, DISABLED_BY_CONFIG, \
                        INCOMPATIBLE, WAITING) and the reason when not active, the tools each provides, tools hidden \
                        by the tier limit, and command hints for installed plugins that have no API integration. \
                        Call this first.""")
                .schema(Schema.object()
                        .prop("module", Schema.string("Only show this module id")))
                .effect(Effect.READ)
                .handler((args, ctx) -> {
                    String only = args.optString("module", null);
                    Map<String, Object> out = new LinkedHashMap<>();
                    Map<String, Object> status = new LinkedHashMap<>();
                    status.put("paused", s.control().paused());
                    status.put("max_effect", s.config().maxEffect().name());
                    status.put("token_scope", ctx.scope().name());
                    Permissions.Grant grant = s.registry().grantFor(ctx);
                    if (grant.hasRoles()) status.put("roles", grant.describe());
                    McpTransport t = transport.get();
                    status.put("sessions", t == null ? 0 : t.activeSessions());
                    out.put("status", status);

                    Map<String, List<String>> coreByTier = new TreeMap<>();
                    List<Map<String, Object>> hidden = new ArrayList<>();
                    Effect limit = s.config().maxEffect().ordinal() < ctx.scope().ordinal() ? s.config().maxEffect() : ctx.scope();
                    for (ToolDef d : s.registry().all()) {
                        if (!s.registry().visible(d, ctx.scope(), grant)) {
                            Map<String, Object> h = new LinkedHashMap<>();
                            h.put("tool", d.name());
                            h.put("effect", d.effect().name());
                            String owner = d.module() == null ? null
                                    : d.module().startsWith("addon:") ? d.module().substring(6) : d.module();
                            h.put("why", s.config().disabledTools().contains(d.name()) ? "disabled in config"
                                    : owner != null && s.config().disabledModules().contains(owner) ? "module disabled in config"
                                    : owner != null && s.config().disabledAddons().contains(owner) ? "addon disabled in config"
                                    : !s.registry().visible(d, ctx.scope()) ? "above tier limit " + limit
                                    : "not allowed by the role(s) " + grant.roles());
                            hidden.add(h);
                            continue;
                        }
                        if (d.module() == null) coreByTier.computeIfAbsent(d.effect().name(), k -> new ArrayList<>()).add(d.name());
                    }
                    if (only == null) out.put("core_tools", coreByTier);

                    List<Map<String, Object>> mods = new ArrayList<>();
                    // Module status reads plugin state: on the server thread, like every other tool.
                    for (Map<String, Object> m : s.mainThread().call(modules::describe)) {
                        if (only == null || only.equalsIgnoreCase(String.valueOf(m.get("id")))) mods.add(m);
                    }
                    out.put("modules", mods);
                    List<Map<String, Object>> addons = new ArrayList<>();
                    for (Map<String, Object> m : s.mainThread().call(modules::describeAddons)) {
                        if (only == null || only.equalsIgnoreCase(String.valueOf(m.get("id")))) addons.add(m);
                    }
                    if (!addons.isEmpty()) out.put("addons", addons);
                    boolean knowledge = java.util.stream.Stream.concat(mods.stream(), addons.stream())
                            .anyMatch(m -> m.containsKey("skills") || m.containsKey("docs"));
                    if (knowledge) {
                        out.put("skills_note", "Module and addon skills: skill_get (or MCP prompts). Their docs: docs_search, "
                                + "docs_get (or MCP resources mmcp://docs/...). Read a matching skill before a task it covers.");
                    }
                    if (!hidden.isEmpty()) out.put("hidden_tools", hidden);

                    if (only == null) {
                        Map<String, Object> hints = new LinkedHashMap<>();
                        ModuleManager.COMMAND_HINTS.forEach((plugin, cmds) -> {
                            Plugin p = Bukkit.getPluginManager().getPlugin(plugin);
                            if (p != null && p.isEnabled()) hints.put(plugin, cmds);
                        });
                        if (!hints.isEmpty()) {
                            out.put("command_only_plugins", hints);
                            out.put("command_only_note", "Use command_search to see exact syntax and command_run (ADMIN) to run them.");
                        }
                    }
                    return ToolResult.of(out);
                }));
    }
}
