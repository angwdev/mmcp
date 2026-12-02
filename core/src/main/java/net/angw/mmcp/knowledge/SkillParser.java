package net.angw.mmcp.knowledge;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import net.angw.mmcp.docsindex.MarkdownChunker;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/** Parses a SKILL.md: YAML front matter ({@code name}, {@code description}, optional {@code arguments}) and body. */
public final class SkillParser {
    private SkillParser() {}

    static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");

    public static Skill parse(String addon, String folder, String markdown, List<String> references) {
        MarkdownChunker.Page page = MarkdownChunker.splitFrontMatter(markdown);
        if (page.frontMatter().isBlank()) throw new IllegalArgumentException(folder + "/SKILL.md has no front matter");
        YamlConfiguration y = new YamlConfiguration();
        try {
            y.loadFromString(page.frontMatter());
        } catch (InvalidConfigurationException e) {
            throw new IllegalArgumentException(folder + "/SKILL.md front matter is not valid YAML: " + e.getMessage(), e);
        }
        String name = y.getString("name", "");
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(folder + "/SKILL.md: name '" + name + "' must be lower case letters, digits and '-'");
        }
        if (!name.equals(folder)) {
            throw new IllegalArgumentException(folder + "/SKILL.md: name '" + name + "' must match its folder");
        }
        String description = y.getString("description", "").strip();
        if (description.isEmpty()) throw new IllegalArgumentException(folder + "/SKILL.md: description is required");
        List<Skill.Arg> args = new ArrayList<>();
        for (Map<?, ?> m : y.getMapList("arguments")) {
            Object n = m.get("name");
            if (n == null || n.toString().isBlank()) throw new IllegalArgumentException(folder + "/SKILL.md: an argument has no name");
            Object d = m.get("description");
            args.add(new Skill.Arg(n.toString(), d == null ? "" : d.toString(), Boolean.TRUE.equals(m.get("required"))));
        }
        return new Skill(name, description, args, page.body().strip(), addon, references);
    }
}
