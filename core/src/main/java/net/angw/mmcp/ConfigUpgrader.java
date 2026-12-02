package net.angw.mmcp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import net.angw.mmcp.llm.LlmConfig;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Brings an existing config.yml up to date with the bundled one: settings added in a newer MMCP
 * appear with their comments, the operator's values and extra keys stay as they are, and
 * {@code config-version} records the layout. The old file is backed up before anything is written;
 * a config that is already current is never rewritten.
 */
public final class ConfigUpgrader {
    static final String VERSION_KEY = "config-version";

    public record Result(List<String> added, int fromVersion, int toVersion, Path backup) {
        public boolean changed() {
            return backup != null;
        }
    }

    private ConfigUpgrader() {}

    public static Result upgrade(Path file, String bundledYaml, Logger logger) throws IOException, InvalidConfigurationException {
        YamlConfiguration defaults = new YamlConfiguration();
        defaults.options().parseComments(true);
        defaults.loadFromString(bundledYaml);
        int target = defaults.getInt(VERSION_KEY, 1);

        if (!Files.exists(file)) return new Result(List.of(), target, target, null);
        String original = Files.readString(file);
        YamlConfiguration user = new YamlConfiguration();
        user.options().parseComments(true);
        user.loadFromString(original);
        int from = user.getInt(VERSION_KEY, 1);

        migrate(user, from, target, logger);

        List<String> added = new ArrayList<>();
        for (String key : defaults.getKeys(true)) {
            if (key.equals(VERSION_KEY) || user.contains(key, true)) continue;
            if (defaults.isConfigurationSection(key)) {
                user.createSection(key);
            } else {
                user.set(key, defaults.get(key));
            }
            user.setComments(key, defaults.getComments(key));
            user.setInlineComments(key, defaults.getInlineComments(key));
            // Report sections once, not every key inside them.
            if (added.stream().noneMatch(a -> key.startsWith(a + "."))) added.add(key);
        }
        if (added.isEmpty() && from >= target) return new Result(List.of(), from, from, null);

        user.set(VERSION_KEY, Math.max(from, target));
        user.setComments(VERSION_KEY, defaults.getComments(VERSION_KEY));
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path backup = file.resolveSibling(file.getFileName() + ".bak-" + stamp);
        Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, user.saveToString());
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return new Result(List.copyOf(added), from, Math.max(from, target), backup);
    }

    /**
     * Renames and value changes between layouts go here, one step per version, so an old config keeps
     * the operator's choices under the new names. Version 2 (the {@code llm} section) only added keys.
     */
    private static void migrate(YamlConfiguration user, int from, int target, Logger logger) {
        // 3: the default in-game tool list drops agent_spawn/agent_despawn, world_get and registry_search.
        // Only an untouched old default is replaced; a list the operator edited stays as it is.
        if (from < 3 && user.isList("llm.tools")
                && user.getStringList("llm.tools").equals(LlmConfig.legacyTools())) {
            user.set("llm.tools", LlmConfig.DEFAULT_TOOLS);
            logger.info("config.yml: llm.tools updated to the new default (tasks no longer get agent_spawn/agent_despawn).");
        }
        // 8: exchanges are grouped in conversations and summarised, so more of them are kept by default.
        if (from < 8 && user.getInt("agent.memory.keep-turns", -1) == 30) {
            user.set("agent.memory.keep-turns", 200);
            logger.info("config.yml: agent.memory.keep-turns raised from the old default 30 to 200.");
        }
    }
}
