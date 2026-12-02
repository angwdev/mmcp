package net.angw.mmcp.module;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;
import net.angw.mmcp.Services;
import net.angw.mmcp.addon.AddonHost;
import net.angw.mmcp.addon.AddonModule;
import net.angw.mmcp.api.Addon;
import net.angw.mmcp.knowledge.Knowledge;
import net.angw.mmcp.api.ToolDef;
import org.bukkit.Bukkit;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;

/**
 * Loads modules by class-name string, only when every plugin they need is enabled, and unloads
 * them when one of those plugins disables. Nothing here references optional-plugin types. Two kinds share the
 * machinery: internal modules (the agent body) and addons registered by other plugins through
 * {@link net.angw.mmcp.api.MmcpApi}, MMCP's own integrations (the mmcp-modules plugins) included.
 */
public final class ModuleManager {

    public enum State { ACTIVE, DEGRADED, DISABLED_BY_CONFIG, PLUGIN_MISSING, WAITING, INCOMPATIBLE, REPLACED_BY_ADDON }

    /** Entry key and tool owner of an addon (module ids have no prefix). */
    public static String addonKey(String addonId) {
        return "addon:" + addonId;
    }

    /**
     * @param className  an internal {@link Module} taking {@link Services} (null for an addon)
     * @param waitEvent  fully-qualified event class of the first plugin that must fire before loading (e.g.
     *                   Citizens' CitizensEnableEvent), or null
     */
    public record Descriptor(String id, List<String> plugins, String className, String waitEvent) {
        public Descriptor(String id, String plugin, String className) {
            this(id, List.of(plugin), className, null);
        }
    }

    public static final class Entry {
        final Descriptor d;
        volatile State state = State.PLUGIN_MISSING;
        volatile String reason;
        volatile Module module;
        volatile boolean waitSatisfied;
        /** Set for addons: the addon and the plugin that registered it. */
        final Addon addon;
        final Plugin owner;
        /** For addons: the module ids it replaces, read once and cleaned (addon code is not asked again). */
        final List<String> replaces;
        /** For addons: why MMCP will not load it (API version, bad declaration), or null. Survives /mmcp reload. */
        final String refusal;

        Entry(Descriptor d) {
            this(d, null, null, List.of(), null);
        }

        Entry(Descriptor d, Addon addon, Plugin owner, List<String> replaces, String refusal) {
            this.d = d;
            this.addon = addon;
            this.owner = owner;
            this.replaces = replaces;
            this.refusal = refusal;
        }
    }

    /** Plugins MMCP knows but drives only through commands; hints are shown in mmcp_catalog. */
    public static final Map<String, List<String>> COMMAND_HINTS = Map.of(
            "sleep-most", List.of("/sleepmost version", "/sleepmost info", "/sleepmost reload"),
            "InventoryRollbackPlus", List.of("/irp restore <player>", "/irp forcebackup <all|player>", "/irp enable|disable"),
            "Jails", List.of("/jail <player> <jail> [time] [reason]", "/unjail <player>", "/jails list"),
            "PortalsProMax", List.of("/portals list", "/portals info <name>"));

    private final Services services;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    /** Hooked wait events → the plugin whose class loader the event class came from. */
    private final Map<String, String> waitEvents = new ConcurrentHashMap<>();
    private boolean started;

    public ModuleManager(Services services, List<Descriptor> descriptors) {
        this.services = services;
        for (Descriptor d : descriptors) entries.put(d.id(), new Entry(d));
        services.setDegradedHandler(this::markDegraded);
        services.registry().onDegraded(this::markDegraded);
    }

    /** Main thread. Loads every module whose plugins are enabled; hooks plugin enable/disable. */
    public void start() {
        for (Entry e : entries.values()) {
            if (e.d.waitEvent() != null) hookWaitEvent(e);
        }
        services.on(null, PluginEnableEvent.class, EventPriority.MONITOR, false, ev -> refresh());
        services.on(null, PluginDisableEvent.class, EventPriority.MONITOR, false, ev -> onPluginDisable(ev.getPlugin()));
        synchronized (this) {
            started = true;
        }
        refresh();
    }

    // ------------------------------------------------------------------ addons

    /**
     * Adds an addon (main thread). With {@code refusal} set it is only listed, as INCOMPATIBLE with that reason.
     * Registering the same id again from the same plugin replaces the earlier registration.
     */
    public synchronized void addAddon(Plugin owner, Addon addon, String refusal) {
        String key = addonKey(addon.id());
        Entry old = entries.get(key);
        if (old != null) {
            if (old.owner != owner) {
                services.logger().warning("Addon id '" + addon.id() + "' from " + owner.getName() + " is already registered by "
                        + old.owner.getName() + "; ignored.");
                return;
            }
            removeEntry(old);
        }
        // Addon code is asked for its declarations once, here; a broken answer makes the addon refused, not MMCP stuck.
        List<String> plugins = new ArrayList<>();
        List<String> replaces = new ArrayList<>();
        String ready = null;
        try {
            for (String p : addon.targetPlugins()) if (p != null && !p.isBlank()) plugins.add(p.strip());
            for (String r : addon.replaces()) if (r != null && !r.isBlank()) replaces.add(r.strip().toLowerCase(Locale.ROOT));
            ready = addon.readyEvent();
            if (ready != null && (ready.isBlank() || plugins.isEmpty())) ready = null; // needs a target plugin's loader
        } catch (RuntimeException | LinkageError ex) {
            if (refusal == null) refusal = "targetPlugins(), readyEvent() or replaces() failed: " + ex;
            replaces.clear();
            ready = null;
        }
        if (!plugins.contains(owner.getName())) plugins.add(owner.getName());
        Entry e = new Entry(new Descriptor(key, List.copyOf(plugins), null, ready == null ? null : ready.strip()),
                addon, owner, List.copyOf(replaces), refusal);
        entries.put(key, e);
        if (refusal != null) {
            e.state = State.INCOMPATIBLE;
            e.reason = refusal;
            services.logger().warning("Addon " + addon.id() + " (" + owner.getName() + ") not loaded: " + refusal);
            return;
        }
        if (started) {
            if (e.d.waitEvent() != null) hookWaitEvent(e);
            services.registry().batch(() -> tryLoad(e));
        }
    }

    /** Unloads and forgets an addon (main thread); modules it replaced come back. */
    public synchronized void removeAddon(Addon addon) {
        for (Entry e : List.copyOf(entries.values())) {
            if (e.addon == addon) removeEntry(e);
        }
    }

    private void removeEntry(Entry e) {
        services.registry().batch(() -> {
            unload(e, State.PLUGIN_MISSING, null);
            entries.remove(e.d.id());
            if (started && !Bukkit.isStopping()) refresh();
        });
    }

    /** The active addon entry that replaces module {@code id}, or null. */
    private Entry replacer(String id) {
        for (Entry x : entries.values()) {
            if (x.addon != null && (x.state == State.ACTIVE || x.state == State.DEGRADED)
                    && x.replaces.contains(id.toLowerCase(Locale.ROOT))) return x;
        }
        return null;
    }

    public synchronized void refresh() {
        services.registry().batch(() -> {
            // A wait event whose plugin was missing at start, or was reloaded since (new class loader, new event
            // class), is hooked here; the old hook would never fire again.
            for (Entry e : entries.values()) {
                if (e.d.waitEvent() != null && !waitEvents.containsKey(e.d.waitEvent())) hookWaitEvent(e);
            }
            for (Entry e : entries.values()) {
                if (e.state == State.ACTIVE || e.state == State.DEGRADED || e.state == State.INCOMPATIBLE) continue;
                tryLoad(e);
            }
        });
    }

    public synchronized void reload() {
        // One tool-list change for the whole reload, not one per module unloaded and loaded again.
        services.registry().batch(() -> {
            for (Entry e : entries.values()) unload(e, State.PLUGIN_MISSING, null);
            refresh();
        });
    }

    private void tryLoad(Entry e) {
        if (e.refusal != null) {
            // Refused when it registered (API version, bad declaration): a reload must not load it after all.
            e.state = State.INCOMPATIBLE;
            e.reason = e.refusal;
            return;
        }
        // Either list turns either kind off: MMCP's own integrations are addon plugins now, and configs from when
        // they were packed into MMCP.jar name them under disabled-modules.
        String plain = (e.addon != null ? e.addon.id() : e.d.id()).toLowerCase(Locale.ROOT);
        if (services.config().disabledModules().contains(plain)) {
            e.state = State.DISABLED_BY_CONFIG;
            e.reason = "listed in disabled-modules";
            return;
        }
        if (services.config().disabledAddons().contains(plain)) {
            e.state = State.DISABLED_BY_CONFIG;
            e.reason = "listed in disabled-addons";
            return;
        }
        if (e.addon == null) {
            Entry by = replacer(e.d.id());
            if (by != null) {
                e.state = State.REPLACED_BY_ADDON;
                e.reason = "replaced by addon " + by.addon.id();
                return;
            }
        }
        for (String p : e.d.plugins()) {
            Plugin pl = Bukkit.getPluginManager().getPlugin(p);
            if (pl == null || !pl.isEnabled()) {
                e.state = State.PLUGIN_MISSING;
                e.reason = p + " is not enabled";
                return;
            }
        }
        if (e.d.waitEvent() != null && !e.waitSatisfied) {
            e.state = State.WAITING;
            e.reason = "waiting for " + simple(e.d.waitEvent());
            return;
        }
        Module enabled = null;
        try {
            Module m;
            if (e.addon != null) {
                m = new AddonModule(e.addon, services, e.d.id(), e.owner, e.owner.getDataFolder().toPath());
            } else {
                Class<? extends Module> c = Class.forName(e.d.className(), true, getClass().getClassLoader())
                        .asSubclass(Module.class);
                m = c.getConstructor(Services.class).newInstance(services);
            }
            m.probe();
            // Built-ins this addon supersedes go now, so their tool names are free for its aliases; not before the
            // probe, so an addon that cannot work leaves them running. A later failure loads them again (fail()).
            for (String r : e.replaces) {
                Entry b = entries.get(r);
                if (b != null && b.addon == null && b.module != null) {
                    unload(b, State.REPLACED_BY_ADDON, "replaced by addon " + e.addon.id());
                }
            }
            enabled = m; // from here on a failure must undo what enable() hooked into the other plugin
            m.enable();
            List<ToolDef> owned = new ArrayList<>();
            for (ToolDef t : m.tools()) owned.add(t.withModule(e.d.id()));
            services.registry().registerAll(owned);
            e.module = m;
            e.state = State.ACTIVE;
            e.reason = null;
            if (e.addon != null) {
                Knowledge.Contribution k = services.knowledge().add(e.addon.id(), path -> e.owner.getResource(path));
                for (String r : e.replaces) {
                    Entry b = entries.get(r);
                    if (b != null && b.addon == null && b.state != State.ACTIVE) {
                        b.state = State.REPLACED_BY_ADDON;
                        b.reason = "replaced by addon " + e.addon.id();
                    }
                }
                services.logger().info("Addon " + e.addon.id() + " (" + e.owner.getName() + " " + e.owner.getPluginMeta().getVersion()
                        + ") active: " + owned.size() + " tools, " + k.skills().size() + " skills"
                        + (k.docsTitle() == null ? "" : ", " + k.docPages() + " doc pages"));
            } else {
                services.logger().info("Module " + e.d.id() + " active (" + owned.size() + " tools)");
            }
        } catch (LinkageError | Exception ex) {
            fail(e, ex, enabled);
        }
    }

    private void fail(Entry e, Throwable ex, Module enabled) {
        Throwable root = ex instanceof InvocationTargetException ite && ite.getCause() != null ? ite.getCause() : ex;
        e.state = State.INCOMPATIBLE;
        e.reason = root.getClass().getSimpleName() + ": " + root.getMessage();
        e.module = null;
        services.logger().log(Level.WARNING, (e.addon != null ? "Addon " + e.addon.id() : "Module " + e.d.id())
                + " not loaded: " + e.reason);
        if (e.addon != null) {
            services.knowledge().remove(e.addon.id());
            releaseReplaced(e);
        }
        if (enabled != null) {
            try {
                enabled.disable();
            } catch (RuntimeException | LinkageError t) {
                services.logger().log(Level.WARNING, "Module " + e.d.id() + " did not shut down cleanly: " + t);
            }
        }
        services.unregisterEvents(e.d.id());
        services.registry().unregisterModule(e.d.id());
        // The modules the failed addon had pushed aside are free again; nothing else would load them until the
        // next plugin-enable event.
        for (String r : e.replaces) {
            Entry b = entries.get(r);
            if (b != null && b.addon == null && b.module == null && b.state == State.PLUGIN_MISSING) tryLoad(b);
        }
    }

    private synchronized void onPluginDisable(Plugin p) {
        services.registry().batch(() -> {
            for (Entry e : List.copyOf(entries.values())) {
                if (e.addon != null && e.owner == p) {
                    // The addon's plugin is going away: forget the addon; it registers again when re-enabled.
                    unload(e, State.PLUGIN_MISSING, null);
                    entries.remove(e.d.id());
                } else if (e.d.plugins().contains(p.getName())) {
                    if (e.module != null) unload(e, State.PLUGIN_MISSING, p.getName() + " was disabled");
                    e.waitSatisfied = false;
                }
            }
            // Its event classes go with its class loader: hook the new ones when it comes back (refresh).
            for (Map.Entry<String, String> w : List.copyOf(waitEvents.entrySet())) {
                if (w.getValue().equalsIgnoreCase(p.getName())) {
                    services.unregisterEvents(waitListener(w.getKey()));
                    waitEvents.remove(w.getKey());
                }
            }
            if (started && !Bukkit.isStopping()) refresh(); // modules a departed addon replaced
        });
    }

    /** Built-ins an addon replaced may load again (on the next refresh). */
    private void releaseReplaced(Entry addonEntry) {
        for (String r : addonEntry.replaces) {
            Entry b = entries.get(r);
            if (b != null && b.addon == null && b.state == State.REPLACED_BY_ADDON) {
                b.state = State.PLUGIN_MISSING;
                b.reason = null;
            }
        }
    }

    private void unload(Entry e, State state, String reason) {
        services.registry().unregisterModule(e.d.id());
        Module m = e.module;
        e.module = null;
        if (m != null) {
            try {
                m.disable();
            } catch (RuntimeException | LinkageError t) {
                services.logger().log(Level.WARNING, "Module " + e.d.id() + " disable failed", t);
            }
        }
        services.unregisterEvents(e.d.id());
        e.state = state;
        e.reason = reason;
        if (e.addon != null && m != null) {
            services.knowledge().remove(e.addon.id());
            releaseReplaced(e);
        }
    }

    /** A module's code hit a LinkageError at runtime: keep it listed but flag it. */
    public synchronized void markDegraded(String id, Throwable t) {
        // Called from the thread of the failing tool call; entries is only safe to read under the lock.
        Entry e = entries.get(id);
        if (e == null || e.module == null || e.state == State.DEGRADED) return;
        e.state = State.DEGRADED;
        e.reason = t.getClass().getSimpleName() + ": " + t.getMessage();
        services.logger().warning("Module " + id + " degraded: " + e.reason);
    }

    @SuppressWarnings("unchecked")
    private void hookWaitEvent(Entry e) {
        String evName = e.d.waitEvent();
        if (waitEvents.containsKey(evName)) return;
        Plugin owner = e.d.plugins().isEmpty() ? null : Bukkit.getPluginManager().getPlugin(e.d.plugins().getFirst());
        if (owner == null || !owner.isEnabled()) return; // hooked by the refresh that follows its enable
        Class<? extends Event> type;
        try {
            type = (Class<? extends Event>) Class.forName(evName, false, owner.getClass().getClassLoader());
        } catch (ClassNotFoundException | LinkageError ex) {
            return;
        }
        waitEvents.put(evName, owner.getName());
        services.on(waitListener(evName), type, EventPriority.MONITOR, false, ev -> {
            for (Entry x : entries.values()) {
                if (evName.equals(x.d.waitEvent())) x.waitSatisfied = true;
            }
            refresh();
        });
        // The plugin may already have fired its enable event before we registered.
        for (Entry x : entries.values()) {
            if (evName.equals(x.d.waitEvent()) && alreadyReady(x)) x.waitSatisfied = true;
        }
    }

    private static String waitListener(String evName) {
        return "wait:" + evName;
    }

    /**
     * Citizens: whether CitizensEnableEvent has fired (NPCs loaded). Citizens sets its private {@code enabled} field
     * right after the event; without that field, a registry that exists after the first server tick counts (only
     * right at start-up: on a runtime reload the registry exists a tick before the NPCs are loaded).
     */
    private boolean alreadyReady(Entry e) {
        if (!e.d.plugins().contains("Citizens")) return false;
        Plugin p = Bukkit.getPluginManager().getPlugin("Citizens");
        if (p == null || !p.isEnabled()) return false;
        try {
            java.lang.reflect.Field f = p.getClass().getDeclaredField("enabled");
            if (f.getType() == boolean.class) {
                f.setAccessible(true);
                return f.getBoolean(p);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            // older or newer Citizens: fall back below
        }
        if (started) return false;
        try {
            Class<?> api = Class.forName("net.citizensnpcs.api.CitizensAPI", false, p.getClass().getClassLoader());
            Object reg = api.getMethod("getNPCRegistry").invoke(null);
            return reg != null && Bukkit.getServer().getCurrentTick() > 0;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
            return false;
        }
    }

    public List<Map<String, Object>> describe() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Entry e : entries.values()) {
            if (e.addon != null) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.d.id());
            m.put("plugins", e.d.plugins());
            m.put("state", e.state.name());
            if (e.reason != null) m.put("reason", e.reason);
            List<String> tools = services.registry().byModule(e.d.id()).stream().map(ToolDef::name).toList();
            if (!tools.isEmpty()) m.put("tools", tools);
            Module mod = e.module;
            if (mod != null) {
                try {
                    Map<String, Object> st = mod.status();
                    if (!st.isEmpty()) m.put("status", st);
                } catch (Throwable t) {
                    m.put("status_error", t.toString());
                }
            }
            out.add(m);
        }
        return out;
    }

    /** Skills, docs and warnings a module or addon contributed, for mmcp_catalog. */
    private void knowledgeInto(Map<String, Object> m, String id) {
        Knowledge.Contribution k = services.knowledge().contribution(id);
        if (k == null) return;
        if (!k.skills().isEmpty()) m.put("skills", k.skills());
        if (k.docsTitle() != null) m.put("docs", Map.of("title", k.docsTitle(), "pages", k.docPages(),
                "uri", Knowledge.DOCS_PREFIX + id + "/"));
        if (!k.warnings().isEmpty()) m.put("warnings", k.warnings());
    }

    /** Addons for mmcp_catalog: id, plugin and version, targets, state, tools, skills, docs, warnings. */
    public List<Map<String, Object>> describeAddons() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Entry e : entries.values()) {
            if (e.addon == null) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.addon.id());
            m.put("plugin", e.owner.getName());
            m.put("version", e.owner.getPluginMeta().getVersion());
            m.put("api_version", safe(e.addon::apiVersion));
            List<String> targets = e.d.plugins().stream().filter(p -> !p.equals(e.owner.getName())).toList();
            if (!targets.isEmpty()) m.put("targets", targets);
            if (!e.replaces.isEmpty()) m.put("replaces", e.replaces);
            m.put("state", e.state.name());
            if (e.reason != null) m.put("reason", e.reason);
            List<String> tools = services.registry().byModule(e.d.id()).stream().map(ToolDef::name).toList();
            if (!tools.isEmpty()) m.put("tools", tools);
            knowledgeInto(m, e.addon.id());
            Module mod = e.module;
            if (mod != null) {
                try {
                    Map<String, Object> st = mod.status();
                    if (!st.isEmpty()) m.put("status", st);
                } catch (Throwable t) {
                    m.put("status_error", t.toString());
                }
            }
            out.add(m);
        }
        return out;
    }

    private static String safe(Supplier<String> s) {
        try {
            return s.get();
        } catch (RuntimeException | LinkageError e) {
            return "?";
        }
    }

    public Module module(String id) {
        Entry e = entries.get(id);
        return e == null ? null : e.module;
    }

    public synchronized void stop() {
        for (Entry e : entries.values()) unload(e, State.PLUGIN_MISSING, "MMCP disabled");
    }

    private static String simple(String fqcn) {
        int i = fqcn.lastIndexOf('.');
        return i < 0 ? fqcn : fqcn.substring(i + 1);
    }
}
