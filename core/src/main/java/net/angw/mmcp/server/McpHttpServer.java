package net.angw.mmcp.server;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.json.schema.jackson3.DefaultJsonSchemaValidator;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncPromptSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceTemplateSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Duration;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.angw.mmcp.MmcpConfig;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.core.Json;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.core.ToolRegistry;
import net.angw.mmcp.knowledge.Knowledge;
import net.angw.mmcp.knowledge.Skill;
import org.eclipse.jetty.ee11.servlet.FilterHolder;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import reactor.core.scheduler.Schedulers;

/**
 * Embedded Jetty 12 + the SDK's stable Streamable HTTP transport at {@code /mcp}, sync server.
 * Everything that might do a ServiceLoader or TCCL lookup is built with the plugin classloader as
 * the context classloader, and the JSON mapper / schema validator are passed explicitly.
 */
public final class McpHttpServer implements McpTransport {
    static final String CTX_SCOPE = "mmcp.scope";
    static final String CTX_TOKEN = "mmcp.tokenId";

    private final Supplier<MmcpConfig> config;
    private final ToolRegistry registry;
    private final AuthFilter auth;
    private final String version;
    private final String instructions;
    private final Logger logger;
    private final ClassLoader pluginLoader;
    private final Knowledge knowledge;
    private final Map<String, ToolDef> registered = new HashMap<>();
    private final Map<String, String> promptsAdded = new HashMap<>();   // name -> description
    private final Set<String> resourcesAdded = new HashSet<>();

    private Server jetty;
    private McpSyncServer mcp;
    private JacksonMcpJsonMapper mapper;
    private String endpoint = "";

    public McpHttpServer(Supplier<MmcpConfig> config, ToolRegistry registry, AuthFilter auth, String version,
                         String instructions, Logger logger, Knowledge knowledge) {
        this.knowledge = knowledge;
        this.config = config;
        this.registry = registry;
        this.auth = auth;
        this.version = version;
        this.instructions = instructions;
        this.logger = logger;
        this.pluginLoader = McpHttpServer.class.getClassLoader();
    }

    @Override
    public void start() throws Exception {
        MmcpConfig cfg = config.get();
        Thread t = Thread.currentThread();
        ClassLoader old = t.getContextClassLoader();
        t.setContextClassLoader(pluginLoader);
        try {
            mapper = new JacksonMcpJsonMapper(Json.MAPPER);
            DefaultServerTransportSecurityValidator.Builder sv = DefaultServerTransportSecurityValidator.builder();
            if (!cfg.allowedHosts().isEmpty()) sv.allowedHosts(cfg.allowedHosts());

            HttpServletStreamableServerTransportProvider transport = HttpServletStreamableServerTransportProvider.builder()
                    .jsonMapper(mapper)
                    .mcpEndpoint("/mcp")
                    .httpHeaderValidator(sv.build())
                    .maxRequestSize(cfg.maxRequestBytes())
                    .sessionSweepInterval(Duration.ofMinutes(cfg.idleMinutes()))
                    .contextExtractor(McpHttpServer::extract)
                    .build();

            mcp = McpServer.sync(transport)
                    .serverInfo(McpSchema.Implementation.builder("mmcp", version).title("MMCP (Minecraft server)").build())
                    .instructions(instructions)
                    .jsonMapper(mapper)
                    .jsonSchemaValidator(new DefaultJsonSchemaValidator(Json.MAPPER))
                    .validateToolInputs(true)
                    .requestTimeout(Duration.ofSeconds(120))
                    .capabilities(McpSchema.ServerCapabilities.builder().tools(true).prompts(true).resources(false, true).build())
                    .uriTemplateManagerFactory(new UriTemplates())
                    .resourceTemplates(
                            new SyncResourceTemplateSpecification(McpSchema.ResourceTemplate.builder(
                                            Knowledge.DOCS_PREFIX + "{addon}/{+page}", "addon-docs")
                                    .title("Addon docs page")
                                    .description("A page of an addon's bundled reference docs. Find pages with docs_search.")
                                    .mimeType("text/markdown")
                                    .build(), (ex, req) -> read(req.uri())),
                            new SyncResourceTemplateSpecification(McpSchema.ResourceTemplate.builder(
                                            Knowledge.SKILLS_PREFIX + "{skill}/{+path}", "addon-skill-file")
                                    .title("Addon skill file")
                                    .description("A skill's SKILL.md or one of its reference files.")
                                    .mimeType("text/markdown")
                                    .build(), (ex, req) -> read(req.uri())))
                    .addToolFilter((ctx, tool) -> {
                        ToolDef def = findDef(tool.name());
                        if (def == null) return false;
                        Object token = ctx == null ? null : ctx.get(CTX_TOKEN);
                        CallContext probe = new CallContext(null, token == null ? null : token.toString(), scopeOf(ctx), null,
                                CallContext.Progress.NONE);
                        return registry.visible(def, scopeOf(ctx), registry.grantFor(probe));
                    })
                    .build();

            QueuedThreadPool pool = new QueuedThreadPool(48, 4);
            pool.setName("MMCP-http");
            pool.setDaemon(true);
            jetty = new Server(pool);
            jetty.setStopTimeout(2000);
            ServerConnector connector = new ServerConnector(jetty);
            connector.setHost(cfg.bind());
            connector.setPort(cfg.port());
            connector.setIdleTimeout(Duration.ofMinutes(5).toMillis());
            jetty.addConnector(connector);

            ServletContextHandler ctx = new ServletContextHandler();
            ctx.setContextPath("/");
            ctx.setClassLoader(pluginLoader);
            FilterHolder fh = new FilterHolder(auth);
            fh.setAsyncSupported(true);
            ctx.addFilter(fh, "/*", EnumSet.of(DispatcherType.REQUEST));
            ServletHolder sh = new ServletHolder("mcp", transport);
            sh.setAsyncSupported(true);
            ctx.addServlet(sh, "/mcp");
            jetty.setHandler(ctx);
            jetty.start();
            endpoint = "http://" + cfg.bind() + ":" + connector.getLocalPort() + "/mcp";
        } finally {
            t.setContextClassLoader(old);
        }
    }

    private static McpTransportContext extract(HttpServletRequest req) {
        Map<String, Object> m = new HashMap<>();
        Object scope = req.getAttribute(AuthFilter.ATTR_SCOPE);
        Object token = req.getAttribute(AuthFilter.ATTR_TOKEN_ID);
        m.put(CTX_SCOPE, scope == null ? Effect.READ.name() : scope);
        if (token != null) m.put(CTX_TOKEN, token);
        return McpTransportContext.create(m);
    }

    private static Effect scopeOf(McpTransportContext ctx) {
        Object s = ctx == null ? null : ctx.get(CTX_SCOPE);
        return Effect.parse(s == null ? null : s.toString(), Effect.READ);
    }

    private volatile Map<String, ToolDef> defs = Map.of();

    private ToolDef findDef(String name) {
        return defs.get(name);
    }

    @Override
    public synchronized void setTools(Collection<ToolDef> tools) {
        if (mcp == null) return;
        Map<String, ToolDef> next = new LinkedHashMap<>();
        for (ToolDef d : tools) next.put(d.name(), d);
        defs = next;
        for (String old : List.copyOf(registered.keySet())) {
            ToolDef now = next.get(old);
            // Gone, or replaced by a tool with the same name but a different definition (an addon took it over).
            if (now == null || !sameSpec(registered.get(old), now)) {
                try {
                    mcp.removeTool(old);
                } catch (RuntimeException e) {
                    logger.log(Level.FINE, "removeTool " + old, e);
                }
                registered.remove(old);
            }
        }
        for (ToolDef d : next.values()) {
            if (registered.containsKey(d.name())) continue;
            mcp.addTool(toSpec(d));
            registered.put(d.name(), d);
        }
    }

    /** What a client sees of a tool; the handler is looked up by name at call time. */
    static boolean sameSpec(ToolDef a, ToolDef b) {
        return a.name().equals(b.name()) && Objects.equals(a.title(), b.title()) && a.description().equals(b.description())
                && a.inputSchema().equals(b.inputSchema()) && a.effect() == b.effect() && a.idempotent() == b.idempotent();
    }

    @Override
    public synchronized void syncKnowledge() {
        if (mcp == null) return;
        Map<String, Skill> skills = new LinkedHashMap<>();
        for (Skill sk : knowledge.skills()) skills.put(sk.name(), sk);
        for (String old : List.copyOf(promptsAdded.keySet())) {
            Skill now = skills.get(old);
            if (now == null || !now.description().equals(promptsAdded.get(old))) {
                try {
                    mcp.removePrompt(old);
                } catch (RuntimeException e) {
                    logger.log(Level.FINE, "removePrompt " + old, e);
                }
                promptsAdded.remove(old);
            }
        }
        for (Skill sk : skills.values()) {
            if (promptsAdded.containsKey(sk.name())) continue;
            List<McpSchema.PromptArgument> args = sk.arguments().stream()
                    .map(a -> McpSchema.PromptArgument.builder(a.name()).description(a.description()).required(a.required()).build())
                    .toList();
            String name = sk.name();
            mcp.addPrompt(new SyncPromptSpecification(McpSchema.Prompt.builder(name).description(sk.description()).arguments(args).build(), (ex, req) -> prompt(name, req)));
            promptsAdded.put(name, sk.description());
        }

        Map<String, Knowledge.Content> pages = new LinkedHashMap<>();
        for (Knowledge.Content c : knowledge.topPages()) pages.put(c.uri(), c);
        for (Skill sk : skills.values()) {
            pages.put(sk.uri(), new Knowledge.Content(sk.uri(), "text/markdown", "Skill: " + sk.name()));
        }
        for (String old : List.copyOf(resourcesAdded)) {
            if (!pages.containsKey(old)) {
                try {
                    mcp.removeResource(old);
                } catch (RuntimeException e) {
                    logger.log(Level.FINE, "removeResource " + old, e);
                }
                resourcesAdded.remove(old);
            }
        }
        for (Knowledge.Content c : pages.values()) {
            if (resourcesAdded.contains(c.uri())) continue;
            McpSchema.Resource r = McpSchema.Resource.builder(c.uri(), c.text()).mimeType(c.mimeType()).build();
            mcp.addResource(new SyncResourceSpecification(r, (ex, req) -> read(req.uri())));
            resourcesAdded.add(c.uri());
        }
    }

    private McpSchema.GetPromptResult prompt(String name, McpSchema.GetPromptRequest req) {
        Skill sk = knowledge.skill(name);
        if (sk == null) throw McpError.builder(McpSchema.ErrorCodes.INVALID_PARAMS).message("No prompt " + name).build();
        Map<String, String> args = new LinkedHashMap<>();
        if (req.arguments() != null) req.arguments().forEach((k, v) -> args.put(k, String.valueOf(v)));
        String text = Knowledge.render(sk, args);
        McpSchema.PromptMessage msg = McpSchema.PromptMessage.builder(McpSchema.Role.USER,
                McpSchema.TextContent.builder(text).build()).build();
        return McpSchema.GetPromptResult.builder(List.of(msg)).description(sk.description()).build();
    }

    private McpSchema.ReadResourceResult read(String uri) {
        Knowledge.Content c;
        try {
            c = knowledge.read(uri);
        } catch (IOException e) {
            throw McpError.builder(McpSchema.ErrorCodes.INTERNAL_ERROR).message("Could not read " + uri + ": " + e.getMessage()).build();
        }
        if (c == null) throw McpError.RESOURCE_NOT_FOUND.apply(uri);
        McpSchema.ResourceContents body = McpSchema.TextResourceContents.builder(c.uri(), c.text()).mimeType(c.mimeType()).build();
        return McpSchema.ReadResourceResult.builder(List.of(body)).build();
    }

    private SyncToolSpecification toSpec(ToolDef d) {
        McpSchema.ToolAnnotations ann = McpSchema.ToolAnnotations.builder()
                .title(d.title())
                .readOnlyHint(d.effect() == Effect.READ)
                .destructiveHint(d.effect().ordinal() >= Effect.DESTRUCTIVE.ordinal())
                .idempotentHint(d.idempotent())
                .openWorldHint(false)
                .build();
        McpSchema.Tool tool = McpSchema.Tool.builder(d.name(), d.inputSchema())
                .title(d.title())
                .description(d.description())
                .annotations(ann)
                .build();
        return SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((exchange, req) -> handle(d.name(), exchange, req))
                .build();
    }

    private McpSchema.CallToolResult handle(String name, McpSyncServerExchange exchange, McpSchema.CallToolRequest req) {
        McpTransportContext tctx = exchange.transportContext();
        Object tokenId = tctx == null ? null : tctx.get(CTX_TOKEN);
        McpSchema.Implementation client = exchange.getClientInfo();
        Object progressToken = req.meta() == null ? null : req.meta().get("progressToken");
        CallContext.Progress progress = progressToken == null ? CallContext.Progress.NONE : (p, total, msg) -> {
            try {
                exchange.progressNotification(new McpSchema.ProgressNotification(progressToken, p, total, msg, null));
            } catch (RuntimeException ignored) {
                // client went away
            }
        };
        CallContext ctx = new CallContext(exchange.sessionId(), tokenId == null ? null : tokenId.toString(),
                scopeOf(tctx), client == null ? null : client.name(), progress);
        ToolRegistry.Outcome out = registry.call(name, req.arguments(), ctx);
        return toResult(out);
    }

    static McpSchema.CallToolResult toResult(ToolRegistry.Outcome out) {
        if (out.error() != null) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", out.error().toMap());
            String text = "ERROR " + out.error().code() + ": " + out.error().getMessage()
                    + (out.error().hint() != null ? "\nHint: " + out.error().hint() : "");
            return McpSchema.CallToolResult.builder()
                    .addTextContent(text)
                    .structuredContent(err)
                    .isError(true)
                    .build();
        }
        Map<String, Object> data = out.result().data();
        String json = Json.write(data);
        String text = out.result().summary() == null ? json : out.result().summary() + "\n" + json;
        return McpSchema.CallToolResult.builder()
                .addTextContent(text)
                .structuredContent(data)
                .isError(false)
                .build();
    }

    @Override
    public int activeSessions() {
        return auth.activeSessions();
    }

    @Override
    public String endpoint() {
        return endpoint;
    }

    @Override
    public synchronized void stop() {
        McpSyncServer m = mcp;
        mcp = null;
        if (m != null) {
            try {
                m.close();
            } catch (RuntimeException e) {
                logger.log(Level.FINE, "mcp close", e);
            }
        }
        Server j = jetty;
        jetty = null;
        if (j != null) {
            try {
                j.stop();
            } catch (Exception e) {
                logger.log(Level.WARNING, "Jetty stop: " + e.getMessage());
            }
        }
        try {
            Schedulers.shutdownNow();
        } catch (RuntimeException ignored) {
            // already down
        }
    }
}
