package net.angw.mmcp.docsindex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DocsIndexTest {

    @Test
    void tokenizerKeepsCompoundsAndParts() {
        assertEquals(List.of("player.fly_speed", "player", "fly_speed", "tag"), Tokenizer.terms("The <player.fly_speed> tag!"));
        assertEquals(List.of("make", "npc", "shop"), Tokenizer.terms("How do I make an NPC shop?"));
        assertEquals(List.of("minecraft:diamond", "minecraft", "diamond"), Tokenizer.terms("minecraft:diamond"));
    }

    @Test
    void chunkerSplitsOnHeadingsAndMergesSmallSections() {
        String md = """
                ---
                source: https://example.org
                ---
                # Narrate

                Shows text to a player.

                ## Syntax

                narrate [<text>] (targets:<player>|...)

                ## Usage

                ```
                # a comment inside a fence, not a heading
                - narrate "hello"
                ```
                """;
        List<Chunk> chunks = MarkdownChunker.chunk("commands/narrate", md);
        // All three sections are tiny, so they merge into one chunk that keeps the page title.
        assertEquals(1, chunks.size());
        Chunk c = chunks.get(0);
        assertEquals("Narrate", c.title());
        assertEquals("commands/narrate", c.page());
        assertTrue(c.text().contains("narrate \"hello\""));
        assertFalse(c.text().contains("source: https"), "front matter is not indexed");
    }

    @Test
    void chunkerKeepsLargeSectionsApartAndSplitsHugeOnes() {
        String para = "Lorem ipsum dolor sit amet, consectetur adipiscing elit. ".repeat(20) + "\n\n";
        String md = "# Big\n\n## One\n\n" + para.repeat(2) + "## Two\n\n" + para.repeat(8);
        List<Chunk> chunks = MarkdownChunker.chunk("big", md);
        assertTrue(chunks.size() >= 3, "got " + chunks.size());
        for (Chunk c : chunks) assertTrue(c.text().length() <= MarkdownChunker.MAX_CHARS, "chunk too large: " + c.text().length());
        assertTrue(chunks.stream().anyMatch(c -> c.section().equals("Two") && c.anchor().equals("two")));
    }

    @Test
    void bm25RanksTitleMatchesFirstAndRoundTrips() throws Exception {
        List<Chunk> chunks = new ArrayList<>();
        chunks.add(new Chunk("commands/narrate", "Narrate", "", "", "Shows text in chat to one or more players."));
        chunks.add(new Chunk("commands/announce", "Announce", "", "", "Broadcasts a message to every player; unlike narrate it reaches all."));
        chunks.add(new Chunk("tags/player", "PlayerTag", "money", "money", "Returns the amount of money the player has, through Vault."));
        chunks.add(new Chunk("guide/shops", "Shops", "Prices", "prices", "Set prices for a shop with money or items."));
        List<Bm25Index.PageInfo> pages = List.of(new Bm25Index.PageInfo("commands/narrate", "Narrate"));
        Bm25Index idx = Bm25Index.build(chunks, pages);

        List<Bm25Index.Hit> hits = idx.search("narrate", 10, null);
        assertEquals(2, hits.size());
        assertEquals(0, hits.get(0).chunk(), "the page titled Narrate beats a passing mention");

        assertEquals(2, idx.search("player money", 1, null).get(0).chunk());
        assertEquals(3, idx.search("shop prices", 5, null).get(0).chunk());
        assertTrue(idx.search("the of and", 5, null).isEmpty(), "stop words alone match nothing");
        assertEquals(1, idx.search("narrate", 10, d -> d != 0).size(), "filter applies");

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        idx.write(bos);
        Bm25Index back = Bm25Index.read(new ByteArrayInputStream(bos.toByteArray()));
        assertEquals(idx.chunks(), back.chunks());
        assertEquals(idx.pages(), back.pages());
        assertEquals(hits, back.search("narrate", 10, null));
    }

    @Test
    void builderWritesALoadablePack(@TempDir Path tmp) throws Exception {
        Path src = tmp.resolve("src");
        Files.createDirectories(src.resolve("commands"));
        Files.writeString(src.resolve("index.md"), "# Example docs\n\nStart here. See the hello command.\n");
        Files.writeString(src.resolve("commands/hello.md"), """
                # Hello

                Says hello.

                ## Arguments

                `name`: who to greet.

                ## Examples

                hello Steve
                """);
        Path lock = tmp.resolve("docs.lock");
        Files.writeString(lock, "example.url=https://example.org/docs\nexample.license=MIT\n");
        Path out = tmp.resolve("out");
        DocsPackBuilder.Result r = DocsPackBuilder.build(src, out, lock, "Example", null);
        assertEquals(2, r.pages());

        Path root = out.resolve(DocsPack.ROOT);
        DocsPack pack = DocsPack.load(p -> {
            Path f = root.resolve(p);
            return Files.exists(f) ? Files.newInputStream(f) : (InputStream) null;
        });
        assertNotNull(pack);
        assertEquals("Example", pack.title());
        assertEquals(Map.of("example", Map.of("url", "https://example.org/docs", "license", "MIT")), pack.sources());
        assertEquals(List.of("commands/hello", "index"), pack.pages().stream().map(Bm25Index.PageInfo::path).toList());

        List<DocsPack.Result> res = pack.search("greet", 5);
        assertEquals("commands/hello", res.get(0).page());
        assertTrue(res.get(0).snippet().contains("greet"));

        String page = pack.page("commands/hello");
        assertTrue(page.startsWith("# Hello"));
        assertEquals("## Arguments\n\n`name`: who to greet.", DocsPack.section(page, "arguments"));
        assertNull(DocsPack.section(page, "nope"));
        assertNull(pack.page("../secret"));
        assertNull(pack.page("missing"));

        // Deterministic output: building again gives identical bytes.
        byte[] first = Files.readAllBytes(root.resolve("index.bin"));
        String props = Files.readString(root.resolve("pack.properties"));
        DocsPackBuilder.build(src, out, lock, "Example", null);
        assertEquals(props, Files.readString(root.resolve("pack.properties")));
        assertTrue(java.util.Arrays.equals(first, Files.readAllBytes(root.resolve("index.bin"))));
    }

    @Test
    void snippetSurvivesTextThatGrowsWhenLowerCased() {
        // U+0130 lower-cases to two characters, so an index found in a lower-cased copy points past the match, and
        // with enough of them past the end of the text.
        String dotted = "\u0130".repeat(400);
        String text = dotted + " then the keyword stands here " + "x".repeat(300);
        String s = DocsPack.snippet(text, List.of("keyword"));
        assertTrue(s.contains("keyword"), s);
        // Near the end of the text, where the shifted index used to run past it.
        String tail = DocsPack.snippet("word ".repeat(60) + dotted + " final keyword", List.of("keyword"));
        assertTrue(tail.endsWith("keyword"), tail);
        // Case does not matter, and the earliest of several terms wins.
        String mixed = DocsPack.snippet("a".repeat(300) + " Narrate and KEYWORD " + "b".repeat(300), List.of("keyword", "narrate"));
        assertTrue(mixed.contains("Narrate and KEYWORD"), mixed);
        // No term in the text: the start of it.
        assertTrue(DocsPack.snippet("start " + "y".repeat(400), List.of("absent")).startsWith("start"));
        assertEquals("short text", DocsPack.snippet("short   text", List.of("text")));
    }

    @FunctionalInterface
    private interface Body {
        void write(DataOutputStream out) throws IOException;
    }

    /** An index file with a valid header and whatever {@code body} writes after it. */
    private static byte[] indexFile(Body body) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        Bm25Index.build(List.of(), List.of()).write(bos);
        byte[] header = Arrays.copyOf(bos.toByteArray(), 8);
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(file);
        out.write(header);
        body.write(out);
        out.flush();
        return file.toByteArray();
    }

    private static void text(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    /** No pages, then {@code chunks} one-word chunks. */
    private static void chunks(DataOutputStream out, int chunks) throws IOException {
        out.writeInt(0);
        out.writeInt(chunks);
        for (int i = 0; i < chunks; i++) {
            for (String field : List.of("page" + i, "Title", "", "", "word")) text(out, field);
            out.writeInt(1);
        }
    }

    private static void refused(String what, Body body) throws IOException {
        byte[] file = indexFile(body);
        IOException e = assertThrows(IOException.class, () -> Bm25Index.read(new ByteArrayInputStream(file)), what);
        assertNotNull(e.getMessage(), what);
    }

    @Test
    void readRefusesImpossibleCountsWithoutAllocatingThem() throws Exception {
        for (int count : new int[] {-1, Integer.MIN_VALUE, Integer.MAX_VALUE, (1 << 20) + 1}) {
            refused("page count " + count, out -> out.writeInt(count));
            refused("chunk count " + count, out -> {
                out.writeInt(0);
                out.writeInt(count);
            });
        }
        for (int count : new int[] {-1, Integer.MAX_VALUE, (1 << 22) + 1}) {
            refused("term count " + count, out -> {
                chunks(out, 2);
                out.writeInt(count);
            });
        }
        // A count the bounds allow but the file does not hold: the end of the file is reached, nothing is reserved for it.
        refused("a million chunks that are not there", out -> {
            out.writeInt(0);
            out.writeInt(1 << 20);
        });
        refused("string length beyond the file", out -> {
            out.writeInt(1);
            out.writeInt(1 << 20);
            out.write(new byte[10]);
        });
        refused("negative string length", out -> {
            out.writeInt(1);
            out.writeInt(-5);
        });
        refused("negative chunk length", out -> {
            out.writeInt(0);
            out.writeInt(1);
            for (int i = 0; i < 5; i++) text(out, "x");
            out.writeInt(-1);
        });
    }

    @Test
    void readValidatesPostingsAndTermOrder() throws Exception {
        // More postings than chunks, a chunk id that does not exist, ids out of order or repeated, a negative frequency.
        int[][][] bad = {
                {{0, 1}, {1, 1}, {2, 1}},
                {{2, 1}},
                {{-1, 1}},
                {{1, 1}, {0, 1}},
                {{0, 1}, {0, 1}},
                {{0, -3}},
        };
        for (int[][] postings : bad) {
            refused("postings " + Arrays.deepToString(postings), out -> {
                chunks(out, 2);
                out.writeInt(1);
                text(out, "word");
                out.writeInt(postings.length);
                for (int[] p : postings) {
                    out.writeInt(p[0]);
                    out.writeInt(p[1]);
                }
            });
        }
        refused("postings count -1", out -> {
            chunks(out, 2);
            out.writeInt(1);
            text(out, "word");
            out.writeInt(-1);
        });
        for (List<String> terms : List.of(List.of("b", "a"), List.of("a", "a"))) {
            refused("terms " + terms, out -> {
                chunks(out, 1);
                out.writeInt(terms.size());
                for (String t : terms) {
                    text(out, t);
                    out.writeInt(0);
                }
            });
        }
        // The same shape with everything in order reads, and can be searched.
        Bm25Index ok = Bm25Index.read(new ByteArrayInputStream(indexFile(out -> {
            chunks(out, 2);
            out.writeInt(2);
            text(out, "title");
            out.writeInt(1);
            out.writeInt(1);
            out.writeInt(3);
            text(out, "word");
            out.writeInt(2);
            out.writeInt(0);
            out.writeInt(1);
            out.writeInt(1);
            out.writeInt(1);
        })));
        assertEquals(2, ok.search("word", 5, null).size());
        assertEquals(1, ok.search("title", 5, null).get(0).chunk());
    }

    @Test
    void everyTruncatedIndexIsAnIoError() throws Exception {
        List<Chunk> chunks = List.of(new Chunk("a", "Alpha", "One", "one", "first words here"), new Chunk("b", "Beta", "", "", "second words"));
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        Bm25Index.build(chunks, List.of(new Bm25Index.PageInfo("a", "Alpha"))).write(bos);
        byte[] full = bos.toByteArray();
        assertEquals(chunks, Bm25Index.read(new ByteArrayInputStream(full)).chunks());
        for (int cut = 0; cut < full.length; cut++) {
            byte[] part = Arrays.copyOf(full, cut);
            assertThrows(IOException.class, () -> Bm25Index.read(new ByteArrayInputStream(part)), "cut at " + cut);
        }
        // An empty index is a valid one.
        ByteArrayOutputStream empty = new ByteArrayOutputStream();
        Bm25Index.build(List.of(), List.of()).write(empty);
        assertTrue(Bm25Index.read(new ByteArrayInputStream(empty.toByteArray())).search("anything", 5, null).isEmpty());
    }

    @Test
    void frontMatterMayBeEmpty() {
        // A page that is only the two fences used to throw StringIndexOutOfBoundsException.
        assertEquals(new MarkdownChunker.Page("", ""), MarkdownChunker.splitFrontMatter("---\n---"));
        assertEquals(new MarkdownChunker.Page("", ""), MarkdownChunker.splitFrontMatter("---\n---\n"));
        assertEquals(new MarkdownChunker.Page("", "# Title\n"), MarkdownChunker.splitFrontMatter("---\n---\n# Title\n"));
        assertEquals(new MarkdownChunker.Page("", "body"), MarkdownChunker.splitFrontMatter("---\r\n---\r\nbody"));
        assertEquals(new MarkdownChunker.Page("", "# Title\n"), MarkdownChunker.splitFrontMatter("---\n\n---\n# Title\n"));
        // As before for front matter with something in it, and for pages without any.
        assertEquals(new MarkdownChunker.Page("name: x", "body"), MarkdownChunker.splitFrontMatter("---\nname: x\n---\nbody"));
        assertEquals(new MarkdownChunker.Page("name: x", ""), MarkdownChunker.splitFrontMatter("---\nname: x\n---"));
        assertEquals(new MarkdownChunker.Page("", "---\nno closing line"), MarkdownChunker.splitFrontMatter("---\nno closing line"));
        assertEquals(new MarkdownChunker.Page("", "---"), MarkdownChunker.splitFrontMatter("---"));
        assertEquals(new MarkdownChunker.Page("", "plain"), MarkdownChunker.splitFrontMatter("plain"));
        assertEquals("fallback", MarkdownChunker.title(MarkdownChunker.splitFrontMatter("---\n---").body(), "fallback"));
        assertTrue(MarkdownChunker.chunk("empty", "---\n---").isEmpty());
        assertNull(DocsPack.section("---\n---", "anything"));
    }
}
