package net.angw.mmcp;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.angw.mmcp.core.AuditIndex;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import org.bukkit.Bukkit;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.tree.LiteralCommandNode;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.core.Permissions;
import net.angw.mmcp.server.TokenStore;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/**
 * /mmcp status | modules | token | roles | newtoken [readonly | role <names>] | revoke <id> | pause | resume | reload
 * | bench [legacy|current|both] | audit [who] [days]
 */
final class MmcpCommand {
    private final MmcpPlugin plugin;

    MmcpCommand(MmcpPlugin plugin) {
        this.plugin = plugin;
    }

    LiteralCommandNode<CommandSourceStack> build() {
        return Commands.literal("mmcp")
                .requires(src -> src.getSender().hasPermission("mmcp.admin"))
                .executes(this::status)
                .then(Commands.literal("status").executes(this::status))
                .then(Commands.literal("modules").executes(this::modules))
                .then(Commands.literal("token").executes(this::tokens))
                .then(Commands.literal("roles").executes(this::roles))
                .then(Commands.literal("newtoken")
                        .executes(c -> newToken(c, Effect.ADMIN, List.of()))
                        .then(Commands.literal("readonly").executes(c -> newToken(c, Effect.READ, List.of())))
                        .then(Commands.literal("role")
                                .then(Commands.argument("names", StringArgumentType.greedyString())
                                        .executes(c -> newToken(c, Effect.ADMIN, Permissions.names(StringArgumentType.getString(c, "names")))))))
                .then(Commands.literal("revoke")
                        .then(Commands.argument("id", StringArgumentType.word()).executes(this::revoke)))
                .then(Commands.literal("pause").executes(c -> pause(c, true)))
                .then(Commands.literal("resume").executes(c -> pause(c, false)))
                .then(Commands.literal("reload").executes(this::reload))
                .then(Commands.literal("audit")
                        .executes(c -> audit(c, null, 1))
                        .then(Commands.argument("who", StringArgumentType.word())
                                .executes(c -> audit(c, StringArgumentType.getString(c, "who"), 7))
                                .then(Commands.argument("days", IntegerArgumentType.integer(1, 3650))
                                        .executes(c -> audit(c, StringArgumentType.getString(c, "who"),
                                                IntegerArgumentType.getInteger(c, "days"))))))
                .then(Commands.literal("bench")
                        .executes(c -> bench(c, List.of("legacy", "current")))
                        .then(Commands.literal("legacy").executes(c -> bench(c, List.of("legacy"))))
                        .then(Commands.literal("current").executes(c -> bench(c, List.of("current"))))
                        .then(Commands.literal("both").executes(c -> bench(c, List.of("legacy", "current")))))
                .build();
    }

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneOffset.UTC);

    /**
     * /mmcp audit [who] [days]: totals and the latest rows for a player, token, task or session (everyone over the
     * last day without one). The database is read off the server thread.
     */
    private int audit(CommandContext<CommandSourceStack> c, String who, int days) {
        CommandSender s = sender(c);
        AuditIndex idx = plugin.services().auditIndex();
        if (!idx.available()) {
            s.sendMessage(Component.text("The audit index is off (MMCP's database could not be opened); the JSONL files in "
                    + plugin.getDataFolder().getName() + "/audit/ are still written.", NamedTextColor.YELLOW));
            return 0;
        }
        long since = System.currentTimeMillis() - days * 86_400_000L;
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            List<Component> out = new ArrayList<>();
            try {
                AuditIndex.Result r = idx.query(new AuditIndex.Filter(who, null, null, null, null, null, null, null, since,
                        null, 10, null));
                AuditIndex.Totals t = r.totals();
                out.add(Component.text("Audit" + (who == null ? "" : " for " + who) + ", last " + days + " d (UTC): ", NamedTextColor.AQUA)
                        .append(Component.text(t.rows() + " rows, " + t.tasks() + " tasks, " + t.toolCalls() + " tool calls, "
                                + t.failed() + " failed; tokens " + (t.inputTokens() + t.cacheReadTokens() + t.cacheWriteTokens())
                                + " in (" + t.cacheReadTokens() + " cached) / " + t.outputTokens() + " out", NamedTextColor.WHITE)));
                for (AuditIndex.Row row : r.rows()) {
                    StringBuilder b = new StringBuilder(WHEN.format(java.time.Instant.ofEpochMilli(row.ts()))).append(' ').append(row.event());
                    if (row.tool() != null) b.append(' ').append(row.tool());
                    if (row.player() != null) b.append(" player=").append(row.player());
                    else if (row.token() != null) b.append(" token=").append(row.token());
                    if (row.agentSession() != null) b.append(" session=").append(row.agentSession());
                    if (row.task() != null) b.append(" task=").append(row.task());
                    if (row.outcome() != null) b.append(' ').append(row.outcome());
                    if (row.ms() != null) b.append(' ').append(row.ms()).append(" ms");
                    if (row.inputTokens() + row.outputTokens() > 0) {
                        b.append(" (").append(row.inputTokens() + row.cacheReadTokens() + row.cacheWriteTokens()).append('/')
                                .append(row.outputTokens()).append(" tok)");
                    }
                    out.add(Component.text("  " + b, Boolean.FALSE.equals(row.ok()) ? NamedTextColor.YELLOW : NamedTextColor.GRAY));
                }
                if (r.rows().isEmpty()) out.add(Component.text("  nothing", NamedTextColor.GRAY));
                out.add(Component.text("More with the audit_query tool (filters, group_by).", NamedTextColor.DARK_GRAY));
            } catch (RuntimeException e) {
                out.add(Component.text("Audit query failed: " + e.getMessage(), NamedTextColor.RED));
            }
            Bukkit.getScheduler().runTask(plugin, () -> out.forEach(s::sendMessage));
        });
        return Command.SINGLE_SUCCESS;
    }

    private static CommandSender sender(CommandContext<CommandSourceStack> c) {
        return c.getSource().getSender();
    }

    private static void line(CommandSender s, String label, Object value) {
        s.sendMessage(Component.text(label + ": ", NamedTextColor.GRAY).append(Component.text(String.valueOf(value), NamedTextColor.WHITE)));
    }

    private int status(CommandContext<CommandSourceStack> c) {
        CommandSender s = sender(c);
        s.sendMessage(Component.text("MMCP " + plugin.getPluginMeta().getVersion(), NamedTextColor.AQUA));
        line(s, "endpoint", plugin.transport() == null ? "not running" : plugin.transport().endpoint());
        line(s, "paused", plugin.services().control().paused());
        line(s, "max-effect", plugin.services().config().maxEffect());
        line(s, "sessions", plugin.transport() == null ? 0 : plugin.transport().activeSessions());
        line(s, "tools", plugin.services().registry().all().size());
        line(s, "tokens", plugin.tokens().list().size());
        return Command.SINGLE_SUCCESS;
    }

    private int modules(CommandContext<CommandSourceStack> c) {
        CommandSender s = sender(c);
        for (Map<String, Object> m : plugin.modules().describe()) {
            String state = String.valueOf(m.get("state"));
            NamedTextColor col = switch (state) {
                case "ACTIVE" -> NamedTextColor.GREEN;
                case "DEGRADED", "WAITING" -> NamedTextColor.YELLOW;
                case "INCOMPATIBLE" -> NamedTextColor.RED;
                default -> NamedTextColor.GRAY;
            };
            Object tools = m.get("tools");
            int n = tools instanceof List<?> l ? l.size() : 0;
            Component line = Component.text(m.get("id") + " ", NamedTextColor.WHITE)
                    .append(Component.text(state, col))
                    .append(Component.text(n > 0 ? " (" + n + " tools)" : "", NamedTextColor.GRAY));
            if (m.get("reason") != null) line = line.append(Component.text(" — " + m.get("reason"), NamedTextColor.DARK_GRAY));
            s.sendMessage(line);
        }
        return Command.SINGLE_SUCCESS;
    }

    private int tokens(CommandContext<CommandSourceStack> c) {
        CommandSender s = sender(c);
        List<TokenStore.Token> list = plugin.tokens().list();
        if (list.isEmpty()) s.sendMessage(Component.text("No tokens. Create one with /mmcp newtoken", NamedTextColor.YELLOW));
        for (TokenStore.Token t : list) {
            s.sendMessage(Component.text(t.id(), NamedTextColor.WHITE)
                    .append(Component.text("  " + (!t.roles().isEmpty() ? "roles=" + String.join(",", t.roles())
                            : "scope=" + (t.scope() == Effect.READ ? "read-only" : "up to max-effect"))
                            + "  created=" + t.created(), NamedTextColor.GRAY)));
        }
        s.sendMessage(Component.text("Plaintext is never stored; a newly created token is written once to "
                + plugin.getDataFolder().getName() + "/token.txt", NamedTextColor.DARK_GRAY));
        return Command.SINGLE_SUCCESS;
    }

    private int roles(CommandContext<CommandSourceStack> c) {
        CommandSender s = sender(c);
        Map<String, Permissions.Role> roles = plugin.services().config().roles();
        if (roles.isEmpty()) {
            s.sendMessage(Component.text("No roles. Define them under roles: in plugins/MMCP/config.yml, then /mmcp reload.", NamedTextColor.YELLOW));
            return Command.SINGLE_SUCCESS;
        }
        for (Permissions.Role r : roles.values()) {
            s.sendMessage(Component.text(r.name(), NamedTextColor.WHITE)
                    .append(Component.text("  up to " + r.maxEffect()
                            + "  tools=" + (r.tools() == null ? "all" : String.join(" ", r.tools()))
                            + (r.commands() == null ? "" : "  commands=" + String.join(" ", r.commands()))
                            + "  permission=" + Permissions.PLAYER_PERMISSION_PREFIX + r.name(), NamedTextColor.GRAY)));
        }
        return Command.SINGLE_SUCCESS;
    }

    private int newToken(CommandContext<CommandSourceStack> c, Effect scope, List<String> roles) {
        CommandSender s = sender(c);
        List<String> unknown = roles.stream().filter(r -> !plugin.services().config().roles().containsKey(r)).toList();
        if (!unknown.isEmpty()) {
            s.sendMessage(Component.text("Unknown role(s): " + unknown + ". /mmcp roles lists them.", NamedTextColor.RED));
            return Command.SINGLE_SUCCESS;
        }
        try {
            String plain = plugin.tokens().create(scope, roles, false);
            plugin.services().audit().record("token_created", Map.of("by", s.getName(), "scope", scope.name(), "roles", roles,
                    "at", Instant.now().toString()));
            if (s instanceof Player p && p.isOp()) {
                p.sendMessage(Component.text("New MMCP token (click to copy, shown once): ", NamedTextColor.GREEN)
                        .append(Component.text("[copy]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.copyToClipboard(plain))
                                .hoverEvent(HoverEvent.showText(Component.text("Copy the bearer token")))));
            }
            s.sendMessage(Component.text("Token written to plugins/MMCP/token.txt (owner-only). Delete the file once copied.", NamedTextColor.GRAY));
        } catch (Exception e) {
            s.sendMessage(Component.text("Failed: " + e.getMessage(), NamedTextColor.RED));
        }
        return Command.SINGLE_SUCCESS;
    }

    private int revoke(CommandContext<CommandSourceStack> c) {
        CommandSender s = sender(c);
        String id = StringArgumentType.getString(c, "id");
        try {
            boolean ok = plugin.tokens().revoke(id);
            s.sendMessage(Component.text(ok ? "Revoked " + id : "No token " + id, ok ? NamedTextColor.GREEN : NamedTextColor.RED));
            if (ok) plugin.services().audit().record("token_revoked", Map.of("by", s.getName(), "id", id));
        } catch (Exception e) {
            s.sendMessage(Component.text("Failed: " + e.getMessage(), NamedTextColor.RED));
        }
        return Command.SINGLE_SUCCESS;
    }

    private int pause(CommandContext<CommandSourceStack> c, boolean value) {
        plugin.services().control().setPaused(value);
        plugin.services().events().publish(value ? "mmcp.paused" : "mmcp.resumed", Map.of("by", sender(c).getName()));
        plugin.services().audit().record(value ? "paused" : "resumed", Map.of("by", sender(c).getName()));
        sender(c).sendMessage(Component.text(value
                ? "MMCP paused: mutations refused, jobs cancelled, bodies halted (persists across restarts)."
                : "MMCP resumed.", value ? NamedTextColor.YELLOW : NamedTextColor.GREEN));
        return Command.SINGLE_SUCCESS;
    }

    /** Runs the in-game LLM benchmark suite (spends API tokens). */
    private int bench(CommandContext<CommandSourceStack> c, List<String> profiles) {
        CommandSender s = sender(c);
        if (plugin.llm() == null) {
            s.sendMessage(Component.text("The in-game LLM is not available.", NamedTextColor.RED));
            return 0;
        }
        var st = plugin.llm().bench(s, profiles);
        s.sendMessage(Component.text(st.message(), st.ok() ? NamedTextColor.GRAY : NamedTextColor.RED));
        return st.ok() ? Command.SINGLE_SUCCESS : 0;
    }

    private int reload(CommandContext<CommandSourceStack> c) {
        List<String> added;
        try {
            added = plugin.reloadMmcp();
        } catch (IllegalStateException e) {
            sender(c).sendMessage(Component.text("config.yml is not valid YAML, so nothing was reloaded and the running settings stay: "
                    + e.getMessage(), NamedTextColor.RED));
            return 0;
        }
        if (!added.isEmpty()) {
            sender(c).sendMessage(Component.text("config.yml gained new settings (your values kept, backup saved): "
                    + String.join(", ", added), NamedTextColor.YELLOW));
        }
        sender(c).sendMessage(Component.text("MMCP config reloaded; modules re-probed. HTTP settings apply after a restart.", NamedTextColor.GREEN));
        return Command.SINGLE_SUCCESS;
    }
}
