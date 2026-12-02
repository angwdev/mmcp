package net.angw.mmcp.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.logging.Logger;
import net.angw.mmcp.store.Database;
import net.angw.mmcp.store.SqliteDialect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AuditIndexTest {
    @TempDir
    Path dir;

    private final Logger log = Logger.getAnonymousLogger();
    private Database db;
    private AuditLog audit;
    private AuditIndex index;
    private Path today;

    @BeforeEach
    void setUp() throws Exception {
        db = Database.open(new SqliteDialect(dir.resolve("mmcp.db")), log);
        audit = new AuditLog(dir.resolve("audit"), log);
        index = new AuditIndex(audit, log);
        index.open(db, 90);
        Files.createDirectories(dir.resolve("audit"));
        today = dir.resolve("audit").resolve("audit-" + LocalDate.now(ZoneOffset.UTC) + ".jsonl");
    }

    @AfterEach
    void tearDown() {
        audit.close();
        db.close();
    }

    private void append(Path f, String text) throws Exception {
        Files.writeString(f, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static String now() {
        return Instant.now().toString();
    }

    private AuditIndex.Result all() {
        return index.query(new AuditIndex.Filter(null, null, null, null, null, null, null, null, null, null, 100, null));
    }

    @Test
    void linesAreIndexedOnceAndAHalfWrittenLineWaits() throws Exception {
        append(today, "{\"ts\":\"" + now() + "\",\"event\":\"tool_call\",\"tool\":\"block_get\",\"token\":\"t1\",\"client\":\"claude-code\","
                + "\"session\":\"mcp-abc\",\"args\":{},\"ok\":true,\"ms\":3}\n");
        append(today, "{\"ts\":\"" + now() + "\",\"event\":\"tool_call\",\"tool\":\"agent_goto\",\"token\":\"llm:Steve\","
                + "\"session\":\"llm:task1\",\"args\":{},\"ok\":false,\"code\":\"FORBIDDEN\",\"ms\":9}\n");
        append(today, "{\"ts\":\"" + now() + "\",\"event\":\"llm_task\",\"task\":\"task1\",\"player\":\"Steve\",\"session\":\"s-abc\","
                + "\"stop\":\"end_turn\",\"input_tokens\":100,\"output_tokens\":20,\"cache_read_tokens\":900,\"cache_write_tokens\":0,\"ms\":4000}\n");
        append(today, "{\"ts\":\"" + now() + "\",\"event\":\"tool_c"); // still being written
        assertEquals(3, index.catchUp());
        assertEquals(0, index.catchUp(), "nothing new, nothing repeated");

        AuditIndex.Result r = all();
        assertEquals(3, r.totals().rows());
        assertEquals(1, r.totals().tasks());
        assertEquals(2, r.totals().toolCalls());
        assertEquals(1, r.totals().failed());
        assertEquals(100, r.totals().inputTokens());
        assertEquals(900, r.totals().cacheReadTokens());

        append(today, "all\",\"tool\":\"x\",\"token\":\"t1\",\"ok\":true}\n");
        assertEquals(1, index.catchUp(), "the finished line is read");
    }

    @Test
    void filtersFollowPlayersTokensAndSessions() throws Exception {
        String t = now();
        append(today, """
                {"ts":"%1$s","event":"tool_call","tool":"block_get","token":"t1","session":"mcp-1","ok":true,"ms":1}
                {"ts":"%1$s","event":"tool_call","tool":"agent_goto","token":"llm:Steve","session":"llm:task1","ok":true,"ms":2}
                {"ts":"%1$s","event":"llm_task","task":"task1","player":"Steve","session":"s-one","stop":"end_turn","input_tokens":10,"output_tokens":5}
                {"ts":"%1$s","event":"llm_task","task":"task2","player":"Alex","session":"s-two","stop":"timed out","input_tokens":7,"output_tokens":1}
                {"ts":"%1$s","event":"llm_summary","session":"s-one","player":"Steve","mode":"llm","input_tokens":50,"output_tokens":30}
                {"ts":"%1$s","event":"token_created","by":"Admin","scope":"READ"}
                """.formatted(t));
        AuditIndex.Result steve = index.query(new AuditIndex.Filter("steve", null, null, null, null, null, null, null, null, null, 50, null));
        assertEquals(3, steve.totals().rows(), "the task, its tool call and the summary");
        AuditIndex.Result session = index.query(new AuditIndex.Filter(null, null, null, "s-one", null, null, null, null, null, null, 50, null));
        assertEquals(3, session.totals().rows(), "a session includes its tasks' tool calls");
        assertEquals(60, session.totals().inputTokens());
        AuditIndex.Result token = index.query(new AuditIndex.Filter(null, null, "t1", null, null, null, null, null, null, null, 50, null));
        assertEquals("mcp-1", token.rows().getFirst().mcpSession());
        AuditIndex.Result failed = index.query(new AuditIndex.Filter(null, null, null, null, null, "llm_task", null, false, null, null, 50, null));
        assertEquals("Alex", failed.rows().getFirst().player());
        AuditIndex.Result byPlayer = index.query(new AuditIndex.Filter(null, null, null, null, null, null, null, null, null, null, 0, "player"));
        assertEquals(0, byPlayer.rows().size());
        assertEquals("Steve", byPlayer.groups().getFirst().key());
        assertEquals(3, byPlayer.groups().getFirst().totals().rows());
        AuditIndex.Result byDay = index.query(new AuditIndex.Filter(null, null, null, null, null, null, null, null, null, null, 0, "day"));
        assertEquals(LocalDate.now(ZoneOffset.UTC).toString(), byDay.groups().getFirst().key());
        assertEquals("Admin", index.query(new AuditIndex.Filter(null, null, null, null, null, "token_created", null, null, null, null, 5, null))
                .rows().getFirst().player());
    }

    @Test
    void filesPastTheRetentionAreSkippedAndOldRowsPruned() throws Exception {
        Path old = dir.resolve("audit").resolve("audit-" + LocalDate.now(ZoneOffset.UTC).minusDays(200) + ".jsonl");
        append(old, "{\"ts\":\"" + Instant.now().minusSeconds(200 * 86400L) + "\",\"event\":\"tool_call\",\"tool\":\"x\",\"ok\":true}\n");
        Path recent = dir.resolve("audit").resolve("audit-" + LocalDate.now(ZoneOffset.UTC).minusDays(10) + ".jsonl");
        append(recent, "{\"ts\":\"" + Instant.now().minusSeconds(10 * 86400L) + "\",\"event\":\"tool_call\",\"tool\":\"y\",\"ok\":true}\n");
        assertEquals(1, index.catchUp());
        index.retention(5);
        assertEquals(1, index.prune(System.currentTimeMillis()));
        assertEquals(0, all().totals().rows());
    }

    @Test
    void junkLinesAreSkipped() {
        assertNull(AuditIndex.parse("not json"));
        assertNull(AuditIndex.parse("{\"event\":\"x\"}"));
        assertEquals("ok", AuditIndex.parse("{\"ts\":\"2026-12-01T00:00:00Z\",\"event\":\"tool_call\",\"ok\":true}").outcome());
    }

    @Test
    void timesParse() {
        long now = 1_000_000_000_000L;
        assertEquals(now - 7 * 86_400_000L, AuditIndex.parseTime("7d", now));
        assertEquals(now - 30 * 60_000L, AuditIndex.parseTime("30m", now));
        assertEquals(Instant.parse("2026-12-01T00:00:00Z").toEpochMilli(), AuditIndex.parseTime("2026-12-01", now));
        assertThrows(IllegalArgumentException.class, () -> AuditIndex.parseTime("yesterday", now));
        assertTrue(List.of("player", "day").stream().allMatch(AuditIndex.GROUPS::contains));
    }
}
