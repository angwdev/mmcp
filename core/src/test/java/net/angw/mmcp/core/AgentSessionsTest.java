package net.angw.mmcp.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;
import net.angw.mmcp.store.Database;
import net.angw.mmcp.store.SqliteDialect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentSessionsTest {
    @TempDir
    Path dir;

    private static final long T0 = 1_700_000_000_000L;
    private static final long MIN = 60_000L;
    private final UUID steve = UUID.randomUUID();
    private final Logger log = Logger.getAnonymousLogger();
    private Database db;
    private AgentMemory memory;
    private AgentSessions sessions;
    private final List<String> closed = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        db = Database.open(new SqliteDialect(dir.resolve("mmcp.db")), log);
        memory = new AgentMemory(null, log);
        memory.open(db);
        sessions = new AgentSessions(log);
        sessions.onClosed(closed::add);
        sessions.open(db);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    /** One task: begin, record an exchange, finish. */
    private AgentSessions.Begin task(long at, String said) {
        AgentSessions.Begin b = sessions.begin(steve, at);
        memory.addTurn(steve, "Steve", new AgentMemory.Turn(at, "chat", said, "ok", null, b.id()));
        sessions.finish(steve, b.id(), at + 1000);
        return b;
    }

    @Test
    void tasksWithinTheGapShareASessionAndAQuietGapStartsANewOne() {
        AgentSessions.Begin a = task(T0, "one");
        assertTrue(a.fresh());
        assertNull(a.previousEnded());
        AgentSessions.Begin b = task(T0 + 10 * MIN, "two");
        assertEquals(a.id(), b.id());
        assertFalse(b.fresh());

        AgentSessions.Begin c = task(T0 + 50 * MIN, "three");
        assertNotEquals(a.id(), c.id());
        assertTrue(c.fresh());
        assertEquals(T0 + 10 * MIN + 1000, c.previousEnded(), "the old one ended at its last activity");
        db.drain(2000);
        assertEquals(List.of(a.id()), closed);
        AgentSessions.Summary old = sessions.get(a.id());
        assertEquals("idle", old.endReason());
        assertEquals(2, old.turns());
        assertEquals(List.of("three"), memory.sessionTurns(c.id(), 10).stream().map(AgentMemory.Turn::said).toList());
    }

    @Test
    void aRunningTaskKeepsTheSessionOpen() {
        AgentSessions.Begin a = sessions.begin(steve, T0);
        assertEquals(0, sessions.sweep(T0 + 120 * MIN), "never closed under a running task");
        sessions.finish(steve, a.id(), T0 + 121 * MIN);
        assertEquals(0, sessions.sweep(T0 + 140 * MIN));
        assertEquals(1, sessions.sweep(T0 + 160 * MIN));
        assertNull(sessions.current(steve));
    }

    @Test
    void agentNewEndsTheSessionAfterTheRunningTask() {
        AgentSessions.Begin a = sessions.begin(steve, T0);
        assertTrue(sessions.end(steve, T0 + MIN));
        assertEquals(a.id(), sessions.current(steve).id(), "still open while the task runs");
        sessions.finish(steve, a.id(), T0 + 2 * MIN);
        assertNull(sessions.current(steve));
        AgentSessions.Begin b = sessions.begin(steve, T0 + 3 * MIN);
        assertTrue(b.fresh());
        db.drain(2000);
        assertEquals("new", sessions.get(a.id()).endReason());
        assertFalse(sessions.end(UUID.randomUUID(), T0));
    }

    @Test
    void aRestartClosesOpenSessionsAndListsThemForSummaries() {
        AgentSessions.Begin a = task(T0, "before the restart");
        db.drain(2000);
        AgentSessions again = new AgentSessions(log);
        List<String> pending = again.open(db);
        assertEquals(List.of(a.id()), pending);
        assertEquals("restart", again.get(a.id()).endReason());
        AgentSessions.Begin b = again.begin(steve, T0 + 2 * MIN);
        assertTrue(b.fresh());
        assertEquals(T0 + 1000, b.previousEnded());
    }

    @Test
    void summariesShowInHistoryUntilForgotten() {
        AgentSessions.Begin a = task(T0, "fence please");
        sessions.sweep(T0 + 60 * MIN);
        db.drain(2000);
        sessions.saveSummary(a.id(), "Steve wanted a fence.", "llm", "claude-haiku-5-5");
        assertEquals(List.of(), sessions.pending());
        assertEquals("Steve wanted a fence.", sessions.summaries(steve, 2).getFirst().text());
        assertEquals(1, sessions.history(steve, 5).size());

        AgentSessions.Begin b = sessions.begin(steve, T0 + 70 * MIN);
        assertEquals(1, sessions.clear(steve, T0 + 71 * MIN));
        assertFalse(sessions.records(b.id()), "the running task records nothing after /agent forget");
        assertNull(sessions.current(steve));
        assertEquals(List.of(), sessions.summaries(steve, 2));
        assertEquals(List.of(), sessions.history(steve, 5));
        sessions.saveSummary(a.id(), "late summary", "llm", "x");
        assertEquals(List.of(), sessions.summaries(steve, 2), "a summary finished after forget is not kept");
    }

    @Test
    void offMeansNoSessions() {
        sessions.apply(AgentSessions.Settings.of(false, 30, true, "llm", "", 2));
        assertNull(sessions.begin(steve, T0));
        AgentSessions none = new AgentSessions(log);
        none.open(null);
        assertNull(none.begin(steve, T0));
    }

    @Test
    void idsLookRight() {
        String id = AgentSessions.newId();
        assertTrue(id.matches("s-[0-9a-z]{9,11}"), id);
    }
}
