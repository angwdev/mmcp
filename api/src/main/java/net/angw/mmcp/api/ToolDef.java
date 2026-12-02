package net.angw.mmcp.api;

import java.util.Map;
import java.util.Objects;

/**
 * A tool definition. {@code module} is null for core tools, else the owning module id.
 * {@code longRunning} tools may hold the request open (jobs, long-polls) and are capped separately.
 */
public record ToolDef(
        String name,
        String title,
        String description,
        Map<String, Object> inputSchema,
        Effect effect,
        boolean idempotent,
        boolean longRunning,
        String module,
        Handler handler) {

    @FunctionalInterface
    public interface Handler {
        ToolResult handle(Args args, CallContext ctx) throws Exception;
    }

    public ToolDef {
        Objects.requireNonNull(name);
        Objects.requireNonNull(description);
        Objects.requireNonNull(inputSchema);
        Objects.requireNonNull(effect);
        Objects.requireNonNull(handler);
    }

    public ToolDef withModule(String moduleId) {
        return new ToolDef(name, title, description, inputSchema, effect, idempotent, longRunning, moduleId, handler);
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    public static final class Builder {
        private final String name;
        private String title;
        private String description;
        private Map<String, Object> schema = Schema.object().buildMap();
        /** No default: a tool that forgot its tier must not quietly become READ (callable by read-only tokens). */
        private Effect effect;
        private boolean idempotent;
        private boolean longRunning;
        private String module;

        private Builder(String name) {
            this.name = name;
        }

        public Builder title(String t) {
            title = t;
            return this;
        }

        public Builder description(String d) {
            description = d;
            return this;
        }

        public Builder schema(Schema.ObjectSchema s) {
            schema = s.buildMap();
            return this;
        }

        public Builder effect(Effect e) {
            effect = e;
            return this;
        }

        public Builder idempotent() {
            idempotent = true;
            return this;
        }

        public Builder longRunning() {
            longRunning = true;
            return this;
        }

        public Builder module(String m) {
            module = m;
            return this;
        }

        public ToolDef handler(Handler h) {
            if (effect == null) throw new IllegalStateException("Tool '" + name + "' must declare its effect(...) tier");
            return new ToolDef(name, title, description, schema, effect,
                    idempotent || effect == Effect.READ, longRunning, module, h);
        }
    }
}
