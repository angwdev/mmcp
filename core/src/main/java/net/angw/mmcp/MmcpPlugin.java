package net.angw.mmcp;

import net.angw.mmcp.core.Tunables;
import org.bukkit.plugin.ServicePriority;
import net.angw.mmcp.api.MmcpApi;
import net.angw.mmcp.addon.AddonConfigImpl;
import net.angw.mmcp.addon.AddonHost;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import net.angw.mmcp.core.AuditLog;
import net.angw.mmcp.store.Database;
import net.angw.mmcp.store.SqliteDialect;
import java.sql.SQLException;
import net.angw.mmcp.core.Control;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.core.Permissions;
import net.angw.mmcp.core.JobManager;
import net.angw.mmcp.core.MainThread;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.core.ToolRegistry;
import net.angw.mmcp.core.Workers;
import net.angw.mmcp.llm.LlmAgent;
import net.angw.mmcp.module.ModuleManager;
import net.angw.mmcp.server.AuthFilter;
import net.angw.mmcp.server.McpHttpServer;
import net.angw.mmcp.server.McpTransport;
import net.angw.mmcp.server.TokenStore;
import net.angw.mmcp.tools.AuditTools;
import net.angw.mmcp.tools.BlockTools;
import net.angw.mmcp.tools.ChatTools;
import net.angw.mmcp.tools.CommandTools;
import net.angw.mmcp.tools.EntityTools;
import net.angw.mmcp.tools.EventTools;
import net.angw.mmcp.tools.FileTools;
import net.angw.mmcp.tools.InventoryTools;
import net.angw.mmcp.tools.JobTools;
import net.angw.mmcp.tools.KnowledgeTools;
import net.angw.mmcp.tools.MetaTools;
import net.angw.mmcp.tools.PlayerTools;
import net.angw.mmcp.tools.ScoreboardTools;
import net.angw.mmcp.tools.ServerTools;
import net.angw.mmcp.tools.WorldTools;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

public final class MmcpPlugin extends JavaPlugin {
    private volatile MmcpConfig config;
    private TokenStore tokens;
    private Services services;
    private ModuleManager modules;
    private McpTransport transport;
    private ExecutorService toolSync;
    private LlmAgent llm;
    private final List<Runnable> shutdownHooks = new ArrayList<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        upgradeConfig();
        String broken = configProblem();
        if (broken != null) {
            // Bukkit reads a broken file as "every setting at its default", which would undo a stricter setup
            // (a lower max-effect, an allowlist, roles). Until the file is fixed, only READ tools work.
            getLogger().severe("config.yml is not valid YAML (" + broken + "). MMCP starts limited to READ tools; fix the file and run /mmcp reload.");
            getConfig().set("security.max-effect", "READ");
        }
        Tunables.set(Tunables.from(getConfig()));
        config = MmcpConfig.from(getConfig(), getLogger());

        tokens = new TokenStore(getDataPath());
        try {
            tokens.load();
            if (tokens.skippedOnLoad() > 0) {
                getLogger().warning("tokens.yml: " + tokens.skippedOnLoad() + " entry(ies) have no usable sha256 and were skipped.");
            }
            // Only a file that really holds no entry gets a first token; one with damaged entries is left alone.
            if (tokens.isEmpty() && tokens.skippedOnLoad() == 0) {
                tokens.create(Effect.ADMIN, false);
                getLogger().info("Created the first MMCP bearer token; it was written to plugins/MMCP/token.txt (not logged).");
            }
        } catch (IOException e) {
            getLogger().log(Level.SEVERE, "Could not load or create tokens; the MCP endpoint will reject every request", e);
        }

        Control control = new Control(getDataPath(), getLogger());
        AuditLog audit = new AuditLog(getDataPath().resolve("audit"), getLogger());
        MainThread mainThread = new MainThread(this, () -> config.mainThreadTimeoutMs());
        Workers workers = new Workers(getClass().getClassLoader(), Tunables.get().workerThreads());
        ToolRegistry registry = new ToolRegistry(() -> config, control, mainThread, audit, getLogger());
        services = new Services(this, () -> config, mainThread, workers, audit, control, registry);
        modules = new ModuleManager(services, ModuleCatalog.descriptors());
        // Addons (separate plugins with depend: [MMCP]) find MMCP here and may register from their onEnable on.
        Bukkit.getServicesManager().register(MmcpApi.class, new AddonHost(modules), this, ServicePriority.Normal);
        registry.onSensitiveCall(this::notifyOps);
        registry.setGrants(this::grantFor);
        EventTools.listen(services);
        String instructions = loadInstructions();
        Database db = openDatabase();
        services.setDatabase(db);
        services.memory().apply(config.memory());
        services.memory().open(db);
        services.sessions().apply(config.sessions());
        List<String> pendingSummaries = services.sessions().open(db);
        services.auditIndex().open(db, config.storage().auditDays());
        llm = new LlmAgent(this, registry, services.events(), audit, instructions,
                mainThread, services::agentOrders, services.memory(), services.sessions());
        llm.configure(config.llm());
        services.sessions().onClosed(llm::summarizeLater);
        pendingSummaries.forEach(llm::summarizeLater);
        if (db != null) {
            // Quiet sessions close soon after the idle gap; the audit index follows the log; rows past their
            // retention are pruned (agent.sessions.check-every-seconds, audit.index-every-seconds, audit.prune-every-hours).
            long sweep = Tunables.get().sessionSweepSeconds() * 20L;
            long catchUp = Tunables.get().auditIndexEverySeconds() * 20L;
            Bukkit.getScheduler().runTaskTimerAsynchronously(this,
                    () -> services.sessions().sweep(System.currentTimeMillis()), sweep, sweep);
            Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> services.auditIndex().catchUp(), catchUp, catchUp);
            Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::pruneStorage, 600L, Tunables.get().auditPruneEveryHours() * 72_000L);
        }
        llm.setKnowledge(services.knowledge());

        AgentCommand agentCommand = new AgentCommand(this);
        services.setAgentInbox(agentCommand::submit);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS,
                event -> {
                    event.registrar().register(new MmcpCommand(this).build(), "Manage the MMCP server");
                    event.registrar().register(agentCommand.build(), "Give the agent body a task, or talk to it");
                });

        toolSync = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "MMCP-toolsync");
            t.setDaemon(true);
            t.setContextClassLoader(getClass().getClassLoader());
            return t;
        });
        quietLibraryLogging();
        McpHttpServer http = new McpHttpServer(() -> config, registry, new AuthFilter(tokens, () -> config, getLogger()),
                getPluginMeta().getVersion(), instructions, getLogger(), services.knowledge());
        try {
            http.start();
            transport = http;
            getLogger().info("MCP endpoint listening on " + http.endpoint());
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "Could not start the MCP endpoint on " + config.bind() + ":" + config.port(), e);
            http.stop();
        }
        // addTool/removeTool may block on session notifications: keep them off the main thread. Only the
        // newest tool list matters, so changes that pile up behind a slow sync collapse into one.
        AtomicReference<Collection<ToolDef>> pending = new AtomicReference<>();
        registry.addListener(all -> {
            if (toolSync.isShutdown()) return; // shutting down: no client will see the change
            pending.set(all);
            try {
                toolSync.execute(() -> {
                    Collection<ToolDef> latest = pending.getAndSet(null);
                    McpTransport t = transport;
                    if (latest != null && t != null) t.setTools(latest);
                });
            } catch (RejectedExecutionException ignored) {
                // raced with shutdown
            }
        });

        // Addon skills and docs become MCP prompts and resources; like tools, synced off the main thread.
        services.knowledge().onChange(() -> {
            if (toolSync.isShutdown()) return;
            try {
                toolSync.execute(() -> {
                    McpTransport t = transport;
                    if (t != null) t.syncKnowledge();
                });
            } catch (RejectedExecutionException ignored) {
                // raced with shutdown
            }
        });

        // Tools register one tick after startup, when every other plugin has enabled.
        Bukkit.getScheduler().runTask(this, () -> {
            List<ToolDef> core = new ArrayList<>();
            core.addAll(MetaTools.create(services, modules, () -> transport));
            core.addAll(ServerTools.create(services));
            core.addAll(CommandTools.create(services));
            core.addAll(JobTools.create(services));
            core.addAll(BlockTools.create(services));
            core.addAll(EventTools.create(services));
            core.addAll(WorldTools.create(services));
            core.add(net.angw.mmcp.tools.LocateTool.create(services));
            core.addAll(FileTools.create(services));
            core.addAll(EntityTools.create(services));
            core.addAll(PlayerTools.create(services));
            core.addAll(InventoryTools.create(services));
            core.addAll(ChatTools.create(services));
            core.addAll(ScoreboardTools.create(services));
            core.addAll(KnowledgeTools.create(services));
            core.addAll(AuditTools.create(services));
            registry.registerAll(core);
            modules.start();
            getLogger().info("MMCP ready: " + registry.all().size() + " tools");
        });

        // Paper's pause-when-empty stops world ticking with no players (spike S5): block it while a job
        // runs or a body exists. Also drives job deadlines and the stall watchdog.
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            updatePausing();
            services.jobs().tick();
        }, 20L, 20L);
        services.control().onPause(() -> services.jobs().cancelAll(JobManager.State.CANCELLED));
    }

    /**
     * The MCP SDK logs every client connect at INFO and every client-side argument mistake at WARN
     * (the client already receives that error); Jetty logs start/stop at INFO. Turn them down through
     * Paper's log4j, by reflection so there is no compile dependency. Best effort.
     */
    private void quietLibraryLogging() {
        try {
            ClassLoader cl = Bukkit.getServer().getClass().getClassLoader();
            Class<?> configurator = Class.forName("org.apache.logging.log4j.core.config.Configurator", true, cl);
            Class<?> level = Class.forName("org.apache.logging.log4j.Level", true, cl);
            var toLevel = level.getMethod("toLevel", String.class);
            var setLevel = configurator.getMethod("setLevel", String.class, level);
            setLevel.invoke(null, "io.modelcontextprotocol", toLevel.invoke(null, "WARN"));
            setLevel.invoke(null, "io.modelcontextprotocol.util.ToolInputValidator", toLevel.invoke(null, "ERROR"));
            setLevel.invoke(null, "org.eclipse.jetty", toLevel.invoke(null, "WARN"));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            getLogger().fine("could not adjust library log levels: " + e);
        }
    }

    private boolean pausingBlocked;

    private void updatePausing() {
        boolean block = services.mustKeepTicking();
        if (block != pausingBlocked) {
            pausingBlocked = block;
            Bukkit.getServer().allowPausing(this, !block);
        }
    }

    @Override
    public void onDisable() {
        // 0. in-game LLM tasks: cancel before their tool calls start failing
        if (llm != null) llm.shutdown();
        // 1. stopping: fail pending main-thread hops and jobs with SERVER_STOPPING, wake long-polls
        if (services != null) {
            services.mainThread().shutdown();
            services.jobs().shutdown();
            services.events().close();
        }
        for (Runnable r : shutdownHooks) {
            try {
                r.run();
            } catch (RuntimeException e) {
                getLogger().log(Level.WARNING, "shutdown hook failed", e);
            }
        }
        // 2. stop the HTTP endpoint (2 s stop timeout; never joins handler threads)
        if (toolSync != null) toolSync.shutdownNow(); // first, so no tool sync runs into a stopped endpoint
        if (transport != null) transport.stop();
        transport = null;
        // 3. modules (drop API handles, despawn bodies), workers, audit
        if (modules != null) modules.stop();
        if (services != null) services.tickets().releaseAll();
        if (services != null) {
            services.setAgentInbox(null);
            services.sessions().shutdown(System.currentTimeMillis());
            services.workers().shutdown();
            services.audit().close();
            services.auditIndex().catchUp();
            Database db = services.database();
            if (db != null) db.close();
        }
    }

    /**
     * Opens MMCP's database (storage section). Null when it cannot be opened: the agent then has no memory or
     * sessions and the audit index is off, but everything else works and the JSONL audit log is still written.
     */
    private Database openDatabase() {
        MmcpConfig.Storage st = config.storage();
        if (!st.type().equals("sqlite")) {
            getLogger().severe("config.yml storage.type '" + st.type() + "' is not supported yet (only sqlite); the agent's "
                    + "memory, sessions and the audit index are off until it is fixed and the server restarted.");
            return null;
        }
        Path file = getDataPath().resolve(st.file()).normalize();
        Database db;
        try {
            db = Database.open(new SqliteDialect(file), getLogger());
        } catch (SQLException | RuntimeException | LinkageError e) {
            getLogger().log(Level.SEVERE, "Could not open MMCP's database " + file + "; the agent's memory, sessions and the "
                    + "audit index are off", e);
            return null;
        }
        getLogger().info("Storage: SQLite at " + file + " (memory, sessions, audit index)");
        return db;
    }

    private void pruneStorage() {
        MmcpConfig.Storage st = config.storage();
        long now = System.currentTimeMillis();
        try {
            int turns = services.memory().available() ? services.memory().prune(now, st.exchangeDays()) : 0;
            int rows = services.auditIndex().prune(now);
            if (turns + rows > 0) {
                getLogger().info("Storage: removed " + turns + " exchange(s) older than " + st.exchangeDays() + " d and "
                        + rows + " audit index row(s) older than " + st.auditDays() + " d");
            }
        } catch (RuntimeException e) {
            getLogger().warning("Storage: pruning failed: " + e.getMessage());
        }
    }

    /** Re-reads tokens.yml (a token added or removed by hand applies at /mmcp reload). A broken file keeps the tokens in memory. */
    private void reloadTokens() {
        try {
            tokens.load();
            if (tokens.skippedOnLoad() > 0) {
                getLogger().warning("tokens.yml: " + tokens.skippedOnLoad() + " entry(ies) have no usable sha256 and were skipped.");
            }
        } catch (IOException e) {
            getLogger().warning("tokens.yml was not reloaded (the tokens in memory stay): " + e.getMessage());
        }
    }

    /** Adds settings from the bundled config.yml that the server's copy lacks. Returns what was added. */
    List<String> upgradeConfig() {
        try (InputStream in = getResource("config.yml")) {
            if (in == null) return List.of();
            ConfigUpgrader.Result r = ConfigUpgrader.upgrade(getDataPath().resolve("config.yml"),
                    new String(in.readAllBytes(), StandardCharsets.UTF_8), getLogger());
            if (r.changed()) {
                getLogger().info("config.yml upgraded to layout " + r.toVersion() + (r.added().isEmpty() ? "" : "; added " + String.join(", ", r.added()))
                        + ". Your values were kept; the previous file is " + r.backup().getFileName() + ".");
                reloadConfig();
            }
            return r.added();
        } catch (IOException | InvalidConfigurationException e) {
            getLogger().log(Level.WARNING, "Could not upgrade config.yml (it is used as is): " + e.getMessage());
            return List.of();
        }
    }

    /** Why config.yml cannot be read as YAML, or null when it can. */
    private String configProblem() {
        Path file = getDataPath().resolve("config.yml");
        if (!Files.exists(file)) return null;
        try {
            new YamlConfiguration().load(file.toFile());
            return null;
        } catch (IOException | InvalidConfigurationException e) {
            String msg = String.valueOf(e.getMessage()).strip();
            int nl = msg.indexOf('\n');
            return nl < 0 ? msg : msg.substring(0, nl);
        }
    }

    /**
     * Reloads config.yml. A file that is not valid YAML is refused and the running settings stay, since Bukkit would
     * read it as every setting at its default.
     *
     * @throws IllegalStateException with the reason when the file cannot be read
     */
    List<String> reloadMmcp() {
        String broken = configProblem();
        if (broken != null) throw new IllegalStateException(broken);
        List<String> added = upgradeConfig();
        reloadConfig();
        services.addonConfigs().forEach(AddonConfigImpl::load);
        reloadTokens();
        MmcpConfig previous = config;
        Tunables.set(Tunables.from(getConfig()));
        config = MmcpConfig.from(getConfig(), getLogger());
        // One tool-list notice for the reload: clients fetch the list again on every one.
        services.registry().batch(() -> {
            modules.reload();
            services.registry().fireChanged(); // tiers or disabled-tools may have changed even if no module did
        });
        services.memory().apply(config.memory());
        services.sessions().apply(config.sessions());
        services.auditIndex().retention(config.storage().auditDays());
        if (!config.storage().type().equals(previous.storage().type()) || !config.storage().file().equals(previous.storage().file())) {
            getLogger().warning("storage.type and storage.file take effect at the next restart.");
        }
        llm.configure(config.llm());
        return added;
    }

    public void addShutdownHook(Runnable r) {
        shutdownHooks.add(r);
    }

    private void notifyOps(ToolDef def, Map<String, Object> args) {
        if (!config.notifyOps()) return;
        Component msg = Component.text("[MMCP] ", NamedTextColor.AQUA)
                .append(Component.text(def.effect() + " tool ran: " + def.name(), NamedTextColor.YELLOW));
        Bukkit.getScheduler().runTask(this, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.hasPermission("mmcp.admin")) p.sendMessage(msg);
            }
        });
    }

    private String loadInstructions() {
        try (InputStream in = getResource("instructions.md")) {
            return in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    Services services() {
        return services;
    }

    ModuleManager modules() {
        return modules;
    }

    LlmAgent llm() {
        return llm;
    }

    McpTransport transport() {
        return transport;
    }

    /**
     * The roles behind a call: an MCP token's roles, or for an in-game task (/agent, token id "llm:<player>") the asking
     * player's mmcp.role.* permissions. No roles: {@link Permissions.Grant#NONE} (the tier model alone).
     */
    Permissions.Grant grantFor(CallContext ctx) {
        MmcpConfig c = config;
        String tid = ctx == null ? null : ctx.tokenId();
        if (tid == null || c == null) return Permissions.Grant.NONE;
        if (tid.startsWith("llm:")) {
            // /mmcp bench has no asking player and runs with llm.tools as the operator who started it.
            if (ctx.actor() == null || c.roles().isEmpty()) return Permissions.Grant.NONE;
            // A task's roles are read once, when it starts (LlmAgent.start pins them on the server thread). Anywhere
            // else, a player who cannot be asked right now gets nothing rather than "no limits".
            Player p = Bukkit.isPrimaryThread() ? Bukkit.getPlayer(ctx.actor()) : null;
            return p == null ? Permissions.Grant.DENY_ALL : Permissions.forPlayer(p, c.roles());
        }
        // A token revoked while its call is in flight must not turn into a caller without limits.
        return tokens.byId(tid).map(t -> Permissions.resolve(t.roles(), c.roles())).orElse(Permissions.Grant.DENY_ALL);
    }

    TokenStore tokens() {
        return tokens;
    }
}
