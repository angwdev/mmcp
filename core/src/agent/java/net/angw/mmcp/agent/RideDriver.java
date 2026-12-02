package net.angw.mmcp.agent;

import java.util.LinkedHashMap;
import java.util.Map;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.core.JobManager;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.core.Tunables;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Strider;
import org.bukkit.util.Vector;

/**
 * Riding to a target: the body sits on a vehicle (horse, camel, llama, pig, strider, boat) and the vehicle is moved.
 * Vanilla steers a ridden mount from its rider's client input, which a body does not have, so the driver moves the
 * vehicle itself in short steps along the ground (a boat along the water surface; a strider over lava too), climbing
 * one block, dropping at most three, and turning aside around what is in the way. Rider and vehicle stay together.
 * Main thread.
 */
final class RideDriver implements Body.Driver {
    /** Longest single move, in blocks; longer steps are split so nothing is jumped over. */
    private static final double SUBSTEP = 0.5;
    /** Turns tried when the straight way is blocked, in degrees. */
    private static final int[] TURNS = {0, 30, -30, 60, -60, 90, -90};
    /** Body ticks without getting closer before the ride gives up. */
    private static final int STALL_TICKS = 40;

    private final AgentModule m;
    private final Body body;
    private final JobManager.Job job;
    private final Location target;
    private final double margin;
    private final double speedFactor;
    private double best = Double.MAX_VALUE;
    private int stalled;
    private boolean stopped;

    RideDriver(AgentModule m, Body body, JobManager.Job job, Location target, double margin, double speed) {
        this.m = m;
        this.body = body;
        this.job = job;
        this.target = target;
        this.margin = margin;
        this.speedFactor = speed;
    }

    /** Whether an entity is something a body can ride, as a player could (saddle where vanilla needs one). Null = yes. */
    static String whyNotRideable(Entity v) {
        if (v instanceof AbstractHorse) return null; // horses, donkeys, mules, llamas, camels; untamed ones may buck
        if (v instanceof org.bukkit.entity.Steerable st) return st.hasSaddle() ? null : "it has no saddle";
        if (v instanceof Boat) return null;
        if (v instanceof org.bukkit.entity.minecart.RideableMinecart) return null;
        return "a " + v.getType().getKey().getKey() + " cannot be ridden";
    }

    /** Blocks per tick the vehicle covers at speed 1. */
    static double baseSpeed(Entity v) {
        if (v instanceof Boat) return 0.4;
        if (v instanceof AbstractHorse h) {
            AttributeInstance a = h.getAttribute(Attribute.MOVEMENT_SPEED);
            return Math.clamp(a == null ? 0.2 : a.getValue() * 2.1, 0.15, 0.75);
        }
        return 0.2; // pig, strider
    }

    @Override
    public void tick() {
        if (stopped || !job.isRunning()) return;
        Player rider = body.entity();
        Entity v = rider == null ? null : rider.getVehicle();
        if (v == null || !v.isValid()) {
            job.fail(new ToolError(ErrorCode.NOT_FOUND, "The body is no longer riding.", "agent_ride mount again, or agent_goto on foot."));
            return;
        }
        Location pos = v.getLocation();
        double dx = target.getX() - pos.getX(), dz = target.getZ() - pos.getZ();
        double flat = Math.hypot(dx, dz);
        if (flat <= margin) {
            finish("ARRIVED", v, flat);
            return;
        }
        if (flat < best - 0.2) {
            best = flat;
            stalled = 0;
        } else if (++stalled > STALL_TICKS) {
            finish("PARTIAL", v, flat);
            return;
        }
        double step = Math.min(flat, baseSpeed(v) * speedFactor * Tunables.get().ridingSpeed() * Tunables.get().bodyTick());
        Vector dir = new Vector(dx / flat, 0, dz / flat);
        for (int turn : TURNS) {
            Vector d = dir.clone().rotateAroundY(Math.toRadians(turn));
            Location next = advance(v, pos, d, step);
            if (next == null) continue;
            next.setYaw((float) Math.toDegrees(Math.atan2(-d.getX(), d.getZ())));
            next.setPitch(0);
            v.teleport(next); // keeps the rider on (Paper's default since 1.21.10)
            if (v instanceof LivingEntity le) le.setRotation(next.getYaw(), 0);
            rider.setRotation(next.getYaw(), 0);
            return;
        }
        // Boxed in this tick: the stall count ends the ride if it stays so.
    }

    /** Where the vehicle ends up going {@code step} blocks along {@code dir}, in substeps; null when the way is blocked. */
    private Location advance(Entity v, Location from, Vector dir, double step) {
        Location at = from.clone();
        double done = 0;
        while (done < step - 1e-6) {
            double len = Math.min(SUBSTEP, step - done);
            Location probe = at.clone().add(dir.clone().multiply(len));
            Double y = surface(v, probe, at.getY());
            if (y == null) return done == 0 ? null : at;
            probe.setY(y);
            if (!m.insideGeofence(probe)) return done == 0 ? null : at;
            at = probe;
            done += len;
        }
        return at;
    }

    /** The y the vehicle stands at in {@code l}'s column near {@code fromY}: up one block, down three; null if none. */
    private static Double surface(Entity v, Location l, double fromY) {
        World w = l.getWorld();
        int x = l.getBlockX(), z = l.getBlockZ();
        if (w == null || !w.isChunkLoaded(x >> 4, z >> 4)) return null;
        int head = (int) Math.ceil(v.getHeight()) + 1; // the rider sits on top
        int base = (int) Math.floor(fromY + 1e-3);
        if (v instanceof Boat) {
            for (int y = base + 1; y >= base - 1; y--) {
                Block b = w.getBlockAt(x, y, z);
                if (b.getType() == Material.WATER && clear(w, x, y + 1, z, 2)) return y + 0.9;
            }
            return null;
        }
        for (int y = base + 1; y >= base - 3; y--) {
            Block below = w.getBlockAt(x, y - 1, z);
            boolean floor = below.getType().isSolid() || (v instanceof Strider && below.getType() == Material.LAVA);
            if (floor && clear(w, x, y, z, head)) return (double) y;
        }
        return null;
    }

    private static boolean clear(World w, int x, int y, int z, int height) {
        for (int i = 0; i < height; i++) {
            Block b = w.getBlockAt(x, y + i, z);
            if (!b.isPassable() || b.getType() == Material.LAVA) return false;
        }
        return true;
    }

    private void finish(String outcome, Entity v, double remaining) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("outcome", outcome);
        r.put("riding", v.getType().getKey().getKey());
        r.put("position", Serializers.pos(v.getLocation()));
        if (!"ARRIVED".equals(outcome)) {
            r.put("remaining", Serializers.round(remaining));
            r.put("note", "The way is blocked for a " + v.getType().getKey().getKey()
                    + " (a wall, more than one block up, a drop over three, or no water for a boat). Dismount and agent_goto on foot.");
        }
        job.complete(r);
    }

    @Override
    public void stop() {
        stopped = true;
    }
}
