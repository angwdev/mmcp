package net.angw.mmcp.docsindex;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Splits text into search terms. Lower case; words are runs of letters, digits, '_', '.', '-', ':' and '@'.
 * A compound word such as {@code player.fly_speed} yields the whole word and its parts
 * ({@code player}, {@code fly_speed}), so both exact and partial lookups match.
 */
public final class Tokenizer {
    private Tokenizer() {}

    private static final Set<String> STOP = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "by", "for", "from", "has", "have", "if", "in", "into", "is",
            "it", "its", "of", "on", "or", "that", "the", "this", "to", "was", "will", "with", "you", "your", "can",
            "do", "does", "how", "what", "when", "which", "i", "me", "my", "we");

    public static List<String> terms(String text) {
        List<String> out = new ArrayList<>();
        String s = text.toLowerCase(Locale.ROOT);
        int i = 0, n = s.length();
        while (i < n) {
            while (i < n && !isWordChar(s.charAt(i))) i++;
            int start = i;
            while (i < n && isWordChar(s.charAt(i))) i++;
            if (start < i) addWord(s.substring(start, i), out);
        }
        return out;
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '-' || c == ':' || c == '@';
    }

    private static void addWord(String raw, List<String> out) {
        String w = trimPunct(raw);
        if (w.isEmpty()) return;
        boolean compound = false;
        for (int k = 0; k < w.length(); k++) {
            char c = w.charAt(k);
            if (c == '.' || c == '-' || c == ':' || c == '@') { compound = true; break; }
        }
        if (!compound) {
            if (keep(w)) out.add(w);
            return;
        }
        out.add(w);
        for (String part : w.split("[.\\-:@]+")) {
            if (keep(part)) out.add(part);
        }
    }

    private static boolean keep(String w) {
        return !w.isEmpty() && !STOP.contains(w) && !(w.length() == 1 && !Character.isDigit(w.charAt(0)));
    }

    private static String trimPunct(String w) {
        int a = 0, b = w.length();
        while (a < b && !Character.isLetterOrDigit(w.charAt(a)) && w.charAt(a) != '_') a++;
        while (b > a && !Character.isLetterOrDigit(w.charAt(b - 1)) && w.charAt(b - 1) != '_') b--;
        return w.substring(a, b);
    }
}
