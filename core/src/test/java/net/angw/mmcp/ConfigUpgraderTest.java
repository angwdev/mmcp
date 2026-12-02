package net.angw.mmcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigUpgraderTest {
    @TempDir
    Path dir;

    static String bundled() throws Exception {
        try (InputStream in = MmcpPlugin.class.getClassLoader().getResourceAsStream("config.yml")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void oldConfigGainsNewSettingsAndKeepsValues() throws Exception {
        Path f = dir.resolve("config.yml");
        // A pre-LLM config with an operator's own choices and an extra key MMCP doesn't know.
        Files.writeString(f, """
                # my server
                http:
                  port: 9999
                security:
                  max-effect: READ
                custom-note: keep me
                """);
        ConfigUpgrader.Result r = ConfigUpgrader.upgrade(f, bundled(), Logger.getAnonymousLogger());
        assertTrue(r.changed());
        assertEquals(1, r.fromVersion());
        assertEquals(12, r.toVersion());
        assertTrue(r.added().contains("llm"), r.added().toString());
        assertTrue(r.added().stream().noneMatch(k -> k.startsWith("llm.")), "sections are reported once");
        assertTrue(Files.exists(r.backup()));
        assertTrue(Files.readString(r.backup()).contains("port: 9999"));

        String text = Files.readString(f);
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f.toFile());
        assertEquals(9999, y.getInt("http.port"));
        assertEquals("READ", y.getString("security.max-effect"));
        assertEquals("keep me", y.getString("custom-note"));
        assertEquals(12, y.getInt("config-version"));
        assertEquals(4, y.getInt("agent.build.blocks-per-second"), "layout 12 adds agent.build");
        assertEquals(3200, y.getInt("limits.locate-max-radius"), "layout 10 adds the locate limit");
        assertEquals(500, y.getInt("agent.orders.max-chars"), "layout 9 adds the fine-grained limits");
        assertEquals("sqlite", y.getString("storage.type"), "layout 8 adds storage");
        assertEquals(30, y.getInt("agent.sessions.idle-minutes"), "and agent.sessions");
        assertEquals("same-as-run", y.getString("commands.stored-lines"), "layout 7 adds commands.stored-lines");
        assertTrue(y.isConfigurationSection("roles"), "and roles");
        assertEquals("agent", y.getString("agent.chat.channel"), "layout 5 adds agent.chat");
        assertEquals(50, y.getInt("backups.keep"), "layout 6 adds backups");
        assertEquals(List.of(), y.getStringList("disabled-addons"), "and disabled-addons");
        assertEquals(List.of(), y.getStringList("llm.skills"), "and llm.skills");
        assertEquals(6, y.getInt("agent.memory.conversation-turns"), "and agent.memory");
        assertFalse(y.getBoolean("llm.enabled"));
        assertEquals("anthropic", y.getString("llm.provider"));
        assertEquals(List.of("agent_*"), y.getStringList("llm.tools").subList(0, 1));
        assertEquals(10, y.getInt("limits.destructive-per-minute"), "missing settings in existing sections are added too");
        assertTrue(text.contains("tool-mode"), "new settings are written");
        assertTrue(text.contains("OpenAI-compatible"), "their comments come along");
        assertTrue(text.contains("# my server"), "the operator's header stays");

        MmcpConfig cfg = MmcpConfig.from(y);
        assertEquals(9999, cfg.port());
    }

    @Test
    void untouchedOldToolListIsMigratedButCustomListsStay() throws Exception {
        Path f = dir.resolve("config.yml");
        Files.writeString(f, "config-version: 2\nllm:\n  tools: [agent_*, job_status, job_cancel, block_get, block_scan, entity_list, entity_get, player_list, world_get, registry_search]\n");
        ConfigUpgrader.upgrade(f, bundled(), Logger.getAnonymousLogger());
        List<String> tools = YamlConfiguration.loadConfiguration(f.toFile()).getStringList("llm.tools");
        assertTrue(tools.contains("!agent_despawn"), tools.toString());

        Files.writeString(f, "config-version: 2\nllm:\n  tools: [agent_*, chat_send]\n");
        ConfigUpgrader.upgrade(f, bundled(), Logger.getAnonymousLogger());
        assertEquals(List.of("agent_*", "chat_send"), YamlConfiguration.loadConfiguration(f.toFile()).getStringList("llm.tools"));
    }

    @Test
    void oldDefaultKeepTurnsIsRaisedButOwnValuesStay() throws Exception {
        Path f = dir.resolve("config.yml");
        Files.writeString(f, "config-version: 7\nagent:\n  memory:\n    keep-turns: 30\n");
        ConfigUpgrader.upgrade(f, bundled(), Logger.getAnonymousLogger());
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f.toFile());
        assertEquals(200, y.getInt("agent.memory.keep-turns"));
        MmcpConfig cfg = MmcpConfig.from(y);
        assertEquals(30, cfg.sessions().idleMinutes());
        assertEquals("claude-haiku-5-5", cfg.sessions().summaryModel());
        assertEquals(90, cfg.storage().auditDays());
        assertEquals(30, cfg.storage().exchangeDays());

        Files.writeString(f, "config-version: 7\nagent:\n  memory:\n    keep-turns: 50\n");
        ConfigUpgrader.upgrade(f, bundled(), Logger.getAnonymousLogger());
        assertEquals(50, YamlConfiguration.loadConfiguration(f.toFile()).getInt("agent.memory.keep-turns"));
    }

    @Test
    void currentConfigIsNotRewritten() throws Exception {
        Path f = dir.resolve("config.yml");
        Files.writeString(f, bundled());
        ConfigUpgrader.Result r = ConfigUpgrader.upgrade(f, bundled(), Logger.getAnonymousLogger());
        assertFalse(r.changed());
        assertEquals(bundled(), Files.readString(f));
        try (var files = Files.list(dir)) {
            assertEquals(1, files.count(), "no backup for an unchanged config");
        }
    }

    @Test
    void secondRunIsANoOp() throws Exception {
        Path f = dir.resolve("config.yml");
        Files.writeString(f, "http:\n  port: 8000\n");
        assertTrue(ConfigUpgrader.upgrade(f, bundled(), Logger.getAnonymousLogger()).changed());
        String after = Files.readString(f);
        assertFalse(ConfigUpgrader.upgrade(f, bundled(), Logger.getAnonymousLogger()).changed());
        assertEquals(after, Files.readString(f));
    }

    @Test
    void missingFileIsLeftToSaveDefaultConfig() throws Exception {
        ConfigUpgrader.Result r = ConfigUpgrader.upgrade(dir.resolve("none.yml"), bundled(), Logger.getAnonymousLogger());
        assertFalse(r.changed());
    }
}
