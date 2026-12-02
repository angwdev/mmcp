package net.angw.mmcp;

import net.angw.mmcp.core.Tunables;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.angw.mmcp.core.AgentInbox;
import net.angw.mmcp.core.AgentOrders;
import net.angw.mmcp.core.AgentMemory;
import net.angw.mmcp.core.AgentSessions;
import java.util.ArrayList;
import java.util.function.Supplier;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.llm.LlmAgent;
import net.angw.mmcp.llm.ReplyOptions;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/**
 * /agent [body] &lt;task&gt; | stop | status | new | history | forget | on | off — orders for the agent body, only for players
 * with {@value AgentOrders#PERMISSION}. With the in-game LLM configured the plugin runs the task itself;
 * otherwise the order is published as an {@code agent.order} event for connected MCP clients.
 * "stop", "status" and the others are matched on the whole text, so "stop following me" is an ordinary task.
 * Lines typed in the agent chat channel arrive through {@link #submit} and are handled the same way.
 */
final class AgentCommand {

    private final MmcpPlugin plugin;
    private final Map<UUID, Long> lastOrder = new ConcurrentHashMap<>();
    /** Each player's last message to the agent, for /agent retry. */
    private final Map<UUID, String> lastText = new ConcurrentHashMap<>();

    AgentCommand(MmcpPlugin plugin) {
        this.plugin = plugin;
    }

    LiteralCommandNode<CommandSourceStack> build() {
        return Commands.literal("agent")
                .requires(src -> src.getSender().hasPermission(AgentOrders.PERMISSION))
                .executes(c -> usage(c.getSource().getSender()))
                .then(Commands.argument("task", StringArgumentType.greedyString())
                        .executes(c -> handle(c.getSource().getSender(), StringArgumentType.getString(c, "task"), AgentInbox.Via.COMMAND)))
                .build();
    }

    private int usage(CommandSender s) {
        s.sendMessage(Component.text("/agent <task>  ·  /agent <body> <task>  ·  /agent stop  ·  /agent status  ·  /agent new  ·  "
                + "/agent retry  ·  /agent undo  ·  /agent history  ·  /agent forget  ·  /agent on|off", NamedTextColor.GRAY));
        var chat = plugin.services().config().chat();
        if (chat.enabled()) {
            s.sendMessage(Component.text("Or talk to it without /agent: /ch join " + chat.channel() + " write (back with /ch join standard write).", NamedTextColor.GRAY));
        }
        return Command.SINGLE_SUCCESS;
    }

    /** {@link AgentInbox}: a line from the agent chat channel. Main thread. */
    void submit(Player player, String text, AgentInbox.Via via) {
        if (!player.hasPermission(AgentOrders.PERMISSION)) {
            err(player, "You need " + AgentOrders.PERMISSION + " to talk to the agent.");
            return;
        }
        handle(player, text, via);
    }

    /**
     * The reply with its answer choices ("Options: a | b" on the last line) as buttons under it. A click sends the
     * choice as the player's next message to the agent, once: the first click answers, the other buttons then do
     * nothing. Only the player who was asked can answer.
     */
    private Component withChoices(UUID asker, AgentInbox.Via via, ReplyOptions r, java.util.function.Function<String, Component> render) {
        Component c = render.apply(r.text());
        if (r.options().isEmpty()) return c;
        java.util.concurrent.atomic.AtomicBoolean answered = new java.util.concurrent.atomic.AtomicBoolean();
        Component row = Component.text("  ");
        for (String choice : r.options()) {
            row = row.append(Component.text("[" + choice + "]", NamedTextColor.AQUA)
                    .hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(Component.text("Answer: " + choice, NamedTextColor.GRAY)))
                    .clickEvent(net.kyori.adventure.text.event.ClickEvent.callback(aud -> {
                        if (!(aud instanceof Player p) || !p.getUniqueId().equals(asker)) return;
                        if (!answered.compareAndSet(false, true)) {
                            p.sendActionBar(Component.text("Already answered.", NamedTextColor.GRAY));
                            return;
                        }
                        Bukkit.getScheduler().runTask(plugin, () -> {
                            if (!p.isOnline()) return;
                            p.sendMessage(Component.text("> " + choice, NamedTextColor.GRAY));
                            handle(p, choice, via);
                        });
                    }, o -> o.uses(net.kyori.adventure.text.event.ClickCallback.UNLIMITED_USES).lifetime(java.time.Duration.ofMinutes(10)))))
                    .append(Component.space());
        }
        return c.append(Component.newline()).append(row);
    }

    /** How the agent's answer looks: "[Agent] text" for /agent, agent.chat.reply-format in the channel. */
    private Component render(AgentInbox.Via via, String player, String body, String text) {
        if (via != AgentInbox.Via.CHAT) return LlmAgent.plainReply(body, text);
        var chat = plugin.services().config().chat();
        String f = chat.replyFormat().replace("{body}", "<mmcp_body>").replace("{player}", "<mmcp_player>")
                .replace("{channel}", "<mmcp_channel>").replace("{message}", "<mmcp_message>");
        try {
            return MiniMessage.miniMessage().deserialize(f, TagResolver.resolver(
                    Placeholder.unparsed("mmcp_body", body), Placeholder.unparsed("mmcp_player", player),
                    Placeholder.unparsed("mmcp_channel", chat.channel()), Placeholder.unparsed("mmcp_message", text)));
        } catch (RuntimeException e) {
            return LlmAgent.plainReply(body, text); // a broken format never swallows the answer
        }
    }

    private static void err(CommandSender s, String msg) {
        s.sendMessage(Component.text(msg, NamedTextColor.RED));
    }

    private int handle(CommandSender sender, String raw, AgentInbox.Via via) {
        String text = raw.strip();
        AgentOrders orders = plugin.services().agentOrders();
        LlmAgent llm = plugin.llm();
        if (orders == null) {
            err(sender, "The agent module is not active.");
            return 0;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.equals("stop") || lower.equals("cancel")) return stop(sender, orders, llm);
        if (lower.equals("status")) return status(sender, orders, llm);
        if (lower.equals("on") || lower.equals("off")) return toggle(sender, orders, llm, lower.equals("on"));
        if (lower.equals("forget")) return forget(sender);
        if (lower.equals("undo")) return undo(sender);
        if (lower.equals("retry")) {
            String again = sender instanceof Player rp ? lastText.get(rp.getUniqueId()) : null;
            if (again == null) {
                err(sender, "There is no earlier message to retry.");
                return 0;
            }
            sender.sendMessage(Component.text("> " + again, NamedTextColor.GRAY));
            return handle(sender, again, via);
        }
        if (lower.equals("new")) return newConversation(sender);
        if (lower.equals("history")) return history(sender);
        if (text.isEmpty()) return usage(sender);
        if (!plugin.services().control().agentOn()) {
            err(sender, "The agent is switched off. " + (sender.hasPermission(AgentOrders.MANAGE_PERMISSION)
                    ? "Turn it on with /agent on." : "Ask an admin to turn it on."));
            return 0;
        }
        if (!(sender instanceof Player player)) {
            err(sender, "Only players can give the agent tasks.");
            return 0;
        }
        int maxChars = Tunables.get().orderMaxChars();
        if (text.length() > maxChars) {
            err(sender, "That task is too long (max " + maxChars + " characters).");
            return 0;
        }
        long now = System.currentTimeMillis();
        Long last = lastOrder.get(player.getUniqueId());
        if (last != null && now - last < Tunables.get().orderCooldownMs()) {
            err(sender, "Slow down a little before the next task.");
            return 0;
        }
        AgentOrders.Target target;
        try {
            target = orders.resolve(text);
        } catch (ToolError e) {
            err(sender, e.getMessage());
            return 0;
        }
        lastOrder.put(player.getUniqueId(), now);
        lastText.put(player.getUniqueId(), text);

        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("body", target.body());
        ev.put("from", player.getName());
        ev.put("from_uuid", player.getUniqueId().toString());
        ev.put("permission", AgentOrders.PERMISSION);
        ev.put("order", target.order());
        ev.put("via", via.name().toLowerCase(Locale.ROOT));
        AgentSessions conversations = plugin.services().sessions();
        AgentSessions.Begin session = conversations.begin(player.getUniqueId(), now);
        if (session != null) {
            ev.put("session", session.id());
            ev.put("new_session", session.fresh());
        }
        if (llm != null && llm.problem() == null) {
            String name = player.getName();
            LlmAgent.Started st = llm.start(player, target.body(), orders.bodies(), target.order(), via, session,
                    (body, reply) -> withChoices(player.getUniqueId(), via, ReplyOptions.parse(reply),
                            t -> render(via, name, body, t)));
            if (!st.ok()) {
                err(sender, st.message());
                return 0;
            }
            notice(player, target.body(), session);
            ev.put("handled_by", "llm");
            plugin.services().events().publish("agent.order", ev);
            if (via == AgentInbox.Via.CHAT) {
                player.sendActionBar(Component.text(target.body() + " is thinking…", NamedTextColor.GRAY));
            } else {
                sender.sendMessage(Component.text(st.message(), NamedTextColor.GRAY));
            }
        } else {
            ev.put("handled_by", "mcp_client");
            if (session != null) conversations.finish(player.getUniqueId(), session.id(), now);
            notice(player, target.body(), session);
            long seq = plugin.services().events().publish("agent.order", ev);
            int sessions = plugin.transport() == null ? 0 : plugin.transport().activeSessions();
            sender.sendMessage(Component.text("Task #" + seq + " sent to " + target.body() + ".", NamedTextColor.GRAY)
                    .append(sessions == 0 ? Component.text(" No AI is connected right now; it will see the task later.", NamedTextColor.YELLOW)
                            : Component.empty()));
        }
        return Command.SINGLE_SUCCESS;
    }

    /** One grey chat line when a task starts a new conversation (agent.sessions.notice). */
    private void notice(Player player, String body, AgentSessions.Begin session) {
        if (session == null || !session.fresh() || !plugin.services().sessions().settings().notice()) return;
        String before = session.previousEnded() == null ? ""
                : " (the last one ended " + AgentMemory.ago(System.currentTimeMillis() - session.previousEnded()) + "; /agent history)";
        player.sendMessage(Component.text("New conversation with " + body + before + ".", NamedTextColor.GRAY)
                .decorate(TextDecoration.ITALIC));
    }

    /** Runs {@code work} off the server thread (it reads the database) and shows its lines on it. */
    private void later(CommandSender sender, Supplier<List<Component>> work) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            List<Component> lines;
            try {
                lines = work.get();
            } catch (RuntimeException e) {
                lines = List.of(Component.text("The agent's memory could not be read: " + e.getMessage(), NamedTextColor.RED));
            }
            List<Component> out = lines;
            Bukkit.getScheduler().runTask(plugin, () -> out.forEach(sender::sendMessage));
        });
    }

    private static Player player(CommandSender sender) {
        if (sender instanceof Player p) return p;
        err(sender, "Only players have a conversation with the agent.");
        return null;
    }

    /** /agent undo: the agent forgets your last exchange (what you said and its answer); what it did stays done. */
    private int undo(CommandSender sender) {
        Player p = player(sender);
        if (p == null) return 0;
        var mem = plugin.services().memory();
        if (!mem.available()) {
            err(sender, "The agent's memory is off.");
            return 0;
        }
        UUID id = p.getUniqueId();
        later(sender, () -> {
            AgentMemory.Turn t = mem.undoLastTurn(id);
            if (t == null) return List.of(Component.text("The agent has no exchange with you to undo.", NamedTextColor.GRAY));
            String said = t.said().length() > 80 ? t.said().substring(0, 80) + "…" : t.said();
            return List.of(Component.text("The agent forgot your last exchange (\"" + said + "\"). What it did in the world stays "
                    + "done; ask it to put things back if needed.", NamedTextColor.GRAY));
        });
        return Command.SINGLE_SUCCESS;
    }

    private int forget(CommandSender sender) {
        Player p = player(sender);
        if (p == null) return 0;
        var mem = plugin.services().memory();
        var sessions = plugin.services().sessions();
        if (!mem.available()) {
            err(sender, "The agent's memory is off.");
            return 0;
        }
        UUID id = p.getUniqueId();
        long now = System.currentTimeMillis();
        later(sender, () -> {
            int summaries = sessions.clear(id, now);
            int n = mem.clearTurns(id);
            String text = n == 0 && summaries == 0 ? "The agent has no conversation with you to forget."
                    : "The agent forgot your " + n + " exchange" + (n == 1 ? "" : "s") + " and " + summaries + " conversation summar"
                            + (summaries == 1 ? "y" : "ies") + ". Its notes about the world stay.";
            return List.of(Component.text(text, NamedTextColor.GRAY));
        });
        return Command.SINGLE_SUCCESS;
    }

    private int newConversation(CommandSender sender) {
        Player p = player(sender);
        if (p == null) return 0;
        var sessions = plugin.services().sessions();
        if (!sessions.enabled()) {
            err(sender, "Conversations are not tracked here (agent.sessions is off or the database is unavailable).");
            return 0;
        }
        boolean had = sessions.end(p.getUniqueId(), System.currentTimeMillis());
        sender.sendMessage(Component.text(had
                ? "Done: your next message starts a new conversation. The agent keeps a short summary of this one (/agent history)."
                : "You have no open conversation; your next message starts a new one.", NamedTextColor.GRAY));
        return Command.SINGLE_SUCCESS;
    }

    private int history(CommandSender sender) {
        Player p = player(sender);
        if (p == null) return 0;
        var mem = plugin.services().memory();
        var sessions = plugin.services().sessions();
        if (!mem.available()) {
            err(sender, "The agent's memory is off.");
            return 0;
        }
        UUID id = p.getUniqueId();
        AgentSessions.Current cur = sessions.current(id);
        long now = System.currentTimeMillis();
        later(sender, () -> {
            List<Component> out = new ArrayList<>();
            out.add(Component.text("Your conversations with the agent, newest first (/agent forget clears them):", NamedTextColor.GRAY));
            if (cur != null) {
                int n = mem.sessionTurnCount(cur.id());
                out.add(Component.text("• now: ", NamedTextColor.AQUA).append(Component.text("current conversation, started "
                        + AgentMemory.ago(now - cur.started()) + ", " + n + " exchange" + (n == 1 ? "" : "s"), NamedTextColor.WHITE)));
            }
            List<AgentSessions.Summary> past = sessions.history(id, 5);
            for (AgentSessions.Summary s : past) {
                long at = s.ended() == null ? s.last() : s.ended();
                String text = s.text() != null ? s.text()
                        : s.state() == null ? "(summary being written)" : "(no summary)";
                out.add(Component.text("• " + AgentMemory.ago(now - at) + " (" + s.turns() + " exchange" + (s.turns() == 1 ? "" : "s")
                        + "): ", NamedTextColor.AQUA).append(Component.text(text, NamedTextColor.WHITE)));
            }
            if (cur == null && past.isEmpty()) out.add(Component.text("Nothing yet.", NamedTextColor.WHITE));
            return out;
        });
        return Command.SINGLE_SUCCESS;
    }

    private int toggle(CommandSender sender, AgentOrders orders, LlmAgent llm, boolean on) {
        if (!sender.hasPermission(AgentOrders.MANAGE_PERMISSION)) {
            err(sender, "You need " + AgentOrders.MANAGE_PERMISSION + " to switch the agent on or off.");
            return 0;
        }
        var control = plugin.services().control();
        if (control.agentOn() == on) {
            sender.sendMessage(Component.text("The agent is already " + (on ? "on" : "off") + ".", NamedTextColor.GRAY));
            return Command.SINGLE_SUCCESS;
        }
        if (!on) {
            for (String b : orders.bodies()) {
                if (llm != null) llm.cancel(b);
                orders.halt(b);
            }
        }
        control.setAgentOn(on);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("on", on);
        ev.put("by", sender.getName());
        plugin.services().events().publish("agent.switched", ev);
        sender.sendMessage(Component.text(on ? "The agent is on: it takes tasks again."
                : "The agent is off: bodies stopped, new tasks are refused until /agent on.", on ? NamedTextColor.GREEN : NamedTextColor.YELLOW));
        return Command.SINGLE_SUCCESS;
    }

    private int stop(CommandSender sender, AgentOrders orders, LlmAgent llm) {
        List<String> bodies = orders.bodies();
        if (bodies.isEmpty()) {
            err(sender, "No agent body is in the world.");
            return 0;
        }
        for (String b : bodies) {
            if (llm != null) llm.cancel(b);
            orders.halt(b);
        }
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("bodies", bodies);
        ev.put("from", sender.getName());
        plugin.services().events().publish("agent.stop", ev);
        sender.sendMessage(Component.text("Stopped " + String.join(", ", bodies) + ".", NamedTextColor.GRAY));
        return Command.SINGLE_SUCCESS;
    }

    private int status(CommandSender sender, AgentOrders orders, LlmAgent llm) {
        List<String> bodies = orders.bodies();
        boolean on = plugin.services().control().agentOn();
        sender.sendMessage(Component.text("Agent: ", NamedTextColor.GRAY)
                .append(Component.text(on ? "on" : "off (/agent on)", on ? NamedTextColor.GREEN : NamedTextColor.YELLOW)));
        sender.sendMessage(Component.text("Bodies: ", NamedTextColor.GRAY)
                .append(Component.text(bodies.isEmpty() ? "none" : String.join(", ", bodies), NamedTextColor.WHITE)));
        var mem = plugin.services().memory();
        if (!mem.enabled()) {
            sender.sendMessage(Component.text("Memory: ", NamedTextColor.GRAY).append(Component.text("off", NamedTextColor.WHITE)));
        } else {
            UUID who = sender instanceof Player p ? p.getUniqueId() : null;
            AgentSessions.Current cur = who == null ? null : plugin.services().sessions().current(who);
            later(sender, () -> List.of(Component.text("Memory: ", NamedTextColor.GRAY).append(Component.text(mem.noteCount() + " notes"
                    + (who == null ? "" : ", " + mem.turnCount(who) + " exchanges with you"
                    + (cur == null ? "" : " (" + mem.sessionTurnCount(cur.id()) + " in this conversation)")), NamedTextColor.WHITE))));
        }
        sender.sendMessage(Component.text("In-game LLM: ", NamedTextColor.GRAY)
                .append(Component.text(llm == null ? "off" : llm.describeConfig(), NamedTextColor.WHITE)));
        if (llm != null && llm.problem() == null) {
            sender.sendMessage(Component.text("Usage: ", NamedTextColor.GRAY).append(Component.text(llm.describeUsage(), NamedTextColor.WHITE)));
        }
        if (llm != null) {
            for (String r : llm.describeRunning()) sender.sendMessage(Component.text("  running " + r, NamedTextColor.WHITE));
        }
        int sessions = plugin.transport() == null ? 0 : plugin.transport().activeSessions();
        sender.sendMessage(Component.text("MCP clients connected: ", NamedTextColor.GRAY)
                .append(Component.text(String.valueOf(sessions), NamedTextColor.WHITE)));
        return Command.SINGLE_SUCCESS;
    }
}
