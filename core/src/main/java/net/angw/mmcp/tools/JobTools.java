package net.angw.mmcp.tools;

import net.angw.mmcp.core.Tunables;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.core.JobManager;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;

/** job_status / job_cancel, plus the shared wait helper for long tools. */
public final class JobTools {
    private JobTools() {}

    public static Schema waitSchema() {
        Tunables t = Tunables.get();
        return Schema.integer("Seconds to wait for completion before returning {job_id, state} (default "
                + t.jobDefaultWaitSeconds() + ", max " + t.jobMaxWaitSeconds() + ")").range(0, t.jobMaxWaitSeconds());
    }

    public static int waitSeconds(Args a) {
        return a.intIn("wait_seconds", Tunables.get().jobDefaultWaitSeconds(), 0, Tunables.get().jobMaxWaitSeconds());
    }

    /** Waits for the job up to wait_seconds and renders it. */
    public static ToolResult respond(Services s, JobManager.Job job, Args a) throws InterruptedException {
        Map<String, Object> d = s.jobs().await(job, waitSeconds(a));
        String state = String.valueOf(d.get("state"));
        String summary = "RUNNING".equals(state)
                ? "Still running — call job_status with job_id " + job.id() + " to keep waiting, or job_cancel."
                : null;
        return ToolResult.of(d, summary);
    }

    public static List<ToolDef> create(Services s) {
        List<ToolDef> out = new ArrayList<>();
        out.add(ToolDef.builder("job_status")
                .title("Job status")
                .description("""
                        Waits (long-poll, up to wait_seconds) for a long-running job and returns its state: RUNNING with \
                        progress, or a terminal DONE / FAILED / CANCELLED / REPLACED / SERVER_STOPPING with its result. \
                        Without job_id, lists recent jobs.""")
                .schema(Schema.object()
                        .prop("job_id", Schema.string("Job id returned by a long tool"))
                        .prop("wait_seconds", waitSchema()))
                .effect(Effect.READ)
                .longRunning()
                .handler((a, ctx) -> {
                    String id = a.optString("job_id", null);
                    if (id == null) {
                        List<Map<String, Object>> jobs = new ArrayList<>();
                        for (JobManager.Job j : s.jobs().all()) jobs.add(j.describe());
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("jobs", jobs);
                        return ToolResult.of(m);
                    }
                    JobManager.Job j = s.jobs().get(id);
                    if (j == null) throw ToolError.notFound("No job '" + id + "' (finished jobs are kept for 10 minutes).");
                    return respond(s, j, a);
                }));
        out.add(ToolDef.builder("job_cancel")
                .title("Cancel a job")
                .description("""
                        Cancels a running job (the action stops; anything already done stays done). Only the client \
                        that started a job can cancel it (ADMIN can cancel any); a body's action can also be ended \
                        by agent_stop.""")
                .schema(Schema.object().req("job_id", Schema.string("Job id")))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> {
                    String id = a.nonBlank("job_id");
                    JobManager.Job j = s.jobs().get(id);
                    if (j == null) throw ToolError.notFound("No job '" + id + "'");
                    if (!mayCancel(j, ctx)) {
                        throw new ToolError(ErrorCode.FORBIDDEN, "Job '" + id + "' was started by another client.",
                                "Only the client that started a job, or an ADMIN token, can cancel it.");
                    }
                    boolean cancelled = s.jobs().cancel(id);
                    Map<String, Object> m = new LinkedHashMap<>(j.describe());
                    m.put("cancelled", cancelled);
                    return ToolResult.of(m);
                }));
        return out;
    }

    /**
     * The caller that started the job, an ADMIN caller, or anyone for a body's action (agent_stop ends it for any
     * caller allowed to drive the body, so refusing here would only hide the shorter way).
     */
    static boolean mayCancel(JobManager.Job j, CallContext ctx) {
        if (ctx.scope() == Effect.ADMIN) return true;
        if (j.owner() != null) return true;
        String me = JobManager.starter(ctx);
        return me != null && me.equals(j.startedBy());
    }
}
