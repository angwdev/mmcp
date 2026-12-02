package net.angw.mmcp.addon.example;

import net.angw.mmcp.api.MmcpApi;
import org.bukkit.plugin.java.JavaPlugin;

/** The addon's plugin: registers the addon with MMCP. MMCP removes it again when this plugin disables. */
public final class ExamplePlugin extends JavaPlugin {
    @Override
    public void onEnable() {
        MmcpApi.get().register(this, new ExampleAddon());
    }
}
