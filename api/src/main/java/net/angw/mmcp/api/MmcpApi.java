package net.angw.mmcp.api;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;

/**
 * MMCP's addon entry point, registered in Bukkit's {@code ServicesManager}. An addon is its own plugin with
 * {@code depend: [MMCP, <TargetPlugin>]}; in {@code onEnable} it calls
 * <pre>{@code MmcpApi.get().register(this, new MyAddon());}</pre>
 * Registration may happen at any time: MMCP queues it until its own modules load (shortly after startup) and
 * removes the addon when its plugin disables. {@link #unregister} is only needed to drop an addon earlier.
 *
 * <p>Versioning: {@link #VERSION} is {@code MAJOR.MINOR}. An addon is accepted when its major equals MMCP's and its
 * minor is not newer. Minor versions only add: 1.1 added roles ({@code Commands.check(CallContext, …)}), 1.2
 * {@link AddonServices#entityHook}, 1.3 what MMCP's own modules need (threads, protection and block-logging providers,
 * offline players, {@link Values}, {@link CallContext#requireOwner}, the agent's chat channel, {@link Addon#readyEvent}), 1.4
 * {@link AddonServices#config()}.
 */
public interface MmcpApi {
    int MAJOR = 1;
    int MINOR = 4;
    /** Compile-time constant: an addon returning it from {@link Addon#apiVersion()} records the API it was built with. */
    String VERSION = MAJOR + "." + MINOR;

    /** The API version of the running MMCP. */
    String version();

    /** Registers an addon owned by {@code owner}. Main thread. Refusals show in {@code mmcp_catalog}, never thrown. */
    void register(Plugin owner, Addon addon);

    /** Unloads and forgets an addon. Main thread. */
    void unregister(Addon addon);

    /** The running MMCP's API. */
    static MmcpApi get() {
        RegisteredServiceProvider<MmcpApi> p = Bukkit.getServicesManager().getRegistration(MmcpApi.class);
        if (p == null) throw new IllegalStateException("MMCP is not enabled (add MMCP to depend: in plugin.yml)");
        return p.getProvider();
    }
}
