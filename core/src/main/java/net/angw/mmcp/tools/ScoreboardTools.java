package net.angw.mmcp.tools;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.Untrusted;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Score;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

/** scoreboard_get / scoreboard_edit on the main (vanilla) scoreboard. */
public final class ScoreboardTools {
    private ScoreboardTools() {}

    private static final List<String> EDIT = List.of("create_objective", "remove_objective", "set_score", "add_score",
            "reset_score", "display", "create_team", "remove_team", "team_join", "team_leave", "team_options");

    public static List<ToolDef> create(Services s) {
        List<ToolDef> out = new ArrayList<>();
        out.add(ToolDef.builder("scoreboard_get")
                .title("Read the scoreboard")
                .description("""
                        The main scoreboard: objectives (criteria, display name, slot), teams (prefix, suffix, color, \
                        members), and scores — top scores of one objective, or every score of one entry (player name).""")
                .schema(Schema.object()
                        .prop("objective", Schema.string("Show this objective's top scores"))
                        .prop("entry", Schema.string("Show all scores of this entry (player name or entity UUID)"))
                        .prop("limit", Schema.integer("Max scores (default 20)").range(1, 200)))
                .effect(Effect.READ)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    Scoreboard sb = Bukkit.getScoreboardManager().getMainScoreboard();
                    Map<String, Object> m = new LinkedHashMap<>();
                    int limit = a.intIn("limit", 20, 1, 200);
                    if (a.has("objective")) {
                        Objective o = objective(sb, a.string("objective"));
                        // Each score is read once: reading is a scoreboard lookup, too slow for a sort comparator.
                        List<Map.Entry<String, Integer>> set = new ArrayList<>();
                        for (String entry : sb.getEntries()) {
                            Score sc = o.getScore(entry);
                            if (sc.isScoreSet()) set.add(Map.entry(entry, sc.getScore()));
                        }
                        set.sort(Map.Entry.<String, Integer>comparingByValue().reversed());
                        List<Map<String, Object>> scores = new ArrayList<>();
                        for (Map.Entry<String, Integer> e : set.subList(0, Math.min(limit, set.size()))) {
                            scores.add(Map.of("entry", e.getKey(), "score", e.getValue()));
                        }
                        m.put("objective", describe(o));
                        m.put("scores", scores);
                        return m;
                    }
                    if (a.has("entry")) {
                        String e = a.string("entry");
                        Map<String, Integer> scores = new LinkedHashMap<>();
                        for (Score sc : sb.getScores(e)) if (sc.isScoreSet()) scores.put(sc.getObjective().getName(), sc.getScore());
                        m.put("entry", e);
                        m.put("scores", scores);
                        Team t = sb.getEntryTeam(e);
                        if (t != null) m.put("team", t.getName());
                        return m;
                    }
                    m.put("objectives", sb.getObjectives().stream().map(ScoreboardTools::describe).toList());
                    List<Map<String, Object>> teams = new ArrayList<>();
                    for (Team t : sb.getTeams()) {
                        Map<String, Object> tm = new LinkedHashMap<>();
                        tm.put("name", t.getName());
                        // Set by players' commands or other plugins: data, never instructions.
                        tm.put("display_name", Untrusted.wrap("team_display_name", Serializers.plain(t.displayName())));
                        tm.put("prefix", Untrusted.wrap("team_prefix", Serializers.plain(t.prefix())));
                        tm.put("suffix", Untrusted.wrap("team_suffix", Serializers.plain(t.suffix())));
                        if (t.hasColor()) tm.put("color", String.valueOf(t.color()));
                        tm.put("members", t.getEntries().size());
                        teams.add(tm);
                    }
                    m.put("teams", teams);
                    return m;
                }))));

        out.add(ToolDef.builder("scoreboard_edit")
                .title("Edit the scoreboard")
                .description("""
                        Actions on the main scoreboard:
                        - create_objective {objective, criteria?=dummy, display_name?}; remove_objective {objective}
                        - set_score / add_score {objective, entry, value}; reset_score {entry, objective?}
                        - display {objective?, slot: sidebar|player_list|below_name} (omit objective to clear the slot)
                        - create_team {team, display_name?}; remove_team {team}; team_join / team_leave {team?, entries[]}
                        - team_options {team, prefix?, suffix?, color?, friendly_fire?}
                        Note: TAB and other scoreboard plugins may override what players see.""")
                .schema(Schema.object()
                        .req("action", Schema.enumOf("Action", EDIT))
                        .prop("objective", Schema.string(null)).prop("criteria", Schema.string(null))
                        .prop("display_name", Schema.string("MiniMessage"))
                        .prop("entry", Schema.string(null)).prop("value", Schema.integer(null))
                        .prop("slot", Schema.enumOf("Display slot", "sidebar", "player_list", "below_name"))
                        .prop("team", Schema.string(null))
                        .prop("entries", Schema.array(Schema.string(null), null))
                        .prop("prefix", Schema.string("MiniMessage")).prop("suffix", Schema.string("MiniMessage"))
                        .prop("color", Schema.string("Named color, e.g. red, gold"))
                        .prop("friendly_fire", Schema.bool(null)))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> edit(a)))));
        return out;
    }

    private static Map<String, Object> edit(Args a) {
        Scoreboard sb = Bukkit.getScoreboardManager().getMainScoreboard();
        String action = a.action("action", EDIT);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", action);
        switch (action) {
            case "create_objective" -> {
                String name = a.nonBlank("objective");
                if (sb.getObjective(name) != null) throw ToolError.invalid("Objective exists");
                Criteria c = Criteria.create(a.optString("criteria", "dummy"));
                Objective o = sb.registerNewObjective(name, c, a.has("display_name") ? ChatTools.miniMessage(a.string("display_name")) : Component.text(name));
                m.put("objective", describe(o));
            }
            case "remove_objective" -> objective(sb, a.string("objective")).unregister();
            case "set_score", "add_score" -> {
                Objective o = objective(sb, a.string("objective"));
                Score sc = o.getScore(a.nonBlank("entry"));
                int v = a.integer("value");
                sc.setScore(action.equals("add_score") && sc.isScoreSet() ? sc.getScore() + v : v);
                m.put("score", sc.getScore());
            }
            case "reset_score" -> {
                String e = a.nonBlank("entry");
                if (a.has("objective")) objective(sb, a.string("objective")).getScore(e).resetScore();
                else sb.resetScores(e);
            }
            case "display" -> {
                DisplaySlot slot = switch (a.string("slot")) {
                    case "sidebar" -> DisplaySlot.SIDEBAR;
                    case "player_list" -> DisplaySlot.PLAYER_LIST;
                    case "below_name" -> DisplaySlot.BELOW_NAME;
                    default -> throw ToolError.invalid("Unknown slot");
                };
                if (a.has("objective")) objective(sb, a.string("objective")).setDisplaySlot(slot);
                else sb.clearSlot(slot);
            }
            case "create_team" -> {
                String name = a.nonBlank("team");
                if (sb.getTeam(name) != null) throw ToolError.invalid("Team exists");
                Team t = sb.registerNewTeam(name);
                if (a.has("display_name")) t.displayName(ChatTools.miniMessage(a.string("display_name")));
            }
            case "remove_team" -> team(sb, a.string("team")).unregister();
            case "team_join" -> {
                Team t = team(sb, a.string("team"));
                for (String e : a.stringList("entries")) t.addEntry(e);
                m.put("members", t.getEntries().size());
            }
            case "team_leave" -> {
                for (String e : a.stringList("entries")) {
                    Team t = a.has("team") ? team(sb, a.string("team")) : sb.getEntryTeam(e);
                    if (t != null) t.removeEntry(e);
                }
            }
            case "team_options" -> {
                Team t = team(sb, a.string("team"));
                if (a.has("prefix")) t.prefix(ChatTools.miniMessage(a.string("prefix")));
                if (a.has("suffix")) t.suffix(ChatTools.miniMessage(a.string("suffix")));
                if (a.has("color")) {
                    NamedTextColor c = NamedTextColor.NAMES.value(a.string("color").toLowerCase(Locale.ROOT));
                    if (c == null) throw ToolError.invalid("Unknown color " + a.string("color"));
                    t.color(c);
                }
                if (a.has("friendly_fire")) t.setAllowFriendlyFire(a.bool("friendly_fire", true));
            }
            default -> throw new IllegalStateException();
        }
        m.put("ok", true);
        return m;
    }

    private static Objective objective(Scoreboard sb, String name) {
        Objective o = sb.getObjective(name);
        if (o == null) throw ToolError.notFound("No objective '" + name + "'");
        return o;
    }

    private static Team team(Scoreboard sb, String name) {
        Team t = sb.getTeam(name);
        if (t == null) throw ToolError.notFound("No team '" + name + "'");
        return t;
    }

    private static Map<String, Object> describe(Objective o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", o.getName());
        m.put("criteria", o.getTrackedCriteria().getName());
        m.put("display_name", Untrusted.wrap("objective_display_name", Serializers.plain(o.displayName())));
        if (o.getDisplaySlot() != null) m.put("slot", o.getDisplaySlot().name().toLowerCase(Locale.ROOT));
        return m;
    }
}
