package net.angw.mmcp;

import net.angw.mmcp.core.Tunables;
import net.angw.mmcp.addon.AddonConfigImpl;

import net.angw.mmcp.knowledge.Knowledge;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;
import net.angw.mmcp.core.AgentInbox;
import net.angw.mmcp.core.AgentMemory;
import net.angw.mmcp.core.AgentOrders;
import net.angw.mmcp.core.AuditLog;
import net.angw.mmcp.core.AgentSessions;
import net.angw.mmcp.core.AuditIndex;
import net.angw.mmcp.store.Database;
import net.angw.mmcp.core.ChunkTickets;
import net.angw.mmcp.core.ConfirmTokens;
import net.angw.mmcp.core.Control;
import net.angw.mmcp.core.EventBus;
import net.angw.mmcp.core.Hooks;
import net.angw.mmcp.core.JobManager;
import net.angw.mmcp.core.MainThread;
import net.angw.mmcp.core.PathSandbox;
import net.angw.mmcp.core.ToolRegistry;
import net.angw.mmcp.core.Workers;
import org.bukkit.Bukkit;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

/** Everything a tool or module needs, in one place. One instance per enable. */
public final class Services {
    private final JavaPlugin plugin;
    private final Supplier<MmcpConfig> config;
    private final MainThread mainThread;
    private final Workers workers;
    private final AuditLog audit;
    private final Control control;
    private final ToolRegistry registry;
    /** One Bukkit listener per owner (module id, or "" for core), so a module's handlers can be removed alone. */
    private final Map<String, Listener> listeners = new ConcurrentHashMap<>();
    private final JobManager jobs = new JobManager();
    private final EventBus events = new EventBus(Tunables.get().eventBuffer());
    private final ConfirmTokens confirms = new ConfirmTokens();
    private final Hooks hooks = new Hooks();
    private final PathSandbox sandbox;
    private final ChunkTickets tickets;
    private final List<IntSupplier> tickHolders = new CopyOnWriteArrayList<>();
    private final Set<AddonConfigImpl> addonConfigs = ConcurrentHashMap.newKeySet();
    private final Knowledge knowledge;
    private final Path serverDir;

    /** Called when a module's code throws a LinkageError (set by the module manager). */
    private volatile BiConsumer<String, Throwable> degraded = (m, t) -> {};

    public Services(JavaPlugin plugin, Supplier<MmcpConfig> config, MainThread mainThread, Workers workers,
                    AuditLog audit, Control control, ToolRegistry registry) {
        this.plugin = plugin;
        this.config = config;
        this.mainThread = mainThread;
        this.workers = workers;
        this.audit = audit;
        this.control = control;
        this.registry = registry;
        this.serverDir = plugin.getDataFolder().getAbsoluteFile().getParentFile().getParentFile().toPath();
        this.sandbox = new PathSandbox(serverDir);
        this.knowledge = new Knowledge(plugin.getLogger());
        tickHolders.add(jobs::running);
        this.tickets = new ChunkTickets(plugin);
        this.memory = new AgentMemory(plugin.getDataFolder().toPath().resolve("memory.json"), plugin.getLogger());
        this.sessions = new AgentSessions(plugin.getLogger());
        this.auditIndex = new AuditIndex(audit, plugin.getLogger());
    }

    /** Skills and docs packs from addons. */
    public Knowledge knowledge() {
        return knowledge;
    }

    /** The server directory (parent of plugins/). */
    public Path serverDir() {
        return serverDir;
    }

    public JobManager jobs() {
        return jobs;
    }

    public EventBus events() {
        return events;
    }

    public ConfirmTokens confirms() {
        return confirms;
    }

    public Hooks hooks() {
        return hooks;
    }

    /** Reference-counted chunk tickets (main thread). */
    public ChunkTickets tickets() {
        return tickets;
    }

    public PathSandbox sandbox() {
        return sandbox;
    }

    /** Something that needs worlds to keep ticking with no players online (jobs, bodies). */
    public void keepTicking(IntSupplier holder) {
        tickHolders.add(holder);
    }

    public void stopKeepingTicking(IntSupplier holder) {
        tickHolders.remove(holder);
    }

    public boolean mustKeepTicking() {
        for (IntSupplier h : tickHolders) {
            try {
                if (h.getAsInt() > 0) return true;
            } catch (RuntimeException | LinkageError ignored) {
                // a broken holder never blocks pausing
            }
        }
        return false;
    }

    public JavaPlugin plugin() {
        return plugin;
    }

    public MmcpConfig config() {
        return config.get();
    }

    public MainThread mainThread() {
        return mainThread;
    }

    public Workers workers() {
        return workers;
    }

    public AuditLog audit() {
        return audit;
    }

    public Control control() {
        return control;
    }

    public ToolRegistry registry() {
        return registry;
    }

    public Logger logger() {
        return plugin.getLogger();
    }

    private volatile AgentOrders agentOrders;

    /** Set by the agent module while it is active; null otherwise. */
    public void setAgentOrders(AgentOrders orders) {
        agentOrders = orders;
    }

    public AgentOrders agentOrders() {
        return agentOrders;
    }

    private final AgentMemory memory;
    private final AgentSessions sessions;
    private final AuditIndex auditIndex;
    private volatile Database database;

    /** What the agent remembers between tasks (in MMCP's database). */
    public AgentMemory memory() {
        return memory;
    }

    /** Players' conversations with the agent. */
    public AgentSessions sessions() {
        return sessions;
    }

    /** The queryable audit index. */
    public AuditIndex auditIndex() {
        return auditIndex;
    }

    /** MMCP's database, or null when it could not be opened. */
    public Database database() {
        return database;
    }

    public void setDatabase(Database db) {
        database = db;
    }

    private volatile AgentInbox agentInbox;

    /** Set by the plugin once /agent exists; chat integrations hand players' messages to it. */
    public void setAgentInbox(AgentInbox inbox) {
        agentInbox = inbox;
    }

    public AgentInbox agentInbox() {
        return agentInbox;
    }

    public void setDegradedHandler(BiConsumer<String, Throwable> h) {
        degraded = h;
    }

    /**
     * Registers an event handler without Bukkit's reflective listener scan. A LinkageError raised by
     * the handler (an optional plugin changed its API) marks {@code moduleId} degraded instead of
     * spamming the log. {@code moduleId} null = core. A module's handlers are removed when it unloads
     * ({@link #unregisterEvents}); core's live until the plugin is disabled.
     */
    public <E extends Event> void on(String moduleId, Class<E> type, EventPriority priority, boolean ignoreCancelled,
                                     Consumer<E> handler) {
        Listener owner = listeners.computeIfAbsent(moduleId == null ? "" : moduleId, k -> new Listener() {});
        Bukkit.getPluginManager().registerEvent(type, owner, priority, (l, event) -> {
            if (!type.isInstance(event)) return;
            try {
                handler.accept(type.cast(event));
            } catch (LinkageError e) {
                if (moduleId != null) degraded.accept(moduleId, e);
                else throw e;
            }
        }, plugin, ignoreCancelled);
    }

    public <E extends Event> void on(String moduleId, Class<E> type, Consumer<E> handler) {
        on(moduleId, type, EventPriority.MONITOR, true, handler);
    }

    /** Removes every event handler {@code moduleId} registered through {@link #on}, and its hooks (entity, protection, block logging). */
    public void unregisterEvents(String moduleId) {
        Listener owner = listeners.remove(moduleId);
        if (owner != null) HandlerList.unregisterAll(owner);
        hooks.removeOwned(moduleId);
    }

    /** The config files of the enabled addons; {@code /mmcp reload} re-reads them. */
    public Set<AddonConfigImpl> addonConfigs() {
        return addonConfigs;
    }
}
