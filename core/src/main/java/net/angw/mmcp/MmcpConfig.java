package net.angw.mmcp;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import net.angw.mmcp.core.AgentMemory;
import net.angw.mmcp.core.AgentSessions;
import net.angw.mmcp.core.Permissions;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.llm.LlmConfig;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.MemoryConfiguration;
import org.bukkit.configuration.file.FileConfiguration;

/** Immutable snapshot of config.yml. */
public record MmcpConfig(
        String bind,
        int port,
        List<String> allowedHosts,
        int maxClients,
        int idleMinutes,
        int maxRequestBytes,
        Effect maxEffect,
        int lockoutFailures,
        int lockoutWindowSeconds,
        int lockoutSeconds,
        boolean notifyOps,
        int confirmTtlSeconds,
        Set<String> disabledModules,
        Set<String> disabledTools,
        Set<String> disabledAddons,
        long mainThreadTimeoutMs,
        boolean commandAllowlistMode,
        Set<String> commandBlocklist,
        Set<String> commandAllowlist,
        long commandCaptureMs,
        boolean storedLinesSameAsRun,
        Map<String, Permissions.Role> roles,
        int blockSetMax,
        int blockFillMax,
        int fillBlocksPerTick,
        int scanMaxVolume,
        int locateMaxRadius,
        int destructivePerMinute,
        int backupsKeep,
        double agentReach,
        int maxBodies,
        ConfigurationSection geofence,
        boolean persistBodies,
        Movement movement,
        AgentMemory.Settings memory,
        Chat chat,
        AgentSessions.Settings sessions,
        Storage storage,
        LlmConfig llm) {

    /**
     * Where MMCP keeps the agent's memory, sessions and the audit index (the {@code storage} section).
     *
     * @param type         only "sqlite" for now
     * @param file         the SQLite file, relative to plugins/MMCP
     * @param auditDays    audit rows kept in the index (the JSONL files are never deleted)
     * @param exchangeDays players' exchanges kept (session summaries and notes stay until cleared)
     */
    public record Storage(String type, String file, int auditDays, int exchangeDays) {
        static Storage from(ConfigurationSection c) {
            if (c == null) c = new MemoryConfiguration();
            String f = c.getString("file", "mmcp.db");
            return new Storage(c.getString("type", "sqlite").trim().toLowerCase(Locale.ROOT),
                    f == null || f.isBlank() ? "mmcp.db" : f.trim(),
                    Math.clamp(c.getInt("audit-days", 90), 1, 3650),
                    Math.clamp(c.getInt("exchange-days", 30), 1, 3650));
        }
    }

    static AgentSessions.Settings sessions(ConfigurationSection c) {
        if (c == null) c = new MemoryConfiguration();
        return AgentSessions.Settings.of(
                c.getBoolean("enabled", true),
                Math.clamp(c.getInt("idle-minutes", 30), 1, 10_080),
                c.getBoolean("notice", true),
                c.getString("summaries", "llm"),
                c.getString("summary-model", "claude-haiku-5-5"),
                Math.clamp(c.getInt("summaries-in-task", 2), 0, 10));
    }

    /**
     * Talking to the agent in a ChatControl channel instead of with /agent (the {@code agent.chat} section).
     *
     * @param enabled     listen to the channel (needs ChatControl and a channel of that name)
     * @param channel     the ChatControl channel name
     * @param hideOthers  only the writer sees their own messages in the channel
     * @param replyFormat MiniMessage for the agent's answers; {body}, {player}, {channel} and {message}
     */
    public record Chat(boolean enabled, String channel, boolean hideOthers, String replyFormat) {
        public static final String DEFAULT_FORMAT =
                "<dark_gray>[<dark_aqua>{channel}</dark_aqua>]</dark_gray> <aqua>{body}</aqua><gray>:</gray> <white>{message}</white>";

        static Chat from(ConfigurationSection c) {
            if (c == null) c = new MemoryConfiguration();
            String ch = c.getString("channel", "agent").trim();
            String f = c.getString("reply-format", DEFAULT_FORMAT);
            return new Chat(c.getBoolean("enabled", true), ch.isEmpty() ? "agent" : ch, c.getBoolean("private", true),
                    f == null || f.isBlank() ? DEFAULT_FORMAT : f);
        }
    }

    static AgentMemory.Settings memory(ConfigurationSection c) {
        if (c == null) c = new MemoryConfiguration();
        return new AgentMemory.Settings(
                c.getBoolean("enabled", true),
                Math.clamp(c.getInt("conversation-turns", 6), 0, 30),
                Math.clamp(c.getInt("keep-turns", 200), 0, 5000),
                Math.clamp(c.getInt("notes-in-task", 12), 0, 50),
                Math.clamp(c.getInt("max-notes", 1000), 10, 100_000),
                Math.clamp(c.getInt("near-radius", 96), 8, 1024));
    }

    /**
     * How agent bodies travel (the {@code agent.movement} section).
     *
     * @param teleport               a body may teleport when walking cannot get it there
     * @param teleportDistance       agent_goto teleports to targets farther away than this, in blocks
     * @param followTeleportDistance a following body teleports to its target when this far behind
     * @param flight                 player-shaped bodies may fly to targets in mid-air
     */
    public record Movement(boolean teleport, int teleportDistance, int followTeleportDistance, boolean flight) {
        static Movement from(ConfigurationSection c) {
            if (c == null) c = new MemoryConfiguration();
            return new Movement(
                    c.getBoolean("teleport", true),
                    Math.clamp(c.getInt("teleport-distance", 64), 16, 1000),
                    Math.clamp(c.getInt("follow-teleport-distance", 24), 8, 128),
                    c.getBoolean("flight", true));
        }
    }

    public static MmcpConfig from(FileConfiguration c) {
        return from(c, null);
    }

    /** A security setting whose value is not one of its two words: the stricter one is used, and the log says so. */
    private static boolean strictUnless(FileConfiguration c, Logger log, String key, String strict, String loose) {
        String v = c.getString(key, loose);
        if (loose.equalsIgnoreCase(v)) return false;
        if (!strict.equalsIgnoreCase(v) && log != null) {
            log.warning("config.yml " + key + ": '" + v + "' is neither '" + loose + "' nor '" + strict + "'; using '" + strict + "' until it is fixed");
        }
        return true;
    }

    private static Effect maxEffect(FileConfiguration c, Logger log) {
        String v = c.getString("security.max-effect");
        if (v == null) return Effect.WRITE;
        Effect e = Effect.parse(v, null);
        if (e != null) return e;
        if (log != null) log.warning("config.yml security.max-effect: '" + v + "' is not READ, WRITE, DESTRUCTIVE or ADMIN; using READ until it is fixed");
        return Effect.READ;
    }

    /** @param log where mistakes in security settings are reported; may be null (tests) */
    public static MmcpConfig from(FileConfiguration c, Logger log) {
        return new MmcpConfig(
                c.getString("http.bind", "0.0.0.0"),
                c.getInt("http.port", 8765),
                List.copyOf(c.getStringList("http.allowed-hosts")),
                Math.max(1, c.getInt("http.max-clients", 4)),
                Math.max(1, c.getInt("http.idle-minutes", 30)),
                Math.max(65536, c.getInt("http.max-request-bytes", 1 << 20)),
                maxEffect(c, log),
                Math.max(1, c.getInt("security.lockout-failures", 5)),
                Math.max(1, c.getInt("security.lockout-window-seconds", 60)),
                Math.max(1, c.getInt("security.lockout-seconds", 300)),
                c.getBoolean("security.notify-ops", true),
                Math.max(10, c.getInt("security.confirm-ttl-seconds", 120)),
                lower(c.getStringList("disabled-modules")),
                lower(c.getStringList("disabled-tools")),
                lower(c.getStringList("disabled-addons")),
                Math.max(500, c.getLong("timeouts.main-thread-ms", 5000)),
                strictUnless(c, log, "commands.mode", "allowlist", "blocklist"),
                lower(c.getStringList("commands.blocklist")),
                lower(c.getStringList("commands.allowlist")),
                Math.max(0, c.getLong("commands.capture-ms", 400)),
                !strictUnless(c, log, "commands.stored-lines", "allowlist", "same-as-run"),
                Permissions.parse(c.getConfigurationSection("roles"), log),
                Math.max(1, c.getInt("limits.block-set-max", 64)),
                Math.max(1, c.getInt("limits.block-fill-max", 32768)),
                Math.max(64, c.getInt("limits.fill-blocks-per-tick", 4096)),
                Math.max(4096, c.getInt("limits.scan-max-volume", 262144)),
                Math.clamp(c.getInt("limits.locate-max-radius", 3200), 64, 30_000),
                Math.max(1, c.getInt("limits.destructive-per-minute", 10)),
                Math.clamp(c.getInt("backups.keep", 50), 1, 10_000),
                c.getDouble("agent.reach", 4.5),
                Math.max(0, c.getInt("agent.max-bodies", 2)),
                c.getConfigurationSection("agent.geofence"),
                c.getBoolean("agent.persist-bodies", true),
                Movement.from(c.getConfigurationSection("agent.movement")),
                memory(c.getConfigurationSection("agent.memory")),
                Chat.from(c.getConfigurationSection("agent.chat")),
                sessions(c.getConfigurationSection("agent.sessions")),
                Storage.from(c.getConfigurationSection("storage")),
                LlmConfig.from(c.getConfigurationSection("llm")));
    }

    private static Set<String> lower(List<String> in) {
        return in.stream().map(s -> s.trim().toLowerCase(Locale.ROOT)).filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }
}
