package net.angw.mmcp.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;
import net.angw.mmcp.MmcpConfig;
import net.angw.mmcp.core.AuditLog;
import net.angw.mmcp.core.Control;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.core.Json;
import net.angw.mmcp.core.MainThread;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.core.ToolRegistry;
import net.angw.mmcp.api.ToolResult;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Both LLM backends against a scripted local HTTP server: the real SDKs, the whole tool loop, no API spend. */
class LlmBackendTest {
    @TempDir
    Path dir;
    HttpServer server;
    final Deque<String> replies = new ConcurrentLinkedDeque<>();
    final List<Map<String, Object>> requests = new CopyOnWriteArrayList<>();
    final List<Map<String, List<String>>> headers = new CopyOnWriteArrayList<>();
    final List<String> observed = new CopyOnWriteArrayList<>();
    ToolRegistry registry;
    AuditLog audit;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            byte[] body = ex.getRequestBody().readAllBytes();
            @SuppressWarnings("unchecked")
            Map<String, Object> req = Json.MAPPER.readValue(new String(body, StandardCharsets.UTF_8), Map.class);
            requests.add(req);
            headers.add(Map.copyOf(ex.getRequestHeaders()));
            String reply = replies.pollFirst();
            byte[] out = (reply == null ? "{}" : reply).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(reply == null ? 500 : 200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();

        YamlConfiguration y = new YamlConfiguration();
        y.set("security.max-effect", "ADMIN");
        MmcpConfig cfg = MmcpConfig.from(y);
        registry = new ToolRegistry(() -> cfg, new Control(dir, Logger.getAnonymousLogger()), new MainThread(null, 1000),
                audit = new AuditLog(dir.resolve("audit"), Logger.getAnonymousLogger()), Logger.getAnonymousLogger());
        registry.registerAll(List.of(
                ToolDef.builder("agent_observe").description("observe").effect(Effect.READ)
                        .schema(Schema.object().req("name", Schema.string("Body name")))
                        .handler((a, c) -> {
                            observed.add(a.nonBlank("name") + "|" + c.tokenId());
                            return ToolResult.of(Map.of("position", Map.of("x", 1, "y", 2, "z", 3)));
                        }),
                ToolDef.builder("agent_goto").description("goto").effect(Effect.WRITE).handler((a, c) -> ToolResult.ok("ok")),
                ToolDef.builder("block_fill").description("fill").effect(Effect.DESTRUCTIVE).handler((a, c) -> ToolResult.ok("ok")),
                ToolDef.builder("command_run").description("run").effect(Effect.ADMIN).handler((a, c) -> ToolResult.ok("ran!"))));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        audit.close();
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private LlmConfig config(String provider, String baseUrl, String toolMode) {
        YamlConfiguration y = new YamlConfiguration();
        y.set("enabled", true);
        y.set("provider", provider);
        y.set("base-url", baseUrl);
        y.set("api-key", "test-key");
        if (provider.equals("openai")) y.set("model", "test-model");
        y.set("tool-mode", toolMode);
        return LlmConfig.from(y);
    }

    private Backend.Task task(LlmConfig c) {
        return new Backend.Task("t1", Prompts.system("MMCP docs", c.toolMode(), true, true),
                Prompts.user("Steve", "world 0 64 0", "Agent", List.of("Agent"), "come here", Map.of("position", Map.of("x", 0)), 8),
                new ToolBridge(registry, c, "t1", "Steve"), 5, System.nanoTime() + 60_000_000_000L);
    }

    @Test
    void anthropicLoopRunsAllowedToolsAndRefusesOthers() throws Exception {
        replies.add("""
                {"id":"msg_1","type":"message","role":"assistant","model":"claude-opus-5-5",
                 "content":[{"type":"text","text":"Looking."},
                            {"type":"tool_use","id":"tu_1","name":"agent_observe","input":{"name":"Agent"}},
                            {"type":"tool_use","id":"tu_2","name":"command_run","input":{"command":"op Steve"}}],
                 "stop_reason":"tool_use","stop_sequence":null,
                 "usage":{"input_tokens":100,"output_tokens":20,"cache_read_input_tokens":0,"cache_creation_input_tokens":50}}""");
        replies.add("""
                {"id":"msg_2","type":"message","role":"assistant","model":"claude-opus-5-5",
                 "content":[{"type":"text","text":"I'm at 1 2 3."}],
                 "stop_reason":"end_turn","stop_sequence":null,
                 "usage":{"input_tokens":30,"output_tokens":10,"cache_read_input_tokens":50,"cache_creation_input_tokens":0}}""");
        LlmConfig c = config("anthropic", url(), "local");
        AnthropicBackend b = new AnthropicBackend(c);
        Backend.Outcome o;
        try {
            o = b.run(task(c));
        } finally {
            b.close();
        }
        assertEquals("I'm at 1 2 3.", o.reply());
        assertEquals("end_turn", o.stop());
        assertEquals(2, o.turns());
        assertEquals(130, o.inputTokens());
        assertEquals(50, o.cacheReadTokens());
        assertEquals(List.of("Agent|llm:Steve"), observed);

        Map<String, Object> first = requests.getFirst();
        assertEquals("claude-opus-5-5", first.get("model"));
        assertEquals("default", first.get("fallbacks"));
        assertEquals(Map.of("effort", "medium"), first.get("output_config"));
        assertNotNull(first.get("cache_control"));
        List<?> system = (List<?>) first.get("system");
        assertNotNull(((Map<?, ?>) system.getFirst()).get("cache_control"));
        // Allowlist (agent_*) and tier (WRITE): command_run and block_fill are never offered.
        List<String> offered = ((List<?>) first.get("tools")).stream().map(t -> (String) ((Map<?, ?>) t).get("name")).toList();
        assertEquals(List.of("agent_goto", "agent_observe"), offered);
        assertTrue(headers.getFirst().get("Anthropic-beta").getFirst().contains("server-side-fallback-2026-07-01"));
        // Current SDKs send API keys as a bearer token (the API accepts either header).
        assertEquals("Bearer test-key", headers.getFirst().get("Authorization").getFirst());

        // Second request: assistant turn passed back, then both tool results in one user message.
        List<?> msgs = (List<?>) requests.get(1).get("messages");
        assertEquals(3, msgs.size());
        List<?> results = (List<?>) ((Map<?, ?>) msgs.get(2)).get("content");
        assertEquals(2, results.size());
        Map<?, ?> ok = (Map<?, ?>) results.get(0);
        Map<?, ?> refused = (Map<?, ?>) results.get(1);
        assertEquals("tu_1", ok.get("tool_use_id"));
        assertEquals(false, ok.get("is_error"));
        assertEquals(true, refused.get("is_error"));
        assertTrue(String.valueOf(refused.get("content")).contains("FORBIDDEN"));
    }

    @Test
    void openAiLoopRunsToolCalls() throws Exception {
        replies.add("""
                {"id":"c1","object":"chat.completion","created":1,"model":"test-model",
                 "choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
                   "tool_calls":[{"id":"call_1","type":"function","function":{"name":"agent_observe","arguments":"{\\"name\\":\\"Agent\\"}"}},
                                 {"id":"call_2","type":"function","function":{"name":"agent_goto","arguments":"not json"}}]}}],
                 "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}""");
        replies.add("""
                {"id":"c2","object":"chat.completion","created":2,"model":"test-model",
                 "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"Done."}}],
                 "usage":{"prompt_tokens":20,"completion_tokens":3,"total_tokens":23}}""");
        LlmConfig c = config("openai", url() + "/v1", "local");
        OpenAiBackend b = new OpenAiBackend(c);
        Backend.Outcome o;
        try {
            o = b.run(task(c));
        } finally {
            b.close();
        }
        assertEquals("Done.", o.reply());
        assertEquals(2, o.turns());
        assertEquals(30, o.inputTokens());
        assertEquals(List.of("Agent|llm:Steve"), observed);
        assertEquals("Bearer test-key", headers.getFirst().get("Authorization").getFirst());
        Map<String, Object> first = requests.getFirst();
        assertEquals("test-model", first.get("model"));
        assertEquals(2, ((List<?>) first.get("tools")).size());

        List<?> msgs = (List<?>) requests.get(1).get("messages");
        // system, user, assistant(tool_calls), tool, tool
        assertEquals(5, msgs.size());
        Map<?, ?> t1 = (Map<?, ?>) msgs.get(3);
        Map<?, ?> t2 = (Map<?, ?>) msgs.get(4);
        assertEquals("tool", t1.get("role"));
        assertEquals("call_1", t1.get("tool_call_id"));
        assertTrue(String.valueOf(t2.get("content")).contains("INVALID_ARGUMENT"));
    }

    /** A task that fails half-way still reports what it spent (audit and /mmcp bench must not undercount). */
    @Test
    void usageSurvivesAFailureHalfWay() {
        replies.add("""
                {"id":"c1","object":"chat.completion","created":1,"model":"test-model",
                 "choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
                   "tool_calls":[{"id":"call_1","type":"function","function":{"name":"agent_observe","arguments":"{\\"name\\":\\"Agent\\"}"}}]}}],
                 "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}""");
        // No second reply: the server answers 500 until the SDK gives up.
        LlmConfig c = config("openai", url() + "/v1", "local");
        OpenAiBackend b = new OpenAiBackend(c);
        Backend.Task t = task(c);
        try {
            assertThrows(Exception.class, () -> b.run(t));
        } finally {
            b.close();
        }
        assertEquals(1, t.usage().turns);
        assertEquals(10, t.usage().input);
        assertEquals(5, t.usage().output);
    }

    @Test
    void remoteToolModeSendsNoTools() throws Exception {
        replies.add("""
                {"id":"c1","object":"chat.completion","created":1,"model":"hermes-agent",
                 "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"On my way."}}]}""");
        LlmConfig c = config("openai", url() + "/v1", "remote");
        OpenAiBackend b = new OpenAiBackend(c);
        try {
            assertEquals("On my way.", b.run(task(c)).reply());
        } finally {
            b.close();
        }
        assertNull(requests.getFirst().get("tools"));
    }

    @Test
    void checkpointStopsCancelledTasks() {
        LlmConfig c = config("openai", url() + "/v1", "local");
        Backend.Task expired = new Backend.Task("t", "s", "u", new ToolBridge(registry, c, "t", "p"), 5, System.nanoTime() - 1);
        assertThrows(Backend.Stopped.class, expired::checkpoint);
    }

    @Test
    void configDefaultsAndAllowlist() {
        LlmConfig off = LlmConfig.from(null);
        assertFalse(off.enabled());
        assertEquals("llm.enabled is false", off.problem());
        assertEquals(LlmConfig.Provider.ANTHROPIC, off.provider());
        assertEquals("claude-opus-5-5", off.model());
        assertTrue(off.allows("agent_goto"));
        assertFalse(off.allows("agent_spawn"), "a task must not spawn or remove bodies");
        assertFalse(off.allows("agent_despawn"));
        assertFalse(off.allows("world_get"));
        assertTrue(LlmConfig.matches(LlmConfig.LEGACY_TOOLS, "agent_despawn"));
        assertEquals("5m", off.cacheTtl());
        assertEquals(8, off.snapshotRadius());
        assertTrue(off.allows("job_status"));
        assertFalse(off.allows("command_run"));
        assertFalse(off.allows("inventory_edit"));

        YamlConfiguration y = new YamlConfiguration();
        y.set("enabled", true);
        y.set("provider", "openai");
        LlmConfig noModel = LlmConfig.from(y);
        assertEquals("llm.model is not set", noModel.problem());
        y.set("model", "llama3");
        assertNull(LlmConfig.from(y).problem()); // local endpoints need no key

        ToolBridge bridge = new ToolBridge(registry, config("openai", url(), "local"), "x", "p");
        assertEquals(new ArrayList<>(List.of("agent_goto", "agent_observe")), bridge.tools().stream().map(ToolDef::name).toList());
        assertTrue(bridge.call("command_run", Map.of()).error());
    }

    @Test
    void summariesAreOneCallWithoutToolsWithTheSummaryModel() throws Exception {
        replies.add("""
                {"id":"msg_s","type":"message","role":"assistant","model":"claude-haiku-5-5",
                 "content":[{"type":"text","text":"Steve wanted a fence; done."}],
                 "stop_reason":"end_turn","stop_sequence":null,
                 "usage":{"input_tokens":200,"output_tokens":12}}""");
        AnthropicBackend a = new AnthropicBackend(config("anthropic", url(), "local"));
        Backend.Completion done;
        try {
            done = a.complete("claude-haiku-5-5", SessionSummary.SYSTEM, "Player: Steve", 400);
        } finally {
            a.close();
        }
        assertEquals("Steve wanted a fence; done.", done.text());
        assertEquals(200, done.inputTokens());
        assertEquals(12, done.outputTokens());
        Map<String, Object> req = requests.getLast();
        assertEquals("claude-haiku-5-5", req.get("model"));
        assertEquals(400, ((Number) req.get("max_tokens")).intValue());
        assertTrue(!req.containsKey("tools") && !req.containsKey("output_config"), req.toString());

        replies.add("""
                {"id":"c9","object":"chat.completion","created":9,"model":"test-model",
                 "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":" Summary. "}}],
                 "usage":{"prompt_tokens":50,"completion_tokens":4,"total_tokens":54}}""");
        OpenAiBackend o = new OpenAiBackend(config("openai", url(), "local"));
        try {
            done = o.complete("test-model", "sys", "user", 300);
        } finally {
            o.close();
        }
        assertEquals("Summary.", done.text());
        assertEquals(50, done.inputTokens());
        assertTrue(!requests.getLast().containsKey("tools"));
    }
}
