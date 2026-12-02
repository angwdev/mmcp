package net.angw.mmcp.core;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.angw.mmcp.store.Database;

/**
 * Conversations ("sessions") between a player and the agent. A session starts with the player's first task after
 * a quiet gap ({@code agent.sessions.idle-minutes}), after {@code /agent new}, and after a restart; the agent then
 * sees only this session's exchanges plus short summaries of earlier ones.
 * <p>
 * Open sessions live in memory, so the server thread never waits on the database: {@link #begin}, {@link #finish}
 * and {@link #end} are cheap and queue their row changes on the database thread. A closed session is handed to the
 * summariser ({@link #onClosed}).
 */
public final class AgentSessions {

    public enum SummaryMode {
        LLM, EXTRACTIVE, OFF;

        static SummaryMode parse(String s) {
            if (s == null) return LLM;
            return switch (s.trim().toLowerCase(Locale.ROOT)) {
                case "extractive" -> EXTRACTIVE;
                case "off", "false", "none" -> OFF;
                default -> LLM;
            };
        }
    }

    /**
     * @param enabled         sessions at all (off: every task sees the player's last exchanges, as before)
     * @param idleMinutes     a quiet gap this long ends a session
     * @param notice          tell the player in chat when a new session starts
     * @param summaries       how a closed session is summarised
     * @param summaryModel    the model for LLM summaries (empty = llm.model)
     * @param summariesInTask earlier sessions' summaries shown in each task
     */
    public record Settings(boolean enabled, int idleMinutes, boolean notice, SummaryMode summaries, String summaryModel,
                           int summariesInTask) {
        public static final Settings DEFAULT = new Settings(true, 30, true, SummaryMode.LLM, "claude-haiku-5-5", 2);

        public static Settings of(boolean enabled, int idleMinutes, boolean notice, String summaries, String model, int inTask) {
            return new Settings(enabled, idleMinutes, notice, SummaryMode.parse(summaries), model == null ? "" : model.trim(), inTask);
        }

        long idleMs() {
            return idleMinutes * 60_000L;
        }
    }

    /** What {@link #begin} decided: the session, whether it starts now, when the one before ended. */
    public record Begin(String id, boolean fresh, Long previousEnded) {}

    /** A session as stored; {@code text} is its summary (null while pending, cleared or empty). */
    public record Summary(String id, long started, long last, Long ended, String endReason, int turns, String text,
                         String state) {}

    /** The player's open session. */
    public record Current(String id, long started, long last) {}

    private static final class Open {
        final String id;
        final long started;
        long last;
        int active;
        boolean endRequested;

        Open(String id, long started) {
            this.id = id;
            this.started = started;
            this.last = started;
        }
    }

    private final Logger logger;
    private volatile Database db;
    private volatile Settings settings = Settings.DEFAULT;
    private final Map<UUID, Open> open = new HashMap<>();
    private final Map<UUID, Long> lastEnded = new HashMap<>();
    /** Sessions cleared with /agent forget while a task was still running: that task records nothing. */
    private final Set<String> cleared = new HashSet<>();
    private volatile Consumer<String> onClosed = id -> {};

    public AgentSessions(Logger logger) {
        this.logger = logger;
    }

    public void apply(Settings s) {
        settings = s;
    }

    public Settings settings() {
        return settings;
    }

    public boolean enabled() {
        Database d = db;
        return settings.enabled() && d != null && !d.closed();
    }

    /** Called on the database thread with the id of each closed session, after its row is final. */
    public void onClosed(Consumer<String> c) {
        onClosed = c == null ? id -> {} : c;
    }

    public static String newId() {
        return "s-" + Long.toString(ThreadLocalRandom.current().nextLong(1L << 50, 1L << 52), 36);
    }

    /**
     * Uses {@code db} (null = sessions off). Sessions still open from before a restart are closed as "restart".
     * Returns the sessions still waiting for a summary.
     */
    public List<String> open(Database db) {
        this.db = db;
        synchronized (this) {
            open.clear();
            lastEnded.clear();
        }
        if (db == null) return List.of();
        try {
            return db.tx(c -> {
                try (PreparedStatement p = c.prepareStatement("UPDATE sessions SET ended = last, end_reason = 'restart', "
                        + "turns = (SELECT COUNT(*) FROM turns t WHERE t.session = sessions.id) WHERE ended IS NULL")) {
                    int n = p.executeUpdate();
                    if (n > 0) logger.info("MMCP: closed " + n + " agent conversation(s) left open by the last shutdown");
                }
                try (PreparedStatement p = c.prepareStatement("SELECT player, MAX(ended) FROM sessions GROUP BY player");
                     ResultSet r = p.executeQuery()) {
                    synchronized (this) {
                        while (r.next()) lastEnded.put(UUID.fromString(r.getString(1)), r.getLong(2));
                    }
                }
                return pending(c);
            });
        } catch (SQLException | RuntimeException e) {
            logger.log(Level.WARNING, "MMCP: could not read the agent's sessions: " + e.getMessage());
            return List.of();
        }
    }

    // ------------------------------------------------------------------ server thread (no database waits)

    /**
     * A task for {@code player} is starting: continues their open session, or starts a new one when there is none
     * or it was quiet longer than the idle gap. Null when sessions are off. Pair every call with {@link #finish}.
     */
    public synchronized Begin begin(UUID player, long now) {
        if (!enabled()) return null;
        Open o = open.get(player);
        if (o != null && o.active == 0 && (o.endRequested || now - o.last > settings.idleMs())) {
            close(player, o, o.endRequested ? "new" : "idle", o.endRequested ? now : o.last);
            o = null;
        }
        boolean fresh = o == null;
        if (fresh) {
            o = new Open(newId(), now);
            open.put(player, o);
            String id = o.id;
            db.async("start a session", c -> {
                try (PreparedStatement p = c.prepareStatement("INSERT INTO sessions (id, player, started, last) VALUES (?, ?, ?, ?)")) {
                    p.setString(1, id);
                    p.setString(2, player.toString());
                    p.setLong(3, now);
                    p.setLong(4, now);
                    return p.executeUpdate();
                }
            });
        }
        o.active++;
        o.last = now;
        return new Begin(o.id, fresh, fresh ? lastEnded.get(player) : null);
    }

    /** The task that {@link #begin} returned {@code id} for is over (any outcome). */
    public synchronized void finish(UUID player, String id, long now) {
        Open o = open.get(player);
        if (o == null || !o.id.equals(id)) return;
        o.active = Math.max(0, o.active - 1);
        o.last = now;
        if (o.active == 0 && o.endRequested) {
            close(player, o, "new", now);
            return;
        }
        Database d = db;
        if (d != null) {
            d.async("update a session", c -> {
                try (PreparedStatement p = c.prepareStatement("UPDATE sessions SET last = ? WHERE id = ? AND ended IS NULL")) {
                    p.setLong(1, now);
                    p.setString(2, id);
                    return p.executeUpdate();
                }
            });
        }
    }

    /**
     * Ends the player's open session now ({@code /agent new}); a running task finishes in it first. Returns whether
     * there was one.
     */
    public synchronized boolean end(UUID player, long now) {
        Open o = open.get(player);
        if (o == null) return false;
        if (o.active > 0) {
            o.endRequested = true;
        } else {
            close(player, o, "new", now);
        }
        return true;
    }

    /** Closes sessions that have been quiet longer than the idle gap. Any thread. */
    public synchronized int sweep(long now) {
        if (!enabled()) return 0;
        int n = 0;
        for (Map.Entry<UUID, Open> e : List.copyOf(open.entrySet())) {
            Open o = e.getValue();
            if (o.active == 0 && now - o.last > settings.idleMs()) {
                close(e.getKey(), o, "idle", o.last);
                n++;
            }
        }
        return n;
    }

    public synchronized Current current(UUID player) {
        Open o = open.get(player);
        return o == null ? null : new Current(o.id, o.started, o.last);
    }

    /** Whether a task in session {@code id} may still record its exchange (false after /agent forget). */
    public synchronized boolean records(String id) {
        return id == null || !cleared.contains(id);
    }

    private void close(UUID player, Open o, String reason, long endedAt) {
        open.remove(player);
        lastEnded.put(player, endedAt);
        Database d = db;
        if (d == null) return;
        String id = o.id;
        d.submit(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE sessions SET ended = ?, end_reason = ?, last = ?, "
                    + "turns = (SELECT COUNT(*) FROM turns t WHERE t.session = ?) WHERE id = ? AND ended IS NULL")) {
                p.setLong(1, endedAt);
                p.setString(2, reason);
                p.setLong(3, Math.max(o.last, o.started));
                p.setString(4, id);
                p.setString(5, id);
                return p.executeUpdate();
            }
        }).whenComplete((n, e) -> {
            if (e != null) {
                logger.warning("MMCP: could not close session " + id + ": " + Database.rootMessage(e));
            } else {
                try {
                    onClosed.accept(id);
                } catch (RuntimeException ex) {
                    logger.log(Level.WARNING, "MMCP: summarising session " + id + " failed to start", ex);
                }
            }
        });
    }

    /** Server stop: open sessions end now (their summaries are written at the next start). */
    public void shutdown(long now) {
        Database d = db;
        List<Map.Entry<UUID, Open>> all;
        synchronized (this) {
            all = List.copyOf(open.entrySet());
            open.clear();
        }
        if (d == null || all.isEmpty()) return;
        try {
            d.tx(c -> {
                try (PreparedStatement p = c.prepareStatement("UPDATE sessions SET ended = ?, end_reason = 'restart', "
                        + "turns = (SELECT COUNT(*) FROM turns t WHERE t.session = ?) WHERE id = ? AND ended IS NULL")) {
                    for (Map.Entry<UUID, Open> e : all) {
                        p.setLong(1, Math.max(e.getValue().last, now));
                        p.setString(2, e.getValue().id);
                        p.setString(3, e.getValue().id);
                        p.addBatch();
                    }
                    p.executeBatch();
                }
                return null;
            });
        } catch (SQLException e) {
            logger.warning("MMCP: could not close the open sessions: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ database (never on the server thread)

    private static final String SUMMARY_COLUMNS = "id, started, last, ended, end_reason, turns, summary, summary_state";

    private static Summary summary(ResultSet r) throws SQLException {
        long ended = r.getLong(4);
        Long e = r.wasNull() ? null : ended;
        return new Summary(r.getString(1), r.getLong(2), r.getLong(3), e, r.getString(5), r.getInt(6), r.getString(7), r.getString(8));
    }

    private Database db() {
        Database d = db;
        if (d == null) throw new IllegalStateException("sessions have no database");
        return d;
    }

    private <T> T run(Database.Work<T> w) {
        try {
            return db().call(w);
        } catch (SQLException e) {
            throw new IllegalStateException("database: " + e.getMessage(), e);
        }
    }

    /** Summaries of the player's ended sessions, newest first (for the prompt). */
    public List<Summary> summaries(UUID player, int n) {
        if (n <= 0 || db == null) return List.of();
        return run(c -> list(c, "SELECT " + SUMMARY_COLUMNS + " FROM sessions WHERE player = ? AND ended IS NOT NULL "
                + "AND summary IS NOT NULL ORDER BY ended DESC", player.toString(), n));
    }

    /** The player's ended sessions that were not cleared, newest first (for /agent history). */
    public List<Summary> history(UUID player, int n) {
        return run(c -> list(c, "SELECT " + SUMMARY_COLUMNS + " FROM sessions WHERE player = ? AND ended IS NOT NULL "
                + "AND (summary_state IS NULL OR summary_state <> 'cleared') AND turns > 0 ORDER BY ended DESC", player.toString(), n));
    }

    /** One session, or null. */
    public Summary get(String id) {
        return run(c -> {
            List<Summary> l = list(c, "SELECT " + SUMMARY_COLUMNS + " FROM sessions WHERE id = ?", id, 1);
            return l.isEmpty() ? null : l.getFirst();
        });
    }

    /** The player a session belongs to, or null. */
    public UUID playerOf(String id) {
        String p = run(c -> {
            try (PreparedStatement s = c.prepareStatement("SELECT player FROM sessions WHERE id = ?")) {
                s.setString(1, id);
                try (ResultSet r = s.executeQuery()) {
                    return r.next() ? r.getString(1) : null;
                }
            }
        });
        return p == null ? null : UUID.fromString(p);
    }

    private static List<Summary> list(Connection c, String sql, String param, int n) throws SQLException {
        List<Summary> out = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement(sql)) {
            p.setString(1, param);
            p.setMaxRows(n);
            try (ResultSet r = p.executeQuery()) {
                while (r.next() && out.size() < n) out.add(summary(r));
            }
        }
        return out;
    }

    /** Ended sessions still waiting for a summary. */
    public List<String> pending() {
        return run(AgentSessions::pending);
    }

    private static List<String> pending(Connection c) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement(
                "SELECT id FROM sessions WHERE ended IS NOT NULL AND summary_state IS NULL ORDER BY ended");
             ResultSet r = p.executeQuery()) {
            while (r.next()) out.add(r.getString(1));
        }
        return out;
    }

    /**
     * Stores a session's summary. {@code state}: "llm" or "extractive" with text; "empty" (no exchanges) or "off"
     * without. A session cleared meanwhile keeps its cleared state.
     */
    public void saveSummary(String id, String text, String state, String by) {
        run(c -> {
            try (PreparedStatement p = c.prepareStatement("UPDATE sessions SET summary = ?, summary_state = ?, summary_by = ? "
                    + "WHERE id = ? AND (summary_state IS NULL OR summary_state <> 'cleared')")) {
                p.setString(1, text);
                p.setString(2, state);
                p.setString(3, by);
                p.setString(4, id);
                return p.executeUpdate();
            }
        });
    }

    /**
     * {@code /agent forget}: the open session ends without a summary and every summary of the player is dropped.
     * Returns how many summaries were removed. Off the server thread.
     */
    public int clear(UUID player, long now) {
        String openId = null;
        synchronized (this) {
            Open o = open.remove(player);
            if (o != null) {
                openId = o.id;
                cleared.add(o.id);
                lastEnded.put(player, now);
            }
        }
        String closing = openId;
        return run(c -> {
            if (closing != null) {
                try (PreparedStatement p = c.prepareStatement(
                        "UPDATE sessions SET ended = ?, end_reason = 'forget' WHERE id = ? AND ended IS NULL")) {
                    p.setLong(1, now);
                    p.setString(2, closing);
                    p.executeUpdate();
                }
            }
            int n;
            try (PreparedStatement p = c.prepareStatement("SELECT COUNT(*) FROM sessions WHERE player = ? AND summary IS NOT NULL")) {
                p.setString(1, player.toString());
                try (ResultSet r = p.executeQuery()) {
                    n = r.next() ? r.getInt(1) : 0;
                }
            }
            try (PreparedStatement p = c.prepareStatement(
                    "UPDATE sessions SET summary = NULL, summary_by = NULL, summary_state = 'cleared' WHERE player = ? AND ended IS NOT NULL")) {
                p.setString(1, player.toString());
                p.executeUpdate();
            }
            return n;
        });
    }
}
