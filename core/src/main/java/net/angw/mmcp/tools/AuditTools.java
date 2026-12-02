package net.angw.mmcp.tools;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.Untrusted;
import net.angw.mmcp.core.AuditIndex;

/** audit_query: the audit index (tool calls, in-game tasks with their token use, summaries, admin actions). */
public final class AuditTools {
    private AuditTools() {}

    public static List<ToolDef> create(Services s) {
        return List.of(ToolDef.builder("audit_query")
                .title("Query the audit log")
                .description("""
                        Searches MMCP's audit log (kept storage.audit-days, default 90): every tool call (MCP clients and \
                        in-game tasks), every in-game LLM task with its tokens, session summaries and admin actions. Newest \
                        first, plus totals over all matches (tasks, tool calls, failures, input/output/cache tokens).
                        Filters (all optional, combined with AND): who (a player, token id, task id, or agent/MCP session id), \
                        player, token, session (agent session "s-…" or MCP session id; an agent session includes its tasks' \
                        tool calls), task, event (tool_call, llm_task, llm_summary, token_created, …), tool, ok, since and \
                        until ("30m", "24h", "7d", "2026-12-01" or an ISO instant; default since 7d). group_by (player, \
                        token, tool, event, session, day) adds per-group totals. Each row's detail is the raw audit line \
                        (long arguments are hashed), as untrusted text.""")
                .schema(Schema.object()
                        .prop("who", Schema.string("Player name, token id, task id or session id").maxLength(100))
                        .prop("player", Schema.string(null).maxLength(64))
                        .prop("token", Schema.string(null).maxLength(100))
                        .prop("session", Schema.string("Agent session (s-…) or MCP session id").maxLength(100))
                        .prop("task", Schema.string("In-game task id").maxLength(64))
                        .prop("event", Schema.string(null).maxLength(64))
                        .prop("tool", Schema.string(null).maxLength(100))
                        .prop("ok", Schema.bool("Only successful (true) or failed (false) rows"))
                        .prop("since", Schema.string("Default 7d").maxLength(40))
                        .prop("until", Schema.string(null).maxLength(40))
                        .prop("group_by", Schema.enumOf("Per-group totals", AuditIndex.GROUPS))
                        .prop("limit", Schema.integer("Rows (default 50)").range(0, 500)))
                .effect(Effect.ADMIN)
                .handler((a, ctx) -> query(s, a, ctx)));
    }

    private static ToolResult query(Services s, Args a, @SuppressWarnings("unused") CallContext ctx) {
        AuditIndex idx = s.auditIndex();
        if (!idx.available()) {
            throw new ToolError(ErrorCode.UNSUPPORTED, "The audit index is off: MMCP's database could not be opened (see the server log).",
                    "The JSONL files in plugins/MMCP/audit/ are still written.");
        }
        long now = System.currentTimeMillis();
        Long since, until;
        try {
            since = AuditIndex.parseTime(a.optString("since", "7d"), now);
            until = a.has("until") ? AuditIndex.parseTime(a.string("until"), now) : null;
        } catch (IllegalArgumentException e) {
            throw ToolError.invalid(e.getMessage());
        }
        AuditIndex.Filter f = new AuditIndex.Filter(opt(a, "who"), opt(a, "player"), opt(a, "token"), opt(a, "session"),
                opt(a, "task"), opt(a, "event"), opt(a, "tool"), a.has("ok") ? a.bool("ok", true) : null, since, until,
                a.intIn("limit", 50, 0, 500), opt(a, "group_by"));
        AuditIndex.Result r = idx.query(f);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("since", Instant.ofEpochMilli(since).toString());
        if (until != null) out.put("until", Instant.ofEpochMilli(until).toString());
        out.put("totals", totals(r.totals()));
        if (!r.groups().isEmpty()) {
            List<Map<String, Object>> groups = new ArrayList<>();
            for (AuditIndex.Group g : r.groups()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("key", g.key());
                m.putAll(totals(g.totals()));
                groups.add(m);
            }
            out.put("groups", groups);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (AuditIndex.Row row : r.rows()) rows.add(row(row));
        out.put("rows", rows);
        out.put("retention_days", idx.days());
        return ToolResult.of(out, r.totals().rows() + " matching row(s); " + rows.size() + " shown.");
    }

    private static String opt(Args a, String name) {
        if (!a.has(name)) return null;
        String v = a.string(name).trim();
        return v.isEmpty() ? null : v;
    }

    static Map<String, Object> totals(AuditIndex.Totals t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rows", t.rows());
        m.put("tasks", t.tasks());
        m.put("tool_calls", t.toolCalls());
        m.put("failed", t.failed());
        m.put("input_tokens", t.inputTokens());
        m.put("output_tokens", t.outputTokens());
        m.put("cache_read_tokens", t.cacheReadTokens());
        m.put("cache_write_tokens", t.cacheWriteTokens());
        return m;
    }

    private static Map<String, Object> row(AuditIndex.Row r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ts", Instant.ofEpochMilli(r.ts()).toString());
        m.put("event", r.event());
        put(m, "tool", r.tool());
        put(m, "token", r.token());
        put(m, "client", r.client());
        put(m, "player", r.player());
        put(m, "task", r.task());
        put(m, "session", r.agentSession());
        put(m, "mcp_session", r.mcpSession());
        put(m, "outcome", r.outcome());
        if (r.ms() != null) m.put("ms", r.ms());
        if (r.inputTokens() + r.outputTokens() + r.cacheReadTokens() + r.cacheWriteTokens() > 0) {
            m.put("tokens", Map.of("input", r.inputTokens(), "output", r.outputTokens(), "cache_read", r.cacheReadTokens(),
                    "cache_write", r.cacheWriteTokens()));
        }
        m.put("detail", Untrusted.wrap("audit", r.line()));
        return m;
    }

    private static void put(Map<String, Object> m, String k, Object v) {
        if (v != null) m.put(k, v);
    }
}
