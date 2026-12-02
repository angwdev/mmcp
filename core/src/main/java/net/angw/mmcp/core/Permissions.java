package net.angw.mmcp.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import net.angw.mmcp.api.Effect;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Roles: named sets of permissions from the {@code roles:} section of config.yml. A token holds roles
 * ({@code /mmcp newtoken role a,b}); a player holds a role through the permission {@code mmcp.role.<name>}. Several
 * roles add up into one {@link Grant}: the highest tier among them, and a tool or command root is allowed when any of
 * them allows it. A caller without roles keeps the plain tier model (its token scope, or llm.tools for /agent).
 */
public final class Permissions {
    private Permissions() {}

    public static final String PLAYER_PERMISSION_PREFIX = "mmcp.role.";

    /**
     * @param maxEffect highest tier (still capped by security.max-effect, and for /agent by llm.max-effect)
     * @param tools     tool patterns like llm.tools ("ei_*", "!ei_remove"); null = every tool of the tier
     * @param commands  the only command roots the role may run or store; null = the commands: policy alone. Only
     *                  ADMIN roles can run or store commands, so only theirs count.
     */
    public record Role(String name, Effect maxEffect, List<String> tools, Set<String> commands) {}

    /**
     * What a set of roles allows together. Each role grants its own tools only up to its own tier, so combining a WRITE
     * role that lists {@code ei_*} with an ADMIN role does not unlock the ADMIN {@code ei_*} tools.
     *
     * @param held     the roles; null = no roles (no extra limits), empty = nothing allowed
     * @param commands command roots ADMIN roles allow; null = no command limit
     */
    public record Grant(List<String> roles, Effect maxEffect, List<Role> held, Set<String> commands) {
        /** No roles: no extra limits. */
        public static final Grant NONE = new Grant(List.of(), Effect.ADMIN, null, null);
        /** Roles were given but none can be resolved (removed from config, or lookup failed): nothing is allowed. */
        public static final Grant DENY_ALL = new Grant(List.of("(unknown)"), Effect.READ, List.of(), Set.of());

        public boolean hasRoles() {
            return !roles.isEmpty();
        }

        /** Whether some role grants {@code tool} at its {@code effect}. */
        public boolean allowsTool(String tool, Effect effect) {
            if (held == null) return true;
            for (Role r : held) {
                if (effect.atMost(r.maxEffect()) && (r.tools() == null || matches(r.tools(), tool))) return true;
            }
            return false;
        }

        /**
         * For an in-game task: whether to offer {@code tool}. A role with a tools list offers those; a role without one
         * offers llm.tools ({@code defaults}); each only up to its own tier.
         */
        public boolean offersToAgent(String tool, Effect effect, List<String> defaults) {
            if (held == null) return matches(defaults, tool);
            for (Role r : held) {
                if (effect.atMost(r.maxEffect()) && matches(r.tools() == null ? defaults : r.tools(), tool)) return true;
            }
            return false;
        }

        /** The first root the roles do not allow, or null (always null when no role limits commands). */
        public String refusedRoot(List<String> roots) {
            if (commands == null) return null;
            for (String r : roots) {
                String root = r.toLowerCase(Locale.ROOT);
                int colon = root.indexOf(':');
                String bare = colon >= 0 ? root.substring(colon + 1) : root;
                if (!commands.contains(root) && !commands.contains(bare)) return r;
            }
            return null;
        }

        public Map<String, Object> describe() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("roles", roles);
            m.put("max_effect", maxEffect.name());
            if (held != null) {
                List<Map<String, Object>> rs = new ArrayList<>();
                for (Role r : held) {
                    Map<String, Object> one = new LinkedHashMap<>();
                    one.put("role", r.name());
                    one.put("max_effect", r.maxEffect().name());
                    one.put("tools", r.tools() == null ? "all of its tier" : r.tools());
                    if (r.commands() != null) one.put("commands", List.copyOf(r.commands()));
                    rs.add(one);
                }
                m.put("grants", rs);
            }
            if (commands != null) m.put("commands", List.copyOf(commands));
            return m;
        }
    }

    /** Combines roles (unknown names are skipped by the caller). Empty list = {@link Grant#NONE}. */
    public static Grant combine(List<Role> roles) {
        if (roles.isEmpty()) return Grant.NONE;
        Effect max = Effect.READ;
        // Only ADMIN tools run or store commands, so only ADMIN roles take part in the command limit: a WRITE role
        // without a commands list must not lift the limit of an ADMIN role it is combined with.
        Set<String> commands = new LinkedHashSet<>();
        boolean allCommands = false;
        List<String> names = new ArrayList<>();
        for (Role r : roles) {
            names.add(r.name());
            if (!r.maxEffect().atMost(max)) max = r.maxEffect();
            if (r.maxEffect() != Effect.ADMIN) continue;
            if (r.commands() == null) allCommands = true;
            else commands.addAll(r.commands());
        }
        return new Grant(List.copyOf(names), max, List.copyOf(roles), allCommands ? null : Set.copyOf(commands));
    }

    /**
     * The grant for a list of role names. Names that are no longer in config.yml are skipped; if none is left, the
     * caller gets nothing (a token limited to a role must never become unlimited because the role was deleted).
     */
    public static Grant resolve(List<String> names, Map<String, Role> roles) {
        if (names == null || names.isEmpty()) return Grant.NONE;
        List<Role> found = new ArrayList<>();
        for (String n : names) {
            Role r = roles.get(n.toLowerCase(Locale.ROOT));
            if (r != null) found.add(r);
        }
        if (found.isEmpty()) return new Grant(List.copyOf(names), Effect.READ, List.of(), Set.of());
        return combine(found);
    }

    /** Parses {@code roles:}; bad entries are logged and skipped. */
    public static Map<String, Role> parse(ConfigurationSection section, Logger logger) {
        Map<String, Role> out = new LinkedHashMap<>();
        if (section == null) return out;
        for (String name : section.getKeys(false)) {
            String n = name.toLowerCase(Locale.ROOT);
            ConfigurationSection r = section.getConfigurationSection(name);
            if (!n.matches("[a-z0-9_-]{1,32}") || r == null) {
                if (logger != null) logger.warning("config.yml roles: skipping '" + name + "' (name: a-z, 0-9, '_' or '-'; it must be a section)");
                continue;
            }
            Effect max = Effect.parse(r.getString("max-effect"), Effect.READ);
            List<String> tools = listOrNull(r, "tools");
            List<String> commands = listOrNull(r, "commands");
            if (tools == MALFORMED || commands == MALFORMED) {
                // Absent means "no limit", so a list written wrongly must not be read as absent. The role stays known
                // (a token or player holding it is still limited) but grants nothing until it is fixed.
                if (logger != null) {
                    logger.warning("config.yml roles." + name + ": 'tools' and 'commands' must be lists (or one word); "
                            + "the role grants nothing until this is fixed");
                }
                out.put(n, new Role(n, Effect.READ, List.of(), Set.of()));
                continue;
            }
            out.put(n, new Role(n, max, tools, commands == null ? null : Set.copyOf(commands)));
        }
        return Map.copyOf(out);
    }

    /**
     * A player's roles: every configured role whose permission {@code mmcp.role.<name>} the player has. An offline or
     * unknown player has none. (Operators have every permission that is not explicitly denied, so they hold every role.)
     */
    public static Grant forPlayer(org.bukkit.entity.Player p, Map<String, Role> roles) {
        if (p == null || roles.isEmpty()) return Grant.NONE;
        List<Role> held = new ArrayList<>();
        for (Role r : roles.values()) if (p.hasPermission(PLAYER_PERMISSION_PREFIX + r.name())) held.add(r);
        return combine(held);
    }

    private static final List<String> MALFORMED = new ArrayList<>(0);

    /** null when {@code key} is absent, its entries for a list or a single word, {@link #MALFORMED} for anything else. */
    private static List<String> listOrNull(ConfigurationSection r, String key) {
        if (!r.contains(key, true)) return null;
        if (r.isList(key)) return lowerList(r.getStringList(key));
        if (r.isString(key)) return lowerList(List.of(r.getString(key)));
        return MALFORMED;
    }

    /** Role names from a comma or space separated list. */
    public static List<String> names(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        for (String p : s.split("[,\\s]+")) {
            String n = p.trim().toLowerCase(Locale.ROOT);
            if (!n.isEmpty() && !out.contains(n)) out.add(n);
        }
        return out;
    }

    private static List<String> lowerList(List<String> in) {
        List<String> out = new ArrayList<>();
        for (String s : in) {
            String t = s.trim().toLowerCase(Locale.ROOT);
            if (!t.isEmpty()) out.add(t);
        }
        return List.copyOf(out);
    }

    /** Whether {@code tool} is in {@code patterns}: any positive match and no "!" match ("x_*" matches a prefix). */
    public static boolean matches(List<String> patterns, String tool) {
        String t = tool.toLowerCase(Locale.ROOT);
        boolean in = false;
        for (String p : patterns) {
            boolean not = p.startsWith("!");
            String q = not ? p.substring(1) : p;
            boolean hit = q.endsWith("*") ? t.startsWith(q.substring(0, q.length() - 1)) : t.equals(q);
            if (hit && not) return false;
            if (hit) in = true;
        }
        return in;
    }
}
