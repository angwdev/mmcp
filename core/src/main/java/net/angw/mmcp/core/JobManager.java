package net.angw.mmcp.core;

import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ErrorCode;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Long actions. A long tool waits up to {@code wait_seconds} for its job, then returns
 * {job_id, state}; {@code job_status} long-polls, {@code job_cancel} cancels. Every job has a
 * deadline, a progress watchdog and exactly one terminal state.
 */
public final class JobManager {

    public enum State {
        RUNNING, DONE, FAILED, CANCELLED, REPLACED, SERVER_STOPPING;

        public boolean terminal() {
            return this != RUNNING;
        }
    }

    public static final int DEFAULT_WAIT = 20;
    public static final int MAX_WAIT = 60;
    private static final long RETAIN_MS = 10 * 60_000L;
    private static final SecureRandom RANDOM = new SecureRandom();

    public final class Job {
        private final String id;
        private final String kind;
        private final String owner;
        private final String startedBy;
        private final long created;
        private final long deadline;
        private final long stallMs;
        private final Consumer<State> onStop;
        private volatile long lastProgress;
        private volatile State state = State.RUNNING;
        private volatile long finished;
        private volatile Map<String, Object> progress = Map.of();
        private volatile Map<String, Object> result;
        private volatile ToolError error;

        private Job(String kind, String owner, String startedBy, long timeoutMs, long stallMs, Consumer<State> onStop) {
            this.id = "job_" + Long.toHexString(RANDOM.nextLong() & 0xffffffffffL);
            this.kind = kind;
            this.owner = owner;
            this.startedBy = startedBy;
            this.created = clock.getAsLong();
            this.deadline = created + timeoutMs;
            this.stallMs = stallMs;
            this.onStop = onStop;
            this.lastProgress = created;
        }

        public String id() {
            return id;
        }

        public String owner() {
            return owner;
        }

        /** Who started the job ({@link #starter}); null when unknown (then only ADMIN may cancel it). */
        public String startedBy() {
            return startedBy;
        }

        public State state() {
            return state;
        }

        public boolean isRunning() {
            return state == State.RUNNING;
        }

        /** Report progress; also feeds the stall watchdog. */
        public void progress(Map<String, Object> p) {
            progress = p;
            lastProgress = clock.getAsLong();
        }

        /** Feed the watchdog without changing the progress snapshot. */
        public void heartbeat() {
            lastProgress = clock.getAsLong();
        }

        public boolean complete(Map<String, Object> r) {
            return finish(State.DONE, r, null);
        }

        public boolean fail(ToolError e) {
            return finish(State.FAILED, null, e);
        }

        public boolean fail(ToolError e, Map<String, Object> partial) {
            return finish(State.FAILED, partial, e);
        }

        boolean finish(State s, Map<String, Object> r, ToolError e) {
            synchronized (this) {
                if (state.terminal()) return false;
                // The state last: readers that do not take this lock (tick, describe) must never see a finished job
                // without its result and end time.
                result = r;
                error = e;
                finished = clock.getAsLong();
                state = s;
                notifyAll();
            }
            if (s != State.DONE && s != State.FAILED) fireStop(s);
            return true;
        }

        /** Tells the driver to stop. A failing hook must not disturb the caller: the job is terminal regardless. */
        private void fireStop(State s) {
            if (onStop == null) return;
            try {
                onStop.accept(s);
            } catch (RuntimeException | LinkageError ignored) {
                // nothing left to undo
            }
        }

        public Map<String, Object> describe() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("job_id", id);
            m.put("kind", kind);
            if (owner != null) m.put("owner", owner);
            m.put("state", state.name());
            m.put("elapsed_s", Math.round((((state.terminal() ? finished : clock.getAsLong()) - created)) / 100.0) / 10.0);
            if (!state.terminal() && !progress.isEmpty()) m.put("progress", progress);
            if (result != null) m.put("result", result);
            if (error != null) m.put("error", error.toMap());
            return m;
        }
    }

    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final LongSupplier clock;
    private volatile boolean stopping;

    public JobManager() {
        this(System::currentTimeMillis);
    }

    public JobManager(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * @param onStop called when the job ends other than DONE/FAILED (cancel, replace, deadline,
     *               stall, shutdown) so the driver can stop whatever it is doing
     */
    public Job start(String kind, String owner, long timeoutMs, long stallMs, Consumer<State> onStop) {
        return start(kind, owner, null, timeoutMs, stallMs, onStop);
    }

    /** @param startedBy the caller, as {@link #starter} gives it; job_cancel lets only that caller (or ADMIN) cancel it */
    public Job start(String kind, String owner, String startedBy, long timeoutMs, long stallMs, Consumer<State> onStop) {
        if (stopping) throw MainThread.stoppingError();
        Job j = new Job(kind, owner, startedBy, timeoutMs, stallMs, onStop);
        jobs.put(j.id, j);
        return j;
    }

    /** The caller a job belongs to: the token, and for an in-game task also the player it runs for. */
    public static String starter(net.angw.mmcp.api.CallContext ctx) {
        if (ctx == null || ctx.tokenId() == null) return null;
        return ctx.actor() == null ? ctx.tokenId() : ctx.tokenId() + "/" + ctx.actor();
    }

    public Job get(String id) {
        return jobs.get(id);
    }

    public int running() {
        int n = 0;
        for (Job j : jobs.values()) if (j.isRunning()) n++;
        return n;
    }

    public Collection<Job> all() {
        return List.copyOf(jobs.values());
    }

    /** Blocks the calling (handler) thread up to waitSeconds; returns the job description. */
    public Map<String, Object> await(Job j, int waitSeconds) throws InterruptedException {
        long until = clock.getAsLong() + TimeUnit.SECONDS.toMillis(Math.max(0, Math.min(MAX_WAIT, waitSeconds)));
        synchronized (j) {
            while (!j.state.terminal()) {
                long left = until - clock.getAsLong();
                if (left <= 0) break;
                j.wait(Math.min(left, 1000));
            }
        }
        return j.describe();
    }

    public boolean cancel(String id) {
        Job j = jobs.get(id);
        return j != null && j.finish(State.CANCELLED, null, null);
    }

    public void replace(Job j) {
        if (j != null) j.finish(State.REPLACED, null, null);
    }

    public void cancelAll(State why) {
        for (Job j : jobs.values()) {
            j.finish(why, null, why == State.SERVER_STOPPING ? MainThread.stoppingError() : null);
        }
    }

    /** Called once a second: deadlines, stalls, retention. */
    public void tick() {
        long now = clock.getAsLong();
        List<String> drop = new ArrayList<>();
        for (Job j : jobs.values()) {
            if (j.isRunning()) {
                if (now > j.deadline) {
                    boolean ended = j.finish(State.FAILED, null, new ToolError(ErrorCode.TIMEOUT_MAY_COMPLETE,
                            "The job hit its deadline and was stopped.", "Check the current state before retrying."));
                    if (ended) j.fireStop(State.FAILED);
                } else if (j.stallMs > 0 && now - j.lastProgress > j.stallMs) {
                    boolean ended = j.finish(State.FAILED, null, new ToolError(ErrorCode.INTERNAL,
                            "The job made no progress for " + j.stallMs / 1000 + " s and was stopped."));
                    if (ended) j.fireStop(State.FAILED);
                }
            } else if (now - j.finished > RETAIN_MS) {
                drop.add(j.id);
            }
        }
        drop.forEach(jobs::remove);
    }

    public void shutdown() {
        stopping = true;
        cancelAll(State.SERVER_STOPPING);
    }
}
