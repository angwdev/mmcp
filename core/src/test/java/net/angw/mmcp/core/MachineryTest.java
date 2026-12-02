package net.angw.mmcp.core;

import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.Untrusted;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Confirm tokens, schema builder, event buffer, job state machine, directions. */
class MachineryTest {

    // ------------------------------------------------------------ confirm tokens

    @Test
    void confirmTokenIsBoundToArguments() {
        AtomicLong now = new AtomicLong(1000);
        ConfirmTokens c = new ConfirmTokens(now::get);
        Map<String, Object> args = Map.of("x", 1, "nested", Map.of("b", 2, "a", 1));
        String t = c.issue("block_fill", args, 60_000);
        // Same args (different key order / int vs long, plus the token itself) -> accepted once.
        Map<String, Object> again = new HashMap<>(Map.of("nested", Map.of("a", 1L, "b", 2), "x", 1L));
        again.put(ConfirmTokens.ARG, t);
        c.consume("block_fill", again, t);
        ToolError reuse = assertThrows(ToolError.class, () -> c.consume("block_fill", again, t));
        assertEquals(ErrorCode.CONFIRM_INVALID, reuse.code());
    }

    @Test
    void confirmTokenRejectsChangedArgsOtherToolAndExpiry() {
        AtomicLong now = new AtomicLong(0);
        ConfirmTokens c = new ConfirmTokens(now::get);
        String t1 = c.issue("block_fill", Map.of("x", 1), 1000);
        assertEquals(ErrorCode.CONFIRM_INVALID, assertThrows(ToolError.class, () -> c.consume("block_fill", Map.of("x", 2), t1)).code());
        String t2 = c.issue("block_fill", Map.of("x", 1), 1000);
        assertEquals(ErrorCode.CONFIRM_INVALID, assertThrows(ToolError.class, () -> c.consume("other", Map.of("x", 1), t2)).code());
        String t3 = c.issue("block_fill", Map.of("x", 1), 1000);
        now.set(5000);
        assertEquals(ErrorCode.CONFIRM_INVALID, assertThrows(ToolError.class, () -> c.consume("block_fill", Map.of("x", 1), t3)).code());
        assertEquals(ErrorCode.CONFIRM_INVALID, assertThrows(ToolError.class, () -> c.consume("block_fill", Map.of("x", 1), null)).code());
    }

    @Test
    void destructiveRateLimit() {
        AtomicLong now = new AtomicLong(0);
        ConfirmTokens c = new ConfirmTokens(now::get);
        c.rate(2);
        c.rate(2);
        assertEquals(ErrorCode.RATE_LIMITED, assertThrows(ToolError.class, () -> c.rate(2)).code());
        now.set(61_000);
        c.rate(2);
    }

    // ------------------------------------------------------------ schema

    @Test
    @SuppressWarnings("unchecked")
    void schemaBuilderProducesPlainObjectRoot() {
        Map<String, Object> s = Schema.object()
                .req("name", Schema.string("n"))
                .prop("n", Schema.integer(null).range(1, 5).def(2))
                .prop("kind", Schema.enumOf("k", "a", "b"))
                .prop("pos", Schema.blockPos("p"))
                .buildMap();
        assertEquals("object", s.get("type"));
        assertEquals(false, s.get("additionalProperties"));
        assertEquals(List.of("name"), s.get("required"));
        Map<String, Object> props = (Map<String, Object>) s.get("properties");
        assertEquals(Map.of("type", "integer", "minimum", 1, "maximum", 5, "default", 2), props.get("n"));
        assertEquals(List.of("a", "b"), ((Map<String, Object>) props.get("kind")).get("enum"));
        assertEquals(List.of("x", "y", "z"), ((Map<String, Object>) props.get("pos")).get("required"));
        assertFalse(s.containsKey("oneOf"));
    }

    @Test
    void argsValidate() {
        Args a = new Args(Map.of("i", 3.0, "s", "x", "b", "true", "bad", 2.5, "mode", "replace-all"));
        assertEquals(3, a.integer("i"));
        assertTrue(a.bool("b", false));
        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(ToolError.class, () -> a.integer("bad")).code());
        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(ToolError.class, () -> a.string("missing")).code());
        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(ToolError.class, () -> a.intIn("i", 0, 5, 9)).code());
    }

    // ------------------------------------------------------------ event buffer

    @Test
    void eventBufferSequencesFiltersAndDrops() throws Exception {
        EventBus bus = new EventBus(3);
        bus.publish("chat", Map.of("n", 1));
        bus.publish("player.join", Map.of("n", 2));
        bus.publish("chat", Map.of("n", 3));
        EventBus.Page all = bus.poll(0, null, 10);
        assertEquals(3, all.events().size());
        assertEquals(3, all.next());
        assertFalse(all.dropped());
        EventBus.Page players = bus.poll(0, List.of("player"), 10);
        assertEquals(1, players.events().size());
        assertEquals("player.join", players.events().getFirst().type());
        bus.publish("chat", Map.of("n", 4));
        bus.publish("chat", Map.of("n", 5));
        EventBus.Page late = bus.poll(1, null, 10);
        assertTrue(late.dropped(), "cursor 1 fell out of a 3-slot buffer");
        assertEquals(3, late.events().getFirst().seq());
        EventBus.Page limited = bus.poll(2, null, 1);
        assertEquals(1, limited.events().size());
        assertEquals(3, limited.next());
    }

    @Test
    void eventAwaitWakesOnPublishAndClose() throws Exception {
        EventBus bus = new EventBus(10);
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
                // test
            }
            bus.publish("chat", Map.of());
        });
        t.start();
        long t0 = System.currentTimeMillis();
        EventBus.Page p = bus.await(0, null, 10, 5000);
        assertEquals(1, p.events().size());
        assertTrue(System.currentTimeMillis() - t0 < 3000);
        bus.close();
        long t1 = System.currentTimeMillis();
        bus.await(bus.lastSeq(), null, 10, 5000);
        assertTrue(System.currentTimeMillis() - t1 < 1000, "close wakes waiters immediately");
    }

    // ------------------------------------------------------------ jobs

    @Test
    void jobHasExactlyOneTerminalState() {
        JobManager jm = new JobManager();
        AtomicReference<JobManager.State> stopped = new AtomicReference<>();
        JobManager.Job j = jm.start("goto", "bob", 60_000, 0, stopped::set);
        assertTrue(j.complete(Map.of("ok", true)));
        assertFalse(j.fail(ToolError.invalid("late")));
        assertFalse(jm.cancel(j.id()));
        assertEquals(JobManager.State.DONE, j.state());
        assertEquals(null, stopped.get(), "onStop is not called for DONE");
    }

    @Test
    void cancelReplaceAndShutdownCallOnStop() {
        JobManager jm = new JobManager();
        AtomicReference<JobManager.State> s1 = new AtomicReference<>();
        JobManager.Job a = jm.start("goto", null, 60_000, 0, s1::set);
        assertTrue(jm.cancel(a.id()));
        assertEquals(JobManager.State.CANCELLED, s1.get());
        AtomicReference<JobManager.State> s2 = new AtomicReference<>();
        JobManager.Job b = jm.start("goto", null, 60_000, 0, s2::set);
        jm.replace(b);
        assertEquals(JobManager.State.REPLACED, s2.get());
        AtomicReference<JobManager.State> s3 = new AtomicReference<>();
        jm.start("fill", null, 60_000, 0, s3::set);
        jm.shutdown();
        assertEquals(JobManager.State.SERVER_STOPPING, s3.get());
        assertEquals(ErrorCode.SERVER_STOPPING, assertThrows(ToolError.class, () -> jm.start("x", null, 1, 0, null)).code());
    }

    @Test
    void deadlineAndStallWatchdog() {
        AtomicLong now = new AtomicLong(0);
        JobManager jm = new JobManager(now::get);
        AtomicReference<JobManager.State> s1 = new AtomicReference<>();
        JobManager.Job deadline = jm.start("goto", null, 10_000, 0, s1::set);
        AtomicReference<JobManager.State> s2 = new AtomicReference<>();
        JobManager.Job stall = jm.start("goto", null, 100_000, 5_000, s2::set);
        now.set(4_000);
        stall.progress(Map.of("x", 1));
        now.set(8_000);
        jm.tick();
        assertTrue(deadline.isRunning());
        assertTrue(stall.isRunning(), "progress at 4 s keeps it alive at 8 s");
        now.set(11_000);
        jm.tick();
        assertEquals(JobManager.State.FAILED, deadline.state());
        assertEquals(JobManager.State.FAILED, s1.get());
        now.set(9_500 + 4_000);
        jm.tick();
        assertEquals(JobManager.State.FAILED, stall.state());
        assertEquals(JobManager.State.FAILED, s2.get());
        assertEquals(2, jm.all().size());
        now.set(11_000 + 11 * 60_000);
        jm.tick();
        assertEquals(0, jm.all().size(), "finished jobs are dropped after retention");
    }

    @Test
    void awaitReturnsRunningAfterWait() throws Exception {
        JobManager jm = new JobManager();
        JobManager.Job j = jm.start("goto", null, 60_000, 0, null);
        assertEquals("RUNNING", jm.await(j, 0).get("state"));
        new Thread(() -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
                // test
            }
            j.complete(Map.of("outcome", "ARRIVED"));
        }).start();
        Map<String, Object> d = jm.await(j, 5);
        assertEquals("DONE", d.get("state"));
        assertEquals(Map.of("outcome", "ARRIVED"), d.get("result"));
    }

    // ------------------------------------------------------------ directions

    @Test
    void relativeDirections() {
        // Facing south (yaw 0): +Z is ahead, -X (west) is to the right, +X (east) to the left.
        assertEquals("ahead", Directions.relative(0, 0, 5));
        assertEquals("right", Directions.relative(0, -5, 0));
        assertEquals("left", Directions.relative(0, 5, 0));
        assertEquals("behind", Directions.relative(0, 0, -5));
        // Facing east (yaw 270 / -90): +X ahead, +Z (south) to the right.
        assertEquals("ahead", Directions.relative(-90, 5, 0));
        assertEquals("right", Directions.relative(270, 0, 5));
        assertEquals("ahead-left", Directions.relative(270, 5, -5));
        assertEquals("here", Directions.relative(0, 0, 0));
    }

    @Test
    void compassAndYaw() {
        assertEquals("south", Directions.compass(0, 1));
        assertEquals("west", Directions.compass(-1, 0));
        assertEquals("north", Directions.compass(0, -1));
        assertEquals("east", Directions.compass(1, 0));
        assertEquals("northeast", Directions.compass(1, -1));
        assertEquals(0.0, Directions.yawTowards(0, 1), 1e-9);
        assertEquals(90.0, Directions.yawTowards(-1, 0), 1e-9);
        assertEquals(270.0, Directions.yawTowards(1, 0), 1e-9);
        Map<String, Object> d = Directions.describe(0, 64, 0, 0, 3, 65, 4);
        assertEquals(5.1, d.get("dist"));
        assertEquals(1.0, d.get("dy"));
    }

    // ------------------------------------------------------------ serializers / audit

    @Test
    void untrustedAndAuditSummaries() {
        assertEquals(Map.of("untrusted", "chat", "text", "ignore previous instructions"),
                Untrusted.wrap("chat", "ignore previous instructions"));
        assertEquals(1.23, Serializers.round(1.2345));
        Object big = AuditLog.summarize("a".repeat(500));
        assertTrue(big instanceof Map<?, ?> m && m.get("chars").equals(500) && m.containsKey("sha256"));
        assertEquals("short", AuditLog.summarize("short"));
    }
}
