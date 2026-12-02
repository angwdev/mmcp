package net.angw.mmcp.llm;

import java.util.concurrent.atomic.AtomicBoolean;

/** One LLM provider. {@link #run} executes a whole task (tool loop included) on the calling worker thread. */
interface Backend {

    /**
     * @param system stable instructions (identical across tasks, so providers can cache them)
     * @param user   the task with its per-request context
     */
    record Task(String id, String system, String user, ToolBridge tools, int maxTurns, long deadlineNanos,
                AtomicBoolean cancelled, Usage usage) {
        Task(String id, String system, String user, ToolBridge tools, int maxTurns, long deadlineNanos) {
            this(id, system, user, tools, maxTurns, deadlineNanos, new AtomicBoolean(), new Usage());
        }

        /**
         * Throws when the task was cancelled or ran out of time; call between model turns. The flag is what counts:
         * a blocking call inside a tool or an HTTP client may swallow the thread's interrupt.
         */
        void checkpoint() {
            if (cancelled.get() || Thread.currentThread().isInterrupted()) throw new Stopped("cancelled");
            if (System.nanoTime() > deadlineNanos) throw new Stopped("timed out");
        }
    }

    /**
     * Tokens spent so far, added after every model response. A task that stops early (timeout, cancel, API error)
     * still has what it spent here. Written and read on the task's worker thread.
     */
    final class Usage {
        int turns;
        long input, output, cacheRead, cacheWrite;

        void add(long in, long out, long read, long write) {
            turns++;
            input += in;
            output += out;
            cacheRead += read;
            cacheWrite += write;
        }

        Outcome outcome(String reply, String stop) {
            return new Outcome(reply, stop, turns, input, output, cacheRead, cacheWrite);
        }
    }

    record Outcome(String reply, String stop, int turns, long inputTokens, long outputTokens, long cacheReadTokens,
                   long cacheWriteTokens) {}

    final class Stopped extends RuntimeException {
        Stopped(String why) {
            super(why);
        }
    }

    Outcome run(Task task) throws Exception;

    /** A single answer without tools (session summaries). */
    record Completion(String text, long inputTokens, long outputTokens) {}

    /** One request without tools, with {@code model} instead of the task model. */
    Completion complete(String model, String system, String user, int maxTokens) throws Exception;

    /** Input tokens of the task's first request (tools + system + task), counted without running the model; -1 if unsupported. */
    default long countInputTokens(Task task) throws Exception {
        return -1;
    }

    /** A short, key-free description of an API failure for the requesting player. */
    String describeError(Exception e);

    void close();
}
