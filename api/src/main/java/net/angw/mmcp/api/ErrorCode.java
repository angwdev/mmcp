package net.angw.mmcp.api;

/** Stable error codes returned in {@code structuredContent.error.code}. Never rename; only add. */
public enum ErrorCode {
    INVALID_ARGUMENT,
    NOT_FOUND,
    FORBIDDEN,
    TIER_DENIED,
    TOOL_DISABLED,
    PAUSED,
    CONFIRM_REQUIRED,
    CONFIRM_INVALID,
    LIMIT_EXCEEDED,
    RATE_LIMITED,
    BUSY,
    CHUNK_NOT_LOADED,
    /** The main-thread hop timed out before it started; nothing happened. */
    TIMEOUT_NOT_STARTED,
    /** The main-thread hop timed out while running; the effect may still complete. */
    TIMEOUT_MAY_COMPLETE,
    SERVER_STOPPING,
    PLUGIN_UNAVAILABLE,
    PLUGIN_INCOMPATIBLE,
    UNSUPPORTED,
    INTERNAL
}
