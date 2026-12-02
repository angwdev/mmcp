package net.angw.mmcp.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Decides whether command_run may dispatch a command line.
 *
 * <p>Blocklist mode is a guard against mistakes, not a security boundary (plugins offer endless
 * indirections such as sudo-style commands). Allowlist mode is the only hard boundary.
 *
 * <p>Normalisation: trims, strips a leading '/', collapses whitespace. Roots are compared both
 * with and without a namespace ("minecraft:stop" also matches "stop"). {@code execute ... run X}
 * and {@code return run X} are unwrapped at every standalone {@code run} token, recursively, so every
 * command that could end up running is checked.
 */
public final class CommandPolicy {

    public record Decision(boolean allowed, String normalized, String reason) {}

    private final boolean allowlistMode;
    private final Set<String> blocklist;
    private final Set<String> allowlist;
    private final boolean storedSameAsRun;

    /** Stored server/op lines need the allowlist (commands.stored-lines: allowlist). */
    public CommandPolicy(boolean allowlistMode, Set<String> blocklist, Set<String> allowlist) {
        this(allowlistMode, blocklist, allowlist, false);
    }

    /** @param storedSameAsRun commands.stored-lines: same-as-run: stored lines get exactly {@link #check} */
    public CommandPolicy(boolean allowlistMode, Set<String> blocklist, Set<String> allowlist, boolean storedSameAsRun) {
        this.allowlistMode = allowlistMode;
        this.blocklist = blocklist;
        this.allowlist = allowlist;
        this.storedSameAsRun = storedSameAsRun;
    }

    /**
     * Narrows an allowed decision to the caller's roles: with a role that lists commands, every root of the line (execute
     * chains included) must be among them.
     */
    public static Decision limit(Decision d, Permissions.Grant grant) {
        if (!d.allowed() || grant == null || grant.commands() == null) return d;
        List<String> roots = new ArrayList<>();
        collectRoots(d.normalized(), roots);
        String refused = grant.refusedRoot(roots);
        if (refused == null) return d;
        return new Decision(false, d.normalized(), "'" + refused + "' is not among the commands of the role(s) " + grant.roles());
    }

    public static String normalize(String line) {
        if (line == null) return "";
        String s = line.strip();
        while (s.startsWith("/")) s = s.substring(1).stripLeading();
        return s.replaceAll("\\s+", " ");
    }

    public Decision check(String line) {
        String norm = normalize(line);
        if (norm.isEmpty()) return new Decision(false, norm, "empty command");
        // Checked on the raw line: normalize() folds line breaks into spaces.
        if (line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0) return new Decision(false, norm, "multi-line command");
        List<String> roots = new ArrayList<>();
        collectRoots(norm, roots);
        for (String root : roots) {
            String bare = stripNamespace(root);
            if (allowlistMode) {
                if (!allowlist.contains(root) && !allowlist.contains(bare)) {
                    return new Decision(false, norm, "'" + root + "' is not in commands.allowlist");
                }
            } else if (blocklist.contains(root) || blocklist.contains(bare)) {
                return new Decision(false, norm, "'" + root + "' is blocked by commands.blocklist");
            }
        }
        return new Decision(true, norm, null);
    }

    /**
     * For a line stored to run later (NPC click commands, item activators, scripts). Everything {@link #check}
     * refuses; and when the line will run as the server or with op, every root must be on the allowlist, in either
     * mode: a stored line runs whenever a player triggers it, so the blocklist alone is not enough.
     */
    public Decision checkDeferred(String line, boolean asServer) {
        Decision d = check(line);
        if (!d.allowed() || !asServer || storedSameAsRun) return d;
        List<String> roots = new ArrayList<>();
        collectRoots(d.normalized(), roots);
        for (String root : roots) {
            if (!allowlist.contains(root) && !allowlist.contains(stripNamespace(root))) {
                return new Decision(false, d.normalized(), "'" + root + "' would run as the server or with op later; "
                        + "only roots on commands.allowlist may be stored that way");
            }
        }
        return d;
    }

    /**
     * Adds the root of {@code cmd} and, for {@code execute} and {@code return} chains, the root of every possible run
     * target, however deeply they nest. Each word is looked at as a command start at most once, so a line of many
     * nested {@code execute run} pairs costs words² at worst and nothing is skipped past some depth.
     */
    static void collectRoots(String cmd, List<String> out) {
        String[] tok = cmd.split(" ");
        collectRoots(tok, 0, out, new boolean[tok.length]);
    }

    private static void collectRoots(String[] tok, int from, List<String> out, boolean[] seen) {
        if (from >= tok.length || seen[from] || tok[from].isEmpty()) return;
        seen[from] = true;
        String root = tok[from].toLowerCase(Locale.ROOT);
        out.add(root);
        String bare = stripNamespace(root);
        // Vanilla forwards both "execute ... run <command>" and "return run <command>" to the dispatcher.
        if (!bare.equals("execute") && !bare.equals("return")) return;
        for (int i = from + 1; i + 1 < tok.length; i++) {
            if (tok[i].equalsIgnoreCase("run")) collectRoots(tok, i + 1, out, seen);
        }
    }

    static String stripNamespace(String root) {
        int i = root.indexOf(':');
        return i >= 0 ? root.substring(i + 1) : root;
    }
}
