package net.angw.mmcp.core;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.MemoryConfiguration;

/**
 * The fine-grained limits and timings from config.yml that code all over MMCP reads, including static helpers that
 * have no config at hand (movement, summaries). Replaced as a whole on start and {@code /mmcp reload}; until then
 * (and in tests) every value is its default, which is what MMCP used before these settings existed.
 * Values marked "restart" in config.yml are read once, when the part that uses them starts.
 */
public record Tunables(
        // http
        long staleSessionMs,
        // timeouts / events (restart)
        int workerThreads,
        int eventBuffer,
        // jobs
        int jobDefaultWaitSeconds,
        int jobMaxWaitSeconds,
        long jobRetainMs,
        // audit
        int auditMaxInlineChars,
        int auditIndexEverySeconds,
        int auditPruneEveryHours,
        // limits
        int fileReadBytes,
        int fileWriteBytes,
        int docChars,
        int knowledgeFileBytes,
        // agent orders
        long orderCooldownMs,
        int orderMaxChars,
        boolean busyInterrupt,
        boolean showProgress,
        // agent body
        int bodyTick,
        boolean autoPickup,
        double ridingSpeed,
        int observeMaxNotable,
        double pearlRange,
        Motion motion,
        Build build,
        // memory
        int noteChars,
        int saidChars,
        int replyChars,
        int didChars,
        int nearCandidates,
        // sessions
        int sessionSweepSeconds,
        int summaryChars,
        int summaryOutputTokens,
        int summaryTurns,
        // llm
        int llmResultChars,
        int llmRequestTimeoutSeconds) {

    /**
     * How a body moves, under {@code agent.movement.tuning}. Speeds are blocks per tick.
     *
     * @param followKeepAway      a follow teleport lands at least this far from the target
     * @param followStallChecks   follow checks without progress before the body counts as stuck
     * @param sprintFrom          legs longer than this are sprinted
     * @param sprintSpeed         speed multiplier while sprinting
     * @param legLength           longest waypoint leg of agent_goto
     * @param landingTicks        body ticks a teleported body may take to show up
     * @param flightSlack         overshoot a flier may have and still count as there
     * @param swimStallTicks      body ticks without progress before a swimmer gives up
     * @param swimSpeed           forward swimming speed
     * @param swimRise            rise or dive rate in water
     * @param climb               upward push that lifts a swimmer onto a bank
     * @param diveWithin          a land body dives for an underwater goal only this close horizontally
     * @param landingRadius       how far around a teleport target a safe landing spot is searched
     * @param airGap              a point with no support this many blocks below counts as mid-air
     * @param flightGain          per-tick momentum kept while flying (must stay below 1)
     */
    public record Motion(double followKeepAway, int followStallChecks, double sprintFrom, float sprintSpeed,
                         double legLength, int landingTicks, double flightSlack, int swimStallTicks, double swimSpeed,
                         double swimRise, double climb, double diveWithin, int landingRadius, int airGap, float flightGain) {
        static Motion from(ConfigurationSection c) {
            if (c == null) c = new MemoryConfiguration();
            return new Motion(
                    d(c, "follow-keep-away", 1.5, 0.5, 16),
                    i(c, "follow-stall-checks", 8, 2, 200),
                    d(c, "sprint-from", 10, 0, 1000),
                    (float) d(c, "sprint-speed", 1.3, 1, 3),
                    d(c, "leg-length", 32, 8, 128),
                    i(c, "landing-ticks", 40, 5, 400),
                    d(c, "flight-slack", 1.0, 0, 8),
                    i(c, "swim-stall-ticks", 60, 10, 1200),
                    d(c, "swim-speed", 0.2, 0.05, 1),
                    d(c, "swim-rise", 0.12, 0.02, 0.5),
                    d(c, "climb", 0.42, 0.1, 1),
                    d(c, "dive-within", 3, 0, 32),
                    i(c, "landing-search-radius", 4, 1, 16),
                    i(c, "air-gap", 3, 1, 64),
                    (float) d(c, "flight-gain", 0.9, 0.5, 0.95));
        }
    }

    /**
     * agent_build, under {@code agent.build}.
     *
     * @param structuresFolder where named structure files (.nbt) are looked up; relative to MMCP's data folder
     * @param blocksPerSecond  how fast a body places (or removes) blocks once it is within reach
     * @param maxBlocks        most positions one build may cover (a copied area's volume); undo remembers as many
     * @param maxInline        most blocks an inline {@code blocks} list may hold
     * @param stuckSeconds     a body that gets no closer to where it must stand for this long counts as stuck
     * @param stuckTeleport    a stuck body teleports to the spot instead of skipping the block
     * @param markSeconds      how long {@code mark} outlines the build with particles
     */
    public record Build(String structuresFolder, double blocksPerSecond, int maxBlocks, int maxInline, int stuckSeconds,
                        boolean stuckTeleport, int markSeconds) {
        static Build from(ConfigurationSection c) {
            if (c == null) c = new MemoryConfiguration();
            String folder = c.getString("structures-folder", "structures");
            return new Build(
                    folder == null || folder.isBlank() ? "structures" : folder.strip(),
                    d(c, "blocks-per-second", 4, 0.5, 40),
                    i(c, "max-blocks", 32_768, 64, 1_048_576),
                    i(c, "max-inline-blocks", 4096, 16, 65_536),
                    i(c, "stuck-seconds", 6, 1, 120),
                    !c.isBoolean("stuck-teleport") || c.getBoolean("stuck-teleport"),
                    i(c, "mark-seconds", 15, 1, 300));
        }
    }

    private static final Tunables DEFAULTS = from(new MemoryConfiguration());
    private static volatile Tunables current = DEFAULTS;

    /** The settings in force. */
    public static Tunables get() {
        return current;
    }

    public static void set(Tunables t) {
        current = t == null ? DEFAULTS : t;
    }

    public static Tunables from(ConfigurationSection c) {
        int maxWait = i(c, "jobs.max-wait-seconds", 60, 1, 600);
        return new Tunables(
                i(c, "http.stale-session-seconds", 120, 10, 86_400) * 1000L,
                i(c, "timeouts.worker-threads", 4, 1, 64),
                i(c, "events.buffer", 4096, 256, 1_000_000),
                i(c, "jobs.default-wait-seconds", 20, 0, maxWait),
                maxWait,
                i(c, "jobs.keep-finished-minutes", 10, 1, 10_080) * 60_000L,
                i(c, "audit.max-inline-chars", 200, 16, 100_000),
                i(c, "audit.index-every-seconds", 10, 1, 3600),
                i(c, "audit.prune-every-hours", 6, 1, 168),
                i(c, "limits.file-read-bytes", 512 * 1024, 1024, 64 << 20),
                i(c, "limits.file-write-bytes", 256 * 1024, 1024, 64 << 20),
                i(c, "limits.doc-chars", 24_000, 1000, 1_000_000),
                i(c, "limits.knowledge-file-bytes", 4 << 20, 64 << 10, 256 << 20),
                i(c, "agent.orders.cooldown-ms", 3000, 0, 600_000),
                i(c, "agent.orders.max-chars", 500, 20, 8000),
                "interrupt".equalsIgnoreCase(c.getString("agent.orders.busy", "queue").strip()),
                !c.isBoolean("agent.orders.progress") || c.getBoolean("agent.orders.progress"),
                i(c, "agent.body-tick", 2, 1, 20),
                !c.isBoolean("agent.auto-pickup") || c.getBoolean("agent.auto-pickup"),
                d(c, "agent.riding-speed", 1.0, 0.2, 3),
                i(c, "agent.observe-max-notable", 25, 1, 500),
                d(c, "agent.pearl-range", 64, 8, 256),
                Motion.from(c.getConfigurationSection("agent.movement.tuning")),
                Build.from(c.getConfigurationSection("agent.build")),
                i(c, "agent.memory.max-note-chars", 300, 50, 4000),
                i(c, "agent.memory.max-said-chars", 500, 50, 8000),
                i(c, "agent.memory.max-reply-chars", 600, 50, 8000),
                i(c, "agent.memory.max-did-chars", 400, 50, 8000),
                i(c, "agent.memory.near-candidates", 2000, 100, 100_000),
                i(c, "agent.sessions.check-every-seconds", 60, 5, 3600),
                i(c, "agent.sessions.summary-max-chars", 600, 100, 8000),
                i(c, "agent.sessions.summary-max-output-tokens", 400, 100, 8000),
                i(c, "agent.sessions.summary-max-turns", 60, 6, 1000),
                i(c, "llm.max-result-chars", 8000, 1000, 200_000),
                i(c, "llm.request-timeout-seconds", 600, 10, 3600));
    }

    private static int i(ConfigurationSection c, String k, int def, int min, int max) {
        return Math.clamp(c.isInt(k) || c.isLong(k) ? c.getLong(k) : def, min, max);
    }

    private static double d(ConfigurationSection c, String k, double def, double min, double max) {
        double v = c.isDouble(k) || c.isInt(k) || c.isLong(k) ? c.getDouble(k) : def;
        return Double.isNaN(v) ? def : Math.clamp(v, min, max);
    }
}
