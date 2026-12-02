package net.angw.mmcp.api;

import java.util.LinkedHashMap;
import java.util.Map;

/** A tool failure the model can act on: stable code, human message, optional hint and details. */
public final class ToolError extends RuntimeException {
    private final ErrorCode code;
    private final String hint;
    private final Map<String, Object> details;

    public ToolError(ErrorCode code, String message) {
        this(code, message, null, null);
    }

    public ToolError(ErrorCode code, String message, String hint) {
        this(code, message, hint, null);
    }

    public ToolError(ErrorCode code, String message, String hint, Map<String, Object> details) {
        super(message, null, false, false);
        this.code = code;
        this.hint = hint;
        this.details = details;
    }

    public ErrorCode code() {
        return code;
    }

    public String hint() {
        return hint;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code.name());
        m.put("message", getMessage());
        if (hint != null) m.put("hint", hint);
        if (details != null && !details.isEmpty()) m.put("details", details);
        return m;
    }

    public static ToolError invalid(String message) {
        return new ToolError(ErrorCode.INVALID_ARGUMENT, message);
    }

    public static ToolError notFound(String message) {
        return new ToolError(ErrorCode.NOT_FOUND, message);
    }

    public static ToolError notFound(String message, String hint) {
        return new ToolError(ErrorCode.NOT_FOUND, message, hint);
    }
}
