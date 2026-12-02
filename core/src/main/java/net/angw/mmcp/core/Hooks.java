package net.angw.mmcp.core;

import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Protection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import net.angw.mmcp.api.BlockLogger;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.EntityHook;
import org.bukkit.Location;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

/**
 * Cross-module seams. Core and the agent body call these; modules and addons register them through AddonServices
 * (WorldGuard → {@link Protection}, CoreProtect → {@link BlockLogger}, MyPet → {@link EntityHook}).
 */
public final class Hooks {

    /** CoreProtect convention: non-player actors are prefixed with '#'. */
    public static final String MMCP_USER = BlockLogger.MMCP_USER;

    private record Owned<T>(String owner, T value) {}

    private final List<Owned<Protection>> protections = new CopyOnWriteArrayList<>();
    private final List<Owned<BlockLogger>> loggers = new CopyOnWriteArrayList<>();
    private record OwnedEntityHook(String owner, EntityHook hook) {}
    private final List<OwnedEntityHook> entityHooks = new CopyOnWriteArrayList<>();

    /** An addon's {@link EntityHook}; {@code owner} is its module key, dropped by {@link #removeEntityHooks}. */
    public void addEntityHook(String owner, EntityHook hook) {
        entityHooks.add(new OwnedEntityHook(owner, hook));
    }

    /** Drops everything {@code owner} (a module key) registered: entity hooks, protection checks, block loggers. */
    public void removeOwned(String owner) {
        entityHooks.removeIf(h -> h.owner().equals(owner));
        protections.removeIf(h -> h.owner().equals(owner));
        loggers.removeIf(h -> h.owner().equals(owner));
    }

    /**
     * What the entity hooks add about {@code e} (keys already in {@code into} are kept). A hook that throws is
     * skipped: a description is best effort. Main thread.
     */
    public void describeEntity(Entity e, Map<String, Object> into) {
        for (OwnedEntityHook h : entityHooks) {
            Map<String, Object> extra;
            try {
                extra = h.hook().describe(e);
            } catch (RuntimeException | LinkageError ex) {
                continue;
            }
            if (extra == null) continue;
            for (var en : extra.entrySet()) into.putIfAbsent(en.getKey(), en.getValue());
        }
    }

    /** The entity hooks' facts about {@code e} alone (empty when none knows it). Main thread. */
    public Map<String, Object> describeEntity(Entity e) {
        Map<String, Object> m = new LinkedHashMap<>();
        describeEntity(e, m);
        return m;
    }

    /**
     * Why an entity hook refuses {@code action} on {@code e} for {@code ctx}, or null. A hook that fails refuses:
     * its plugin's rule could not be checked. Main thread.
     */
    public String entityRefusal(Entity e, EntityHook.Action action, CallContext ctx) {
        for (OwnedEntityHook h : entityHooks) {
            try {
                String why = h.hook().refuse(e, action, ctx);
                if (why != null) return why;
            } catch (RuntimeException | LinkageError ex) {
                return "the " + h.owner() + " rule for this entity could not be checked (" + ex + ")";
            }
        }
        return null;
    }

    /** Throws FORBIDDEN when an entity hook refuses {@code action} on {@code e}. Main thread. */
    public void requireEntityAllowed(Entity e, EntityHook.Action action, CallContext ctx) {
        String why = entityRefusal(e, action, ctx);
        if (why != null) {
            throw new ToolError(ErrorCode.FORBIDDEN, action.name().toLowerCase() + " refused: " + why,
                    "The entity belongs to a plugin that does not allow this for this caller.",
                    Map.of("entity", e.getUniqueId().toString()));
        }
    }

    /** A module's protection check; dropped by {@link #removeOwned}. */
    public void addProtection(String owner, Protection p) {
        protections.add(new Owned<>(owner, p));
    }

    /** A module's block logger; dropped by {@link #removeOwned}. */
    public void addLogger(String owner, BlockLogger l) {
        loggers.add(new Owned<>(owner, l));
    }

    public List<String> protectionSources() {
        List<String> out = new ArrayList<>();
        for (Owned<Protection> p : protections) out.add(p.value().id());
        return out;
    }

    /** Throws FORBIDDEN (with the region ids) if any protection denies the action. */
    public void requireAllowed(Player actor, Location at, Protection.Action action) {
        for (Owned<Protection> o : protections) {
            Protection p = o.value();
            Protection.Verdict v;
            try {
                v = p.check(actor, at, action);
            } catch (LinkageError e) {
                throw new ToolError(ErrorCode.PLUGIN_INCOMPATIBLE,
                        "Protection check '" + p.id() + "' failed: " + e, "Refusing the action because protection could not be verified.");
            }
            if (!v.allowed()) {
                throw new ToolError(ErrorCode.FORBIDDEN,
                        action.name().toLowerCase() + " denied by " + v.source() + " at "
                                + at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ(),
                        "The body is not a member of the protecting region(s).",
                        Map.of("source", v.source(), "regions", v.regions()));
            }
        }
    }

    /** Whether any block logger (CoreProtect) is hooked in; lets bulk edits skip building log records. */
    public boolean hasBlockLoggers() {
        return !loggers.isEmpty();
    }

    public void logRemoval(String user, BlockState before) {
        for (Owned<BlockLogger> l : loggers) safe(() -> l.value().logRemoval(user, before));
    }

    public void logPlacement(String user, BlockState after) {
        for (Owned<BlockLogger> l : loggers) safe(() -> l.value().logPlacement(user, after));
    }

    public void logContainerTransaction(String user, Location at) {
        for (Owned<BlockLogger> l : loggers) safe(() -> l.value().logContainerTransaction(user, at));
    }

    public void logInteraction(String user, Location at) {
        for (Owned<BlockLogger> l : loggers) safe(() -> l.value().logInteraction(user, at));
    }

    private static void safe(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException | LinkageError ignored) {
            // logging is best effort
        }
    }
}
