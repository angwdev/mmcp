package net.angw.mmcp.llm;

import net.angw.mmcp.core.Tunables;
import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.errors.UnauthorizedException;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCountTokensParams;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.angw.mmcp.api.ToolDef;

/** Claude through the official Anthropic Java SDK: a manual tool-use loop over MMCP's tools. */
final class AnthropicBackend implements Backend {
    /** Models that accept server-side refusal fallbacks (beta server-side-fallback-2026-07-01). */
    private static final Set<String> FALLBACK_MODELS = Set.of(
            "claude-fable-5-2", "claude-fable-5-1", "claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5");

    private final LlmConfig cfg;
    private final AnthropicClient client;

    AnthropicBackend(LlmConfig cfg) {
        this.cfg = cfg;
        AnthropicOkHttpClient.Builder b = AnthropicOkHttpClient.builder()
                .apiKey(cfg.resolvedApiKey())
                .timeout(Duration.ofSeconds(Math.min(cfg.taskTimeoutSeconds(), Tunables.get().llmRequestTimeoutSeconds())))
                .maxRetries(2);
        if (!cfg.baseUrl().isEmpty()) b.baseUrl(cfg.baseUrl());
        this.client = b.build();
    }

    /** The stable prefix (tools + system) caches for llm.cache-ttl; the growing conversation for 5 minutes. */
    private CacheControlEphemeral prefixCache() {
        CacheControlEphemeral.Builder b = CacheControlEphemeral.builder();
        if ("1h".equals(cfg.cacheTtl())) b.ttl(CacheControlEphemeral.Ttl.TTL_1H);
        return b.build();
    }

    @Override
    public long countInputTokens(Task task) {
        MessageCountTokensParams.Builder p = MessageCountTokensParams.builder()
                .model(cfg.model())
                .systemOfTextBlockParams(List.of(TextBlockParam.builder().text(task.system()).build()))
                .addUserMessage(task.user());
        for (ToolDef d : task.tools().tools()) p.addTool(toTool(d));
        return client.messages().countTokens(p.build()).inputTokens();
    }

    @Override
    public Outcome run(Task task) {
        List<Tool> tools = new ArrayList<>();
        for (ToolDef d : task.tools().tools()) tools.add(toTool(d));

        MessageCreateParams.Builder base = MessageCreateParams.builder()
                .model(cfg.model())
                .maxTokens(cfg.maxOutputTokens())
                // Breakpoint at the end of the stable system prompt caches tools + system across tasks;
                // the top-level one caches the growing conversation between turns.
                .systemOfTextBlockParams(List.of(TextBlockParam.builder()
                        .text(task.system())
                        .cacheControl(prefixCache())
                        .build()))
                .cacheControl(CacheControlEphemeral.builder().build())
                .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.of(cfg.effort())).build());
        for (Tool t : tools) base.addTool(t);
        if (FALLBACK_MODELS.contains(cfg.model())) {
            base.putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
                    .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"));
        }

        List<MessageParam> messages = new ArrayList<>();
        messages.add(MessageParam.ofUserOfContentBlockParams(List.of(
                ContentBlockParam.ofText(TextBlockParam.builder().text(task.user()).build()))));

        Usage u = task.usage();
        for (int turn = 1; turn <= task.maxTurns(); turn++) {
            task.checkpoint();
            Message resp = client.messages().create(base.messages(messages).build());
            u.add(resp.usage().inputTokens(), resp.usage().outputTokens(),
                    resp.usage().cacheReadInputTokens().orElse(0L), resp.usage().cacheCreationInputTokens().orElse(0L));
            // Pass the assistant turn back unchanged (thinking blocks included).
            messages.add(resp.toParam());

            StopReason stop = resp.stopReason().orElse(StopReason.END_TURN);
            String text = text(resp);
            if (stop.equals(StopReason.REFUSAL)) {
                return u.outcome(text.isEmpty() ? "I can't help with that." : text, "refusal");
            }
            List<ToolUseBlock> calls = resp.content().stream().flatMap(c -> c.toolUse().stream()).toList();
            if (!stop.equals(StopReason.TOOL_USE) || calls.isEmpty()) {
                String why = stop.equals(StopReason.MAX_TOKENS) ? "max_tokens" : "end_turn";
                return u.outcome(text, why);
            }
            List<ContentBlockParam> results = new ArrayList<>();
            for (ToolUseBlock call : calls) {
                task.checkpoint();
                @SuppressWarnings("unchecked")
                Map<String, Object> args = call._input().convert(Map.class);
                ToolBridge.Result r = task.tools().call(call.name(), args);
                results.add(ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
                        .toolUseId(call.id())
                        .content(r.json())
                        .isError(r.error())
                        .build()));
            }
            // All results of one turn go back in a single user message.
            messages.add(MessageParam.ofUserOfContentBlockParams(results));
        }
        return u.outcome("I ran out of steps before finishing.", "max_turns");
    }

    @Override
    public Completion complete(String model, String system, String user, int maxTokens) {
        Message resp = client.messages().create(MessageCreateParams.builder()
                .model(model)
                .maxTokens(maxTokens)
                .systemOfTextBlockParams(List.of(TextBlockParam.builder().text(system).build()))
                .addUserMessage(user)
                .build());
        return new Completion(text(resp), resp.usage().inputTokens(), resp.usage().outputTokens());
    }

    private static String text(Message m) {
        StringBuilder sb = new StringBuilder();
        for (ContentBlock c : m.content()) c.text().ifPresent(t -> sb.append(sb.isEmpty() ? "" : "\n").append(t.text()));
        return sb.toString().strip();
    }

    private static Tool toTool(ToolDef d) {
        Map<String, Object> schema = d.inputSchema();
        Tool.InputSchema.Builder sb = Tool.InputSchema.builder();
        if (schema.get("properties") instanceof Map<?, ?> props) {
            Tool.InputSchema.Properties.Builder pb = Tool.InputSchema.Properties.builder();
            props.forEach((k, v) -> pb.putAdditionalProperty(String.valueOf(k), JsonValue.from(v)));
            sb.properties(pb.build());
        }
        if (schema.get("required") instanceof List<?> req && !req.isEmpty()) {
            sb.required(req.stream().map(String::valueOf).toList());
        }
        schema.forEach((k, v) -> {
            if (!k.equals("type") && !k.equals("properties") && !k.equals("required")) sb.putAdditionalProperty(k, JsonValue.from(v));
        });
        return Tool.builder().name(d.name()).description(d.description()).inputSchema(sb.build()).build();
    }

    @Override
    public String describeError(Exception e) {
        if (e instanceof UnauthorizedException) return "the Claude API rejected the API key";
        if (e instanceof RateLimitException) return "the Claude API is rate-limiting us; try again shortly";
        if (e instanceof AnthropicServiceException se) return "the Claude API returned HTTP " + se.statusCode();
        return "could not reach the Claude API (" + e.getClass().getSimpleName() + ")";
    }

    @Override
    public void close() {
        client.close();
    }
}
