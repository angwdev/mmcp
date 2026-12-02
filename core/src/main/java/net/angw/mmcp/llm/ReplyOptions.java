package net.angw.mmcp.llm;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Answer choices at the end of an agent reply: a last line "Options: first | second | third" (also "Opciones:").
 * The line is taken off the text and the choices become buttons the player clicks to answer, so a clarifying question
 * costs the player one click instead of typing. Fewer than two choices is no choice: the text stays as it was.
 */
public record ReplyOptions(String text, List<String> options) {
    static final int MAX_OPTIONS = 4;
    static final int MAX_CHARS = 60;

    public static ReplyOptions parse(String reply) {
        if (reply == null) return new ReplyOptions("", List.of());
        String body = reply.stripTrailing();
        int nl = body.lastIndexOf('\n');
        String last = body.substring(nl + 1).strip();
        String lower = last.toLowerCase(Locale.ROOT);
        String rest = null;
        for (String p : new String[]{"options:", "opciones:", "**options:**", "**opciones:**"}) {
            if (lower.startsWith(p)) {
                rest = last.substring(p.length());
                break;
            }
        }
        if (rest == null) return new ReplyOptions(reply, List.of());
        List<String> opts = new ArrayList<>();
        for (String o : rest.split("\\|")) {
            String t = o.strip().replaceAll("^[\\[(\"']+|[\\])\"']+$", "").strip();
            if (t.isEmpty() || opts.contains(t)) continue;
            opts.add(t.length() > MAX_CHARS ? t.substring(0, MAX_CHARS) : t);
            if (opts.size() == MAX_OPTIONS) break;
        }
        if (opts.size() < 2) return new ReplyOptions(reply, List.of());
        return new ReplyOptions(nl < 0 ? "" : body.substring(0, nl).stripTrailing(), List.copyOf(opts));
    }
}
