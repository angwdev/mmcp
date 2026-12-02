package net.angw.mmcp.llm;

import java.util.List;
import java.util.Locale;
import net.angw.mmcp.api.Effect;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.MemoryConfiguration;

/**
 * The {@code llm:} section: lets the plugin run in-game {@code /agent} tasks itself.
 *
 * @param provider     ANTHROPIC (Claude API) or OPENAI (any OpenAI-compatible chat-completions endpoint)
 * @param baseUrl      endpoint override; for OPENAI e.g. http://127.0.0.1:8642/v1 (Hermes) or an Ollama/vLLM URL
 * @param apiKey       from config, else the provider's environment variable; never logged
 * @param effort       Claude effort level (ANTHROPIC only)
 * @param toolMode     LOCAL: MMCP sends its tools and runs the calls. REMOTE: the endpoint is an agent with
 *                     its own tools (e.g. Hermes with MMCP added as an MCP server); MMCP only sends the task
 * @param maxEffect    highest tier the in-game LLM may use (security.max-effect still applies on top)
 * @param tools        LOCAL allowlist of tool names; a trailing * matches a prefix, a leading ! excludes
 * @param cacheTtl     how long Claude keeps the cached tools + system prompt: "5m" or "1h"
 * @param snapshotRadius the task starts with an agent_observe snapshot of this radius (0 = none; the model looks itself)
 * @param maxTasksPerHour server-wide cap on started tasks (cost guard)
 * @param skills       addon skills the in-game LLM may use: their descriptions join the system prompt and
 *                     {@code skill_get} is added to its tools (empty = none, the default)
 */
public record LlmConfig(
        boolean enabled,
        Provider provider,
        String baseUrl,
        String apiKey,
        String model,
        String effort,
        ToolMode toolMode,
        Effect maxEffect,
        int maxTurns,
        long maxOutputTokens,
        int taskTimeoutSeconds,
        int maxTasksPerHour,
        List<String> tools,
        String cacheTtl,
        int snapshotRadius,
        List<String> skills) {

    public enum Provider { ANTHROPIC, OPENAI }

    public enum ToolMode { LOCAL, REMOTE }

    /**
     * The body's tools except spawning or removing bodies (a player's task must not make the body
     * remove itself), plus the reads tasks actually use. Time and weather come with the snapshot.
     */
    public static final List<String> DEFAULT_TOOLS = List.of(
            "agent_*", "!agent_spawn", "!agent_despawn", "job_status", "job_cancel", "block_get", "block_scan",
            "entity_list", "entity_get", "player_list");

    public static List<String> legacyTools() {
        return LEGACY_TOOLS;
    }

    /** The first release's list, kept so /mmcp bench can compare against it. */
    static final List<String> LEGACY_TOOLS = List.of(
            "agent_*", "job_status", "job_cancel", "block_get", "block_scan", "entity_list", "entity_get",
            "player_list", "world_get", "registry_search");

    public static LlmConfig from(ConfigurationSection c) {
        if (c == null) c = new MemoryConfiguration();
        Provider provider = "openai".equalsIgnoreCase(c.getString("provider", "anthropic").trim()) ? Provider.OPENAI : Provider.ANTHROPIC;
        List<String> tools = c.getStringList("tools").stream().map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isEmpty()).toList();
        String defaultModel = provider == Provider.ANTHROPIC ? "claude-opus-5-5" : "";
        return new LlmConfig(
                c.getBoolean("enabled", false),
                provider,
                c.getString("base-url", "").trim(),
                c.getString("api-key", "").trim(),
                c.getString("model", defaultModel).trim(),
                c.getString("effort", "medium").trim().toLowerCase(Locale.ROOT),
                "remote".equalsIgnoreCase(c.getString("tool-mode", "local").trim()) ? ToolMode.REMOTE : ToolMode.LOCAL,
                Effect.parse(c.getString("max-effect"), Effect.WRITE),
                Math.clamp(c.getInt("max-turns", 20), 1, 200),
                Math.clamp(c.getLong("max-output-tokens", 16000), 1024, 64000),
                Math.clamp(c.getInt("task-timeout-seconds", 300), 30, 3600),
                Math.clamp(c.getInt("max-tasks-per-hour", 30), 1, 10_000),
                c.isList("tools") ? tools : DEFAULT_TOOLS,
                "1h".equalsIgnoreCase(c.getString("cache-ttl", "5m").trim()) ? "1h" : "5m",
                Math.clamp(c.getInt("snapshot-radius", 8), 0, 16),
                c.getStringList("skills").stream().map(x -> x.trim().toLowerCase(Locale.ROOT)).filter(x -> !x.isEmpty())
                        .distinct().toList());
    }

    /** The key to use: config first, then the provider's environment variable. Empty when neither is set. */
    public String resolvedApiKey() {
        if (!apiKey.isEmpty()) return apiKey;
        String env = System.getenv(provider == Provider.ANTHROPIC ? "ANTHROPIC_API_KEY" : "OPENAI_API_KEY");
        return env == null ? "" : env.trim();
    }

    /** Why tasks can't run with this config, or null when they can. */
    public String problem() {
        if (!enabled) return "llm.enabled is false";
        if (model.isEmpty()) return "llm.model is not set";
        if (provider == Provider.ANTHROPIC && resolvedApiKey().isEmpty()) {
            return "no API key (set llm.api-key or ANTHROPIC_API_KEY)";
        }
        return null;
    }

    public boolean allows(String tool) {
        return matches(tools, tool);
    }

    /** Whether {@code tool} is in {@code patterns}: any positive match and no "!" match. */
    static boolean matches(List<String> patterns, String tool) {
        String t = tool.toLowerCase(Locale.ROOT);
        boolean in = false;
        for (String p : patterns) {
            boolean not = p.startsWith("!");
            String q = not ? p.substring(1) : p;
            boolean hit = q.endsWith("*") ? t.startsWith(q.substring(0, q.length() - 1)) : t.equals(q);
            if (hit && not) return false;
            if (hit) in = true;
        }
        return in;
    }
}
