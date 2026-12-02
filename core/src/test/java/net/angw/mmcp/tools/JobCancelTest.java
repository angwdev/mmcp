package net.angw.mmcp.tools;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.core.JobManager;
import org.junit.jupiter.api.Test;

/** job_cancel: only the caller that started a job, an ADMIN caller, or anyone for a body's action. */
class JobCancelTest {
    private static CallContext ctx(String token, Effect scope, UUID actor) {
        return new CallContext("s", token, scope, "test", CallContext.Progress.NONE, actor, Effect.WRITE);
    }

    @Test
    void onlyTheStarterOrAdminCancels() {
        JobManager jobs = new JobManager();
        CallContext alice = ctx("tok-a", Effect.WRITE, null);
        JobManager.Job fill = jobs.start("block_fill", null, JobManager.starter(alice), 60_000, 15_000, st -> {});
        assertTrue(JobTools.mayCancel(fill, alice));
        assertFalse(JobTools.mayCancel(fill, ctx("tok-b", Effect.WRITE, null)));
        assertFalse(JobTools.mayCancel(fill, ctx("tok-a", Effect.WRITE, UUID.randomUUID())), "an in-game task on the same token");
        assertTrue(JobTools.mayCancel(fill, ctx("tok-b", Effect.ADMIN, null)));
        // A job whose starter is unknown: ADMIN only.
        JobManager.Job old = jobs.start("block_fill", null, 60_000, 15_000, st -> {});
        assertFalse(JobTools.mayCancel(old, alice));
        // A body's action: agent_stop ends it for any caller that may drive the body.
        JobManager.Job walk = jobs.start("agent_goto", "Agent", JobManager.starter(alice), 60_000, 15_000, st -> {});
        assertTrue(JobTools.mayCancel(walk, ctx("tok-b", Effect.WRITE, null)));
        jobs.shutdown();
    }
}
