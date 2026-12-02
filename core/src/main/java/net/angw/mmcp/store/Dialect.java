package net.angw.mmcp.store;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/**
 * What differs between database engines. MMCP ships {@link SqliteDialect}; a MySQL dialect can be added later
 * without touching the code that stores memory, sessions and the audit index: everything else is portable SQL
 * (no LIMIT inside subqueries, no engine-specific upserts outside this interface).
 */
public interface Dialect {

    /** Short name for logs and config ("sqlite"). */
    String name();

    /** Where the data is, for the log ("plugins/MMCP/mmcp.db"). */
    String describe();

    /** Opens a connection and applies per-connection settings. */
    Connection connect() throws SQLException;

    /** The newest schema version this dialect knows. */
    int schemaVersion();

    /** Statements that bring the schema from {@code version - 1} to {@code version}. */
    List<String> migration(int version);

    /** Insert-or-replace of one {@code meta(key, value)} row; parameters key, value. */
    String upsertMeta();

    /** Insert-or-update of one {@code players(uuid, name, name_lower)} row; parameters uuid, name, name_lower. */
    String upsertPlayer();

    /**
     * Full-text search over notes. {@link #noteMatchJoin()} is joined to {@code notes n}, {@link #noteMatchWhere()} is
     * a condition with one parameter ({@link #noteMatchQuery(List)}), {@link #noteMatchRank()} an ORDER BY term,
     * best first.
     */
    String noteMatchJoin();

    String noteMatchWhere();

    String noteMatchRank();

    /** An integer expression: the UTC day number of the epoch-millisecond column {@code column}. */
    String dayOf(String column);

    /** The parameter for {@link #noteMatchWhere()}: every word must appear (as a prefix of a word in the note). */
    String noteMatchQuery(List<String> words);
}
