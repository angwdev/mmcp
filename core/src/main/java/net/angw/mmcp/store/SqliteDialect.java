package net.angw.mmcp.store;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.stream.Collectors;

/**
 * An embedded SQLite file through the sqlite-jdbc driver that Paper ships (no server, nothing to configure).
 * WAL journal, FTS5 for ranked note search.
 */
public final class SqliteDialect implements Dialect {
    private final Path file;

    public SqliteDialect(Path file) {
        this.file = file;
    }

    @Override
    public String name() {
        return "sqlite";
    }

    @Override
    public String describe() {
        return file.toString();
    }

    @Override
    public Connection connect() throws SQLException {
        try {
            // Registers the driver with DriverManager; Paper's server class path has it.
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new SQLException("the SQLite driver (org.sqlite.JDBC) is not on the server's class path", e);
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
        } catch (java.io.IOException e) {
            throw new SQLException("cannot create " + file.getParent() + ": " + e.getMessage(), e);
        }
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        try (Statement s = c.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA synchronous=NORMAL");
            s.execute("PRAGMA foreign_keys=ON");
            s.execute("PRAGMA busy_timeout=5000");
        } catch (SQLException e) {
            c.close();
            throw e;
        }
        return c;
    }

    @Override
    public int schemaVersion() {
        return 1;
    }

    @Override
    public List<String> migration(int version) {
        if (version != 1) throw new IllegalArgumentException("unknown schema version " + version);
        return List.of(
                "CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT)",
                "CREATE TABLE IF NOT EXISTS players (uuid TEXT PRIMARY KEY, name TEXT NOT NULL, name_lower TEXT NOT NULL)",
                "CREATE INDEX IF NOT EXISTS players_name ON players (name_lower)",
                // Notes: shared facts about the world.
                """
                CREATE TABLE IF NOT EXISTS notes (
                  id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER NOT NULL, by_player TEXT NOT NULL DEFAULT '',
                  kind TEXT NOT NULL, text TEXT NOT NULL, world TEXT, x INTEGER, y INTEGER, z INTEGER, entity TEXT)""",
                "CREATE INDEX IF NOT EXISTS notes_at ON notes (at)",
                "CREATE INDEX IF NOT EXISTS notes_place ON notes (world, x, z)",
                "CREATE INDEX IF NOT EXISTS notes_by ON notes (by_player COLLATE NOCASE)",
                "CREATE INDEX IF NOT EXISTS notes_kind ON notes (kind, id)",
                """
                CREATE VIRTUAL TABLE IF NOT EXISTS notes_fts USING fts5(text, kind, entity, content='notes',
                  content_rowid='id', tokenize='unicode61 remove_diacritics 2')""",
                """
                CREATE TRIGGER IF NOT EXISTS notes_ai AFTER INSERT ON notes BEGIN
                  INSERT INTO notes_fts(rowid, text, kind, entity) VALUES (new.id, new.text, new.kind, new.entity);
                END""",
                """
                CREATE TRIGGER IF NOT EXISTS notes_ad AFTER DELETE ON notes BEGIN
                  INSERT INTO notes_fts(notes_fts, rowid, text, kind, entity) VALUES ('delete', old.id, old.text, old.kind, old.entity);
                END""",
                """
                CREATE TRIGGER IF NOT EXISTS notes_au AFTER UPDATE ON notes BEGIN
                  INSERT INTO notes_fts(notes_fts, rowid, text, kind, entity) VALUES ('delete', old.id, old.text, old.kind, old.entity);
                  INSERT INTO notes_fts(rowid, text, kind, entity) VALUES (new.id, new.text, new.kind, new.entity);
                END""",
                // Sessions: one conversation of a player with the agent.
                """
                CREATE TABLE IF NOT EXISTS sessions (
                  id TEXT PRIMARY KEY, player TEXT NOT NULL, started INTEGER NOT NULL, last INTEGER NOT NULL,
                  ended INTEGER, end_reason TEXT, turns INTEGER NOT NULL DEFAULT 0, summary TEXT, summary_state TEXT,
                  summary_by TEXT)""",
                "CREATE INDEX IF NOT EXISTS sessions_player ON sessions (player, started)",
                "CREATE INDEX IF NOT EXISTS sessions_open ON sessions (ended)",
                // Exchanges: what a player said, what the agent answered and did.
                """
                CREATE TABLE IF NOT EXISTS turns (
                  id INTEGER PRIMARY KEY AUTOINCREMENT, player TEXT NOT NULL, session TEXT, at INTEGER NOT NULL,
                  via TEXT NOT NULL, said TEXT NOT NULL, reply TEXT NOT NULL, did TEXT, task TEXT)""",
                "CREATE INDEX IF NOT EXISTS turns_player ON turns (player, id)",
                "CREATE INDEX IF NOT EXISTS turns_session ON turns (session, id)",
                "CREATE INDEX IF NOT EXISTS turns_at ON turns (at)",
                // The audit index: one row per JSONL audit line.
                """
                CREATE TABLE IF NOT EXISTS audit (
                  id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, event TEXT NOT NULL, tool TEXT,
                  token TEXT, client TEXT, player TEXT, task TEXT, agent_session TEXT, mcp_session TEXT,
                  outcome TEXT, ok INTEGER, ms INTEGER, input_tokens INTEGER, output_tokens INTEGER,
                  cache_read_tokens INTEGER, cache_write_tokens INTEGER, line TEXT NOT NULL)""",
                "CREATE INDEX IF NOT EXISTS audit_ts ON audit (ts)",
                "CREATE INDEX IF NOT EXISTS audit_player ON audit (player COLLATE NOCASE, ts)",
                "CREATE INDEX IF NOT EXISTS audit_token ON audit (token, ts)",
                "CREATE INDEX IF NOT EXISTS audit_task ON audit (task)",
                "CREATE INDEX IF NOT EXISTS audit_agent_session ON audit (agent_session)",
                "CREATE INDEX IF NOT EXISTS audit_mcp_session ON audit (mcp_session)");
    }

    @Override
    public String upsertMeta() {
        return "INSERT INTO meta (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value";
    }

    @Override
    public String upsertPlayer() {
        return "INSERT INTO players (uuid, name, name_lower) VALUES (?, ?, ?) "
                + "ON CONFLICT(uuid) DO UPDATE SET name = excluded.name, name_lower = excluded.name_lower";
    }

    @Override
    public String noteMatchJoin() {
        return " JOIN notes_fts ON notes_fts.rowid = n.id";
    }

    @Override
    public String noteMatchWhere() {
        return "notes_fts MATCH ?";
    }

    @Override
    public String noteMatchRank() {
        return "bm25(notes_fts)";
    }

    @Override
    public String dayOf(String column) {
        return "(" + column + " / 86400000)";
    }

    @Override
    public String noteMatchQuery(List<String> words) {
        // Each word as a quoted phrase (so punctuation and FTS operators in it are plain text), matched as a prefix.
        return words.stream().map(w -> "\"" + w.replace("\"", "\"\"") + "\"*").collect(Collectors.joining(" AND "));
    }
}
