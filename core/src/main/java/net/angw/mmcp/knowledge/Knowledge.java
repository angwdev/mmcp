package net.angw.mmcp.knowledge;

import net.angw.mmcp.core.Tunables;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;
import net.angw.mmcp.docsindex.Bm25Index;
import net.angw.mmcp.docsindex.DocsPack;

/**
 * Skills and docs packs contributed by addons, keyed by addon id. Thread-safe: readers see an immutable snapshot,
 * {@link #add}/{@link #remove} replace it. Listeners run after every change (the MCP transport resyncs prompts and
 * resources from them).
 *
 * <p>An addon jar carries:
 * <ul>
 *   <li>{@code mmcp/skills/index.txt}: every file below {@code mmcp/skills/}, one path per line (generated at build
 *       time, because a class loader cannot list a directory), and the files themselves;</li>
 *   <li>{@code mmcp/docs/}: a docs pack built by {@code DocsPackBuilder}.</li>
 * </ul>
 *
 * <p>URIs: {@code mmcp://docs/<addon>/<page>} and {@code mmcp://skills/<skill>/<path>}.
 */
public final class Knowledge {
    public static final String DOCS_PREFIX = "mmcp://docs/";
    public static final String SKILLS_PREFIX = "mmcp://skills/";

    /** Opens a resource of an addon jar by its path (e.g. {@code mmcp/skills/index.txt}); null when missing. */
    @FunctionalInterface
    public interface Opener {
        InputStream open(String path) throws IOException;
    }

    /** What one addon contributed, for the catalog. */
    public record Contribution(String addon, List<String> skills, String docsTitle, int docPages, List<String> warnings) {}

    /** A search hit across packs. */
    public record Hit(String addon, String uri, String title, String section, String anchor, String snippet, double score) {}

    /** A resource's content. */
    public record Content(String uri, String mimeType, String text) {}

    private record Entry(Contribution contribution, Map<String, Skill> skills, Map<String, Opener> skillFiles,
                         DocsPack docs, Opener opener) {}

    private final Logger logger;
    private volatile Map<String, Entry> entries = Map.of();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    public Knowledge(Logger logger) {
        this.logger = logger;
    }

    public void onChange(Runnable r) {
        listeners.add(r);
    }

    private void changed() {
        for (Runnable r : listeners) {
            try {
                r.run();
            } catch (RuntimeException e) {
                logger.warning("Knowledge listener failed: " + e);
            }
        }
    }

    /** Loads an addon's skills and docs; replaces what the same addon contributed before. Never throws for bad content. */
    public Contribution add(String addon, Opener opener) {
        List<String> warnings = new ArrayList<>();
        Map<String, Skill> skills = new TreeMap<>();
        Map<String, Opener> skillFiles = new LinkedHashMap<>();
        loadSkills(addon, opener, skills, skillFiles, warnings);
        DocsPack docs = null;
        try {
            docs = DocsPack.load(p -> opener.open(DocsPack.ROOT + p));
        } catch (IOException | RuntimeException e) {
            warnings.add("docs pack not loaded: " + e.getMessage());
        }
        synchronized (this) {
            // A skill name already taken by another addon keeps its first owner.
            for (var it = skills.keySet().iterator(); it.hasNext(); ) {
                String name = it.next();
                for (Entry e : entries.values()) {
                    if (!e.contribution.addon().equals(addon) && e.skills.containsKey(name)) {
                        warnings.add("skill " + name + " is already provided by " + e.contribution.addon() + "; skipped");
                        it.remove();
                        break;
                    }
                }
            }
            Contribution c = new Contribution(addon, List.copyOf(skills.keySet()), docs == null ? null : docs.title(),
                    docs == null ? 0 : docs.pages().size(), List.copyOf(warnings));
            Map<String, Entry> next = new TreeMap<>(entries);
            next.put(addon, new Entry(c, Map.copyOf(skills), Map.copyOf(skillFiles), docs, opener));
            entries = Map.copyOf(next);
            for (String w : warnings) logger.warning("Addon " + addon + ": " + w);
            changed();
            return c;
        }
    }

    public synchronized void remove(String addon) {
        if (!entries.containsKey(addon)) return;
        Map<String, Entry> next = new TreeMap<>(entries);
        next.remove(addon);
        entries = Map.copyOf(next);
        changed();
    }

    private static void loadSkills(String addon, Opener opener, Map<String, Skill> skills, Map<String, Opener> files,
                                   List<String> warnings) {
        String index;
        try {
            index = read(opener, "mmcp/skills/index.txt");
        } catch (IOException e) {
            warnings.add("skills index unreadable: " + e.getMessage());
            return;
        }
        if (index == null) return;
        Map<String, List<String>> byFolder = new TreeMap<>();
        for (String line : index.split("\n")) {
            String path = line.strip();
            if (path.isEmpty() || path.startsWith("#") || path.equals("index.txt")) continue;
            if (path.contains("..") || path.startsWith("/") || path.contains("\\")) {
                warnings.add("skills index: bad path " + path);
                continue;
            }
            int slash = path.indexOf('/');
            if (slash <= 0) continue;
            byFolder.computeIfAbsent(path.substring(0, slash), k -> new ArrayList<>()).add(path.substring(slash + 1));
        }
        for (var e : byFolder.entrySet()) {
            String folder = e.getKey();
            if (!e.getValue().contains("SKILL.md")) {
                warnings.add("skill folder " + folder + " has no SKILL.md");
                continue;
            }
            try {
                String md = read(opener, "mmcp/skills/" + folder + "/SKILL.md");
                if (md == null) throw new IOException("SKILL.md listed but missing from the jar");
                List<String> refs = e.getValue().stream().filter(p -> !p.equals("SKILL.md")).sorted().toList();
                Skill s = SkillParser.parse(addon, folder, md, refs);
                skills.put(s.name(), s);
                files.put(s.name(), p -> opener.open("mmcp/skills/" + folder + "/" + p));
            } catch (IOException | RuntimeException ex) {
                warnings.add("skill " + folder + " not loaded: " + ex.getMessage());
            }
        }
    }

    private static String read(Opener opener, String path) throws IOException {
        try (InputStream in = opener.open(path)) {
            if (in == null) return null;
            int max = Tunables.get().knowledgeFileBytes();
            byte[] b = in.readNBytes(max + 1);
            if (b.length > max) throw new IOException(path + " is larger than " + max + " bytes (limits.knowledge-file-bytes)");
            return new String(b, StandardCharsets.UTF_8);
        }
    }

    // ------------------------------------------------------------------ queries

    public List<Contribution> contributions() {
        return entries.values().stream().map(Entry::contribution).toList();
    }

    public Contribution contribution(String addon) {
        Entry e = entries.get(addon);
        return e == null ? null : e.contribution;
    }

    public List<Skill> skills() {
        List<Skill> out = new ArrayList<>();
        for (Entry e : entries.values()) out.addAll(e.skills.values());
        out.sort(Comparator.comparing(Skill::name));
        return out;
    }

    public Skill skill(String name) {
        for (Entry e : entries.values()) {
            Skill s = e.skills.get(name);
            if (s != null) return s;
        }
        return null;
    }

    /** Ids of addons that have a docs pack. */
    public List<String> docAddons() {
        return entries.values().stream().filter(e -> e.docs != null).map(e -> e.contribution.addon()).toList();
    }

    /** Top-level pages of every pack (paths without '/'), for resources/list. */
    public List<Content> topPages() {
        List<Content> out = new ArrayList<>();
        for (Entry e : entries.values()) {
            if (e.docs == null) continue;
            for (Bm25Index.PageInfo p : e.docs.pages()) {
                if (!p.path().contains("/")) out.add(new Content(docUri(e.contribution.addon(), p.path()), "text/markdown", p.title()));
            }
        }
        return out;
    }

    public List<Hit> search(String query, String addon, int limit) {
        List<Hit> hits = new ArrayList<>();
        for (Entry e : entries.values()) {
            if (e.docs == null || (addon != null && !addon.equals(e.contribution.addon()))) continue;
            for (DocsPack.Result r : e.docs.search(query, limit)) {
                String uri = docUri(e.contribution.addon(), r.page());
                hits.add(new Hit(e.contribution.addon(), uri, r.title(), r.section(), r.anchor(), r.snippet(), r.score()));
            }
        }
        hits.sort(Comparator.comparingDouble(Hit::score).reversed());
        return hits.size() > limit ? List.copyOf(hits.subList(0, limit)) : hits;
    }

    /** Reads {@code mmcp://docs/...} or {@code mmcp://skills/...}; null when there is no such resource. */
    public Content read(String uri) throws IOException {
        if (uri.startsWith(DOCS_PREFIX)) {
            String rest = uri.substring(DOCS_PREFIX.length());
            int slash = rest.indexOf('/');
            if (slash <= 0) return null;
            Entry e = entries.get(rest.substring(0, slash));
            if (e == null || e.docs == null) return null;
            String page = stripMd(rest.substring(slash + 1));
            String md = e.docs.page(page);
            return md == null ? null : new Content(uri, "text/markdown", withHeader(e, page, md));
        }
        if (uri.startsWith(SKILLS_PREFIX)) {
            String rest = uri.substring(SKILLS_PREFIX.length());
            int slash = rest.indexOf('/');
            if (slash <= 0) return null;
            Skill s = skill(rest.substring(0, slash));
            if (s == null) return null;
            String path = rest.substring(slash + 1);
            if (path.contains("..") || path.startsWith("/")) return null;
            if (path.equals("SKILL.md")) return new Content(uri, "text/markdown", render(s, Map.of()));
            if (!s.references().contains(path)) return null;
            Entry e = entries.get(s.addon());
            if (e == null) return null; // the addon went away between the two lookups
            String text = read(e.skillFiles.get(s.name()), path);
            return text == null ? null : new Content(uri, path.endsWith(".md") ? "text/markdown" : "text/plain", text);
        }
        return null;
    }

    /** The text of a skill as a prompt: its body, the arguments given, and links to its reference files. */
    public static String render(Skill s, Map<String, String> args) {
        StringBuilder b = new StringBuilder();
        b.append("# Skill: ").append(s.name()).append("\n\n").append(s.description()).append("\n\n");
        if (!args.isEmpty()) {
            b.append("Arguments:\n");
            for (var a : args.entrySet()) b.append("- ").append(a.getKey()).append(": ").append(a.getValue()).append('\n');
            b.append('\n');
        }
        b.append(s.body()).append('\n');
        if (!s.references().isEmpty()) {
            b.append("\n## Reference files\n\nRead these when the steps above point to them (resources/read, or docs_get):\n");
            for (String r : s.references()) b.append("- ").append(skillUri(s.name(), r)).append('\n');
        }
        return b.toString();
    }

    private static String withHeader(Entry e, String page, String md) {
        Map<String, Map<String, String>> sources = e.docs.sources();
        if (sources.isEmpty()) return md;
        StringBuilder b = new StringBuilder("<!-- ").append(e.contribution.addon()).append(" docs");
        for (var s : sources.entrySet()) {
            b.append(" | ").append(s.getKey());
            Map<String, String> v = s.getValue();
            if (v.containsKey("url")) b.append(' ').append(v.get("url"));
            if (v.containsKey("commit")) b.append(" @").append(v.get("commit"), 0, Math.min(12, v.get("commit").length()));
            if (v.containsKey("version")) b.append(" v").append(v.get("version"));
            if (v.containsKey("license")) b.append(" (").append(v.get("license")).append(')');
        }
        return b.append(" -->\n").append(md).toString();
    }

    private static String stripMd(String page) {
        return page.endsWith(".md") ? page.substring(0, page.length() - 3) : page;
    }

    public static String docUri(String addon, String page) {
        return DOCS_PREFIX + addon + "/" + page;
    }

    public static String skillUri(String skill, String path) {
        return SKILLS_PREFIX + skill + "/" + path;
    }
}
