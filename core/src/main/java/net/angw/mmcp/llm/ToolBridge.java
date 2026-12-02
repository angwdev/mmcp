package net.angw.mmcp.llm;

import java.util.UUID;
import net.angw.mmcp.core.Permissions;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.json.schema.jackson3.DefaultJsonSchemaValidator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.core.Json;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.core.ToolRegistry;

/**
 * The tools one in-game task may use, called in-process through the registry, so tier limits, pause,
 * disabled tools and the audit log apply exactly as for MCP clients.
 */
final class ToolBridge {
    static final int MAX_RESULT_CHARS = 8_000;

    private static final JsonSchemaValidator VALIDATOR = new DefaultJsonSchemaValidator(Json.MAPPER);

    record Result(String json, boolean error) {}

    /** One call as made: arguments, and the result's data when it succeeded (for the task's activity note). */
    record Call(String name, Map<String, Object> args, Object data, boolean error) {}

    private final ToolRegistry registry;
    private final LlmConfig cfg;
    private final CallContext ctx;
    private final List<ToolDef> tools;
    private final Map<String, ToolDef> byName;
    private final List<Call> calls = new CopyOnWriteArrayList<>();

    /** A task without an asking player (/mmcp bench, tests). */
    ToolBridge(ToolRegistry registry, LlmConfig cfg, String taskId, String player) {
        this(registry, cfg, taskId, player, null, cfg.tools());
    }

    /** {@code patterns} overrides the configured tool list (used by /mmcp bench). */
    ToolBridge(ToolRegistry registry, LlmConfig cfg, String taskId, String player, List<String> patterns) {
        this(registry, cfg, taskId, player, null, patterns);
    }

    /**
     * @param actor the asking player's UUID, taken when the task started, so tools can limit an in-game task to that
     *              player's own things; null when nobody asked
     */
    ToolBridge(ToolRegistry registry, LlmConfig cfg, String taskId, String player, UUID actor, List<String> patterns) {
        this.registry = registry;
        this.cfg = cfg;
        // The asking player's roles (mmcp.role.<name>) replace llm.tools with the roles' tools and can lower the tier;
        // llm.max-effect stays the ceiling. A role without a tools list keeps llm.tools.
        Permissions.Grant grant = registry.grantFor(new CallContext("llm:" + taskId, "llm:" + player, cfg.maxEffect(), "mmcp-llm",
                CallContext.Progress.NONE, actor, null));
        Effect scope = grant.hasRoles() && grant.maxEffect().atMost(cfg.maxEffect()) ? grant.maxEffect() : cfg.maxEffect();
        this.ctx = new CallContext("llm:" + taskId, "llm:" + player, scope, "mmcp-llm", CallContext.Progress.NONE, actor, null);
        List<ToolDef> list = new ArrayList<>();
        if (cfg.toolMode() == LlmConfig.ToolMode.LOCAL) {
            for (ToolDef d : registry.all()) {
                boolean wanted = grant.offersToAgent(d.name(), d.effect(), patterns)
                        || (d.name().equals("skill_get") && !cfg.skills().isEmpty()); // llm.skills needs a way to read them
                if (wanted && registry.visible(d, scope)) list.add(d);
            }
        }
        // Stable order keeps the prompt prefix (and its cache) identical across tasks.
        list.sort(Comparator.comparing(ToolDef::name));
        this.tools = List.copyOf(list);
        Map<String, ToolDef> index = new HashMap<>();
        for (ToolDef d : list) index.put(d.name(), d);
        this.byName = Map.copyOf(index);
    }

    List<ToolDef> tools() {
        return tools;
    }

    Effect scope() {
        return ctx.scope();
    }

    /** Tool names the model called, in order. */
    List<String> calls() {
        return calls.stream().map(Call::name).toList();
    }

    /** The calls with their arguments and results, in order. */
    List<Call> log() {
        return List.copyOf(calls);
    }

    Result call(String name, Map<String, Object> args) {
        ToolDef def = byName.get(name);
        if (def == null) {
            calls.add(new Call(name, args == null ? Map.of() : args, null, true));
            return new Result(Json.write(Map.of("error", Map.of("code", "FORBIDDEN",
                    "message", "Tool '" + name + "' is not available to in-game tasks."))), true);
        }
        Map<String, Object> input = args == null ? Map.of() : args;
        // MCP clients' arguments are checked against the schema by the SDK; these calls skip it, and
        // some limits (a radius, a list size) exist only in the schema.
        JsonSchemaValidator.ValidationResponse valid = VALIDATOR.validate(def.inputSchema(), input);
        ToolRegistry.Outcome out = valid.valid() ? registry.call(name, input, ctx)
                : registry.reject(name, input, ctx, ToolError.invalid(valid.errorMessage()));
        calls.add(new Call(name, input, out.error() == null ? out.result().data() : null, out.error() != null));
        String json;
        if (out.error() != null) {
            json = Json.write(Map.of("error", out.error().toMap()));
        } else {
            Map<String, Object> m = new LinkedHashMap<>();
            if (out.result().summary() != null) m.put("summary", out.result().summary());
            if (out.result().data() != null) m.put("data", out.result().data());
            json = Json.write(m);
        }
        if (json.length() > MAX_RESULT_CHARS) {
            json = json.substring(0, MAX_RESULT_CHARS) + "…[truncated " + (json.length() - MAX_RESULT_CHARS) + " chars]";
        }
        return new Result(json, out.error() != null);
    }

    LlmConfig config() {
        return cfg;
    }
}
