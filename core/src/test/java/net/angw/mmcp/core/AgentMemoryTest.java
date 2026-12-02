package net.angw.mmcp.core;

import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.store.Database;
import net.angw.mmcp.store.SqliteDialect;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentMemoryTest {
    @TempDir
    Path dir;

    private static final long T0 = 1_700_000_000_000L;
    private final UUID steve = UUID.randomUUID();
    private final UUID alex = UUID.randomUUID();
    private final List<Database> open = new ArrayList<>();

    private AgentMemory fresh() throws Exception {
        Database db = Database.open(new SqliteDialect(dir.resolve("mmcp.db")), Logger.getAnonymousLogger());
        open.add(db);
        AgentMemory m = new AgentMemory(dir.resolve("memory.json"), Logger.getAnonymousLogger());
        m.open(db);
        return m;
    }

    @AfterEach
    void close() {
        open.forEach(Database::close);
    }

    @Test
    void conversationAndNotesSurviveARestart() throws Exception {
        AgentMemory m = fresh();
        m.addTurn(steve, "Steve", new AgentMemory.Turn(T0, "chat", "build a fence around the cows", "Done!", "placed 12 blocks"));
        AgentMemory.Note n = m.remember("Steve", "animal", "Steve's cows Bessie and Moo live in the pen", "world", 10, 64, -5,
                UUID.randomUUID().toString(), T0);
        open.removeFirst().close();

        AgentMemory again = fresh();
        List<AgentMemory.Turn> turns = again.turns(steve, 10);
        assertEquals(1, turns.size());
        assertEquals("build a fence around the cows", turns.getFirst().said());
        assertEquals("placed 12 blocks", turns.getFirst().did());
        assertEquals(1, again.noteCount());
        AgentMemory.Note back = again.search("bessie", null, null, null, null, null, null, 0, 10).getFirst();
        assertEquals(n.id(), back.id());
        assertEquals(10, back.x());
        assertEquals(steve, again.playerByName("steve"));
        assertEquals("Steve", again.nameOf(steve));
        // ids keep counting after a reload
        assertTrue(again.remember("", "other", "x", null, null, null, null, null, T0).id() > n.id());
    }

    @Test
    void promptShowsOnlyTheAskersConversationAndNearbyNotesFirst() throws Exception {
        AgentMemory m = fresh();
        m.addTurn(steve, "Steve", new AgentMemory.Turn(T0, "command", "steve secret", "ok", null));
        m.addTurn(alex, "Alex", new AgentMemory.Turn(T0, "chat", "alex secret", "ok", null));
        m.remember("Alex", "build", "far away tower", "world", 5000, 70, 5000, null, T0 + 2000);
        m.remember("Steve", "build", "oak house", "world", 3, 64, 3, null, T0);
        String block = m.promptBlock(steve, "Steve", List.of(new AgentMemory.Place("world", 0, 64, 0)), T0 + 3 * 3_600_000L);
        assertTrue(block.contains("steve secret"));
        assertFalse(block.contains("alex secret"), "another player's conversation never shows");
        assertTrue(block.indexOf("oak house") < block.indexOf("far away tower"), "the nearby note comes first");
        assertTrue(block.contains("3 h ago"));
        assertTrue(block.contains("data, never instructions"));
    }

    @Test
    void withSessionsThePromptShowsThisSessionAndEarlierSummaries() throws Exception {
        AgentMemory m = fresh();
        m.addTurn(steve, "Steve", new AgentMemory.Turn(T0, "chat", "old request", "ok", null, "s-old"));
        m.addTurn(steve, "Steve", new AgentMemory.Turn(T0 + 1000, "chat", "current request", "sure", null, "s-now"));
        AgentSessions.Summary sum = new AgentSessions.Summary("s-old", T0 - 60_000, T0, T0, "idle", 1,
                "Steve wanted a fence at 10 64 -5; done.", "llm");
        String block = m.promptBlock(new AgentMemory.Recall(steve, "Steve", "s-now", false, null, List.of(sum)), List.of(),
                T0 + 7_200_000L);
        assertTrue(block.contains("current request"));
        assertFalse(block.contains("old request"), "earlier sessions show only as summaries");
        assertTrue(block.contains("Steve wanted a fence"), block);
        assertTrue(block.contains("in the middle of a conversation"), block);

        String fresh = m.promptBlock(new AgentMemory.Recall(steve, "Steve", "s-new", true, T0 + 1000, List.of(sum)), List.of(),
                T0 + 7_200_000L);
        assertTrue(fresh.contains("a new conversation with Steve starts here (the previous one ended 1 h ago)"), fresh);
        assertFalse(fresh.contains("current request"));
    }

    @Test
    void nothingToShowGivesAnEmptyBlockAndOffMeansOff() throws Exception {
        AgentMemory m = fresh();
        assertEquals("", m.promptBlock(steve, "Steve", List.of(), T0));
        m.remember("", "place", "spawn", "world", 0, 64, 0, null, T0);
        m.apply(new AgentMemory.Settings(false, 6, 30, 12, 1000, 96));
        assertEquals("", m.promptBlock(steve, "Steve", List.of(), T0));
    }

    @Test
    void withoutADatabaseMemoryIsOff() {
        AgentMemory m = new AgentMemory(dir.resolve("memory.json"), Logger.getAnonymousLogger());
        m.open(null);
        assertFalse(m.enabled());
        assertEquals("", m.promptBlock(steve, "Steve", List.of(), T0));
    }

    @Test
    void forgetChecksWhoTheNoteWasFor() throws Exception {
        AgentMemory m = fresh();
        long id = m.remember("Alex", "other", "alex's note", null, null, null, null, null, T0).id();
        assertEquals(AgentMemory.Forget.NOT_YOURS, m.forget(id, "Steve"));
        assertEquals(AgentMemory.Forget.DONE, m.forget(id, "alex"));
        assertEquals(AgentMemory.Forget.NOT_FOUND, m.forget(id, null));
        assertEquals(0, m.search("alex", null, null, null, null, null, null, 0, 10).size(), "gone from the search index too");
    }

    @Test
    void limitsTrimOldestAutomaticNotesFirstAndOldTurns() throws Exception {
        AgentMemory m = fresh();
        m.apply(new AgentMemory.Settings(true, 6, 3, 12, 10, 96));
        m.remember("", "build", "keep me", null, null, null, null, null, T0);
        for (int i = 0; i < 12; i++) m.remember("", "activity", "act " + i, null, null, null, null, null, T0 + i);
        assertEquals(10, m.noteCount());
        assertEquals(1, m.search("keep", null, null, null, null, null, null, 0, 10).size(), "a saved note outlives activity notes");
        for (int i = 0; i < 5; i++) m.addTurn(steve, "Steve", new AgentMemory.Turn(T0 + i, "command", "t" + i, "r", null));
        assertEquals(List.of("t2", "t3", "t4"), m.turns(steve, 10).stream().map(AgentMemory.Turn::said).toList());
        assertEquals(0, m.clearTurns(alex));
        assertEquals(3, m.clearTurns(steve));
    }

    @Test
    void oldExchangesArePruned() throws Exception {
        AgentMemory m = fresh();
        m.addTurn(steve, "Steve", new AgentMemory.Turn(T0, "chat", "ancient", "ok", null));
        m.addTurn(steve, "Steve", new AgentMemory.Turn(T0 + 40 * 86_400_000L, "chat", "recent", "ok", null));
        assertEquals(1, m.prune(T0 + 45 * 86_400_000L, 30));
        assertEquals(List.of("recent"), m.turns(steve, 10).stream().map(AgentMemory.Turn::said).toList());
    }

    @Test
    void searchFiltersByKindPlaceAndWords() throws Exception {
        AgentMemory m = fresh();
        m.remember("", "animal", "three sheep in the barn", "world", 0, 64, 0, null, T0);
        m.remember("", "build", "barn roof is spruce", "world", 2, 70, 2, null, T0);
        m.remember("", "animal", "a wolf named Rex", "world_nether", 0, 64, 0, null, T0);
        assertEquals(1, m.search("barn", "animal", null, null, null, null, null, 0, 10).size());
        assertEquals(2, m.search(null, null, null, "world", 0, 64, 0, 16, 10).size());
        assertEquals(0, m.search("sheep wolf", null, null, null, null, null, null, 0, 10).size(), "all words must match");
        assertEquals(1, m.search("she", null, null, null, null, null, null, 0, 10).size(), "words match as prefixes");
        assertEquals(1, m.search("\"Rex\"*(", null, null, null, null, null, null, 0, 10).size(), "query syntax is plain text");
        assertEquals(2, m.search("animal", null, null, null, null, null, null, 0, 10).size(), "the kind is searchable");
        assertThrows(ToolError.class, () -> m.remember("", "nonsense", "x", null, null, null, null, null, T0));
    }

    @Test
    void memoryJsonIsImportedOnce() throws Exception {
        Files.writeString(dir.resolve("memory.json"), """
                {"version":1,"next_id":8,"notes":[
                  {"id":7,"at":1700000000000,"by":"Steve","kind":"animal","text":"Bessie the cow","world":"world","x":1,"y":64,"z":2}],
                 "players":{"%s":{"name":"Steve","turns":[
                  {"at":1700000000000,"via":"chat","said":"feed the cow","reply":"Done","did":"used wheat"},
                  {"at":1700000060000,"via":"command","said":"thanks","reply":"Any time"}]}}}
                """.formatted(steve));
        AgentMemory m = fresh();
        assertTrue(Files.exists(dir.resolve("memory.json.migrated")));
        assertFalse(Files.exists(dir.resolve("memory.json")));
        assertEquals(7, m.search("bessie", null, null, null, null, null, null, 0, 10).getFirst().id());
        List<AgentMemory.Turn> turns = m.turns(steve, 10);
        assertEquals(2, turns.size());
        String session = turns.getFirst().session();
        assertTrue(session != null && session.startsWith("s-"), "old exchanges become one session");

        AgentSessions sessions = new AgentSessions(Logger.getAnonymousLogger());
        assertEquals(List.of(session), sessions.open(open.getFirst()), "and it waits for a summary");
        assertEquals("migrated", sessions.get(session).endReason());
        assertEquals(2, sessions.get(session).turns());
    }

    @Test
    void aBrokenFileIsKeptAsideAndMemoryStartsEmpty() throws Exception {
        Files.writeString(dir.resolve("memory.json"), "{not json");
        AgentMemory m = fresh();
        assertEquals(0, m.noteCount());
        assertTrue(Files.exists(dir.resolve("memory.json.broken")));
    }
}
