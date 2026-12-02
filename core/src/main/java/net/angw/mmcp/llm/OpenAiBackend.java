package net.angw.mmcp.llm;

import net.angw.mmcp.core.Tunables;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonValue;
import com.openai.errors.OpenAIServiceException;
import com.openai.errors.RateLimitException;
import com.openai.errors.UnauthorizedException;
import com.openai.models.FunctionDefinition;
import com.openai.models.FunctionParameters;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionFunctionTool;
import com.openai.models.chat.completions.ChatCompletionMessage;
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall;
import com.openai.models.chat.completions.ChatCompletionMessageToolCall;
import com.openai.models.chat.completions.ChatCompletionToolMessageParam;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.angw.mmcp.core.Json;
import net.angw.mmcp.api.ToolDef;

/**
 * Any OpenAI-compatible chat-completions endpoint (OpenAI, Ollama, vLLM, LM Studio, OpenRouter, Hermes...)
 * through the official OpenAI Java SDK. In REMOTE tool mode no tools are sent: the endpoint is expected
 * to be an agent that already has MMCP connected as an MCP server, and its answer is relayed as-is.
 */
final class OpenAiBackend implements Backend {
    private final LlmConfig cfg;
    private final OpenAIClient client;

    OpenAiBackend(LlmConfig cfg) {
        this.cfg = cfg;
        String key = cfg.resolvedApiKey();
        OpenAIOkHttpClient.Builder b = OpenAIOkHttpClient.builder()
                // Local servers (Ollama, LM Studio) take no key, but the SDK needs a non-empty one.
                .apiKey(key.isEmpty() ? "none" : key)
                .timeout(Duration.ofSeconds(Math.min(cfg.taskTimeoutSeconds(), Tunables.get().llmRequestTimeoutSeconds())))
                .maxRetries(2);
        if (!cfg.baseUrl().isEmpty()) b.baseUrl(cfg.baseUrl());
        this.client = b.build();
    }

    @Override
    public Outcome run(Task task) {
        ChatCompletionCreateParams.Builder params = ChatCompletionCreateParams.builder()
                .model(cfg.model())
                .maxCompletionTokens(cfg.maxOutputTokens())
                .addSystemMessage(task.system())
                .addUserMessage(task.user());
        for (ToolDef d : task.tools().tools()) params.addTool(toTool(d));

        Usage u = task.usage();
        for (int turn = 1; turn <= task.maxTurns(); turn++) {
            task.checkpoint();
            ChatCompletion resp = client.chat().completions().create(params.build());
            u.add(resp.usage().map(x -> x.promptTokens()).orElse(0L), resp.usage().map(x -> x.completionTokens()).orElse(0L), 0, 0);
            if (resp.choices().isEmpty()) return u.outcome("", "empty");
            ChatCompletion.Choice choice = resp.choices().getFirst();
            ChatCompletionMessage msg = choice.message();
            params.addMessage(msg);
            List<ChatCompletionMessageFunctionToolCall> calls = msg.toolCalls().orElse(List.of()).stream()
                    .filter(ChatCompletionMessageToolCall::isFunction)
                    .map(ChatCompletionMessageToolCall::asFunction)
                    .toList();
            String text = msg.content().orElse("").strip();
            if (calls.isEmpty()) {
                return u.outcome(text, choice.finishReason().toString());
            }
            for (ChatCompletionMessageFunctionToolCall call : calls) {
                task.checkpoint();
                ToolBridge.Result r;
                try {
                    r = task.tools().call(call.function().name(), parseArgs(call.function().arguments()));
                } catch (IllegalArgumentException e) {
                    r = new ToolBridge.Result(Json.write(Map.of("error", Map.of("code", "INVALID_ARGUMENT",
                            "message", "Tool arguments are not a JSON object: " + e.getMessage()))), true);
                }
                params.addMessage(ChatCompletionToolMessageParam.builder()
                        .toolCallId(call.id())
                        .content(r.json())
                        .build());
            }
        }
        return u.outcome("I ran out of steps before finishing.", "max_turns");
    }

    @Override
    public Completion complete(String model, String system, String user, int maxTokens) {
        ChatCompletion resp = client.chat().completions().create(ChatCompletionCreateParams.builder()
                .model(model)
                .maxCompletionTokens(maxTokens)
                .addSystemMessage(system)
                .addUserMessage(user)
                .build());
        String text = resp.choices().isEmpty() ? "" : resp.choices().getFirst().message().content().orElse("").strip();
        return new Completion(text, resp.usage().map(x -> x.promptTokens()).orElse(0L),
                resp.usage().map(x -> x.completionTokens()).orElse(0L));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseArgs(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            Object v = Json.MAPPER.readValue(json, Object.class);
            if (v instanceof Map<?, ?> m) return (Map<String, Object>) m;
            throw new IllegalArgumentException("got " + (v == null ? "null" : v.getClass().getSimpleName()));
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalArgumentException(e.getOriginalMessage());
        }
    }

    private static ChatCompletionFunctionTool toTool(ToolDef d) {
        Map<String, JsonValue> schema = new LinkedHashMap<>();
        d.inputSchema().forEach((k, v) -> schema.put(k, JsonValue.from(v)));
        return ChatCompletionFunctionTool.builder()
                .function(FunctionDefinition.builder()
                        .name(d.name())
                        .description(d.description())
                        .parameters(FunctionParameters.builder().putAllAdditionalProperties(schema).build())
                        .build())
                .build();
    }

    @Override
    public String describeError(Exception e) {
        if (e instanceof UnauthorizedException) return "the LLM endpoint rejected the API key";
        if (e instanceof RateLimitException) return "the LLM endpoint is rate-limiting us; try again shortly";
        if (e instanceof OpenAIServiceException se) return "the LLM endpoint returned HTTP " + se.statusCode();
        return "could not reach the LLM endpoint (" + e.getClass().getSimpleName() + ")";
    }

    @Override
    public void close() {
        client.close();
    }
}
