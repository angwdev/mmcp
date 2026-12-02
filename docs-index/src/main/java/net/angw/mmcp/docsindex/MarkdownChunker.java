package net.angw.mmcp.docsindex;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Splits a markdown page into search chunks on headings. Sections smaller than {@link #MIN_CHARS} merge into the
 * next one at the same or a deeper level; sections larger than {@link #MAX_CHARS} split on blank lines (never
 * inside a fenced code block unless one block alone is too large). Sizes are characters; a token is about four.
 */
public final class MarkdownChunker {
    /** About 400 tokens. */
    public static final int MIN_CHARS = 1600;
    /** About 800 tokens. */
    public static final int MAX_CHARS = 3200;

    private MarkdownChunker() {}

    /** A page split off its YAML front matter (between leading {@code ---} lines), if any. */
    public record Page(String frontMatter, String body) {}

    public static Page splitFrontMatter(String markdown) {
        String md = markdown.replace("\r\n", "\n");
        if (md.startsWith("---\n")) {
            // The closing line may follow the opening one directly (empty front matter): its line break is then the
            // opening line's own, at index 3.
            int end = md.indexOf("\n---\n", 3);
            if (end >= 0) return new Page(end > 3 ? md.substring(4, end) : "", md.substring(end + 5));
            if (md.endsWith("\n---")) return new Page(md.length() > 7 ? md.substring(4, md.length() - 4) : "", "");
        }
        return new Page("", md);
    }

    /** The first level-1 heading, else {@code fallback}. */
    public static String title(String body, String fallback) {
        boolean fence = false;
        for (String line : body.split("\n", -1)) {
            if (isFence(line)) fence = !fence;
            if (!fence && line.startsWith("# ")) return line.substring(2).strip();
        }
        return fallback;
    }

    public static List<Chunk> chunk(String page, String markdown) {
        String body = splitFrontMatter(markdown).body();
        String title = title(body, page.substring(page.lastIndexOf('/') + 1));
        List<Section> sections = sections(body);
        List<Section> merged = merge(sections);
        List<Chunk> out = new ArrayList<>();
        for (Section s : merged) {
            for (String part : split(s.text)) {
                if (part.isBlank()) continue;
                out.add(new Chunk(page, title, s.trail, s.anchor, part.strip()));
            }
        }
        return out;
    }

    /** GitHub-style heading slug: lower case, spaces to '-', punctuation dropped. */
    public static String slug(String heading) {
        StringBuilder b = new StringBuilder();
        for (char c : heading.strip().toLowerCase(Locale.ROOT).toCharArray()) {
            if (Character.isLetterOrDigit(c) || c == '_' || c == '-') b.append(c);
            else if (c == ' ') b.append('-');
        }
        return b.toString();
    }

    private static final class Section {
        final int level;
        final String trail;
        final String anchor;
        String text;

        Section(int level, String trail, String anchor, String text) {
            this.level = level;
            this.trail = trail;
            this.anchor = anchor;
            this.text = text;
        }
    }

    private static boolean isFence(String line) {
        String t = line.stripLeading();
        return t.startsWith("```") || t.startsWith("~~~");
    }

    private static int headingLevel(String line) {
        int n = 0;
        while (n < line.length() && line.charAt(n) == '#') n++;
        return n >= 1 && n <= 6 && line.length() > n && line.charAt(n) == ' ' ? n : 0;
    }

    private static List<Section> sections(String body) {
        List<Section> out = new ArrayList<>();
        String[] trail = new String[7];
        int level = 0;
        String anchor = "";
        StringBuilder cur = new StringBuilder();
        boolean fence = false;
        for (String line : body.split("\n", -1)) {
            if (isFence(line)) fence = !fence;
            int h = fence ? 0 : headingLevel(line);
            if (h > 0) {
                out.add(new Section(level, join(trail, level), anchor, cur.toString()));
                cur.setLength(0);
                String text = line.substring(h + 1).strip();
                trail[h] = text;
                for (int k = h + 1; k < trail.length; k++) trail[k] = null;
                level = h;
                anchor = slug(text);
            }
            cur.append(line).append('\n');
        }
        out.add(new Section(level, join(trail, level), anchor, cur.toString()));
        out.removeIf(s -> s.text.isBlank());
        return out;
    }

    /** The heading trail below the page title (level 1 is the title itself). */
    private static String join(String[] trail, int level) {
        List<String> parts = new ArrayList<>();
        for (int k = 2; k <= level; k++) if (trail[k] != null) parts.add(trail[k]);
        return String.join(" › ", parts);
    }

    private static List<Section> merge(List<Section> in) {
        List<Section> out = new ArrayList<>();
        Section pending = null;
        for (Section s : in) {
            if (pending != null) {
                if (s.level >= pending.level && pending.text.length() + s.text.length() <= MAX_CHARS) {
                    pending.text = pending.text + "\n" + s.text;
                    if (pending.text.length() >= MIN_CHARS) { out.add(pending); pending = null; }
                    continue;
                }
                out.add(pending);
                pending = null;
            }
            if (s.text.length() < MIN_CHARS) pending = s;
            else out.add(s);
        }
        if (pending != null) out.add(pending);
        return out;
    }

    /** Splits text longer than MAX_CHARS on blank lines outside code fences, packing paragraphs up to MAX_CHARS. */
    static List<String> split(String text) {
        if (text.length() <= MAX_CHARS) return List.of(text);
        List<String> paras = new ArrayList<>();
        StringBuilder p = new StringBuilder();
        boolean fence = false;
        for (String line : text.split("\n", -1)) {
            if (isFence(line)) fence = !fence;
            if (!fence && line.isBlank() && p.length() > 0) {
                paras.add(p.toString());
                p.setLength(0);
                continue;
            }
            p.append(line).append('\n');
        }
        if (p.length() > 0) paras.add(p.toString());
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String para : paras) {
            if (cur.length() > 0 && cur.length() + para.length() > MAX_CHARS) {
                out.add(cur.toString());
                cur.setLength(0);
            }
            if (para.length() > MAX_CHARS) {
                for (int i = 0; i < para.length(); i += MAX_CHARS) out.add(para.substring(i, Math.min(para.length(), i + MAX_CHARS)));
                continue;
            }
            if (cur.length() > 0) cur.append('\n');
            cur.append(para);
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }
}
