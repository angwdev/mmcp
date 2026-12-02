package net.angw.mmcp.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.angw.mmcp.store.Database;

/**
 * A queryable index of the audit log. The JSONL files stay the append-only record; this class reads them from where
 * it stopped last time (an offset per file, saved in the same transaction as the rows, so a crash neither loses nor
 * repeats a line) and keeps {@code storage.audit-days} of rows. Never on the server thread.
 */
public final class AuditIndex {
    private static final Pattern FILE = Pattern.compile("audit-(\\d{4}-\\d{2}-\\d{2})\\.jsonl");
    /** Bytes read from a file per transaction while catching up. */
    private static final int CHUNK = 4 << 20;

    public record Filter(String who, String player, String token, String session, String task, String event, String tool,
                         Boolean ok, Long since, Long until, int limit, String groupBy) {}

    public record Row(long ts, String event, String tool, String token, String client, String player, String task,
                      String agentSession, String mcpSession, String outcome, Boolean ok, Long ms, long inputTokens,
                      long outputTokens, long cacheReadTokens, long cacheWriteTokens, String line) {}

    public record Totals(long rows, long tasks, long toolCalls, long failed, long inputTokens, long outputTokens,
                         long cacheReadTokens, long cacheWriteTokens) {}

    public record Group(String key, Totals totals) {}

    public record Result(List<Row> rows, Totals totals, List<Group> groups) {}

    public static final List<String> GROUPS = List.of("player", "token", "tool", "event", "session", "day");

    private final AuditLog log;
    private final Logger logger;
    private volatile Database db;
    private volatile int days = 90;

    public AuditIndex(AuditLog log, Logger logger) {
        this.log = log;
        this.logger = logger;
    }

    public void open(Database db, int days) {
        this.db = db;
        this.days = days;
    }

    public void retention(int days) {
        this.days = days;
    }

    public int days() {
        return days;
    }

    public boolean available() {
        Database d = db;
        return d != null && !d.closed();
    }

    private Database db() {
        Database d = db;
        if (d == null || d.closed()) throw new IllegalStateException("the audit index has no database (see the server log)");
        return d;
    }

    // ------------------------------------------------------------------ indexing

    /** Indexes every line written since the last call (flushing the log first). Returns how many. */
    public synchronized int catchUp() {
        if (!available()) return 0;
        log.flush(2000);
        Path dir = log.dir();
        if (!Files.isDirectory(dir)) return 0;
        LocalDate oldest = LocalDate.now(ZoneOffset.UTC).minusDays(Math.max(0, days));
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "audit-*.jsonl")) {
            for (Path p : ds) {
                Matcher m = FILE.matcher(p.getFileName().toString());
                if (!m.matches()) continue;
                try {
                    if (!LocalDate.parse(m.group(1)).isBefore(oldest)) files.add(p);
                } catch (DateTimeParseException ignored) {
                    // not ours
                }
            }
        } catch (IOException e) {
            logger.warning("MMCP: audit index: cannot list " + dir + ": " + e.getMessage());
            return 0;
        }
        files.sort(null);
        int total = 0;
        for (Path f : files) {
            try {
                total += indexFile(f);
            } catch (IOException | SQLException | RuntimeException e) {
                logger.log(Level.WARNING, "MMCP: audit index: " + f.getFileName() + ": " + e.getMessage());
            }
        }
        return total;
    }

    private int indexFile(Path f) throws IOException, SQLException {
        Database d = db();
        String key = "audit_offset:" + f.getFileName();
        int total = 0;
        while (true) {
            long offset = Long.parseLong(d.call(c -> Database.meta(c, key, "0")));
            long size = Files.size(f);
            if (size <= offset) return total;
            byte[] bytes;
            try (FileChannel ch = FileChannel.open(f, StandardOpenOption.READ)) {
                ByteBuffer buf = ByteBuffer.allocate((int) Math.min(CHUNK, size - offset));
                ch.position(offset);
                while (buf.hasRemaining() && ch.read(buf) > 0) {
                    // fill
                }
                bytes = new byte[buf.position()];
                buf.flip();
                buf.get(bytes);
            }
            int end = -1;
            for (int i = bytes.length - 1; i >= 0; i--) {
                if (bytes[i] == '\n') {
                    end = i;
                    break;
                }
            }
            if (end < 0) {
                if (bytes.length < CHUNK) return total; // a line still being written
                end = bytes.length - 1; // one line longer than a chunk: skip it
            }
            String text = new String(bytes, 0, end + 1, StandardCharsets.UTF_8);
            long next = offset + end + 1;
            int n = d.tx(c -> {
                int rows = 0;
                try (PreparedStatement p = c.prepareStatement("INSERT INTO audit (ts, event, tool, token, client, player, "
                        + "task, agent_session, mcp_session, outcome, ok, ms, input_tokens, output_tokens, cache_read_tokens, "
                        + "cache_write_tokens, line) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                    for (String line : text.split("\n")) {
                        Row r = parse(line.strip());
                        if (r == null) continue;
                        bind(p, r);
                        p.addBatch();
                        rows++;
                    }
                    if (rows > 0) p.executeBatch();
                }
                d.setMeta(c, key, String.valueOf(next));
                return rows;
            });
            total += n;
        }
    }

    private static void bind(PreparedStatement p, Row r) throws SQLException {
        p.setLong(1, r.ts());
        p.setString(2, r.event());
        p.setString(3, r.tool());
        p.setString(4, r.token());
        p.setString(5, r.client());
        p.setString(6, r.player());
        p.setString(7, r.task());
        p.setString(8, r.agentSession());
        p.setString(9, r.mcpSession());
        p.setString(10, r.outcome());
        if (r.ok() == null) p.setNull(11, Types.INTEGER);
        else p.setInt(11, r.ok() ? 1 : 0);
        if (r.ms() == null) p.setNull(12, Types.BIGINT);
        else p.setLong(12, r.ms());
        p.setLong(13, r.inputTokens());
        p.setLong(14, r.outputTokens());
        p.setLong(15, r.cacheReadTokens());
        p.setLong(16, r.cacheWriteTokens());
        p.setString(17, r.line());
    }

    /** One JSONL line as an index row, or null when it is not a valid audit line. */
    static Row parse(String line) {
        if (line.isEmpty()) return null;
        Map<?, ?> m;
        try {
            m = Json.MAPPER.readValue(line, Map.class);
        } catch (RuntimeException e) {
            return null;
        }
        long ts;
        try {
            ts = Instant.parse(String.valueOf(m.get("ts"))).toEpochMilli();
        } catch (DateTimeParseException e) {
            return null;
        }
        String event = str(m.get("event"));
        if (event == null) return null;
        String token = str(m.get("token"));
        String session = str(m.get("session"));
        String player = str(m.get("player"));
        String task = str(m.get("task"));
        String agentSession = null, mcpSession = null, outcome = null;
        Boolean ok = null;
        switch (event) {
            case "tool_call" -> {
                if (token != null && token.startsWith("llm:")) player = token.substring(4);
                if (session != null && session.startsWith("llm:")) task = session.substring(4);
                else mcpSession = session;
                ok = Boolean.TRUE.equals(m.get("ok"));
                outcome = ok ? "ok" : str(m.get("code"));
            }
            case "llm_task" -> {
                agentSession = session;
                outcome = str(m.get("stop"));
                ok = "end_turn".equals(outcome);
            }
            case "llm_summary" -> {
                agentSession = session;
                outcome = str(m.get("mode"));
                ok = m.get("error") == null;
            }
            default -> {
                if (player == null) player = str(m.get("by"));
                agentSession = session != null && session.startsWith("s-") ? session : null;
            }
        }
        return new Row(ts, event, str(m.get("tool")), token, str(m.get("client")), player, task, agentSession, mcpSession,
                outcome, ok, m.get("ms") instanceof Number n ? n.longValue() : null, num(m.get("input_tokens")),
                num(m.get("output_tokens")), num(m.get("cache_read_tokens")), num(m.get("cache_write_tokens")), line);
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    /** Drops rows (and file offsets) older than the retention. Returns the rows dropped. */
    public synchronized int prune(long now) {
        if (!available() || days <= 0) return 0;
        long cut = now - days * 86_400_000L;
        String oldestFile = "audit_offset:audit-" + LocalDate.now(ZoneOffset.UTC).minusDays(days) + ".jsonl";
        try {
            return db().tx(c -> {
                int n;
                try (PreparedStatement p = c.prepareStatement("DELETE FROM audit WHERE ts < ?")) {
                    p.setLong(1, cut);
                    n = p.executeUpdate();
                }
                try (PreparedStatement p = c.prepareStatement("DELETE FROM meta WHERE key LIKE 'audit_offset:%' AND key < ?")) {
                    p.setString(1, oldestFile);
                    p.executeUpdate();
                }
                return n;
            });
        } catch (SQLException e) {
            logger.warning("MMCP: audit index: pruning failed: " + e.getMessage());
            return 0;
        }
    }

    // ------------------------------------------------------------------ queries

    /** Rows matching {@code f}, newest first, with totals over every match (and per group). Catches up first. */
    public Result query(Filter f) {
        catchUp();
        Database d = db();
        List<String> where = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (f.who() != null) {
            where.add("(LOWER(player) = ? OR token = ? OR task = ? OR agent_session = ? OR mcp_session = ? OR task IN "
                    + "(SELECT a2.task FROM audit a2 WHERE a2.event = 'llm_task' AND a2.agent_session = ?))");
            params.addAll(List.of(f.who().toLowerCase(Locale.ROOT), f.who(), f.who(), f.who(), f.who(), f.who()));
        }
        if (f.player() != null) {
            where.add("LOWER(player) = ?");
            params.add(f.player().toLowerCase(Locale.ROOT));
        }
        if (f.token() != null) {
            where.add("token = ?");
            params.add(f.token());
        }
        if (f.session() != null) {
            where.add("(agent_session = ? OR mcp_session = ? OR task IN "
                    + "(SELECT a2.task FROM audit a2 WHERE a2.event = 'llm_task' AND a2.agent_session = ?))");
            params.addAll(List.of(f.session(), f.session(), f.session()));
        }
        if (f.task() != null) {
            where.add("task = ?");
            params.add(f.task());
        }
        if (f.event() != null) {
            where.add("event = ?");
            params.add(f.event());
        }
        if (f.tool() != null) {
            where.add("tool = ?");
            params.add(f.tool());
        }
        if (f.ok() != null) {
            where.add("ok = ?");
            params.add(f.ok() ? 1 : 0);
        }
        if (f.since() != null) {
            where.add("ts >= ?");
            params.add(f.since());
        }
        if (f.until() != null) {
            where.add("ts < ?");
            params.add(f.until());
        }
        String w = where.isEmpty() ? "" : " WHERE " + String.join(" AND ", where);
        String sums = "COUNT(*), SUM(CASE WHEN event = 'llm_task' THEN 1 ELSE 0 END), SUM(CASE WHEN event = 'tool_call' "
                + "THEN 1 ELSE 0 END), SUM(CASE WHEN ok = 0 THEN 1 ELSE 0 END), SUM(input_tokens), SUM(output_tokens), "
                + "SUM(cache_read_tokens), SUM(cache_write_tokens)";
        try {
            return d.call(c -> {
                List<Row> rows = new ArrayList<>();
                try (PreparedStatement p = prepare(c, "SELECT ts, event, tool, token, client, player, task, agent_session, "
                        + "mcp_session, outcome, ok, ms, input_tokens, output_tokens, cache_read_tokens, cache_write_tokens, line "
                        + "FROM audit" + w + " ORDER BY ts DESC, id DESC", params)) {
                    p.setMaxRows(f.limit());
                    try (ResultSet r = p.executeQuery()) {
                        while (r.next() && rows.size() < f.limit()) rows.add(row(r));
                    }
                }
                Totals totals;
                try (PreparedStatement p = prepare(c, "SELECT " + sums + " FROM audit" + w, params);
                     ResultSet r = p.executeQuery()) {
                    r.next();
                    totals = totals(r, 1);
                }
                List<Group> groups = List.of();
                if (f.groupBy() != null) {
                    String key = switch (f.groupBy()) {
                        case "player", "token", "tool", "event" -> f.groupBy();
                        case "session" -> "COALESCE(agent_session, mcp_session)";
                        case "day" -> d.dialect().dayOf("ts");
                        default -> throw new IllegalArgumentException("group_by must be one of " + GROUPS);
                    };
                    groups = new ArrayList<>();
                    try (PreparedStatement p = prepare(c, "SELECT " + key + " AS k, " + sums + " FROM audit" + w
                            + " GROUP BY " + key + " ORDER BY COUNT(*) DESC", params)) {
                        p.setMaxRows(100);
                        try (ResultSet r = p.executeQuery()) {
                            while (r.next() && groups.size() < 100) {
                                String k = r.getString(1);
                                if (k != null && f.groupBy().equals("day")) k = LocalDate.ofEpochDay(Long.parseLong(k)).toString();
                                groups.add(new Group(k, totals(r, 2)));
                            }
                        }
                    }
                }
                return new Result(rows, totals, groups);
            });
        } catch (SQLException e) {
            throw new IllegalStateException("audit index: " + e.getMessage(), e);
        }
    }

    private static PreparedStatement prepare(Connection c, String sql, List<Object> params) throws SQLException {
        PreparedStatement p = c.prepareStatement(sql);
        for (int i = 0; i < params.size(); i++) p.setObject(i + 1, params.get(i));
        return p;
    }

    private static Totals totals(ResultSet r, int first) throws SQLException {
        return new Totals(r.getLong(first), r.getLong(first + 1), r.getLong(first + 2), r.getLong(first + 3),
                r.getLong(first + 4), r.getLong(first + 5), r.getLong(first + 6), r.getLong(first + 7));
    }

    private static Row row(ResultSet r) throws SQLException {
        int ok = r.getInt(11);
        Boolean okB = r.wasNull() ? null : ok != 0;
        long ms = r.getLong(12);
        Long msL = r.wasNull() ? null : ms;
        return new Row(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6),
                r.getString(7), r.getString(8), r.getString(9), r.getString(10), okB, msL, r.getLong(13), r.getLong(14),
                r.getLong(15), r.getLong(16), r.getString(17));
    }

    /**
     * A point in time: "30m", "24h", "7d" (that long ago), an ISO date (start of that UTC day) or an ISO instant.
     *
     * @throws IllegalArgumentException when it is none of those
     */
    public static long parseTime(String s, long now) {
        String t = s.trim().toLowerCase(Locale.ROOT);
        Matcher m = Pattern.compile("(\\d{1,6})\\s*(m|min|h|d)").matcher(t);
        if (m.matches()) {
            long n = Long.parseLong(m.group(1));
            long unit = switch (m.group(2)) {
                case "m", "min" -> 60_000L;
                case "h" -> 3_600_000L;
                default -> 86_400_000L;
            };
            return now - n * unit;
        }
        try {
            return LocalDate.parse(s.trim()).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // try an instant
        }
        try {
            return Instant.parse(s.trim()).toEpochMilli();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("'" + s + "' is not a time: use 30m, 24h, 7d, 2026-12-01 or 2026-12-01T10:00:00Z");
        }
    }
}
