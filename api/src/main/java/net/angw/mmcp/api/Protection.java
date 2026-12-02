package net.angw.mmcp.api;

import java.util.List;
import org.bukkit.Location;
import org.bukkit.entity.Player;

/**
 * A region-protection plugin's say on what the agent body may do (WorldGuard's module is one). MMCP asks every
 * registered check before the body breaks, places, uses or attacks; any denial refuses the action with
 * {@link ErrorCode#FORBIDDEN}. Register with {@link AddonServices#protection}; it is removed when the addon unloads.
 *
 * @since API 1.3
 */
public interface Protection {

    /**
     * What the body is about to do. The attack actions follow the target's kind the way region plugins judge a
     * player's hit: animals ({@code ATTACK_ENTITY}), hostile or ambient mobs ({@code ATTACK_HOSTILE}), item frames,
     * paintings, armor stands and crystals ({@code BUILD_ENTITY}), boats and minecarts ({@code DESTROY_VEHICLE}),
     * anything else ({@code INTERACT_ENTITY}).
     */
    enum Action {
        BREAK, PLACE, USE, CONTAINER, ATTACK_PLAYER, ATTACK_ENTITY, ATTACK_HOSTILE, BUILD_ENTITY, DESTROY_VEHICLE, INTERACT_ENTITY
    }

    /**
     * @param allowed whether the action may go ahead
     * @param source  who decided (e.g. {@code WorldGuard}), shown in the refusal
     * @param regions the regions that denied it, if any
     */
    record Verdict(boolean allowed, String source, List<String> regions) {
        public static final Verdict ALLOW = new Verdict(true, null, List.of());

        public Verdict {
            regions = regions == null ? List.of() : List.copyOf(regions);
        }
    }

    /** A short name for {@code mmcp_catalog}, e.g. {@code worldguard}. */
    String id();

    /** Main thread. {@code actor} is the body's NPC player entity. */
    Verdict check(Player actor, Location at, Action action);
}
