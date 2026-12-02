package net.angw.mmcp.api;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Small fluent builder for JSON Schema maps. Tool input schemas are always a plain root object
 * (no top-level oneOf) with {@code additionalProperties: false}.
 */
public final class Schema {
    private final Map<String, Object> m = new LinkedHashMap<>();

    private Schema(String type) {
        if (type != null) m.put("type", type);
    }

    public static Schema string(String description) {
        return new Schema("string").desc(description);
    }

    public static Schema integer(String description) {
        return new Schema("integer").desc(description);
    }

    public static Schema number(String description) {
        return new Schema("number").desc(description);
    }

    public static Schema bool(String description) {
        return new Schema("boolean").desc(description);
    }

    public static Schema array(Schema items, String description) {
        Schema s = new Schema("array").desc(description);
        s.m.put("items", items.build());
        return s;
    }

    public static Schema enumOf(String description, String... values) {
        Schema s = new Schema("string").desc(description);
        s.m.put("enum", List.of(values));
        return s;
    }

    public static Schema enumOf(String description, List<String> values) {
        Schema s = new Schema("string").desc(description);
        s.m.put("enum", List.copyOf(values));
        return s;
    }

    /** x/y/z integer block position. */
    public static Schema blockPos(String description) {
        return object()
                .req("x", integer(null))
                .req("y", integer(null))
                .req("z", integer(null))
                .desc(description)
                .asSchema();
    }

    /** Free-form object (no property constraints). */
    public static Schema anyObject(String description) {
        Schema s = new Schema("object").desc(description);
        return s;
    }

    public static ObjectSchema object() {
        return new ObjectSchema();
    }

    public Schema desc(String description) {
        if (description != null && !description.isBlank()) m.put("description", description);
        return this;
    }

    public Schema min(Number min) {
        m.put("minimum", min);
        return this;
    }

    public Schema max(Number max) {
        m.put("maximum", max);
        return this;
    }

    public Schema range(Number min, Number max) {
        return min(min).max(max);
    }

    public Schema minItems(int n) {
        m.put("minItems", n);
        return this;
    }

    public Schema maxItems(int n) {
        m.put("maxItems", n);
        return this;
    }

    public Schema maxLength(int n) {
        m.put("maxLength", n);
        return this;
    }

    public Schema def(Object value) {
        m.put("default", value);
        return this;
    }

    public Map<String, Object> build() {
        return m;
    }

    public static final class ObjectSchema {
        private final Map<String, Object> props = new LinkedHashMap<>();
        private final List<String> required = new ArrayList<>();
        private String description;

        public ObjectSchema prop(String name, Schema s) {
            props.put(name, s.build());
            return this;
        }

        public ObjectSchema prop(String name, ObjectSchema s) {
            props.put(name, s.buildMap());
            return this;
        }

        public ObjectSchema req(String name, Schema s) {
            prop(name, s);
            required.add(name);
            return this;
        }

        public ObjectSchema req(String name, ObjectSchema s) {
            prop(name, s);
            required.add(name);
            return this;
        }

        public ObjectSchema required(String... names) {
            required.addAll(Arrays.asList(names));
            return this;
        }

        public ObjectSchema desc(String d) {
            description = d;
            return this;
        }

        public Schema asSchema() {
            Schema s = new Schema(null);
            s.m.putAll(buildMap());
            return s;
        }

        public Map<String, Object> buildMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "object");
            if (description != null) m.put("description", description);
            m.put("properties", props);
            if (!required.isEmpty()) m.put("required", List.copyOf(required));
            m.put("additionalProperties", false);
            return m;
        }
    }

    // ObjectSchema can be used where a Schema is expected via asSchema(); convenience overloads:
    public static Schema of(ObjectSchema o) {
        return o.asSchema();
    }
}
