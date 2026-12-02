package net.angw.mmcp.addon;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.angw.mmcp.ConfigUpgrader;
import net.angw.mmcp.api.AddonConfig;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

/**
 * An addon's {@code config.yml} in its plugin's data folder, with the jar's bundled copy as defaults. Written from the
 * bundled copy when missing, upgraded like MMCP's own config, swapped as a whole on {@link #load}.
 */
public final class AddonConfigImpl implements AddonConfig {
    private final Path file;
    private final Logger log;
    /** The jar's bundled config.yml, or null when there is none. */
    private final Supplier<String> bundled;
    /** Replaced as a whole, so a reader never sees a half-loaded file. */
    private volatile YamlConfiguration cfg = new YamlConfiguration();

    /** @param bundled read defaults from {@code plugin}'s jar (false for MMCP's own built-in modules) */
    public AddonConfigImpl(Plugin plugin, Path dataDir, Logger log, boolean bundled) {
        this(dataDir, log, bundled ? () -> bundledYaml(plugin) : () -> null);
    }

    AddonConfigImpl(Path dataDir, Logger log, Supplier<String> bundled) {
        this.file = dataDir.resolve("config.yml");
        this.log = log;
        this.bundled = bundled;
    }

    /** (Re)reads the file. A broken file keeps the previous settings and logs why. */
    public synchronized void load() {
        String defaults = bundled.get();
        try {
            if (defaults != null) {
                if (!Files.exists(file)) {
                    Files.createDirectories(file.getParent());
                    Files.writeString(file, defaults, StandardCharsets.UTF_8);
                } else {
                    ConfigUpgrader.Result r = ConfigUpgrader.upgrade(file, defaults, log);
                    if (r.changed()) {
                        log.info(file + " upgraded" + (r.added().isEmpty() ? "" : "; added " + String.join(", ", r.added()))
                                + ". Your values were kept; the previous file is " + r.backup().getFileName() + ".");
                    }
                }
            }
            YamlConfiguration next = new YamlConfiguration();
            if (Files.exists(file)) next.load(file.toFile());
            if (defaults != null) {
                YamlConfiguration d = new YamlConfiguration();
                d.loadFromString(defaults);
                next.setDefaults(d);
            }
            cfg = next;
        } catch (IOException | InvalidConfigurationException e) {
            log.log(Level.WARNING, file + " could not be read (" + firstLine(e.getMessage())
                    + "); the previous settings stay until it is fixed and /mmcp reload runs");
        }
    }

    private static String bundledYaml(Plugin plugin) {
        try (InputStream in = plugin.getResource("config.yml")) {
            return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static String firstLine(String s) {
        String m = String.valueOf(s).strip();
        int nl = m.indexOf('\n');
        return nl < 0 ? m : m.substring(0, nl);
    }

    @Override
    public boolean contains(String path) {
        return cfg.contains(path);
    }

    @Override
    public boolean getBoolean(String path, boolean def) {
        Object v = cfg.get(path);
        return v instanceof Boolean b ? b : def;
    }

    @Override
    public String getString(String path, String def) {
        Object v = cfg.get(path);
        return v == null || v instanceof ConfigurationSection || v instanceof List<?> ? def : v.toString().trim();
    }

    @Override
    public int getInt(String path, int def, int min, int max) {
        return (int) getLong(path, def, min, max);
    }

    @Override
    public long getLong(String path, long def, long min, long max) {
        Object v = cfg.get(path);
        long n = v instanceof Number x ? x.longValue() : parseLong(v, def);
        return Math.clamp(n, min, max);
    }

    private static long parseLong(Object v, long def) {
        if (v instanceof String s) {
            try {
                return Long.parseLong(s.trim().replace("_", ""));
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        return def;
    }

    @Override
    public double getDouble(String path, double def, double min, double max) {
        Object v = cfg.get(path);
        double n = def;
        if (v instanceof Number x) n = x.doubleValue();
        else if (v instanceof String s) {
            try {
                n = Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                // default
            }
        }
        if (Double.isNaN(n)) n = def;
        return Math.clamp(n, min, max);
    }

    @Override
    public List<String> getStringList(String path, List<String> def) {
        if (!cfg.isList(path)) return def;
        List<String> out = new ArrayList<>();
        for (String s : cfg.getStringList(path)) {
            if (s != null && !s.isBlank()) out.add(s.trim());
        }
        return List.copyOf(out);
    }

    @Override
    public List<String> keys(String path) {
        ConfigurationSection s = path == null || path.isEmpty() ? cfg : cfg.getConfigurationSection(path);
        return s == null ? List.of() : List.copyOf(s.getKeys(false));
    }
}
