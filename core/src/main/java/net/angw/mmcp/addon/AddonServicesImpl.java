package net.angw.mmcp.addon;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.angw.mmcp.api.AgentChannel;
import net.angw.mmcp.api.BlockLogger;
import net.angw.mmcp.api.Protection;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.Plugin;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.logging.Logger;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.AddonConfig;
import net.angw.mmcp.api.AddonServices;
import net.angw.mmcp.api.Backups;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Commands;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.EntityHook;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.core.BackupStore;
import net.angw.mmcp.core.CommandPolicy;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.core.TwoStep;
import net.angw.mmcp.tools.CommandTools;
import net.angw.mmcp.tools.InventoryTools;
import net.angw.mmcp.tools.PlayerTools;
import net.angw.mmcp.tools.Worlds;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.inventory.ItemStack;

/** The facade one addon gets over MMCP's services. Event handlers are registered under the addon's owner key. */
final class AddonServicesImpl implements AddonServices {
    private final Services s;
    private final String ownerKey;
    private final Logger logger;
    private final BackupStore backups;
    private final Commands commands;
    private final Plugin plugin;
    private final Path dataDir;
    private final AddonConfig config;

    AddonServicesImpl(Services s, String addonId, String ownerKey, Logger logger, Plugin plugin, Path dataDir, AddonConfig config) {
        this.s = s;
        this.ownerKey = ownerKey;
        this.logger = logger;
        this.plugin = plugin;
        this.dataDir = dataDir;
        this.config = config;
        this.backups = new BackupStore(s.serverDir(), s.plugin().getDataPath().resolve("backups"), addonId,
                () -> s.config().backupsKeep());
        this.commands = new CommandsImpl(s);
    }

    @Override
    public Logger logger() {
        return logger;
    }

    @Override
    public Plugin plugin() {
        return plugin;
    }

    @Override
    public Path dataDir() {
        try {
            return Files.createDirectories(dataDir);
        } catch (IOException e) {
            throw new UncheckedIOException("could not create " + dataDir, e);
        }
    }

    @Override
    public <T> T sync(Callable<T> task) {
        return s.mainThread().call(task);
    }

    @Override
    public <T> T sync(Callable<T> task, long timeoutMs) {
        return s.mainThread().call(task, timeoutMs);
    }

    @Override
    public <T> T async(Callable<T> task, long timeoutMs) {
        return s.workers().call(task, timeoutMs);
    }

    @Override
    public void publish(String type, Map<String, Object> data) {
        s.events().publish(type, data);
    }

    @Override
    public <E extends Event> void on(Class<E> type, Consumer<E> handler) {
        s.on(ownerKey, type, EventPriority.MONITOR, false, handler);
    }

    @Override
    public <E extends Event> void on(Class<E> type, EventPriority priority, boolean ignoreCancelled, Consumer<E> handler) {
        s.on(ownerKey, type, priority, ignoreCancelled, handler);
    }

    @Override
    public Schema.ObjectSchema withConfirm(Schema.ObjectSchema schema) {
        return TwoStep.schema(schema);
    }

    @Override
    public ToolDef.Handler twoStep(String tool, Preview preview, ToolDef.Handler execute) {
        return TwoStep.handler(s, tool, preview::preview, execute);
    }

    @Override
    public Backups backups() {
        return backups;
    }

    @Override
    public Commands commands() {
        return commands;
    }

    @Override
    public Player onlinePlayer(String nameOrUuid) {
        return PlayerTools.online(nameOrUuid);
    }

    @Override
    public OfflinePlayer player(String nameOrUuid) {
        return PlayerTools.resolve(nameOrUuid);
    }

    @Override
    public World world(String name) {
        return Worlds.world(name);
    }

    @Override
    public ItemStack parseItem(String spec, int amount) {
        return InventoryTools.parseItem(spec, amount);
    }

    @Override
    public Map<String, Object> describeItem(ItemStack item) {
        return Serializers.item(item);
    }

    @Override
    public void entityHook(EntityHook hook) {
        s.hooks().addEntityHook(ownerKey, hook);
    }

    @Override
    public void protection(Protection check) {
        s.hooks().addProtection(ownerKey, check);
    }

    @Override
    public void blockLogger(BlockLogger logger) {
        s.hooks().addLogger(ownerKey, logger);
    }

    @Override
    public int blockFillMax() {
        return s.config().blockFillMax();
    }

    @Override
    public AgentChannel agentChannel() {
        return new AgentChannelImpl(s);
    }

    /** The command policy for addons; {@link #run} only from an ADMIN tool. */
    static final class CommandsImpl implements Commands {
        private final Services s;

        CommandsImpl(Services s) {
            this.s = s;
        }

        private CommandPolicy policy() {
            return CommandTools.policy(s.config());
        }

        private static Decision of(CommandPolicy.Decision d) {
            return new Decision(d.allowed(), d.normalized(), d.reason());
        }

        /** The caller-less checks cannot apply roles: with roles configured they refuse rather than skip them. */
        private Decision rolesBlind(CommandPolicy.Decision d) {
            if (!d.allowed() || s.config().roles().isEmpty()) return of(d);
            return new Decision(false, d.normalized(), "this addon checks commands without saying who is asking, so roles "
                    + "cannot apply; update the addon (Commands.check with a CallContext)");
        }

        @Override
        @Deprecated
        public Decision check(String line) {
            return rolesBlind(policy().check(line));
        }

        @Override
        @Deprecated
        public Decision checkDeferred(String line, boolean asServer) {
            return rolesBlind(policy().checkDeferred(line, asServer));
        }

        @Override
        public Decision check(CallContext ctx, String line) {
            return of(CommandPolicy.limit(policy().check(line), s.registry().grantFor(ctx)));
        }

        @Override
        public Decision checkDeferred(CallContext ctx, String line, boolean asServer) {
            return of(CommandPolicy.limit(policy().checkDeferred(line, asServer), s.registry().grantFor(ctx)));
        }

        @Override
        public Map<String, Object> run(CallContext ctx, String line) throws Exception {
            if (ctx == null || ctx.toolEffect() != Effect.ADMIN) {
                throw new ToolError(ErrorCode.FORBIDDEN, "Only an ADMIN tool may run console commands.",
                        "This is a bug in the addon: a lower-tier tool tried to run a command.");
            }
            return CommandTools.runOne(s, ctx, line);
        }
    }

    @Override
    public AddonConfig config() {
        return config;
    }
}
