package net.angw.mmcp.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;
import org.bukkit.configuration.file.YamlConfiguration;

/** Human kill switch: {@code /mmcp pause} persists across restarts and halts every mutation. */
public final class Control {
    private final Path file;
    private final Logger logger;
    private final List<Runnable> onPause = new CopyOnWriteArrayList<>();
    private volatile boolean paused;
    private volatile boolean agentOn = true;

    public Control(Path dataDir, Logger logger) {
        this.file = dataDir.resolve("state.yml");
        this.logger = logger;
        if (Files.exists(file)) {
            YamlConfiguration y = YamlConfiguration.loadConfiguration(file.toFile());
            paused = y.getBoolean("paused", false);
            agentOn = y.getBoolean("agent-on", true);
        }
    }

    public boolean paused() {
        return paused;
    }

    /** Called (on the thread that paused) whenever MMCP is paused: cancel jobs, halt bodies. */
    public void onPause(Runnable r) {
        onPause.add(r);
    }

    /** Whether /agent accepts tasks ({@code /agent on|off}); persists across restarts. */
    public boolean agentOn() {
        return agentOn;
    }

    public void setAgentOn(boolean value) {
        agentOn = value;
        save();
    }

    private synchronized void save() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("paused", paused);
        y.set("agent-on", agentOn);
        try {
            // Temp file and atomic move: a crash mid-write must not leave an empty file that un-pauses MMCP.
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, y.saveToString());
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            logger.warning("could not persist MMCP state: " + e.getMessage());
        }
    }

    public void setPaused(boolean value) {
        paused = value;
        save();
        if (value) {
            for (Runnable r : onPause) {
                try {
                    r.run();
                } catch (RuntimeException e) {
                    logger.warning("pause hook failed: " + e);
                }
            }
        }
    }
}
