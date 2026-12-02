package net.angw.mmcp.tools;

import net.angw.mmcp.core.Tunables;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.docsindex.DocsPack;
import net.angw.mmcp.knowledge.Knowledge;
import net.angw.mmcp.knowledge.Skill;

/**
 * skill_get, docs_search and docs_get (READ): the skills and docs addons ship, for clients that don't surface MCP
 * prompts or resources, and for the in-game LLM.
 */
public final class KnowledgeTools {
    private KnowledgeTools() {}

    public static List<ToolDef> create(Services s) {
        Knowledge k = s.knowledge();
        List<ToolDef> out = new ArrayList<>();

        out.add(ToolDef.builder("skill_get")
                .title("Read a skill")
                .description("""
                        Returns an addon skill: a step-by-step recipe for a task such as setting up a shop NPC. Without \
                        'name' it lists the installed skills with what each is for. Read the matching skill before a \
                        task it covers; its reference files are mmcp://skills/... URIs that docs_get reads.""")
                .schema(Schema.object()
                        .prop("name", Schema.string("Skill name, e.g. citizens-shopkeeper (omit to list)").maxLength(64)))
                .effect(Effect.READ)
                .handler((a, ctx) -> {
                    String name = a.optString("name", null);
                    if (name == null || name.isBlank()) {
                        List<Map<String, Object>> list = new ArrayList<>();
                        for (Skill sk : k.skills()) {
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("name", sk.name());
                            m.put("addon", sk.addon());
                            m.put("description", sk.description());
                            list.add(m);
                        }
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("skills", list);
                        if (list.isEmpty()) m.put("note", "No addon with skills is installed.");
                        return ToolResult.of(m);
                    }
                    Skill sk = k.skill(name.strip());
                    if (sk == null) throw ToolError.notFound("No skill '" + name + "'", "Call skill_get without a name to list them.");
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", sk.name());
                    m.put("addon", sk.addon());
                    m.put("description", sk.description());
                    if (!sk.arguments().isEmpty()) {
                        m.put("arguments", sk.arguments().stream().map(x -> Map.<String, Object>of(
                                "name", x.name(), "description", x.description(), "required", x.required())).toList());
                    }
                    m.put("text", sk.body());
                    if (!sk.references().isEmpty()) {
                        m.put("references", sk.references().stream().map(r -> Knowledge.skillUri(sk.name(), r)).toList());
                    }
                    return ToolResult.of(m);
                }));

        out.add(ToolDef.builder("docs_search")
                .title("Search addon docs")
                .description("""
                        Searches the reference docs addons bundle (plugin commands, script syntax, item keys...) and \
                        returns the best sections with a snippet and a URI for docs_get. Use it to check exact syntax \
                        before writing configuration or scripts.""")
                .schema(Schema.object()
                        .req("query", Schema.string("Words to look for").maxLength(300))
                        .prop("addon", Schema.string("Only this addon's docs (mmcp_catalog lists them)").maxLength(32))
                        .prop("limit", Schema.integer("Results, 1-20 (default 8)").range(1, 20)))
                .effect(Effect.READ)
                .handler((a, ctx) -> {
                    String addon = a.optString("addon", null);
                    if (addon != null && !k.docAddons().contains(addon)) {
                        throw ToolError.notFound("No docs from addon '" + addon + "'", "Addons with docs: " + k.docAddons());
                    }
                    List<Map<String, Object>> hits = new ArrayList<>();
                    for (Knowledge.Hit h : k.search(a.string("query"), addon, a.intIn("limit", 8, 1, 20))) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("uri", h.uri());
                        m.put("title", h.title());
                        if (!h.section().isEmpty()) m.put("section", h.section());
                        if (!h.anchor().isEmpty()) m.put("anchor", h.anchor());
                        m.put("snippet", h.snippet());
                        hits.add(m);
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("results", hits);
                    if (hits.isEmpty()) {
                        m.put("note", k.docAddons().isEmpty() ? "No addon with docs is installed." : "Nothing matched; try other words.");
                    }
                    return ToolResult.of(m);
                }));

        out.add(ToolDef.builder("docs_get")
                .title("Read an addon doc page")
                .description("""
                        Reads a page from docs_search or a skill's reference file (mmcp://docs/... or mmcp://skills/... \
                        URI). Pass 'section' (an anchor from docs_search) to get only that part of a long page.""")
                .schema(Schema.object()
                        .req("uri", Schema.string("mmcp://docs/<addon>/<page> or mmcp://skills/<skill>/<file>").maxLength(512))
                        .prop("section", Schema.string("Heading anchor, e.g. 'arguments'").maxLength(128)))
                .effect(Effect.READ)
                .handler((a, ctx) -> {
                    String uri = a.string("uri").strip();
                    Knowledge.Content c = k.read(uri);
                    if (c == null) throw ToolError.notFound("No document at " + uri, "Find URIs with docs_search or skill_get.");
                    String text = c.text();
                    String section = a.optString("section", null);
                    if (section != null && !section.isBlank()) {
                        String part = DocsPack.section(text, section.strip());
                        if (part == null) throw ToolError.notFound("No section '" + section + "' in " + uri);
                        text = part;
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("uri", uri);
                    int max = Tunables.get().docChars();
                    boolean cut = text.length() > max;
                    m.put("text", cut ? text.substring(0, max) : text);
                    if (cut) m.put("truncated", "The page is longer; ask for a section (anchors are its headings in lower case with '-').");
                    return ToolResult.of(m);
                }));
        return out;
    }
}
