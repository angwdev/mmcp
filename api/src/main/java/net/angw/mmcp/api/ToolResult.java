package net.angw.mmcp.api;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Successful tool output. {@code data} becomes {@code structuredContent}; the text content is a
 * compact JSON rendering of the same map (optionally preceded by a one-line summary), so clients
 * that only show {@code content} still see everything.
 */
public record ToolResult(Map<String, Object> data, String summary) {

    public static ToolResult of(Map<String, Object> data) {
        return new ToolResult(data, null);
    }

    public static ToolResult of(Map<String, Object> data, String summary) {
        return new ToolResult(data, summary);
    }

    public static ToolResult ok(String summary) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return new ToolResult(m, summary);
    }
}
