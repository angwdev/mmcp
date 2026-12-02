package net.angw.mmcp.tools;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.bukkit.Material;

/**
 * Matches block ids against names and {@code *} globs, as block_scan and block_fill take them. Scans
 * and fills ask once per block, so each glob is compiled once and the answer for a material is
 * remembered.
 */
final class BlockMatcher {
    private BlockMatcher() {}

    static Predicate<Material> of(List<String> patterns) {
        Set<String> exact = new HashSet<>();
        List<String> globs = new ArrayList<>();
        for (String raw : patterns) {
            String p = raw.trim().toLowerCase(Locale.ROOT);
            if (p.startsWith("minecraft:")) p = p.substring(10);
            if (p.contains("*")) globs.add(p);
            else exact.add(p);
        }
        Map<Material, Boolean> known = new ConcurrentHashMap<>();
        return m -> known.computeIfAbsent(m, t -> {
            String id = t.getKey().getKey();
            if (exact.contains(id)) return true;
            for (String g : globs) if (glob(g, id)) return true;
            return false;
        });
    }

    /**
     * Whether {@code text} matches {@code pattern}, where {@code *} stands for any run of characters and everything
     * else is literal. Linear in practice and never worse than pattern × text, whatever the pattern: a regex built
     * from many stars could backtrack for minutes.
     */
    static boolean glob(String pattern, String text) {
        int p = 0, t = 0, star = -1, mark = 0;
        while (t < text.length()) {
            if (p < pattern.length() && pattern.charAt(p) == '*') {
                star = p++;
                mark = t;
            } else if (p < pattern.length() && pattern.charAt(p) == text.charAt(t)) {
                p++;
                t++;
            } else if (star >= 0) {
                p = star + 1;
                t = ++mark;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') p++;
        return p == pattern.length();
    }
}
