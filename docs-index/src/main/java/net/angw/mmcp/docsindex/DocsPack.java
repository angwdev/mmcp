package net.angw.mmcp.docsindex;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

/**
 * A built docs pack as shipped in an addon jar under {@value #ROOT}:
 * <ul>
 *   <li>{@code pack.properties}: {@code title}, {@code built}, and {@code source.<name>.<key>} lines copied from the
 *       addon's {@code docs.lock} (url, commit or version, sha256, license);</li>
 *   <li>{@code index.bin}: the {@link Bm25Index} with chunks and page list;</li>
 *   <li>{@code pages/<path>.md}: the pages, read on demand.</li>
 * </ul>
 */
public final class DocsPack {
    public static final String ROOT = "mmcp/docs/";

    /** Opens a resource of the pack by its path below {@value #ROOT}; null when missing. */
    @FunctionalInterface
    public interface Resources {
        InputStream open(String path) throws IOException;
    }

    /** A search result. {@code snippet} is plain text around the first matching term. */
    public record Result(String page, String title, String section, String anchor, String snippet, double score) {}

    private final Map<String, String> meta;
    private final Bm25Index index;
    private final Resources resources;

    private DocsPack(Map<String, String> meta, Bm25Index index, Resources resources) {
        this.meta = Collections.unmodifiableMap(meta);
        this.index = index;
        this.resources = resources;
    }

    /** Loads a pack; returns null when the resources hold no pack. */
    public static DocsPack load(Resources resources) throws IOException {
        Map<String, String> meta = new TreeMap<>();
        try (InputStream p = resources.open("pack.properties")) {
            if (p == null) return null;
            Properties props = new Properties();
            props.load(new StringReader(new String(p.readAllBytes(), StandardCharsets.UTF_8)));
            for (String k : props.stringPropertyNames()) meta.put(k, props.getProperty(k));
        }
        try (InputStream i = resources.open("index.bin")) {
            if (i == null) throw new IOException("docs pack has pack.properties but no index.bin");
            return new DocsPack(meta, Bm25Index.read(new BufferedInputStream(i)), resources);
        }
    }

    public static DocsPack of(Map<String, String> meta, Bm25Index index, Resources resources) {
        return new DocsPack(new TreeMap<>(meta), index, resources);
    }

    public Map<String, String> meta() {
        return meta;
    }

    public String title() {
        return meta.getOrDefault("title", "");
    }

    /** {@code source.<name>.*} entries grouped by source name. */
    public Map<String, Map<String, String>> sources() {
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        for (var e : meta.entrySet()) {
            if (!e.getKey().startsWith("source.")) continue;
            String rest = e.getKey().substring(7);
            int dot = rest.indexOf('.');
            if (dot <= 0) continue;
            out.computeIfAbsent(rest.substring(0, dot), k -> new TreeMap<>()).put(rest.substring(dot + 1), e.getValue());
        }
        return out;
    }

    public List<Bm25Index.PageInfo> pages() {
        return index.pages();
    }

    public int chunkCount() {
        return index.chunks().size();
    }

    public List<Result> search(String query, int limit) {
        List<Result> out = new ArrayList<>();
        List<String> q = Tokenizer.terms(query);
        for (Bm25Index.Hit h : index.search(query, limit, null)) {
            Chunk c = index.chunks().get(h.chunk());
            out.add(new Result(c.page(), c.title(), c.section(), c.anchor(), snippet(c.text(), q), h.score()));
        }
        return out;
    }

    /** The page's markdown, or null when the pack has no such page. */
    public String page(String path) throws IOException {
        if (path.contains("..") || path.startsWith("/")) return null;
        try (InputStream in = resources.open("pages/" + path + ".md")) {
            return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** One section of a page by anchor (heading slug), up to the next heading of the same or a higher level. */
    public static String section(String markdown, String anchor) {
        String[] lines = MarkdownChunker.splitFrontMatter(markdown).body().split("\n", -1);
        StringBuilder out = null;
        int level = 0;
        boolean fence = false;
        for (String line : lines) {
            String t = line.stripLeading();
            if (t.startsWith("```") || t.startsWith("~~~")) fence = !fence;
            int h = 0;
            if (!fence) while (h < line.length() && line.charAt(h) == '#') h++;
            boolean heading = h >= 1 && h <= 6 && line.length() > h && line.charAt(h) == ' ';
            if (heading && out != null && h <= level) break;
            if (heading && out == null && MarkdownChunker.slug(line.substring(h + 1)).equals(anchor)) {
                out = new StringBuilder();
                level = h;
            }
            if (out != null) out.append(line).append('\n');
        }
        return out == null ? null : out.toString().strip();
    }

    static String snippet(String text, List<String> terms) {
        String flat = text.replaceAll("\\s+", " ").strip();
        // Searched in the text itself, not in a lower-cased copy: lower-casing can change the length (U+0130 becomes
        // two characters), and an index into the copy would then be wrong, or past the end, in the text.
        int at = -1;
        for (String t : terms) {
            int i = indexOfIgnoreCase(flat, t);
            if (i >= 0 && (at < 0 || i < at)) at = i;
        }
        int width = 240;
        if (flat.length() <= width) return flat;
        int start = Math.max(0, (at < 0 ? 0 : at) - 60);
        int end = Math.min(flat.length(), start + width);
        if (start > 0) {
            int sp = flat.indexOf(' ', start);
            if (sp > 0 && sp < at) start = sp + 1;
        }
        if (end < flat.length()) {
            int sp = flat.lastIndexOf(' ', end);
            if (sp > start) end = sp;
        }
        return (start > 0 ? "…" : "") + flat.substring(start, end) + (end < flat.length() ? "…" : "");
    }

    /** The first place {@code term} stands in {@code text}, whatever the case; -1 when it does not. */
    private static int indexOfIgnoreCase(String text, String term) {
        if (term.isEmpty()) return -1;
        for (int i = 0, last = text.length() - term.length(); i <= last; i++) {
            if (text.regionMatches(true, i, term, 0, term.length())) return i;
        }
        return -1;
    }
}
