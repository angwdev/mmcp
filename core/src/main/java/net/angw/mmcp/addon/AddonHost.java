package net.angw.mmcp.addon;

import java.util.regex.Pattern;
import net.angw.mmcp.api.Addon;
import net.angw.mmcp.api.MmcpApi;
import net.angw.mmcp.module.ModuleManager;
import org.bukkit.plugin.Plugin;

/** MMCP's {@link MmcpApi} service: checks an addon's id and API version, then hands it to the module manager. */
public final class AddonHost implements MmcpApi {
    static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,31}");

    private final ModuleManager modules;

    public AddonHost(ModuleManager modules) {
        this.modules = modules;
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public void register(Plugin owner, Addon addon) {
        if (owner == null || addon == null) throw new IllegalArgumentException("owner and addon are required");
        String id;
        try {
            id = addon.id();
        } catch (RuntimeException | LinkageError e) {
            owner.getLogger().warning("MMCP addon refused: id() failed: " + e);
            return;
        }
        if (id == null || !ID.matcher(id).matches()) {
            owner.getLogger().warning("MMCP addon refused: id '" + id + "' must be 1-32 lower case letters, digits, '-' or '_'.");
            return;
        }
        modules.addAddon(owner, addon, refusal(addon));
    }

    @Override
    public void unregister(Addon addon) {
        if (addon != null) modules.removeAddon(addon);
    }

    /** Why the addon's API version is not accepted, or null when it is. */
    public static String refusal(Addon addon) {
        String v;
        try {
            v = addon.apiVersion();
        } catch (RuntimeException | LinkageError e) {
            return "apiVersion() failed: " + e;
        }
        return refusal(v);
    }

    static String refusal(String v) {
        int dot = v == null ? -1 : v.indexOf('.');
        int major, minor;
        try {
            major = Integer.parseInt(dot < 0 ? String.valueOf(v) : v.substring(0, dot));
            minor = dot < 0 ? 0 : Integer.parseInt(v.substring(dot + 1));
        } catch (NumberFormatException e) {
            return "apiVersion '" + v + "' is not MAJOR.MINOR";
        }
        if (major != MAJOR) {
            return "built for MMCP API " + v + ", this MMCP provides " + VERSION + " (major versions must match)";
        }
        if (minor > MINOR) {
            return "built for MMCP API " + v + ", newer than this MMCP's " + VERSION + "; update MMCP";
        }
        return null;
    }
}
