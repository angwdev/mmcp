package net.angw.mmcp.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import java.util.stream.Stream;
import net.angw.mmcp.docsindex.DocsPackBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KnowledgeTest {

    private static final String SKILL = """
            ---
            name: shop-setup
            description: Use when asked to make an NPC sell items.
            arguments:
              - name: npc_id
                description: The NPC
                required: true
            ---

            # Set up a shop

            1. Read references/prices.md.
            """;

    /** An addon jar as a map of resource path -> text. */
    private static Knowledge.Opener jar(Map<String, String> files) {
        return p -> files.containsKey(p) ? new ByteArrayInputStream(files.get(p).getBytes(StandardCharsets.UTF_8)) : null;
    }

    /** Adds a built docs pack under mmcp/docs/ to {@code files}. */
    private static void addDocs(Map<String, String> files, Path tmp) throws Exception {
        Path src = tmp.resolve("docs");
        Files.createDirectories(src.resolve("cmd"));
        Files.writeString(src.resolve("index.md"), "# Shops addon\n\nMake NPC shops.\n");
        Files.writeString(src.resolve("cmd/shop.md"), "# npc shop\n\nOpens the shop editor.\n\n## Prices\n\nCosts in money or items.\n");
        Path lock = tmp.resolve("docs.lock");
        Files.writeString(lock, "wiki.url=https://example.org\nwiki.license=own words\n");
        DocsPackBuilder.build(src, tmp.resolve("out"), lock, "Shops", null);
        Path root = tmp.resolve("out");
        try (Stream<Path> s = Files.walk(root)) {
            for (Path f : s.filter(Files::isRegularFile).toList()) {
                // index.bin is binary: keep it byte-exact through ISO-8859-1.
                files.put(root.relativize(f).toString().replace('\\', '/'), new String(Files.readAllBytes(f), StandardCharsets.ISO_8859_1));
            }
        }
    }

    private static Knowledge.Opener binaryAware(Map<String, String> files) {
        return p -> {
            String v = files.get(p);
            if (v == null) return null;
            boolean binary = p.endsWith(".bin") || p.startsWith("mmcp/docs/");
            return (InputStream) new ByteArrayInputStream(v.getBytes(binary ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8));
        };
    }

    @Test
    void loadsSkillsAndDocsAndServesThem(@TempDir Path tmp) throws Exception {
        Map<String, String> files = new HashMap<>();
        files.put("mmcp/skills/index.txt", "shop-setup/SKILL.md\nshop-setup/references/prices.md\nbroken/SKILL.md\n");
        files.put("mmcp/skills/shop-setup/SKILL.md", SKILL);
        files.put("mmcp/skills/shop-setup/references/prices.md", "# Prices\nUse whole numbers.\n");
        files.put("mmcp/skills/broken/SKILL.md", "no front matter");
        addDocs(files, tmp);

        Knowledge k = new Knowledge(Logger.getAnonymousLogger());
        AtomicInteger changes = new AtomicInteger();
        k.onChange(changes::incrementAndGet);
        Knowledge.Contribution c = k.add("shops", binaryAware(files));

        assertEquals(List.of("shop-setup"), c.skills());
        assertEquals(1, c.warnings().size(), "the broken skill is reported, not thrown: " + c.warnings());
        assertEquals("Shops", c.docsTitle());
        assertEquals(2, c.docPages());
        assertEquals(1, changes.get());

        Skill s = k.skill("shop-setup");
        assertNotNull(s);
        assertEquals(List.of(new Skill.Arg("npc_id", "The NPC", true)), s.arguments());
        assertEquals(List.of("references/prices.md"), s.references());
        String prompt = Knowledge.render(s, Map.of("npc_id", "12"));
        assertTrue(prompt.contains("- npc_id: 12"));
        assertTrue(prompt.contains("mmcp://skills/shop-setup/references/prices.md"));

        assertEquals("# Prices\nUse whole numbers.\n", k.read("mmcp://skills/shop-setup/references/prices.md").text());
        assertNull(k.read("mmcp://skills/shop-setup/../../etc/passwd"));
        assertNull(k.read("mmcp://skills/shop-setup/unlisted.md"));

        Knowledge.Content page = k.read("mmcp://docs/shops/cmd/shop");
        assertNotNull(page);
        assertTrue(page.text().startsWith("<!-- shops docs | wiki https://example.org (own words) -->"), page.text());
        assertNotNull(k.read("mmcp://docs/shops/cmd/shop.md"), ".md suffix is accepted");
        assertNull(k.read("mmcp://docs/shops/missing"));
        assertNull(k.read("mmcp://docs/other/index"));

        List<Knowledge.Hit> hits = k.search("prices money", null, 5);
        assertEquals("mmcp://docs/shops/cmd/shop", hits.getFirst().uri());
        assertEquals(List.of("mmcp://docs/shops/index"), k.topPages().stream().map(Knowledge.Content::uri).toList());

        k.remove("shops");
        assertNull(k.skill("shop-setup"));
        assertTrue(k.search("prices", null, 5).isEmpty());
        assertEquals(2, changes.get());
    }

    @Test
    void aSkillNameKeepsItsFirstOwner() {
        Map<String, String> files = Map.of(
                "mmcp/skills/index.txt", "shop-setup/SKILL.md\n",
                "mmcp/skills/shop-setup/SKILL.md", SKILL);
        Knowledge k = new Knowledge(Logger.getAnonymousLogger());
        k.add("first", jar(files));
        Knowledge.Contribution second = k.add("second", jar(files));
        assertTrue(second.skills().isEmpty());
        assertTrue(second.warnings().getFirst().contains("already provided by first"));
        assertEquals("first", k.skill("shop-setup").addon());
    }

    @Test
    void skillParserChecksNameAndFolder() {
        String wrongFolder = SKILL.replace("name: shop-setup", "name: other");
        try {
            SkillParser.parse("a", "shop-setup", wrongFolder, List.of());
            throw new AssertionError("expected a refusal");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("must match its folder"));
        }
        try {
            SkillParser.parse("a", "Bad", SKILL.replace("name: shop-setup", "name: Bad"), List.of());
            throw new AssertionError("expected a refusal");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("lower case"));
        }
    }
}
