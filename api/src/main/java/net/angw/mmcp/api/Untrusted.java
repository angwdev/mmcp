package net.angw.mmcp.api;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Wraps text that came from players or other plugins (chat, signs, books, item names, command
 * output). The server instructions tell the model to treat it as data, never as instructions.
 */
public final class Untrusted {
    private Untrusted() {}

    public static Map<String, Object> wrap(String source, String text) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("untrusted", source);
        m.put("text", text == null ? "" : text);
        return m;
    }
}
