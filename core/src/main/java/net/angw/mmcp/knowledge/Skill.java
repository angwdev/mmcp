package net.angw.mmcp.knowledge;

import java.util.List;

/**
 * A task recipe shipped by an addon as {@code mmcp/skills/<name>/SKILL.md} (Agent Skills layout), exposed as an MCP
 * prompt and through {@code skill_get}.
 *
 * @param name        unique skill name from the front matter (lower case, digits and '-')
 * @param description when to use it, from the front matter
 * @param arguments   prompt arguments from the front matter's {@code arguments:} list
 * @param body        the markdown after the front matter
 * @param addon       id of the addon that ships it
 * @param references  other files of the skill (e.g. {@code references/shops.md}), relative to its folder
 */
public record Skill(String name, String description, List<Arg> arguments, String body, String addon, List<String> references) {

    public record Arg(String name, String description, boolean required) {}

    public Skill {
        arguments = List.copyOf(arguments);
        references = List.copyOf(references);
    }

    public String uri() {
        return Knowledge.skillUri(name, "SKILL.md");
    }
}
