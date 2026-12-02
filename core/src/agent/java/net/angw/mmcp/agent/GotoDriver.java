package net.angw.mmcp.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.angw.mmcp.MmcpConfig;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.core.JobManager;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.api.ToolError;
import net.citizensnpcs.api.ai.Navigator;
import net.citizensnpcs.api.ai.NavigatorParameters;
import net.citizensnpcs.api.ai.event.CancelReason;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;

/**
 * agent_goto state machine. The body travels in waypoints of at most {@link #LEG} blocks, each
 * pre-loaded (existing chunks only) before it moves; after every navigator callback the distance
 * decides: ARRIVED, next leg, retry with a shorter leg, or give up. A null callback reason is not
 * proof of arrival.
 *
 * <p>How it travels is chosen per trip: on foot (sprinting on long legs), through the air when the
 * body's form flies or the target hangs in mid-air, and by teleport to a safe spot beside the target
 * when the target is too far or no path leads there. A walker that finds no path first tries the
 * other pathfinder (the server's default is usually vanilla's, which will not cross deep water;
 * Citizens' own swims). A teleport is used at most once per trip.
 */
final class GotoDriver implements Body.Driver {
    static final double LEG = 32;
    /** Legs longer than this are sprinted. */
    private static final double SPRINT_FROM = 10;
    private static final float SPRINT = 1.3f;
    /** How long a teleported body may take to show up at its landing spot, in body ticks. */
    private static final int LANDING_TICKS = 40;
    /** A flier carries momentum past its target; this much overshoot still counts as there. */
    private static final double FLIGHT_SLACK = 1.0;
    /** A swimmer that gets no closer for this many body ticks (6 s) has no way through the water. */
    private static final int SWIM_STALL_TICKS = 60;

    /** What the caller asked for: let the body choose, or force one way of travelling. */
    enum Mode {
        AUTO, WALK, FLY, TELEPORT;

        static Mode parse(String raw) {
            try {
                return valueOf(raw.strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw ToolError.invalid("mode must be auto, walk, fly or teleport");
            }
        }
    }

    private enum Phase { PRELOAD, MOVING, SWIMMING, EVALUATE, TELEPORT_LOAD, LANDING }

    private final AgentModule m;
    private final Body body;
    private final JobManager.Job job;
    private final Location target;
    private final double margin;
    private final float speed;
    private final double startDistance;
    private final boolean mayTeleport;
    private final boolean mayFly;
    private final boolean teleportOnly;
    private Phase phase;
    private List<CompletableFuture<Chunk>> preload = List.of();
    private Location waypoint;
    private boolean finalLeg;
    private double legStartDistance;
    private double legLength = LEG;
    private int shortRetries;
    private int legs;
    /** Identifies the current leg, so a navigator callback from a leg that was taken over is ignored. */
    private int legId;
    private double swimBest;
    private int swimStalled;
    private volatile String reason;
    private volatile boolean legDone;
    private Location lastPos;
    private int missingTicks;
    private int respawnReplans;
    private boolean flew;
    private boolean otherPathfinderTried;
    private boolean straightTried;
    private boolean straight;
    private boolean teleportTried;
    private String teleportWhy;
    private String teleported;
    private String teleportFailure;
    private Location landing;
    private int landingTicks;
    /** The trip began outside the geofence and has not come back in yet. */
    private boolean returning;
    private boolean settled;

    GotoDriver(AgentModule m, Body body, JobManager.Job job, Location target, double margin, float speed, Mode mode) {
        this.m = m;
        this.body = body;
        this.job = job;
        this.target = target;
        this.margin = margin;
        this.speed = speed;
        MmcpConfig.Movement mv = m.movement();
        this.mayTeleport = mv.teleport() && mode != Mode.WALK && mode != Mode.FLY;
        this.teleportOnly = mode == Mode.TELEPORT;
        LivingEntity e = body.living();
        this.mayFly = Locomotion.flies(body.form) || mode == Mode.FLY
                || (mv.flight() && mode != Mode.WALK && e instanceof Player);
        this.startDistance = e == null ? 0 : e.getLocation().distance(target);
        this.returning = e != null && !m.insideGeofence(e.getLocation());
        if (e == null) {
            fail("the body is not spawned");
            return;
        }
        chooseTravel(e, mode);
        if (mode == Mode.TELEPORT) {
            beginTeleport("as asked");
        } else if (mayTeleport && startDistance > mv.teleportDistance()) {
            beginTeleport(String.format(Locale.ROOT, "the target was %.0f blocks away", startDistance));
        } else {
            planLeg();
        }
    }

    /** Air or ground for this trip. A flying form always flies; a player-shaped body flies only to or from mid-air. */
    private void chooseTravel(LivingEntity e, Mode mode) {
        boolean fly = Locomotion.flies(body.form) || mode == Mode.FLY
                || (mayFly && (Locomotion.midAir(target) || Locomotion.midAir(e.getLocation())));
        Locomotion.setFlight(body, fly);
        flew = fly;
    }

    private void planLeg() {
        LivingEntity e = body.living();
        if (e == null) {
            fail("the body is not spawned");
            return;
        }
        Location here = e.getLocation();
        double dx = target.getX() - here.getX(), dz = target.getZ() - here.getZ();
        double horiz = Math.sqrt(dx * dx + dz * dz);
        finalLeg = horiz <= legLength + 2;
        if (finalLeg) {
            waypoint = target.clone();
        } else {
            double f = legLength / horiz;
            // The height is settled once the waypoint's chunk is loaded.
            waypoint = new Location(here.getWorld(), here.getX() + dx * f, here.getY() + (target.getY() - here.getY()) * f,
                    here.getZ() + dz * f);
        }
        legStartDistance = here.distance(target);
        preload = loadAround(waypoint);
        phase = Phase.PRELOAD;
    }

    /** Asks for the chunk at {@code l} and its neighbours (never generating any) and keeps them ticketed. */
    private List<CompletableFuture<Chunk>> loadAround(Location l) {
        World w = l.getWorld();
        int cx = l.getBlockX() >> 4, cz = l.getBlockZ() >> 4;
        List<CompletableFuture<Chunk>> fs = new ArrayList<>(9);
        body.extraTickets.clear();
        for (int x = cx - 1; x <= cx + 1; x++) {
            for (int z = cz - 1; z <= cz + 1; z++) {
                fs.add(w.getChunkAtAsync(x, z, false));
                body.extraTickets.add(new AgentModule.ChunkKey(w.getName(), x, z));
            }
        }
        return fs;
    }

    /** Null while the chunks are still loading; otherwise whether the centre chunk exists. */
    private Boolean loaded() {
        for (CompletableFuture<Chunk> f : preload) if (!f.isDone()) return null;
        // Only the centre chunk must exist; ungenerated neighbours are simply not ticketed.
        CompletableFuture<Chunk> center = preload.get(preload.size() / 2);
        return !center.isCompletedExceptionally() && center.join() != null;
    }

    @Override
    public void tick() {
        if (!job.isRunning()) return;
        LivingEntity e = body.living();
        if (e == null) {
            // Citizens briefly despawns player NPCs to respawn them (e.g. when the skin arrives): wait up to ~5 s.
            if (++missingTicks > 50) {
                fail("the body despawned" + (body.lastDespawnReason == null ? "" : " (" + body.lastDespawnReason + ")"));
            }
            return;
        }
        if (missingTicks > 0) {
            missingTicks = 0;
            if (phase == Phase.MOVING || phase == Phase.SWIMMING) {
                reason = null;
                legDone = false;
                planLeg();
                return;
            }
        }
        Location pos = e.getLocation();
        if (returning && m.insideGeofence(pos)) returning = false; // back inside: the fence holds again
        if (lastPos == null || lastPos.getWorld() != pos.getWorld() || lastPos.distanceSquared(pos) > 0.25) {
            lastPos = pos;
            job.heartbeat();
        }
        switch (phase) {
            case PRELOAD -> {
                Boolean ok = loaded();
                if (ok == null) return;
                if (!ok) {
                    giveUp(pos, "the terrain on the way has never been generated; MMCP does not generate chunks");
                    return;
                }
                m.ensureTickets(body);
                if (!finalLeg) settleWaypointHeight();
                startLeg(pos);
            }
            case MOVING -> {
                if (legDone) phase = Phase.EVALUATE;
                else if (Locomotion.mustSwim(body, pos)) beginSwim(pos);
                else reportProgress(pos);
            }
            case SWIMMING -> swim(e, pos);
            case EVALUATE -> evaluate(pos);
            case TELEPORT_LOAD -> {
                Boolean ok = loaded();
                if (ok == null) return;
                if (!ok) {
                    teleportFailed(pos, "the terrain at the target has never been generated; MMCP does not generate chunks");
                    return;
                }
                m.ensureTickets(body);
                teleport(e);
            }
            case LANDING -> {
                boolean there = pos.getWorld() == landing.getWorld() && pos.distanceSquared(landing) < 9;
                if (!there && ++landingTicks < LANDING_TICKS) return;
                if (!there) {
                    finish(outcomeShort(pos), "the teleport did not take effect");
                    return;
                }
                teleported = teleportWhy;
                if (pos.distance(target) <= margin) {
                    finish("ARRIVED", null);
                } else {
                    planLeg(); // the landing spot was a little off: walk the rest
                }
            }
        }
    }

    /** An intermediate waypoint sits on the surface for a walker, in the water for a swimmer, above ground for a flier. */
    private void settleWaypointHeight() {
        World w = waypoint.getWorld();
        int top = w.getHighestBlockYAt(waypoint.getBlockX(), waypoint.getBlockZ());
        if (body.npc.isFlyable()) {
            waypoint.setY(Math.max(waypoint.getY(), top + 2));
        } else if (Locomotion.swims(body.form) && Locomotion.inWater(new Location(w, waypoint.getX(), top, waypoint.getZ()))) {
            waypoint.setY(top);
        } else {
            waypoint.setY(top + 1);
        }
    }

    private void startLeg(Location pos) {
        Navigator nav = body.npc.getNavigator();
        int leg = ++legId;
        legDone = false;
        reason = null;
        boolean sprint = pos.distance(waypoint) > SPRINT_FROM;
        if (body.entity() instanceof Player p) p.setSprinting(sprint);
        // The pathfinders stop a step short of some targets; the last few blocks can be walked in a straight line.
        if (straight) nav.setStraightLineTarget(waypoint);
        else nav.setTarget(waypoint);
        straight = false;
        NavigatorParameters params = nav.getLocalParameters();
        params.stationaryTicks(60)
                .stuckAction(null)
                .avoidWater(false)
                .destinationTeleportMargin(-1)
                .distanceMargin(finalLeg ? Math.max(0.5, margin - 0.5) : 1.5)
                .range((float) (legLength + 16))
                .speedModifier(body.npc.isFlyable() ? Locomotion.flightModifier(params, speed) : sprint ? speed * SPRINT : speed)
                .addSingleUseCallback((CancelReason cr) -> {
                    if (leg != legId) return;
                    reason = cr == null ? null : cr.name();
                    legDone = true;
                });
        legs++;
        phase = Phase.MOVING;
    }

    private void beginSwim(Location pos) {
        legId++; // the navigator's callback for this leg no longer counts
        body.npc.getNavigator().cancelNavigation();
        if (body.entity() instanceof Player p) p.setSprinting(false);
        swimBest = pos.distance(target);
        swimStalled = 0;
        phase = Phase.SWIMMING;
    }

    private void swim(LivingEntity e, Location pos) {
        double dist = pos.distance(target);
        if (dist <= margin + 0.5) {
            finish("ARRIVED", null);
            return;
        }
        boolean aquatic = Locomotion.swims(body.form);
        if (!Locomotion.inWater(pos) && (aquatic || !pos.getBlock().getRelative(BlockFace.DOWN).isPassable())) {
            planLeg(); // out of the water: on by foot from here
            return;
        }
        double dx = waypoint.getX() - pos.getX(), dz = waypoint.getZ() - pos.getZ();
        if (!finalLeg && dx * dx + dz * dz < 4) {
            planLeg(); // next stretch
            return;
        }
        if (dist < swimBest - 0.5) {
            swimBest = dist;
            swimStalled = 0;
        } else if (++swimStalled > SWIM_STALL_TICKS) {
            giveUp(pos, "could not swim any closer");
            return;
        }
        Locomotion.swimStep(e, pos, waypoint, aquatic);
        body.npc.faceLocation(waypoint);
        reportProgress(pos);
    }

    private void evaluate(Location pos) {
        double dist = pos.distance(target);
        reportProgress(pos);
        if (dist <= margin + (body.npc.isFlyable() ? FLIGHT_SLACK : 0)) {
            finish("ARRIVED", null);
            return;
        }
        String r = reason;
        if ("NPC_DESPAWNED".equals(r) && respawnReplans++ < 3) {
            planLeg(); // respawned mid-leg: continue from where it stands now
            return;
        }
        if (r != null && !r.equals("STUCK")) {
            fail("navigation stopped: " + r);
            return;
        }
        boolean progressed = legStartDistance - dist >= 1.0;
        if (r == null && progressed) {
            legLength = LEG;
            shortRetries = 0;
            planLeg();
            return;
        }
        // STUCK, or a "completed" leg that got nowhere. Almost there: walk straight at it.
        if (!straightTried && dist <= margin + 3 && !body.npc.isFlyable()) {
            straightTried = true;
            straight = true;
            planLeg();
            return;
        }
        // Otherwise try the other pathfinder, which may know a way (through water, say), then a shorter
        // leg (once, when a teleport can take over).
        if (!otherPathfinderTried && !body.npc.isFlyable()) {
            otherPathfinderTried = true;
            Locomotion.usePathfinder(body, Locomotion.otherPathfinder(body));
            legLength = LEG;
            shortRetries = 0;
            planLeg();
            return;
        }
        if (shortRetries < (canTeleport() ? 1 : 2) && legLength > 6) {
            shortRetries++;
            legLength = Math.max(6, legLength / 2);
            planLeg();
            return;
        }
        giveUp(pos, startDistance - dist < 2.0
                ? "no path found from the starting position (blocked, enclosed or too far vertically)"
                : "stopped making progress");
    }

    private boolean canTeleport() {
        return mayTeleport && !teleportTried;
    }

    /** The path ran out: teleport if this trip still may, otherwise report how far the body got. */
    private void giveUp(Location pos, String why) {
        if (canTeleport()) beginTeleport("there was no way through on foot");
        else finish(outcomeShort(pos), why);
    }

    /** No teleport after all: a trip that has not walked yet does that instead, as far as it gets. */
    private void teleportFailed(Location pos, String why) {
        teleportFailure = "could not teleport: " + why;
        if (teleportOnly || legs > 0) finish(outcomeShort(pos), null);
        else planLeg();
    }

    private String outcomeShort(Location pos) {
        boolean sameWorld = pos.getWorld() == target.getWorld();
        return sameWorld && startDistance - pos.distance(target) >= 2.0 ? "PARTIAL" : "UNREACHABLE";
    }

    private void beginTeleport(String why) {
        if (body.npc.isSpawned()) body.npc.getNavigator().cancelNavigation();
        teleportTried = true;
        teleportWhy = why;
        preload = loadAround(target);
        phase = Phase.TELEPORT_LOAD;
    }

    private void teleport(LivingEntity e) {
        // Only now is the target's terrain loaded: a target in mid-air needs a body that can hover there.
        if (mayFly && !body.npc.isFlyable() && Locomotion.midAir(target)) {
            Locomotion.setFlight(body, true);
            flew = true;
        }
        Location spot = Locomotion.safeSpot(target, body.npc.isFlyable(), Locomotion.swims(body.form), 0);
        if (spot == null) {
            teleportFailed(e.getLocation(), "there is no safe place to stand within " + Locomotion.SPOT_RADIUS
                    + " blocks of the target");
            return;
        }
        if (!m.insideGeofence(spot)) {
            teleportFailed(e.getLocation(), "the only safe places near the target are outside the geofence");
            return;
        }
        if (e instanceof Player p) p.setSprinting(false);
        e.setFallDistance(0);
        body.npc.teleport(spot, PlayerTeleportEvent.TeleportCause.PLUGIN);
        landing = spot;
        landingTicks = 0;
        phase = Phase.LANDING;
    }

    private void reportProgress(Location pos) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("position", Serializers.pos(pos));
        p.put("remaining", Serializers.round(pos.distance(target)));
        p.put("leg", legs);
        job.progress(p);
    }

    private void finish(String outcome, String note) {
        LivingEntity e = body.living();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("outcome", outcome);
        if (e != null) {
            r.put("position", Serializers.pos(e.getLocation()));
            r.put("remaining", Serializers.round(e.getLocation().distance(target)));
        }
        r.put("target", Serializers.pos(target));
        r.put("legs", legs);
        if (flew) r.put("flew", true);
        if (teleported != null) r.put("teleported", teleported);
        String why = note;
        if (teleportFailure != null && !outcome.equals("ARRIVED")) why = why == null ? teleportFailure : why + "; " + teleportFailure;
        if (why != null) r.put("note", why);
        settle();
        m.ensureTickets(body);
        job.complete(r);
    }

    private void fail(String why) {
        settle();
        Map<String, Object> partial = new LinkedHashMap<>();
        partial.put("target", Serializers.pos(target));
        job.fail(new ToolError(ErrorCode.INTERNAL, "goto failed: " + why), partial);
    }

    @Override
    public void stop() {
        settle();
    }

    /** The target is inside the fence (agent_goto checks it), so a trip that starts outside leads back in. */
    @Override
    public boolean returningToFence() {
        return returning;
    }

    /**
     * Leaves the body standing: navigation off, no sprint, back on its feet if it flew only for this
     * trip. Once per trip: a later call must not disturb whatever the body does next.
     */
    private void settle() {
        if (settled) return;
        settled = true;
        body.extraTickets.clear();
        if (!body.npc.isSpawned()) return;
        body.npc.getNavigator().cancelNavigation();
        if (body.entity() instanceof Player p) p.setSprinting(false);
        Locomotion.halt(body);
        Locomotion.land(body);
        if (otherPathfinderTried && !body.npc.isFlyable()) Locomotion.usePathfinder(body, body.groundPathfinder);
    }
}
