package net.angw.mmcp.agent;

import java.util.Map;
import java.util.UUID;
import net.angw.mmcp.MmcpConfig;
import net.angw.mmcp.Services;
import net.citizensnpcs.api.ai.Navigator;
import net.citizensnpcs.api.ai.NavigatorParameters;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;

/**
 * FOLLOW mode, checked twice a second per following body. The body walks after its target, speeds up
 * as the gap grows, takes to the air when the target does, and teleports to the target's side when
 * it is left too far behind, cannot move, or the target changes world, the way a tamed pet does.
 * Main thread.
 */
final class Follow {
    /** Checks without movement, while behind, before the body counts as stuck (4 s). */
    private static final int STALL_CHECKS = 8;
    /** A teleport lands at least this far from the target, not on top of it. */
    private static final double KEEP_AWAY = 1.5;

    private final AgentModule m;
    private final Services s;

    Follow(AgentModule m, Services s) {
        this.m = m;
        this.s = s;
    }

    void tick(Body b) {
        LivingEntity e = b.living();
        if (e == null) return;
        Entity t = b.followTarget == null ? null : Bukkit.getEntity(UUID.fromString(b.followTarget));
        if (t == null || t.isDead() || !t.isValid()) {
            lose(b);
            return;
        }
        MmcpConfig.Movement mv = m.movement();
        Navigator nav = b.npc.getNavigator();
        Location here = e.getLocation();
        Location there = t.getLocation();
        if (!m.insideGeofence(there)) {
            if (nav.isNavigating()) nav.cancelNavigation(); // waits at the fence
            return;
        }
        if (there.getWorld() != here.getWorld()) {
            if (mv.teleport()) catchUp(b, e, t, mv);
            else lose(b);
            return;
        }
        double d = here.distance(there);
        boolean stuck = d > b.followDistance + 2 && b.followLastPos != null
                && b.followLastPos.getWorld() == here.getWorld() && b.followLastPos.distanceSquared(here) < 0.25;
        b.followStalled = stuck ? b.followStalled + 1 : 0;
        b.followLastPos = here;
        if (mv.teleport() && (d > mv.followTeleportDistance() || b.followStalled >= STALL_CHECKS)
                && catchUp(b, e, t, mv)) {
            return;
        }
        chooseTravel(b, e, t, mv);
        if (Locomotion.mustSwim(b, here)) return; // swim(b) steers it, every body tick
        if (d > b.followDistance + 1.0) {
            if (!nav.isNavigating()) {
                nav.setTarget(t, false);
                nav.getLocalParameters().distanceMargin(b.followDistance).stuckAction(null).avoidWater(false)
                        .destinationTeleportMargin(-1).stationaryTicks(60)
                        .range(Math.max(64, mv.followTeleportDistance() + 16));
            }
            float pace = pace(d - b.followDistance);
            NavigatorParameters params = nav.getLocalParameters();
            params.speedModifier(b.npc.isFlyable() ? Locomotion.flightModifier(params, pace) : pace);
            if (e instanceof Player p) p.setSprinting(pace > 1f);
        } else if (d <= b.followDistance && nav.isNavigating()) {
            nav.cancelNavigation();
            if (e instanceof Player p) p.setSprinting(false);
            Locomotion.halt(b);
            b.npc.faceLocation(there);
        }
    }

    /** Every body tick: a following body in deep water swims toward its target; the navigators only float it. */
    void swim(Body b) {
        LivingEntity e = b.living();
        if (e == null) return;
        Location here = e.getLocation();
        if (!Locomotion.mustSwim(b, here)) return;
        Entity t = b.followTarget == null ? null : Bukkit.getEntity(UUID.fromString(b.followTarget));
        if (t == null || t.getWorld() != here.getWorld() || !m.insideGeofence(t.getLocation())) return;
        Navigator nav = b.npc.getNavigator();
        if (nav.isNavigating()) nav.cancelNavigation();
        if (here.distance(t.getLocation()) <= b.followDistance) return;
        Locomotion.swimStep(e, here, t.getLocation(), Locomotion.swims(b.form));
        b.npc.faceLocation(t.getLocation());
    }

    /** Faster the farther behind: a walk when close, a sprint to close a gap. */
    private static float pace(double gap) {
        return gap > 10 ? 1.6f : gap > 5 ? 1.3f : 1f;
    }

    /** A flying form always flies. A player-shaped body takes off when its target does and lands once both are down. */
    private static void chooseTravel(Body b, LivingEntity e, Entity t, MmcpConfig.Movement mv) {
        boolean fly = Locomotion.flies(b.form);
        if (!fly && mv.flight() && e instanceof Player) {
            fly = Locomotion.airborne(t) || (b.npc.isFlyable() && Locomotion.midAir(e.getLocation()));
        }
        if (fly == b.npc.isFlyable()) return;
        b.npc.getNavigator().cancelNavigation(); // the next check starts a path of the right kind
        Locomotion.setFlight(b, fly);
    }

    /** Teleports the body next to its target. False when there is no safe place for it there. */
    private boolean catchUp(Body b, LivingEntity e, Entity t, MmcpConfig.Movement mv) {
        boolean hover = Locomotion.flies(b.form) || (mv.flight() && e instanceof Player && Locomotion.airborne(t));
        Location spot = Locomotion.safeSpot(t.getLocation(), hover, Locomotion.swims(b.form), KEEP_AWAY);
        if (spot == null || !m.insideGeofence(spot)) return false;
        b.npc.getNavigator().cancelNavigation();
        Locomotion.setFlight(b, hover);
        if (e instanceof Player p) p.setSprinting(false);
        e.setFallDistance(0);
        b.npc.teleport(spot, PlayerTeleportEvent.TeleportCause.PLUGIN);
        b.followLastPos = null;
        b.followStalled = 0;
        m.ensureTickets(b);
        return true;
    }

    private void lose(Body b) {
        b.stopFollowing();
        if (b.npc.isSpawned()) b.npc.getNavigator().cancelNavigation();
        Locomotion.land(b);
        s.events().publish("agent.follow_lost", Map.of("body", b.name));
    }
}
