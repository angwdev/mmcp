package net.angw.mmcp.core;

import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Shared Jackson 3 mapper (built once, explicitly, so no ServiceLoader lookups are involved). */
public final class Json {
    public static final JsonMapper MAPPER = JsonMapper.builder()
            .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
            .build();

    private Json() {}

    public static String write(Object o) {
        try {
            return MAPPER.writeValueAsString(o);
        } catch (RuntimeException e) {
            return "{\"error\":\"unserializable result\"}";
        }
    }
}
