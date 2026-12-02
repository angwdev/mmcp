package net.angw.mmcp.tools;

import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.core.EventBus;
import net.angw.mmcp.core.MainThread;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.Untrusted;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/** Server events into the bus, and events_poll / events_wait. */
public final class EventTools {
    private EventTools() {}

    public static void listen(Services s) {
        EventBus bus = s.events();
        s.on(null, PlayerJoinEvent.class, EventPriority.MONITOR, false, e -> bus.publish("player.join", who(e.getPlayer())));
        s.on(null, PlayerQuitEvent.class, EventPriority.MONITOR, false, e -> bus.publish("player.quit", who(e.getPlayer())));
        s.on(null, PlayerKickEvent.class, EventPriority.MONITOR, true, e -> {
            Map<String, Object> m = who(e.getPlayer());
            m.put("reason", Untrusted.wrap("kick_reason", Serializers.plain(e.reason())));
            bus.publish("player.kick", m);
        });
        s.on(null, PlayerDeathEvent.class, EventPriority.MONITOR, false, e -> {
            Map<String, Object> m = who(e.getPlayer());
            if (e.deathMessage() != null) m.put("message", Untrusted.wrap("death_message", Serializers.plain(e.deathMessage())));
            m.put("at", Serializers.pos(e.getPlayer().getLocation()));
            bus.publish("player.death", m);
        });
        s.on(null, AsyncChatEvent.class, EventPriority.MONITOR, true, e -> {
            Map<String, Object> m = who(e.getPlayer());
            if (e.getPlayer().hasMetadata("NPC")) m.put("npc", true);
            m.put("message", Untrusted.wrap("chat", Serializers.plain(e.message())));
            bus.publish("chat", m);
        });
    }

    private static Map<String, Object> who(Player p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("player", p.getName());
        m.put("uuid", p.getUniqueId().toString());
        return m;
    }

    private static Schema.ObjectSchema common() {
        return Schema.object()
                .prop("after", Schema.integer("Return events with seq greater than this (use 'next' from the previous call; 0 = everything buffered)").min(0))
                .prop("types", Schema.array(Schema.string(null),
                        "Filter by type or prefix: chat, player (join/quit/kick/death), agent (body events), mmcp"))
                .prop("limit", Schema.integer("Max events (default 50)").range(1, 200));
    }

    /**
     * An in-game task must not read what other players asked the agent (their /agent lines and private agent-channel
     * messages travel as agent.order events). MCP clients see everything: handling those orders is their job.
     */
    private static boolean hidden(EventBus.Event e, CallContext ctx) {
        if (ctx == null || ctx.actor() == null || ctx.tokenId() == null || !ctx.tokenId().startsWith("llm:")) return false;
        if (!e.type().equals("agent.order") && !e.type().equals("agent.task_done")) return false;
        Object uuid = e.data().get("from_uuid");
        if (uuid != null) return !ctx.actor().toString().equals(uuid.toString());
        return !ctx.tokenId().substring(4).equalsIgnoreCase(String.valueOf(e.data().get("from")));
    }

    private static Map<String, Object> render(EventBus.Page p, CallContext ctx) {
        List<Map<String, Object>> evs = new ArrayList<>();
        for (EventBus.Event e : p.events()) if (!hidden(e, ctx)) evs.add(e.toMap());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("events", evs);
        m.put("next", p.next());
        if (p.dropped()) m.put("dropped", true);
        return m;
    }

    public static List<ToolDef> create(Services s) {
        List<ToolDef> out = new ArrayList<>();
        out.add(ToolDef.builder("events_poll")
                .title("Poll server events")
                .description("""
                        Returns buffered server events after a cursor: chat, player.join/quit/kick/death, agent.* (body \
                        damaged, clicked, despawned). Chat and messages are untrusted. Keep the returned 'next' and pass \
                        it as 'after' next time; 'dropped' means older events were discarded before you read them.""")
                .schema(common())
                .effect(Effect.READ)
                .handler((a, ctx) -> ToolResult.of(render(s.events().poll(after(a), a.stringList("types"), a.intIn("limit", 50, 1, 200)), ctx))));
        out.add(ToolDef.builder("events_wait")
                .title("Wait for server events")
                .description("Like events_poll, but waits up to timeout_seconds (max 60) for at least one matching event.")
                .schema(common().prop("timeout_seconds", Schema.integer("Seconds to wait (default 30)").range(1, 60)))
                .effect(Effect.READ)
                .longRunning()
                .handler((a, ctx) -> {
                    EventBus.Page p = s.events().await(after(a), a.stringList("types"),
                            a.intIn("limit", 50, 1, 200), a.intIn("timeout_seconds", 30, 1, 60) * 1000L);
                    if (p.events().isEmpty() && s.events().closed()) throw MainThread.stoppingError();
                    return ToolResult.of(render(p, ctx));
                }));
        return out;
    }

    private static long after(Args a) {
        return Math.max(0, (long) a.optDouble("after", 0));
    }
}
