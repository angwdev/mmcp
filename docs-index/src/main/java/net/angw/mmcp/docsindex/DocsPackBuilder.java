package net.angw.mmcp.docsindex;

import java.io.IOException;
import java.io.OutputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Builds a docs pack from a tree of markdown pages:
 * <pre>java -cp mmcp-docs.jar net.angw.mmcp.docsindex.DocsPackBuilder --src DIR --out DIR [--lock FILE] [--title TEXT]</pre>
 * Writes {@code <out>/mmcp/docs/{pack.properties,index.bin,pages/...}}. Every {@code *.md} under {@code --src} is a
 * page; its path relative to {@code --src}, without {@code .md} and with '/' separators, is the page path. The
 * {@code --lock} file (properties format, {@code <source>.<key>=value}) is copied into pack.properties as
 * {@code source.<source>.<key>}. The output is deterministic: no timestamps unless {@code --built} is given.
 */
public final class DocsPackBuilder {
    private DocsPackBuilder() {}

    public static void main(String[] args) throws IOException {
        Map<String, String> opt = new TreeMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) {
            if (!args[i].startsWith("--")) usage("unexpected argument " + args[i]);
            opt.put(args[i].substring(2), args[i + 1]);
        }
        if (args.length % 2 != 0) usage("missing value for " + args[args.length - 1]);
        if (!opt.containsKey("src") || !opt.containsKey("out")) usage("--src and --out are required");
        Path lock = opt.containsKey("lock") ? Path.of(opt.get("lock")) : null;
        Result r = build(Path.of(opt.get("src")), Path.of(opt.get("out")), lock, opt.getOrDefault("title", ""), opt.get("built"));
        System.out.println("docs pack: " + r.pages() + " pages, " + r.chunks() + " chunks, " + r.terms() + " terms -> " + r.root());
    }

    private static void usage(String why) {
        System.err.println(why);
        System.err.println("usage: DocsPackBuilder --src DIR --out DIR [--lock FILE] [--title TEXT] [--built TEXT]");
        System.exit(2);
    }

    public record Result(Path root, int pages, int chunks, int terms) {}

    public static Result build(Path src, Path out, Path lock, String title, String built) throws IOException {
        if (!Files.isDirectory(src)) throw new IOException("not a directory: " + src);
        List<Path> files;
        try (Stream<Path> s = Files.walk(src)) {
            files = s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".md")).sorted().toList();
        }
        Path root = out.resolve(DocsPack.ROOT);
        Path pagesDir = root.resolve("pages");
        if (Files.isDirectory(root)) deleteTree(root);
        Files.createDirectories(pagesDir);

        List<Chunk> chunks = new ArrayList<>();
        List<Bm25Index.PageInfo> pages = new ArrayList<>();
        for (Path f : files) {
            String rel = src.relativize(f).toString().replace('\\', '/');
            String page = rel.substring(0, rel.length() - 3);
            String md = Files.readString(f, StandardCharsets.UTF_8);
            String body = MarkdownChunker.splitFrontMatter(md).body();
            pages.add(new Bm25Index.PageInfo(page, MarkdownChunker.title(body, page.substring(page.lastIndexOf('/') + 1))));
            chunks.addAll(MarkdownChunker.chunk(page, md));
            Path dest = pagesDir.resolve(rel);
            Files.createDirectories(dest.getParent());
            Files.writeString(dest, md, StandardCharsets.UTF_8);
        }
        Bm25Index index = Bm25Index.build(chunks, pages);
        try (OutputStream os = Files.newOutputStream(root.resolve("index.bin"))) {
            index.write(os);
        }

        TreeMap<String, String> meta = new TreeMap<>();
        if (!title.isEmpty()) meta.put("title", title);
        if (built != null) meta.put("built", built);
        if (lock != null) {
            Properties p = new Properties();
            p.load(new StringReader(Files.readString(lock, StandardCharsets.UTF_8)));
            for (String k : p.stringPropertyNames()) meta.put("source." + k, p.getProperty(k));
        }
        Files.writeString(root.resolve("pack.properties"), properties(meta), StandardCharsets.UTF_8);
        return new Result(root, pages.size(), chunks.size(), index.termCount());
    }

    /** Properties text without the timestamp comment {@link Properties#store} adds, in key order. */
    static String properties(Map<String, String> meta) throws IOException {
        StringBuilder b = new StringBuilder("# MMCP docs pack\n");
        for (var e : meta.entrySet()) {
            Properties one = new Properties();
            one.setProperty(e.getKey(), e.getValue());
            StringWriter w = new StringWriter();
            one.store(w, null);
            for (String line : w.toString().split("\n")) {
                if (!line.startsWith("#") && !line.isBlank()) b.append(line.strip()).append('\n');
            }
        }
        return b.toString();
    }

    private static void deleteTree(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) Files.delete(p);
        }
    }
}
