package net.angw.mmcp.core;

import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.CallContext;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.angw.mmcp.MmcpConfig;

/**
 * Holds every tool and dispatches calls. All policy is enforced here at call time, independent of
 * what the client was shown: disabled tools/modules, the configured max tier, the token's scope,
 * pause, shutdown, the long-poll cap. Handler failures map to stable error codes; a
 * {@link LinkageError} (plugin API changed underneath us) becomes PLUGIN_INCOMPATIBLE and marks
 * the owning module degraded.
 */
public final class ToolRegistry {

    /** Outcome of a dispatch: exactly one of result / error is non-null. */
    public record Outcome(ToolDef def, ToolResult result, ToolError error) {}

    public interface Listener {
        void toolsChanged(Collection<ToolDef> tools);
    }

    private final Map<String, ToolDef> tools = new ConcurrentSkipListMap<>();
    private final Supplier<MmcpConfig> config;
    private final Control control;
    private final MainThread mainThread;
    private final AuditLog audit;
    private final Logger logger;
    /** Long calls that change the world (fills, rollbacks, pastes, body trips) and long calls that only wait. */
    private final Semaphore longWork = new Semaphore(4);
    private final Semaphore longWaits = new Semaphore(16);
    private final Object batchLock = new Object();
    private int batchDepth;
    private boolean batchDirty;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private volatile BiConsumer<String, Throwable> degradedHandler = (m, t) -> {};
    private volatile BiConsumer<ToolDef, Map<String, Object>> sensitiveNotifier = (d, a) -> {};

    public ToolRegistry(Supplier<MmcpConfig> config, Control control, MainThread mainThread, AuditLog audit, Logger logger) {
        this.config = config;
        this.control = control;
        this.mainThread = mainThread;
        this.audit = audit;
        this.logger = logger;
    }

    public void onDegraded(BiConsumer<String, Throwable> handler) {
        degradedHandler = handler;
    }

    public void onSensitiveCall(BiConsumer<ToolDef, Map<String, Object>> notifier) {
        sensitiveNotifier = notifier;
    }

    public void addListener(Listener l) {
        listeners.add(l);
    }

    public void register(ToolDef def) {
        ToolDef prev = tools.putIfAbsent(def.name(), def);
        if (prev != null && prev != def) throw new IllegalStateException("duplicate tool " + def.name());
    }

    public void registerAll(Collection<ToolDef> defs) {
        for (ToolDef d : defs) register(d);
        fireChanged();
    }

    public void unregisterModule(String moduleId) {
        if (tools.values().removeIf(d -> moduleId.equals(d.module()))) fireChanged();
    }

    /**
     * Runs {@code changes} and tells the listeners once at the end, however many modules registered
     * or unregistered tools meanwhile. Every notice makes each connected client fetch the tool list again.
     */
    public void batch(Runnable changes) {
        synchronized (batchLock) {
            batchDepth++;
        }
        try {
            changes.run();
        } finally {
            boolean fire;
            synchronized (batchLock) {
                fire = --batchDepth == 0 && batchDirty;
                if (fire) batchDirty = false;
            }
            if (fire) fireChanged();
        }
    }

    public void fireChanged() {
        synchronized (batchLock) {
            if (batchDepth > 0) {
                batchDirty = true;
                return;
            }
        }
        Collection<ToolDef> snapshot = List.copyOf(tools.values());
        for (Listener l : listeners) {
            try {
                l.toolsChanged(snapshot);
            } catch (RuntimeException e) {
                logger.log(Level.WARNING, "tool listener failed", e);
            }
        }
    }

    public Collection<ToolDef> all() {
        return List.copyOf(tools.values());
    }

    public List<ToolDef> byModule(String moduleId) {
        List<ToolDef> out = new ArrayList<>();
        for (ToolDef d : tools.values()) {
            if (moduleId == null ? d.module() == null : moduleId.equals(d.module())) out.add(d);
        }
        return out;
    }

    private volatile Function<CallContext, Permissions.Grant> grants = ctx -> Permissions.Grant.NONE;

    /** How a call's roles are found (tokens' roles, players' mmcp.role.* permissions). */
    public void setGrants(Function<CallContext, Permissions.Grant> grants) {
        this.grants = grants;
    }

    /** Grants fixed for the life of one in-game task, by session id ("llm:<task>"). */
    private final Map<String, Permissions.Grant> pinned = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Fixes the roles of an in-game task at the moment it starts (server thread, player online), so the task keeps
     * exactly those limits if the player logs off, and no later lookup has to touch Bukkit from a worker thread.
     */
    public void pinGrant(String sessionId, Permissions.Grant grant) {
        pinned.put(sessionId, grant);
    }

    public void unpinGrant(String sessionId) {
        pinned.remove(sessionId);
    }

    public Permissions.Grant grantFor(CallContext ctx) {
        if (ctx != null && ctx.sessionId() != null && ctx.tokenId() != null && ctx.tokenId().startsWith("llm:")) {
            Permissions.Grant fixed = pinned.get(ctx.sessionId());
            if (fixed != null) return fixed;
        }
        try {
            return grants.apply(ctx);
        } catch (RuntimeException e) {
            logger.warning("Resolving roles failed: " + e);
            return Permissions.Grant.DENY_ALL;
        }
    }

    /** Whether the tool should be listed for a token of {@code scope} (no roles). */
    public boolean visible(ToolDef def, Effect scope) {
        return visible(def, scope, Permissions.Grant.NONE);
    }

    /** Whether the tool should be listed for a caller of {@code scope} holding {@code grant}. */
    public boolean visible(ToolDef def, Effect scope, Permissions.Grant grant) {
        MmcpConfig cfg = config.get();
        if (cfg.disabledTools().contains(def.name())) return false;
        if (def.module() != null && cfg.disabledModules().contains(def.module())) return false;
        if (!def.effect().atMost(cfg.maxEffect()) || !def.effect().atMost(scope)) return false;
        return grant.allowsTool(def.name(), def.effect());
    }

    /** Told of every call before it runs (tool name, caller); for progress shown to players. Never throws through. */
    private volatile java.util.function.BiConsumer<String, CallContext> callWatcher;

    public void watchCalls(java.util.function.BiConsumer<String, CallContext> w) {
        callWatcher = w;
    }

    public Outcome call(String name, Map<String, Object> rawArgs, CallContext ctx) {
        long start = System.nanoTime();
        ToolDef def = tools.get(name);
        var w = callWatcher;
        if (w != null && def != null) {
            try {
                w.accept(name, ctx);
            } catch (RuntimeException ignored) {
                // progress display is best effort
            }
        }
        Outcome out;
        if (def == null) {
            out = new Outcome(null, null, new ToolError(ErrorCode.NOT_FOUND, "Unknown tool '" + name + "'",
                    "Call mmcp_catalog to see available tools."));
        } else {
            out = dispatch(def, rawArgs, ctx);
        }
        return record(name, def, rawArgs, ctx, out, start);
    }

    /**
     * Records a call that its caller refused before it reached the tool (the in-game LLM validates
     * arguments itself; MCP clients are validated by the SDK), so the audit log still shows it.
     */
    public Outcome reject(String name, Map<String, Object> rawArgs, CallContext ctx, ToolError error) {
        ToolDef def = tools.get(name);
        return record(name, def, rawArgs, ctx, new Outcome(def, null, error), System.nanoTime());
    }

    private Outcome record(String name, ToolDef def, Map<String, Object> rawArgs, CallContext ctx, Outcome out, long start) {
        long ms = (System.nanoTime() - start) / 1_000_000;
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("tool", name);
        if (def != null) rec.put("effect", def.effect().name());
        rec.put("token", ctx.tokenId());
        Permissions.Grant grant = grantFor(ctx);
        if (grant.hasRoles()) rec.put("roles", grant.roles());
        rec.put("session", ctx.sessionId());
        if (ctx.clientName() != null && !ctx.clientName().isEmpty()) rec.put("client", ctx.clientName());
        rec.put("args", AuditLog.summarize(rawArgs == null ? Map.of() : rawArgs));
        rec.put("ok", out.error() == null);
        if (out.error() != null) rec.put("code", out.error().code().name());
        rec.put("ms", ms);
        audit.record("tool_call", rec);
        if (def != null && out.error() == null && def.effect().ordinal() >= Effect.DESTRUCTIVE.ordinal()) {
            try {
                sensitiveNotifier.accept(def, rawArgs == null ? Map.of() : rawArgs);
            } catch (RuntimeException ignored) {
                // notification is best effort
            }
        }
        return out;
    }

    private Outcome dispatch(ToolDef def, Map<String, Object> rawArgs, CallContext ctx) {
        MmcpConfig cfg = config.get();
        if (cfg.disabledTools().contains(def.name())
                || (def.module() != null && cfg.disabledModules().contains(def.module()))) {
            return fail(def, new ToolError(ErrorCode.TOOL_DISABLED, "Tool '" + def.name() + "' is disabled in MMCP's config."));
        }
        if (!def.effect().atMost(cfg.maxEffect())) {
            return fail(def, new ToolError(ErrorCode.TIER_DENIED,
                    def.name() + " is " + def.effect() + " but the server allows at most " + cfg.maxEffect() + ".",
                    "An operator can raise security.max-effect in plugins/MMCP/config.yml."));
        }
        if (!def.effect().atMost(ctx.scope())) {
            return fail(def, new ToolError(ErrorCode.TIER_DENIED,
                    def.name() + " is " + def.effect() + " but this token is limited to " + ctx.scope() + "."));
        }
        Permissions.Grant grant = grantFor(ctx);
        if (grant.hasRoles()) {
            if (!def.effect().atMost(grant.maxEffect())) {
                return fail(def, new ToolError(ErrorCode.TIER_DENIED, def.name() + " is " + def.effect() + " but the role(s) "
                        + grant.roles() + " allow at most " + grant.maxEffect() + "."));
            }
            if (!grant.allowsTool(def.name(), def.effect())) {
                return fail(def, new ToolError(ErrorCode.FORBIDDEN, def.name() + " (" + def.effect() + ") is not granted by the role(s) "
                        + grant.roles() + ".",
                        "An operator can add it to the role's tools in plugins/MMCP/config.yml (roles:)."));
            }
        }
        if (mainThread.isStopping()) return fail(def, MainThread.stoppingError());
        if (control.paused() && def.effect() != Effect.READ) {
            return fail(def, new ToolError(ErrorCode.PAUSED, "MMCP is paused by an operator; only READ tools are available.",
                    "Ask an operator to run /mmcp resume."));
        }
        // Clients parked in events_wait or job_status must not use up the slots for actual work.
        Semaphore permit = !def.longRunning() ? null : def.effect() == Effect.READ ? longWaits : longWork;
        if (permit != null && !permit.tryAcquire()) {
            return fail(def, new ToolError(ErrorCode.BUSY, "Too many long-running calls in flight; retry shortly."));
        }
        try {
            // Handlers that look at the caller's tier (two-step restores, "ADMIN only" branches) must see what the
            // roles allow, not the token's wider scope.
            CallContext eff = grant.hasRoles() && !ctx.scope().atMost(grant.maxEffect())
                    ? new CallContext(ctx.sessionId(), ctx.tokenId(), grant.maxEffect(), ctx.clientName(), ctx.progress(),
                            ctx.actor(), ctx.toolEffect())
                    : ctx;
            ToolResult r = def.handler().handle(new Args(rawArgs), eff.forTool(def.effect()));
            if (r == null) r = ToolResult.ok(null);
            return new Outcome(def, r, null);
        } catch (ToolError e) {
            return fail(def, e);
        } catch (LinkageError e) {
            String module = def.module();
            logger.log(Level.WARNING, "MMCP: " + def.name() + " hit an incompatible plugin API", e);
            if (module != null) degradedHandler.accept(module, e);
            return fail(def, new ToolError(ErrorCode.PLUGIN_INCOMPATIBLE,
                    "The installed plugin's API does not match what MMCP was built against (" + e.getClass().getSimpleName()
                            + ": " + e.getMessage() + ").",
                    module == null ? null : "Module '" + module + "' is now marked degraded; see mmcp_catalog."));
        } catch (InterruptedException e) {
            // A cancelled in-game task or a stopping server. Keep the flag: the caller's loop checks it to stop.
            Thread.currentThread().interrupt();
            return fail(def, new ToolError(ErrorCode.INTERNAL, "The call was interrupted (task cancelled or server stopping)."));
        } catch (Exception | AssertionError e) {
            logger.log(Level.WARNING, "MMCP: tool " + def.name() + " failed", e);
            return fail(def, new ToolError(ErrorCode.INTERNAL, e.getClass().getSimpleName() + ": " + e.getMessage()));
        } finally {
            if (permit != null) permit.release();
        }
    }

    private static Outcome fail(ToolDef def, ToolError e) {
        return new Outcome(def, null, e);
    }
}
