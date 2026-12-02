package net.angw.mmcp.core;

import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ErrorCode;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import org.bukkit.Bukkit;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;

/**
 * One hop onto the server thread per call, with an honest timeout: a hop that never started
 * reports {@link ErrorCode#TIMEOUT_NOT_STARTED} (and is guaranteed not to run later), one that
 * started reports {@link ErrorCode#TIMEOUT_MAY_COMPLETE}. Never blocks the main thread itself.
 */
public final class MainThread {
    private static final int PENDING = 0, RUNNING = 1, DONE = 2, ABANDONED = 3;

    private final Plugin plugin;
    private final LongSupplier defaultTimeoutMs;
    private final Set<Hop<?>> inFlight = ConcurrentHashMap.newKeySet();
    private volatile boolean stopping;

    public MainThread(Plugin plugin, long defaultTimeoutMs) {
        this(plugin, () -> defaultTimeoutMs);
    }

    /** @param defaultTimeoutMs read on every call, so a config reload takes effect */
    public MainThread(Plugin plugin, LongSupplier defaultTimeoutMs) {
        this.plugin = plugin;
        this.defaultTimeoutMs = defaultTimeoutMs;
    }

    public <T> T call(Callable<T> task) {
        return call(task, defaultTimeoutMs.getAsLong());
    }

    public void run(Runnable task) {
        call(() -> {
            task.run();
            return null;
        });
    }

    public <T> T call(Callable<T> task, long timeoutMs) {
        if (Bukkit.isPrimaryThread()) {
            try {
                return task.call();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new ToolError(ErrorCode.INTERNAL, e.toString());
            }
        }
        if (stopping) throw stoppingError();
        Hop<T> hop = new Hop<>(task);
        inFlight.add(hop);
        try {
            try {
                Bukkit.getScheduler().runTask(plugin, hop);
            } catch (IllegalPluginAccessException e) {
                throw stoppingError();
            }
            return hop.future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            if (hop.state.compareAndSet(PENDING, ABANDONED)) {
                throw new ToolError(ErrorCode.TIMEOUT_NOT_STARTED,
                        "The server thread did not pick up the request within " + timeoutMs + " ms; nothing was done.",
                        "The server may be lagging; check server_status and retry.");
            }
            throw new ToolError(ErrorCode.TIMEOUT_MAY_COMPLETE,
                    "The action started on the server thread but did not finish within " + timeoutMs + " ms; it may still complete.",
                    "Re-read the affected state before retrying.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (!hop.state.compareAndSet(PENDING, ABANDONED)) {
                throw new ToolError(ErrorCode.TIMEOUT_MAY_COMPLETE,
                        "Interrupted while the action was running on the server thread; it may still complete.",
                        "Re-read the affected state before retrying.");
            }
            if (stopping) throw stoppingError();
            throw new ToolError(ErrorCode.TIMEOUT_NOT_STARTED, "Interrupted before the server thread picked up the request; nothing was done.");
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof ToolError te) throw te;
            if (c instanceof LinkageError le) throw le;
            if (c instanceof RuntimeException re) throw re;
            throw new ToolError(ErrorCode.INTERNAL, String.valueOf(c));
        } finally {
            inFlight.remove(hop);
        }
    }

    public boolean isStopping() {
        return stopping;
    }

    /** Fails every hop that has not completed with SERVER_STOPPING. Called first in onDisable. */
    public void shutdown() {
        stopping = true;
        for (Hop<?> h : inFlight) {
            // Only a hop that never started may be reported as "nothing was done".
            h.future.completeExceptionally(h.state.compareAndSet(PENDING, ABANDONED) ? stoppingError()
                    : new ToolError(ErrorCode.TIMEOUT_MAY_COMPLETE,
                            "The server is shutting down while the action was running; it may have completed."));
        }
    }

    public static ToolError stoppingError() {
        return new ToolError(ErrorCode.SERVER_STOPPING, "The server or MMCP is shutting down.");
    }

    private static final class Hop<T> implements Runnable {
        final Callable<T> task;
        final AtomicInteger state = new AtomicInteger(PENDING);
        final CompletableFuture<T> future = new CompletableFuture<>();

        Hop(Callable<T> task) {
            this.task = task;
        }

        @Override
        public void run() {
            if (!state.compareAndSet(PENDING, RUNNING)) return;
            try {
                future.complete(task.call());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            } finally {
                state.set(DONE);
            }
        }
    }
}
