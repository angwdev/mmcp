package net.angw.mmcp.core;

import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ErrorCode;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/** WORKER context: blocking plugin APIs (CoreProtect, FAWE, LuckPerms loads). Never the main thread. */
public final class Workers {
    private final ExecutorService pool;
    private volatile boolean stopping;

    public Workers(ClassLoader loader, int threads) {
        AtomicInteger n = new AtomicInteger();
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "MMCP-worker-" + n.incrementAndGet());
            t.setDaemon(true);
            t.setContextClassLoader(loader);
            return t;
        };
        pool = Executors.newFixedThreadPool(threads, tf);
    }

    public ExecutorService executor() {
        return pool;
    }

    public <T> Future<T> submit(Callable<T> task) {
        if (stopping) throw MainThread.stoppingError();
        try {
            return pool.submit(task);
        } catch (RejectedExecutionException e) {
            throw MainThread.stoppingError(); // shut down between the check and the submit
        }
    }

    private static final int PENDING = 0, RUNNING = 1, ABANDONED = 2;

    /** Runs on a worker and waits up to timeoutMs on the calling (handler) thread. */
    public <T> T call(Callable<T> task, long timeoutMs) {
        // A task still queued when its caller gives up must not run later: the caller was told it timed out and may
        // have retried, which would apply a rollback or an edit twice.
        AtomicInteger state = new AtomicInteger(PENDING);
        Future<T> f = submit(() -> state.compareAndSet(PENDING, RUNNING) ? task.call() : null);
        try {
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            if (state.compareAndSet(PENDING, ABANDONED)) {
                throw new ToolError(ErrorCode.TIMEOUT_NOT_STARTED,
                        "No worker was free within " + timeoutMs + " ms; nothing was done.",
                        "Other long operations are still running; retry when they have finished (job_status).");
            }
            // Not cancelled: interrupting a rollback or a region save half-way is worse than letting it end.
            throw new ToolError(ErrorCode.TIMEOUT_MAY_COMPLETE,
                    "The operation did not finish within " + timeoutMs + " ms; it may still complete.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw MainThread.stoppingError();
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof ToolError te) throw te;
            if (c instanceof LinkageError le) throw le;
            if (c instanceof RuntimeException re) throw re;
            throw new ToolError(ErrorCode.INTERNAL, String.valueOf(c));
        }
    }

    /**
     * Stops taking work, lets what is queued or running finish for a few seconds (a body save, the end of a rollback),
     * and only then interrupts what is left.
     */
    public void shutdown() {
        stopping = true;
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) pool.shutdownNow();
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
