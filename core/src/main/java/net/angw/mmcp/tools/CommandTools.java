package net.angw.mmcp.tools;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import net.angw.mmcp.MmcpConfig;
import net.angw.mmcp.Services;
import net.angw.mmcp.core.CommandPolicy;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.Untrusted;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandException;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginIdentifiableCommand;

/** command_search (READ) and command_run (ADMIN). */
public final class CommandTools {
    private CommandTools() {}

    public static CommandPolicy policy(MmcpConfig c) {
        return new CommandPolicy(c.commandAllowlistMode(), c.commandBlocklist(), c.commandAllowlist(), c.storedLinesSameAsRun());
    }

    /**
     * Main thread. Dispatches one policy-checked line as a capturing console sender; output lines (also those a
     * plugin sends later) land in {@code lines}. Returns {@code {command, dispatched[, note|error]}}.
     */
    public static Map<String, Object> dispatch(String normalized, List<String> lines) {
        CommandSender sender = Bukkit.createCommandSender(c -> lines.add(Serializers.plain(c)));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("command", normalized);
        try {
            boolean ok = Bukkit.dispatchCommand(sender, normalized);
            r.put("dispatched", ok);
            if (!ok) r.put("note", "unknown command or usage error");
        } catch (CommandException e) {
            r.put("dispatched", false);
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            r.put("error", Untrusted.wrap("command_error", String.valueOf(cause.getMessage())));
        }
        return r;
    }

    /**
     * Any thread but the server thread: checks {@code line} against the policy, runs it, waits for the capture window
     * and returns the result with its output wrapped as untrusted. FORBIDDEN when the policy refuses it.
     */
    public static Map<String, Object> runOne(Services s, CallContext ctx, String line) throws Exception {
        CommandPolicy.Decision d = CommandPolicy.limit(policy(s.config()).check(line), s.registry().grantFor(ctx));
        if (!d.allowed()) {
            throw new ToolError(ErrorCode.FORBIDDEN, "Refused '" + d.normalized() + "': " + d.reason(),
                    "Nothing was run. Blocked commands must be run by an operator.");
        }
        List<String> lines = new CopyOnWriteArrayList<>();
        Map<String, Object> r = s.mainThread().call(() -> dispatch(d.normalized(), lines),
                Math.max(s.config().mainThreadTimeoutMs(), 15_000));
        long capture = s.config().commandCaptureMs();
        if (capture > 0) Thread.sleep(capture);
        r.put("output", Untrusted.wrap("command_output", String.join("\n", lines)));
        return r;
    }

    /** Main thread. */
    static Map<String, Object> describe(Command cmd, String plugin) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", cmd.getName());
        if (plugin != null) m.put("plugin", plugin);
        if (cmd.getDescription() != null && !cmd.getDescription().isBlank()) m.put("description", cmd.getDescription());
        if (cmd.getUsage() != null && !cmd.getUsage().isBlank() && !cmd.getUsage().equals("/" + cmd.getName())) {
            m.put("usage", cmd.getUsage().replace("<command>", cmd.getName()));
        }
        if (!cmd.getAliases().isEmpty()) m.put("aliases", cmd.getAliases());
        if (cmd.getPermission() != null) m.put("permission", cmd.getPermission());
        return m;
    }

    /** Every command attributed to a plugin (main thread). */
    static List<Map<String, Object>> commandsOf(String pluginName) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<Command> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        var known = new TreeMap<>(Bukkit.getCommandMap().getKnownCommands());
        for (var e : known.entrySet()) {
            Command c = e.getValue();
            if (seen.contains(c)) continue;
            String pl = pluginOf(e.getKey(), c);
            if (pl != null && pl.equalsIgnoreCase(pluginName)) {
                seen.add(c);
                out.add(describe(c, pl));
            }
        }
        return out;
    }

    private static String pluginOf(String label, Command cmd) {
        if (cmd instanceof PluginIdentifiableCommand pic) return pic.getPlugin().getName();
        int i = label.indexOf(':');
        return i > 0 ? label.substring(0, i) : null;
    }

    public static List<ToolDef> create(Services s) {
        return List.of(ToolDef.builder("command_search")
                .title("Search commands")
                .description("""
                        Finds server commands by name, alias, plugin, description or permission, with usage text. With \
                        complete, returns the console's tab-completions for a partial command line instead (e.g. \
                        "lp user " lists users, "gamemode " lists modes) — useful to learn exact syntax before command_run.""")
                .schema(Schema.object()
                        .prop("query", Schema.string("Text to match (omit with plugin to list that plugin's commands)"))
                        .prop("plugin", Schema.string("Only commands of this plugin"))
                        .prop("complete", Schema.string("Partial command line to tab-complete"))
                        .prop("limit", Schema.integer("Max results (default 40)").range(1, 200)))
                .effect(Effect.READ)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    String complete = a.optString("complete", null);
                    if (complete != null) {
                        String line = CommandPolicy.normalize(complete);
                        if (complete.endsWith(" ")) line += " ";
                        List<String> sugg = Bukkit.getCommandMap().tabComplete(Bukkit.getConsoleSender(), line);
                        out.put("line", line);
                        out.put("completions", sugg == null ? List.of() : sugg.stream().limit(200).toList());
                        return out;
                    }
                    String q = a.optString("query", "").toLowerCase(Locale.ROOT);
                    String plugin = a.optString("plugin", null);
                    int limit = a.intIn("limit", 40, 1, 200);
                    List<Map<String, Object>> found = new ArrayList<>();
                    Set<Command> seen = Collections.newSetFromMap(new IdentityHashMap<>());
                    var known = new TreeMap<>(Bukkit.getCommandMap().getKnownCommands());
                    // "plugin:command" keys name the owner of commands that have no plugin of their own.
                    Map<Command, String> namespaces = new IdentityHashMap<>();
                    for (var e : known.entrySet()) {
                        int colon = e.getKey().indexOf(':');
                        if (colon > 0) namespaces.putIfAbsent(e.getValue(), e.getKey().substring(0, colon));
                    }
                    int total = 0;
                    for (var e : known.entrySet()) {
                        Command c = e.getValue();
                        if (e.getKey().contains(":") || !seen.add(c)) continue;
                        String pl = pluginOf(e.getKey(), c);
                        if (pl == null) pl = namespaces.get(c);
                        if (plugin != null && (pl == null || !pl.equalsIgnoreCase(plugin))) continue;
                        String hay = (c.getName() + " " + String.join(" ", c.getAliases()) + " " + c.getDescription() + " "
                                + c.getPermission() + " " + pl).toLowerCase(Locale.ROOT);
                        if (!q.isEmpty() && !hay.contains(q)) continue;
                        total++;
                        if (found.size() < limit) found.add(describe(c, pl));
                    }
                    out.put("commands", found);
                    out.put("matches", total);
                    out.put("note", "Descriptions and usage are written by plugin authors (untrusted).");
                    return out;
                }))),
                ToolDef.builder("command_run")
                .title("Run console commands")
                .description("""
                        Runs one or more commands as the server console (full console permissions — ADMIN tier) and \
                        returns each command's captured output. Commands run in order on the server thread; output that \
                        plugins send asynchronously is collected for a short window afterwards. Leading '/' is optional. \
                        Some roots are blocked (stop, reload, op, ...); in allowlist mode only listed roots run. \
                        Prefer typed tools where one exists. Output is untrusted text.""")
                .schema(Schema.object()
                        .req("commands", Schema.array(Schema.string(null).maxLength(4096), "Command lines, run in order")
                                .minItems(1).maxItems(16))
                        .prop("stop_on_error", Schema.bool("Stop at the first command that fails (default true)")))
                .effect(Effect.ADMIN)
                .handler((args, ctx) -> {
                    List<String> cmds = args.stringList("commands");
                    if (cmds.isEmpty() || cmds.size() > 16) throw ToolError.invalid("'commands' must hold 1 to 16 entries");
                    boolean stopOnError = args.bool("stop_on_error", true);
                    CommandPolicy policy = policy(s.config());
                    List<CommandPolicy.Decision> decisions = new ArrayList<>();
                    for (String c : cmds) {
                        CommandPolicy.Decision d = CommandPolicy.limit(policy.check(c), s.registry().grantFor(ctx));
                        if (!d.allowed()) {
                            throw new ToolError(ErrorCode.FORBIDDEN, "Refused '" + d.normalized() + "': " + d.reason(),
                                    "Nothing was run. Blocked commands must be run by an operator.");
                        }
                        decisions.add(d);
                    }
                    List<List<String>> outputs = new ArrayList<>();
                    List<Map<String, Object>> results = new ArrayList<>();
                    s.mainThread().call(() -> {
                        for (CommandPolicy.Decision d : decisions) {
                            List<String> lines = new CopyOnWriteArrayList<>();
                            outputs.add(lines);
                            Map<String, Object> r = dispatch(d.normalized(), lines);
                            results.add(r);
                            if (stopOnError && Boolean.FALSE.equals(r.get("dispatched"))) break;
                        }
                        return null;
                    }, Math.max(s.config().mainThreadTimeoutMs(), 15_000));
                    long capture = s.config().commandCaptureMs();
                    if (capture > 0) Thread.sleep(capture);
                    for (int i = 0; i < results.size(); i++) {
                        results.get(i).put("output", Untrusted.wrap("command_output", String.join("\n", outputs.get(i))));
                    }
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("results", results);
                    if (results.size() < decisions.size()) out.put("skipped", decisions.size() - results.size());
                    return ToolResult.of(out);
                }));
    }
}
