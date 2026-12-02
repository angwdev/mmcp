package net.angw.mmcp.llm;

import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.knowledge.Knowledge;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.angw.mmcp.core.AgentInbox;
import net.angw.mmcp.core.AgentMemory;
import net.angw.mmcp.core.AgentOrders;
import net.angw.mmcp.core.AgentSessions;
import net.angw.mmcp.core.AuditLog;
import net.angw.mmcp.core.EventBus;
import net.angw.mmcp.core.MainThread;
import net.angw.mmcp.core.ToolRegistry;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Runs in-game {@code /agent} tasks with an LLM: one task per body at a time, on worker threads, with
 * the tools of {@link ToolBridge}. Tasks are capped by turns, wall-clock time and a server-wide hourly limit.
 */
public final class LlmAgent {
    public record Started(boolean ok, String message) {}

    private record Running(String id, String player, String order, long startedMs, Future<?> future, AtomicBoolean cancelled,
                           UUID playerId, String body) {}

    /** Words a model replies with to say nothing (Hermes' silence tokens): nothing is sent to the player. */
    static boolean silent(String reply) {
        String t = reply == null ? "" : reply.strip().replace("[", "").replace("]", "").replace('_', ' ').toUpperCase(Locale.ROOT);
        return t.equals("SILENT") || t.equals("NO REPLY");
    }

    /**
     * Shows the asking player which tool their task is using (action bar). Local tasks call with the task's own
     * session; a remote model calls over its MCP connection, so while exactly one task runs its calls are that
     * task's.
     */
    private void showProgress(String tool, CallContext ctx) {
        if (!net.angw.mmcp.core.Tunables.get().showProgress() || running.isEmpty()) return;
        String sid = ctx.sessionId() == null ? "" : ctx.sessionId();
        Running target = null;
        List<Running> live = new ArrayList<>();
        for (Running r : running.values()) {
            if (r.future().isDone() || r.playerId() == null) continue;
            live.add(r);
            if (sid.equals("llm:" + r.id())) target = r;
        }
        if (target == null && !sid.startsWith("llm:") && live.size() == 1 && cfg.toolMode() == LlmConfig.ToolMode.REMOTE) target = live.getFirst();
        if (target == null) return;
        Running t = target;
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player p = Bukkit.getPlayer(t.playerId());
            if (p != null) p.sendActionBar(Component.text(t.body() + " · " + tool + "…", net.kyori.adventure.text.format.NamedTextColor.GRAY));
        });
    }

    /** An order that came while its body was busy; it starts when the body's task ends. */
    private record Waiting(UUID player, String body, List<String> bodies, String order, AgentInbox.Via via,
                           AgentSessions.Begin session, BiFunction<String, String, Component> render) {}

    /** Orders waiting per body, oldest first, at most one per player. Guarded by itself. */
    private final Map<String, java.util.LinkedHashMap<UUID, Waiting>> waiting = new java.util.HashMap<>();
    private static final int MAX_WAITING = 3;

    private final JavaPlugin plugin;
    private final ToolRegistry registry;
    private final EventBus events;
    private final AuditLog audit;
    private final Logger logger;
    private final String instructions;
    private final ExecutorService pool;
    private final Map<String, Running> running = new ConcurrentHashMap<>();
    private final Deque<Long> recentStarts = new ArrayDeque<>();

    private volatile LlmConfig cfg;
    private volatile Backend backend;
    private volatile String problem = "not configured";
    private volatile String lastUsage = "none yet";
    private final AtomicLong totalIn = new AtomicLong();
    private final AtomicLong totalOut = new AtomicLong();
    private final AtomicLong totalCacheRead = new AtomicLong();
    private final AtomicInteger tasksRun = new AtomicInteger();

    private final MainThread mainThread;
    private final Supplier<AgentOrders> orders;
    private final AgentMemory memory;
    private final AgentSessions sessions;
    /** Session summaries, one at a time, off the task threads. */
    private final ExecutorService summaries;

    private volatile Knowledge knowledge;

    /** Addon skills, for the skills block of the system prompt ({@code llm.skills}). */
    public void setKnowledge(Knowledge knowledge) {
        this.knowledge = knowledge;
    }

    public LlmAgent(JavaPlugin plugin, ToolRegistry registry, EventBus events, AuditLog audit, String instructions,
                    MainThread mainThread, Supplier<AgentOrders> orders, AgentMemory memory, AgentSessions sessions) {
        this.plugin = plugin;
        this.memory = memory;
        this.sessions = sessions;
        this.mainThread = mainThread;
        this.orders = orders;
        this.registry = registry;
        registry.watchCalls(this::showProgress);
        this.events = events;
        this.audit = audit;
        this.logger = plugin.getLogger();
        this.instructions = instructions;
        ClassLoader cl = plugin.getClass().getClassLoader();
        this.pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "MMCP-llm");
            t.setDaemon(true);
            t.setContextClassLoader(cl);
            return t;
        });
        this.summaries = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "MMCP-summary");
            t.setDaemon(true);
            t.setContextClassLoader(cl);
            return t;
        });
    }

    /** Applies a (re)loaded config. A changed config cancels running tasks and rebuilds the client. */
    public synchronized void configure(LlmConfig c) {
        if (c.equals(cfg)) return;
        cancelAll();
        closeBackend();
        cfg = c;
        String p = c.problem();
        if (p == null) {
            try {
                backend = c.provider() == LlmConfig.Provider.ANTHROPIC ? new AnthropicBackend(c) : new OpenAiBackend(c);
            } catch (RuntimeException | LinkageError e) {
                p = "could not start the " + c.provider().name().toLowerCase(Locale.ROOT) + " client: " + e.getMessage();
                logger.log(Level.WARNING, "MMCP: " + p, e);
            }
        }
        problem = p;
        if (p == null) {
            logger.info("In-game LLM ready: " + c.provider().name().toLowerCase(Locale.ROOT) + " " + c.model()
                    + (c.baseUrl().isEmpty() ? "" : " at " + c.baseUrl()) + ", tool mode " + c.toolMode().name().toLowerCase(Locale.ROOT));
        }
    }

    /** Null when tasks can run, else why not. */
    public String problem() {
        return problem;
    }

    /**
     * How a task is set up. {@link #CURRENT} is what /agent uses; {@link #LEGACY} is the first release
     * (full MMCP reference in the system prompt, no snapshot, the old tool list), kept for /mmcp bench.
     */
    record Profile(String name, boolean compactPrompt, boolean snapshot, List<String> toolsOverride) {}

    static final Profile CURRENT = new Profile("current", true, true, null);
    static final Profile LEGACY = new Profile("legacy", false, false, LlmConfig.LEGACY_TOOLS);

    /** What one task did, for the audit log, the requester and /mmcp bench. */
    record TaskResult(String id, String reply, String stop, int turns, long inputTokens, long outputTokens,
                      long cacheReadTokens, long cacheWriteTokens, List<String> calls, long ms) {}

    /**
     * Who asked, for memory. {@code id} is null for /mmcp bench, whose tasks neither see nor change memory;
     * {@code session} is null then and while sessions are off.
     */
    record Asker(UUID id, String name, String where, AgentMemory.Place place, AgentInbox.Via via,
                 AgentSessions.Begin session) {
        String sessionId() {
            return session == null ? null : session.id();
        }
    }

    /**
     * Main thread. Starts a task for {@code body}, or says why it can't. The answer goes to the player as
     * {@code render(body, reply)}. {@code session} ({@link AgentSessions#begin}, may be null) is finished here when
     * the task does not start, else when it ends.
     */
    public Started start(Player player, String body, List<String> bodies, String order, AgentInbox.Via via,
                         AgentSessions.Begin session, BiFunction<String, String, Component> render) {
        Started st;
        try {
            st = start0(player, body, bodies, order, via, session, render);
        } catch (RuntimeException e) {
            endSession(player.getUniqueId(), session);
            throw e;
        }
        if (!st.ok()) endSession(player.getUniqueId(), session);
        return st;
    }

    private void endSession(UUID player, AgentSessions.Begin session) {
        if (session != null) sessions.finish(player, session.id(), System.currentTimeMillis());
    }

    private Started start0(Player player, String body, List<String> bodies, String order, AgentInbox.Via via,
                           AgentSessions.Begin session, BiFunction<String, String, Component> render) {
        LlmConfig c = cfg;
        Backend b = backend;
        if (problem != null || b == null) return new Started(false, "The in-game LLM is off: " + problem + ".");
        String key = body.toLowerCase(Locale.ROOT);
        Running cur = running.get(key);
        if (cur != null && !cur.future().isDone() && net.angw.mmcp.core.Tunables.get().busyInterrupt()
                && player.getUniqueId().equals(cur.playerId())) {
            // Interrupt mode: the player's own new message replaces their running task, and the model is told what
            // was stopped, so "no, the other one" or "wait, also..." redirects the work instead of waiting behind it.
            cur.cancelled().set(true);
            cur.future().cancel(true);
            running.remove(key, cur);
            return start0(player, body, bodies, "(You stopped your previous task to send this; it was: \""
                    + clip(cur.order()) + "\". Check what it already did before redoing anything.)\n" + order,
                    via, session, render);
        }
        if (cur != null && !cur.future().isDone()) {
            // Waits instead of being lost: a player who adds to their order while it runs ("and also...") is common.
            Waiting prev;
            synchronized (waiting) {
                java.util.LinkedHashMap<UUID, Waiting> q = waiting.computeIfAbsent(key, k -> new java.util.LinkedHashMap<>());
                prev = q.remove(player.getUniqueId());
                if (q.size() >= MAX_WAITING) {
                    if (prev != null) q.put(prev.player(), prev);
                    return new Started(false, body + " is busy and " + q.size() + " orders are already waiting. Try again soon.");
                }
                q.put(player.getUniqueId(), new Waiting(player.getUniqueId(), body, bodies, order, via, session, render));
            }
            if (prev != null) endSession(prev.player(), prev.session());
            return new Started(true, body + " is busy with " + cur.player() + "'s task; your order runs after it"
                    + (prev != null ? " (it replaces your earlier waiting order)" : "") + ". /agent stop cancels both.");
        }
        synchronized (recentStarts) {
            long now = System.currentTimeMillis();
            while (!recentStarts.isEmpty() && now - recentStarts.peekFirst() > 3_600_000L) recentStarts.pollFirst();
            if (recentStarts.size() >= c.maxTasksPerHour()) {
                return new Started(false, "The hourly task limit (" + c.maxTasksPerHour() + ") is reached; try later.");
            }
            recentStarts.addLast(now);
        }
        String id = UUID.randomUUID().toString().substring(0, 8);
        Location l = player.getLocation();
        Asker asker = new Asker(player.getUniqueId(), player.getName(), describe(l), place(l), via, session);
        long startedMs = System.currentTimeMillis();
        // The player's roles as they are now, kept for the whole task: it must not gain anything when the player
        // logs off, and workers must not ask Bukkit for permissions.
        String grantKey = "llm:" + id;
        registry.pinGrant(grantKey, registry.grantFor(new CallContext(grantKey, "llm:" + asker.name(), c.maxEffect(), "mmcp-llm",
                CallContext.Progress.NONE, asker.id(), null)));
        AtomicBoolean cancelled = new AtomicBoolean();
        Future<?> f;
        try {
            f = pool.submit(() -> {
                try {
                    TaskResult r = execute(b, c, CURRENT, id, body, bodies, asker, order, startedMs, cancelled);
                    if (!silent(r.reply())) tell(asker.id(), render.apply(body, clip(r.reply())));
                } finally {
                    registry.unpinGrant(grantKey);
                    endSession(asker.id(), session);
                    startNext(key);
                }
            });
        } catch (RuntimeException e) {
            registry.unpinGrant(grantKey);
            throw e;
        }
        running.put(key, new Running(id, asker.name(), order, startedMs, f, cancelled, asker.id(), body));
        return new Started(true, body + " is on it.");
    }

    private static String describe(Location l) {
        return l.getWorld().getName() + " " + l.getBlockX() + " " + l.getBlockY() + " " + l.getBlockZ();
    }

    private static AgentMemory.Place place(Location l) {
        return l == null || l.getWorld() == null ? null
                : new AgentMemory.Place(l.getWorld().getName(), l.getBlockX(), l.getBlockY(), l.getBlockZ());
    }

    /** Worker thread: builds the task (snapshot included), runs it, records it. Never throws. */
    private TaskResult execute(Backend b, LlmConfig c, Profile p, String id, String body, List<String> bodies,
                               Asker asker, String order, long startedMs, AtomicBoolean cancelled) {
        String player = asker.name();
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("task", id);
        rec.put("player", player);
        if (asker.session() != null) rec.put("session", asker.sessionId());
        rec.put("body", body);
        rec.put("provider", c.provider().name().toLowerCase(Locale.ROOT));
        rec.put("model", c.model());
        rec.put("profile", p.name());
        rec.put("order", AuditLog.summarize(order));
        String reply;
        String stop;
        ToolBridge tools = new ToolBridge(registry, c, id, player, asker.id(), p.toolsOverride() == null ? c.tools() : p.toolsOverride());
        // What the model spent, whether the task finishes, times out, is cancelled or fails half-way.
        Backend.Usage used = new Backend.Usage();
        try {
            Backend.Task task = buildTask(c, p, id, body, bodies, asker, order, tools, cancelled, used);
            Backend.Outcome o = b.run(task);
            reply = o.reply().isEmpty() ? "Done." : o.reply();
            stop = o.stop();
        } catch (Backend.Stopped e) {
            reply = "Task " + e.getMessage() + ".";
            stop = e.getMessage();
        } catch (Exception e) {
            if (cancelled.get() || Thread.currentThread().isInterrupted() || e instanceof InterruptedException) {
                reply = "Task cancelled.";
                stop = "cancelled";
            } else {
                String why = b.describeError(e);
                reply = "I couldn't finish: " + why + ".";
                stop = "error";
                rec.put("error", why);
                logger.log(Level.WARNING, "MMCP: in-game task " + id + " failed: " + e);
            }
        } catch (LinkageError e) {
            reply = "I couldn't finish: the LLM library failed to load.";
            stop = "error";
            logger.log(Level.WARNING, "MMCP: in-game task " + id + " failed", e);
        } finally {
            running.computeIfPresent(body.toLowerCase(Locale.ROOT), (k, v) -> v.id().equals(id) ? null : v);
        }
        rec.put("turns", used.turns);
        rec.put("input_tokens", used.input);
        rec.put("output_tokens", used.output);
        rec.put("cache_read_tokens", used.cacheRead);
        rec.put("cache_write_tokens", used.cacheWrite);
        if (used.turns > 0) {
            totalIn.addAndGet(used.input + used.cacheRead + used.cacheWrite);
            totalOut.addAndGet(used.output);
            totalCacheRead.addAndGet(used.cacheRead);
            lastUsage = used.turns + " turns, " + (used.input + used.cacheRead + used.cacheWrite) + " in ("
                    + used.cacheRead + " cached) / " + used.output + " out" + (stop.equals("end_turn") ? "" : " (" + stop + ")");
        }
        tasksRun.incrementAndGet();
        long ms = System.currentTimeMillis() - startedMs;
        rec.put("stop", stop);
        rec.put("tool_calls", tools.calls().size());
        rec.put("ms", ms);
        remember(asker, order, reply, stop, tools, body, id);
        audit.record("llm_task", rec);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("body", body);
        ev.put("from", player);
        ev.put("task", id);
        if (asker.session() != null) ev.put("session", asker.sessionId());
        ev.put("stop", stop);
        events.publish("agent.task_done", ev);
        return new TaskResult(id, reply, stop, used.turns, used.input, used.output, used.cacheRead, used.cacheWrite,
                tools.calls(), ms);
    }

    private Backend.Task buildTask(LlmConfig c, Profile p, String id, String body, List<String> bodies, Asker asker,
                                   String order, ToolBridge tools, AtomicBoolean cancelled, Backend.Usage used) {
        Map<String, Object> snap = null;
        AgentMemory.Place bodyAt = null;
        boolean snapshot = p.snapshot() && c.snapshotRadius() > 0;
        boolean remembers = asker.id() != null && memory.enabled();
        AgentOrders o = orders.get();
        if (o != null && (snapshot || remembers)) {
            try {
                Object[] got = mainThread.call(() -> new Object[]{
                        snapshot ? o.snapshot(body, c.snapshotRadius(), asker.id()) : null, place(o.location(body))});
                @SuppressWarnings("unchecked")
                Map<String, Object> s0 = (Map<String, Object>) got[0];
                snap = s0;
                bodyAt = (AgentMemory.Place) got[1];
            } catch (RuntimeException e) {
                // no snapshot: the model will look itself
            }
        }
        String mem = "";
        if (remembers) {
            try {
                AgentSessions.Begin s = asker.session();
                List<AgentSessions.Summary> earlier = s == null ? List.of()
                        : sessions.summaries(asker.id(), sessions.settings().summariesInTask());
                mem = memory.promptBlock(new AgentMemory.Recall(asker.id(), asker.name(), asker.sessionId(),
                                s != null && s.fresh(), s == null ? null : s.previousEnded(), earlier),
                        Arrays.asList(bodyAt, asker.place()), System.currentTimeMillis());
            } catch (RuntimeException e) {
                logger.log(Level.WARNING, "MMCP: could not read the agent's memory for task " + id + ": " + e.getMessage());
            }
        }
        Knowledge k = knowledge;
        String system = Prompts.system(instructions, c.toolMode(), p.compactPrompt(), snap != null, memory.enabled())
                + (k == null ? "" : Prompts.skills(k.skills(), c.skills()));
        return new Backend.Task(id, system,
                Prompts.user(asker.name(), asker.where(), body, bodies, order, snap, c.snapshotRadius(), mem,
                        asker.via() == AgentInbox.Via.CHAT),
                tools, c.maxTurns(), System.nanoTime() + c.taskTimeoutSeconds() * 1_000_000_000L, cancelled, used);
    }

    /** Worker thread: the exchange goes into the player's conversation, and what the body changed into a note. */
    private void remember(Asker asker, String order, String reply, String stop, ToolBridge tools, String body, String task) {
        if (asker.id() == null || !memory.enabled() || !sessions.records(asker.sessionId())) return;
        try {
            long now = System.currentTimeMillis();
            Activity.Summary did = Activity.summarize(tools.log(), asker.place() == null ? null : asker.place().world());
            String said = order;
            String answer = "cancelled".equals(stop) ? reply + " (stopped by the player)" : reply;
            memory.addTurn(asker.id(), asker.name(), new AgentMemory.Turn(now,
                    asker.via().name().toLowerCase(Locale.ROOT), said, answer, did == null ? null : did.text(),
                    asker.sessionId()), task);
            if (did != null) {
                boolean at = did.world() != null;
                memory.remember(asker.name(), "activity", body + " for " + asker.name() + ": " + did.text(),
                        at ? did.world() : null, at ? did.x() : null, at ? did.y() : null, at ? did.z() : null, null, now);
            }
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "MMCP: could not record the task in the agent's memory", e);
        }
    }

    private static String clip(String reply) {
        return reply.length() > 1000 ? reply.substring(0, 1000) + "…" : reply;
    }

    /** The default look of an answer to /agent: "[Agent] text". */
    public static Component plainReply(String body, String text) {
        return Component.text("[" + body + "] ", NamedTextColor.AQUA).append(Component.text(text, NamedTextColor.WHITE));
    }

    private void tell(UUID playerId, Component message) {
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                Player p = Bukkit.getPlayer(playerId);
                if (p != null) p.sendMessage(message);
            });
        } catch (IllegalStateException | IllegalPluginAccessException ignored) {
            // plugin disabling
        }
    }

    // ------------------------------------------------------------------ session summaries

    /** Queues a summary of the closed session {@code id}. Any thread. */
    public void summarizeLater(String id) {
        try {
            summaries.execute(() -> {
                try {
                    summarize(id);
                } catch (RuntimeException e) {
                    logger.log(Level.WARNING, "MMCP: summarising session " + id + " failed", e);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // shutting down: the session stays pending and is summarised at the next start
        }
    }

    /** The model for summaries: agent.sessions.summary-model, or llm.model when that is empty or a Claude model on another provider. */
    static String summaryModel(LlmConfig c, AgentSessions.Settings s) {
        String m = s.summaryModel();
        if (m == null || m.isBlank()) return c.model();
        if (c.provider() != LlmConfig.Provider.ANTHROPIC && m.startsWith("claude-")) return c.model();
        return m;
    }

    private void summarize(String id) {
        long started = System.currentTimeMillis();
        AgentSessions.Summary s;
        UUID player;
        try {
            s = sessions.get(id);
            player = sessions.playerOf(id);
        } catch (RuntimeException e) {
            logger.warning("MMCP: could not read session " + id + " to summarise it: " + e.getMessage());
            return;
        }
        if (s == null || s.state() != null || s.ended() == null || player == null) return;
        List<AgentMemory.Turn> turns = memory.available() ? memory.sessionTurns(id, 1000) : List.of();
        if (turns.isEmpty()) {
            sessions.saveSummary(id, null, "empty", null);
            return;
        }
        AgentSessions.Settings set = sessions.settings();
        if (set.summaries() == AgentSessions.SummaryMode.OFF) {
            sessions.saveSummary(id, null, "off", null);
            return;
        }
        String name = memory.nameOf(player);
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("session", id);
        rec.put("player", name);
        rec.put("turns", turns.size());
        String text = null, state = "extractive", by = "mmcp";
        LlmConfig c = cfg;
        Backend b = backend;
        if (set.summaries() == AgentSessions.SummaryMode.LLM && problem == null && b != null && c != null
                && c.toolMode() == LlmConfig.ToolMode.LOCAL) {
            String model = summaryModel(c, set);
            rec.put("model", model);
            try {
                Backend.Completion done = b.complete(model, SessionSummary.SYSTEM, SessionSummary.prompt(name, turns),
                        SessionSummary.maxOutputTokens());
                rec.put("input_tokens", done.inputTokens());
                rec.put("output_tokens", done.outputTokens());
                if (!done.text().isBlank()) {
                    text = SessionSummary.clip(done.text());
                    state = "llm";
                    by = model;
                }
            } catch (Exception e) {
                rec.put("error", b.describeError(e));
                logger.warning("MMCP: summarising session " + id + " with " + model + " failed (" + b.describeError(e)
                        + "); using a plain summary");
            } catch (LinkageError e) {
                rec.put("error", "the LLM library failed to load");
            }
        }
        if (text == null) text = SessionSummary.extractive(name, turns);
        try {
            sessions.saveSummary(id, text, state, by);
        } catch (RuntimeException e) {
            logger.warning("MMCP: could not save the summary of session " + id + ": " + e.getMessage());
            return;
        }
        rec.put("mode", state);
        rec.put("ms", System.currentTimeMillis() - started);
        audit.record("llm_summary", rec);
    }

    // ------------------------------------------------------------------ /mmcp bench

    /** Main thread. Runs the benchmark suite with {@code profiles} on the first body; reports to {@code sender}. */
    public Started bench(CommandSender sender, List<String> profileNames) {
        LlmConfig c = cfg;
        Backend b = backend;
        if (problem != null || b == null) return new Started(false, "The in-game LLM is off: " + problem + ".");
        AgentOrders o = orders.get();
        if (o == null || o.bodies().isEmpty()) return new Started(false, "Spawn a body first (agent_spawn).");
        String body = o.bodies().getFirst();
        if (running.containsKey(body.toLowerCase(Locale.ROOT))) return new Started(false, body + " is busy; /agent stop first.");
        List<Profile> profiles = new ArrayList<>();
        for (String n : profileNames) {
            if (n.equals("legacy")) profiles.add(LEGACY);
            else if (n.equals("current")) profiles.add(CURRENT);
            else return new Started(false, "Unknown profile '" + n + "' (legacy, current).");
        }
        AtomicBoolean cancelled = new AtomicBoolean();
        Future<?> f = pool.submit(() -> new Bench(this, b, c, o, body, profiles, sender, cancelled).run());
        running.put(body.toLowerCase(Locale.ROOT),
                new Running("bench", sender.getName(), "benchmark", System.currentTimeMillis(), f, cancelled, null, body));
        return new Started(true, "Benchmark started on " + body + " (" + profiles.size() * Bench.CASES.size()
                + " tasks; this spends API tokens). Results follow here and in plugins/MMCP/bench/.");
    }

    /** For Bench: one task with a given profile, as the "benchmark" requester, standing at the body. */
    TaskResult benchTask(Backend b, LlmConfig c, Profile p, String body, List<String> bodies, String where, String order,
                         AtomicBoolean cancelled) {
        String id = "b" + UUID.randomUUID().toString().substring(0, 7);
        return execute(b, c, p, id, body, bodies, benchAsker(where), order, System.currentTimeMillis(), cancelled);
    }

    /** For Bench: the first request's input tokens with profile {@code p}, counted for free. */
    long benchPrefixTokens(Backend b, LlmConfig c, Profile p, String body, List<String> bodies, String where) throws Exception {
        ToolBridge tools = p.toolsOverride() == null ? new ToolBridge(registry, c, "count", "benchmark")
                : new ToolBridge(registry, c, "count", "benchmark", p.toolsOverride());
        return b.countInputTokens(buildTask(c, p, "count", body, bodies, benchAsker(where), "Look around.", tools, new AtomicBoolean(), new Backend.Usage()));
    }

    private static Asker benchAsker(String where) {
        return new Asker(null, "benchmark", where, null, AgentInbox.Via.COMMAND, null);
    }

    MainThread mainThread() {
        return mainThread;
    }

    JavaPlugin plugin() {
        return plugin;
    }

    void benchDone(String body) {
        running.computeIfPresent(body.toLowerCase(Locale.ROOT), (k, v) -> v.id().equals("bench") ? null : v);
    }

    /** Any thread: the body's task ended; its oldest waiting order (of a player still online) starts. */
    private void startNext(String key) {
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                while (true) {
                    Running cur = running.get(key);
                    if (cur != null && !cur.future().isDone()) return; // something else started meanwhile
                    Waiting w;
                    synchronized (waiting) {
                        java.util.LinkedHashMap<UUID, Waiting> q = waiting.get(key);
                        if (q == null || q.isEmpty()) return;
                        UUID first = q.keySet().iterator().next();
                        w = q.remove(first);
                    }
                    Player p = Bukkit.getPlayer(w.player());
                    if (p == null) {
                        endSession(w.player(), w.session());
                        continue;
                    }
                    Started st;
                    try {
                        st = start(p, w.body(), w.bodies(), w.order(), w.via(), w.session(), w.render());
                    } catch (RuntimeException e) {
                        logger.log(Level.WARNING, "MMCP: a waiting in-game order could not start: " + e);
                        continue;
                    }
                    if (!st.ok()) p.sendMessage(Component.text(st.message()));
                    return;
                }
            });
        } catch (IllegalStateException | IllegalPluginAccessException ignored) {
            // plugin disabling: the waiting orders go with it
        }
    }

    /** Drops the body's waiting orders (their sessions end). */
    private void dropWaiting(String key) {
        java.util.LinkedHashMap<UUID, Waiting> q;
        synchronized (waiting) {
            q = waiting.remove(key);
        }
        if (q != null) q.values().forEach(w -> endSession(w.player(), w.session()));
    }

    /** Cancels the body's running task and the orders waiting for it. Returns whether a task was running. */
    public boolean cancel(String body) {
        dropWaiting(body.toLowerCase(Locale.ROOT));
        Running r = running.remove(body.toLowerCase(Locale.ROOT));
        if (r == null || r.future().isDone()) return false;
        r.cancelled().set(true);
        r.future().cancel(true);
        return true;
    }

    public List<String> describeRunning() {
        List<String> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        running.forEach((body, r) -> {
            if (!r.future().isDone()) {
                out.add(body + ": " + r.player() + " — \"" + (r.order().length() > 60 ? r.order().substring(0, 60) + "…" : r.order())
                        + "\" (" + (now - r.startedMs()) / 1000 + " s)");
            }
        });
        return out;
    }

    /** Token usage: the last task and the total since the plugin started. */
    public String describeUsage() {
        long in = totalIn.get();
        long cached = totalCacheRead.get();
        return "last task " + lastUsage + "; since start " + tasksRun.get() + " tasks, " + in + " in ("
                + (in == 0 ? 0 : Math.round(100.0 * cached / in)) + "% cached) / " + totalOut.get() + " out";
    }

    public String describeConfig() {
        LlmConfig c = cfg;
        if (c == null) return "off";
        if (problem != null) return "off (" + problem + ")";
        return c.provider().name().toLowerCase(Locale.ROOT) + " " + c.model() + ", tool mode "
                + c.toolMode().name().toLowerCase(Locale.ROOT) + ", up to " + c.maxEffect();
    }

    private void cancelAll() {
        for (String body : List.copyOf(running.keySet())) cancel(body);
    }

    private void closeBackend() {
        Backend b = backend;
        backend = null;
        if (b != null) {
            try {
                b.close();
            } catch (RuntimeException | LinkageError ignored) {
                // best effort
            }
        }
    }

    public synchronized void shutdown() {
        cancelAll();
        summaries.shutdownNow();
        pool.shutdownNow();
        closeBackend();
    }
}
