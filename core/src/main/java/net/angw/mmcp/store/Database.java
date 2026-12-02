package net.angw.mmcp.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * MMCP's database: the agent's memory, player sessions and the audit index. One connection, used by one thread at a
 * time (SQLite has a single writer anyway). Callers off the server thread use {@link #call}/{@link #tx} directly;
 * the server thread never waits on the database and hands work to {@link #async}/{@link #submit}, which run in order
 * on the {@code MMCP-db} thread.
 */
public final class Database implements AutoCloseable {

    @FunctionalInterface
    public interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private final Dialect dialect;
    private final Connection conn;
    private final Logger logger;
    private final ExecutorService exec;
    private final Object lock = new Object();
    private volatile boolean closed;

    private Database(Dialect dialect, Connection conn, Logger logger, ClassLoader cl) {
        this.dialect = dialect;
        this.conn = conn;
        this.logger = logger;
        this.exec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "MMCP-db");
            t.setDaemon(true);
            if (cl != null) t.setContextClassLoader(cl);
            return t;
        });
    }

    /** Opens the database and brings its schema up to date. */
    public static Database open(Dialect dialect, Logger logger) throws SQLException {
        Connection c = dialect.connect();
        Database db = new Database(dialect, c, logger, Database.class.getClassLoader());
        try {
            db.migrate();
        } catch (SQLException | RuntimeException e) {
            db.close();
            throw e;
        }
        return db;
    }

    private void migrate() throws SQLException {
        tx(c -> {
            try (Statement s = c.createStatement()) {
                s.execute("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT)");
            }
            int have = Integer.parseInt(meta(c, "schema_version", "0"));
            if (have > dialect.schemaVersion()) {
                throw new SQLException("the database has schema version " + have + ", newer than this MMCP knows ("
                        + dialect.schemaVersion() + "); use a newer MMCP or another storage.file");
            }
            for (int v = have + 1; v <= dialect.schemaVersion(); v++) {
                try (Statement s = c.createStatement()) {
                    for (String sql : dialect.migration(v)) s.execute(sql);
                }
                setMeta(c, "schema_version", String.valueOf(v));
            }
            return null;
        });
    }

    public Dialect dialect() {
        return dialect;
    }

    /** Runs {@code w} with the connection (auto-commit). Any thread but the server thread. */
    public <T> T call(Work<T> w) throws SQLException {
        synchronized (lock) {
            if (closed) throw new SQLException("the database is closed");
            return w.run(conn);
        }
    }

    /** Runs {@code w} in one transaction: all of it or nothing. */
    public <T> T tx(Work<T> w) throws SQLException {
        synchronized (lock) {
            if (closed) throw new SQLException("the database is closed");
            conn.setAutoCommit(false);
            try {
                T r = w.run(conn);
                conn.commit();
                return r;
            } catch (SQLException | RuntimeException e) {
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                    // the original failure matters more
                }
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    /** Runs {@code w} later on the database thread, in submission order; failures are logged as {@code what}. */
    public void async(String what, Work<?> w) {
        submit(w).exceptionally(e -> {
            logger.log(Level.WARNING, "MMCP: database: " + what + " failed: " + rootMessage(e));
            return null;
        });
    }

    /** Runs {@code w} on the database thread, in submission order. */
    public <T> CompletableFuture<T> submit(Work<T> w) {
        CompletableFuture<T> f = new CompletableFuture<>();
        try {
            exec.execute(() -> {
                try {
                    f.complete(call(w));
                } catch (Throwable e) {
                    f.completeExceptionally(e);
                }
            });
        } catch (RejectedExecutionException e) {
            f.completeExceptionally(new SQLException("the database is closed"));
        }
        return f;
    }

    /** Waits until everything submitted so far has run (at most {@code ms}). */
    public void drain(long ms) {
        try {
            submit(c -> null).get(ms, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            // best effort
        }
    }

    public static String meta(Connection c, String key, String def) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT value FROM meta WHERE key = ?")) {
            p.setString(1, key);
            try (ResultSet r = p.executeQuery()) {
                return r.next() && r.getString(1) != null ? r.getString(1) : def;
            }
        }
    }

    public void setMeta(Connection c, String key, String value) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(dialect.upsertMeta())) {
            p.setString(1, key);
            p.setString(2, value);
            p.executeUpdate();
        }
    }

    public static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    public boolean closed() {
        return closed;
    }

    /** Finishes queued work (up to 5 s), then closes the connection. */
    @Override
    public void close() {
        exec.shutdown();
        try {
            exec.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        synchronized (lock) {
            if (closed) return;
            closed = true;
            try {
                conn.close();
            } catch (SQLException e) {
                logger.log(Level.WARNING, "MMCP: closing the database: " + e.getMessage());
            }
        }
    }
}
