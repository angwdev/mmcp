package net.angw.mmcp.addon;

import java.nio.file.Path;
import java.util.logging.Logger;
import java.util.List;
import java.util.Map;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Addon;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.module.Module;
import org.bukkit.plugin.Plugin;

/** Runs an {@link Addon} (a bundled module or another plugin's addon) through the module machinery (states, degraded handling, reload, catalog). */
public final class AddonModule implements Module {
    private final Addon addon;
    private final Services services;
    private final String key;
    private final Plugin owner;
    private final Path dataDir;
    private AddonConfigImpl config;

    /**
     * @param owner   the plugin the addon runs under (MMCP itself for a bundled module)
     * @param dataDir the addon's folder for its own files
     */
    public AddonModule(Addon addon, Services services, String key, Plugin owner, Path dataDir) {
        this.addon = addon;
        this.services = services;
        this.key = key;
        this.owner = owner;
        this.dataDir = dataDir;
    }

    @Override
    public String id() {
        return key;
    }

    @Override
    public void probe() throws Exception {
        addon.probe();
    }

    @Override
    public void enable() throws Exception {
        Logger log = owner == services.plugin() ? new ModuleLogger(owner.getLogger(), addon.id()) : owner.getLogger();
        config = new AddonConfigImpl(owner, dataDir, log, owner != services.plugin());
        config.load();
        services.addonConfigs().add(config);
        addon.enable(new AddonServicesImpl(services, addon.id(), key, log, owner, dataDir, config));
    }

    @Override
    public List<ToolDef> tools() {
        return addon.tools();
    }

    @Override
    public void disable() {
        if (config != null) services.addonConfigs().remove(config);
        addon.disable();
    }

    @Override
    public Map<String, Object> status() {
        return addon.status();
    }
}
