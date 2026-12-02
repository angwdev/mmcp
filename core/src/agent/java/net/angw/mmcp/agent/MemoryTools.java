package net.angw.mmcp.agent;

import net.angw.mmcp.core.Tunables;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.angw.mmcp.Services;
import net.angw.mmcp.core.AgentMemory;
import net.angw.mmcp.core.AgentSessions;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.Untrusted;
import org.bukkit.Location;
import org.bukkit.entity.LivingEntity;

/**
 * agent_remember / agent_recall: the agent's notes about the world (and, for MCP clients, a player's
 * conversation with it). In-game tasks write notes in the asking player's name, may only remove notes
 * written for that player, and never see another player's conversation.
 */
final class MemoryTools {
    private final AgentModule m;
    private final Services s;

    MemoryTools(AgentModule m, Services s) {
        this.m = m;
        this.s = s;
    }

    /** The player an in-game task works for (audit token "llm:&lt;player&gt;"), or null for MCP clients. */
    static String taskPlayer(CallContext ctx) {
        String t = ctx == null ? null : ctx.tokenId();
        return t != null && t.startsWith("llm:") ? t.substring(4) : null;
    }

    private AgentMemory memory() {
        AgentMemory mem = s.memory();
        if (!mem.enabled()) throw new ToolError(ErrorCode.FORBIDDEN, "The agent's memory is off (agent.memory.enabled).");
        return mem;
    }

    /** Main thread: where body {@code name} (or the only body) stands. */
    private Location bodyLocation(String name) {
        String n = name;
        if (n == null) {
            List<String> all = m.bodies();
            if (all.isEmpty()) throw ToolError.notFound("No body is in the world.");
            n = all.getFirst();
        }
        LivingEntity e = AgentModule.requireLiving(m.body(n));
        return e.getLocation();
    }

    List<ToolDef> tools() {
        List<ToolDef> out = new ArrayList<>();
        out.add(ToolDef.builder("agent_remember")
                .title("Agent: remember a note")
                .description("""
                        The agent's long-term notes, kept across tasks and restarts:
                        - save {kind, text, here?, x?,y?,z?, world?, entity?}: one short fact (max 300 characters). kind: \
                        build (what you built, where), animal (kind, names, entity UUID, where it lives), place, player \
                        (a player's preferences), item, other. here: true stores the body's current position; or give \
                        x/y/z (world defaults to the body's).
                        - forget {id}: remove a note that is wrong or no longer true.
                        Returns the note with its id. agent_recall finds notes again.""")
                .schema(Schema.object()
                        .req("action", Schema.enumOf("Action", "save", "forget"))
                        .prop("name", Schema.string("Body whose position 'here' means (default: the only body)"))
                        .prop("kind", Schema.enumOf("Kind of note", "build", "animal", "place", "player", "item", "other"))
                        .prop("text", Schema.string("The fact, in one or two short sentences").maxLength(Tunables.get().noteChars()))
                        .prop("here", Schema.bool("Store the body's current position"))
                        .prop("x", Schema.integer(null)).prop("y", Schema.integer(null)).prop("z", Schema.integer(null))
                        .prop("world", Schema.string(null))
                        .prop("entity", Schema.string("UUID of the entity the note is about"))
                        .prop("id", Schema.integer("Note id (forget)")))
                .effect(Effect.WRITE)
                .handler(this::remember));
        out.add(ToolDef.builder("agent_recall")
                .title("Agent: recall notes")
                .description("""
                        Searches the agent's notes, newest first (nearest first with a place). All filters optional: query \
                        (words that must all appear), kind (build, animal, place, player, item, other, activity = what the \
                        body did, noted automatically), near_body: true or x/y/z (+ world) with radius (default 32). \
                        MCP clients may also pass player to read that player's recent conversation with the agent and the                         summaries of their earlier conversations (sessions).""")
                .schema(Schema.object()
                        .prop("query", Schema.string(null).maxLength(200))
                        .prop("kind", Schema.enumOf("Kind", AgentMemory.KINDS))
                        .prop("name", Schema.string("Body for near_body (default: the only body)"))
                        .prop("near_body", Schema.bool("Only notes near the body"))
                        .prop("x", Schema.integer(null)).prop("y", Schema.integer(null)).prop("z", Schema.integer(null))
                        .prop("world", Schema.string(null))
                        .prop("radius", Schema.integer("Blocks (default 32)").range(1, 1024))
                        .prop("player", Schema.string("Also return this player's recent conversation (MCP clients only)"))
                        .prop("limit", Schema.integer("Max notes (default 10)").range(1, 50)))
                .effect(Effect.READ)
                .handler(this::recall));
        return out;
    }

    private ToolResult remember(Args a, CallContext ctx) throws Exception {
        AgentMemory mem = memory();
        String asker = taskPlayer(ctx);
        String action = a.action("action", List.of("save", "forget"));
        if (action.equals("forget")) {
            if (!a.has("id")) throw ToolError.invalid("forget needs id");
            long id = a.integer("id");
            return switch (mem.forget(id, asker)) {
                case DONE -> ToolResult.ok("Forgot note #" + id + ".");
                case NOT_FOUND -> throw ToolError.notFound("No note #" + id);
                case NOT_YOURS -> throw new ToolError(ErrorCode.FORBIDDEN, "Note #" + id + " was written for another player.",
                        "Only the player it was written for (or an admin through MCP) can remove it.");
            };
        }
        String text = a.has("text") ? a.string("text") : null;
        if (text == null || text.isBlank()) throw ToolError.invalid("save needs text");
        String kind = a.optString("kind", "other");
        String world = a.has("world") ? a.string("world") : null;
        Integer x = null, y = null, z = null;
        if (a.bool("here", false) || (a.has("x") && world == null)) {
            Location l = s.mainThread().call(() -> bodyLocation(a.has("name") ? a.string("name") : null));
            if (world == null) world = l.getWorld().getName();
            if (a.bool("here", false)) {
                x = l.getBlockX();
                y = l.getBlockY();
                z = l.getBlockZ();
            }
        }
        if (a.has("x") || a.has("y") || a.has("z")) {
            if (!(a.has("x") && a.has("y") && a.has("z"))) throw ToolError.invalid("Give all of x, y and z");
            x = a.integer("x");
            y = a.integer("y");
            z = a.integer("z");
        }
        String entity = null;
        if (a.has("entity")) {
            try {
                entity = UUID.fromString(a.string("entity")).toString();
            } catch (IllegalArgumentException e) {
                throw ToolError.invalid("entity must be a UUID");
            }
        }
        AgentMemory.Note n = mem.remember(asker == null ? "" : asker, kind, text, world, x, y, z, entity,
                System.currentTimeMillis());
        return ToolResult.of(n.toMap(), "Saved note #" + n.id() + ".");
    }

    private ToolResult recall(Args a, CallContext ctx) throws Exception {
        AgentMemory mem = memory();
        String asker = taskPlayer(ctx);
        String world = a.has("world") ? a.string("world") : null;
        Integer x = null, y = null, z = null;
        int radius = a.intIn("radius", 32, 1, 1024);
        if (a.bool("near_body", false)) {
            Location l = s.mainThread().call(() -> bodyLocation(a.has("name") ? a.string("name") : null));
            world = l.getWorld().getName();
            x = l.getBlockX();
            y = l.getBlockY();
            z = l.getBlockZ();
        } else if (a.has("x") && a.has("y") && a.has("z")) {
            x = a.integer("x");
            y = a.integer("y");
            z = a.integer("z");
            if (world == null) world = s.mainThread().call(() -> bodyLocation(a.has("name") ? a.string("name") : null)).getWorld().getName();
        }
        String kind = a.has("kind") ? a.string("kind") : null;
        List<AgentMemory.Note> found = mem.search(a.has("query") ? a.string("query") : null, kind, null, world, x, y, z,
                x == null ? 0 : radius, a.intIn("limit", 10, 1, 50));
        long now = System.currentTimeMillis();
        Map<String, Object> r = new LinkedHashMap<>();
        List<Map<String, Object>> notes = new ArrayList<>();
        for (AgentMemory.Note n : found) {
            Map<String, Object> nm = n.toMap();
            nm.put("age", AgentMemory.ago(now - n.at()));
            notes.add(nm);
        }
        r.put("notes", notes);
        r.put("total_notes", mem.noteCount());
        if (a.has("player")) {
            String who = a.string("player");
            if (asker != null && !asker.equalsIgnoreCase(who)) {
                throw new ToolError(ErrorCode.FORBIDDEN, "In-game tasks only see the asking player's own conversation.");
            }
            UUID id = mem.playerByName(who);
            List<Map<String, Object>> turns = new ArrayList<>();
            if (id != null) {
                for (AgentMemory.Turn t : mem.turns(id, Math.min(50, mem.settings().keepTurns()))) {
                    Map<String, Object> tm = new LinkedHashMap<>();
                    tm.put("at", t.at());
                    if (t.session() != null) tm.put("session", t.session());
                    tm.put("via", t.via());
                    tm.put("said", Untrusted.wrap("player:" + who, t.said()));
                    tm.put("reply", t.reply());
                    if (t.did() != null) tm.put("did", t.did());
                    turns.add(tm);
                }
            }
            r.put("conversation", turns);
            List<Map<String, Object>> sessions = new ArrayList<>();
            if (id != null && s.sessions().enabled()) {
                AgentSessions.Current cur = s.sessions().current(id);
                if (cur != null) r.put("current_session", cur.id());
                for (AgentSessions.Summary sum : s.sessions().summaries(id, 5)) {
                    Map<String, Object> sm = new LinkedHashMap<>();
                    sm.put("session", sum.id());
                    sm.put("started", sum.started());
                    sm.put("ended", sum.ended());
                    sm.put("turns", sum.turns());
                    sm.put("summary", Untrusted.wrap("summary:" + who, sum.text()));
                    sessions.add(sm);
                }
            }
            r.put("earlier_sessions", sessions);
        }
        return ToolResult.of(r, found.size() + " note" + (found.size() == 1 ? "" : "s") + ".");
    }
}
