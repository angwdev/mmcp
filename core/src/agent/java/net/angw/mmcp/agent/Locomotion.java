package net.angw.mmcp.agent;

import java.util.Set;
import net.citizensnpcs.api.ai.NavigatorParameters;
import net.citizensnpcs.api.ai.PathfinderType;
import net.citizensnpcs.trait.Gravity;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.WaterMob;
import org.bukkit.util.Vector;

/**
 * How a body gets around: which forms fly or swim, switching a body between ground and air travel,
 * and finding a safe place to land a teleport. Main thread; reads loaded chunks only.
 */
final class Locomotion {
    /** How far around a teleport target a landing spot is searched, in blocks. */
    static final int SPOT_RADIUS = 4;
    /** A point with no support this many blocks below it counts as mid-air. */
    private static final int AIR_GAP = 3;
    private static final float FLIGHT_GAIN = 0.9f;
    /** Swimming, in blocks per tick: forward speed, rise or dive rate, and the push that lifts a body up a bank. */
    private static final double SWIM_SPEED = 0.2;
    private static final double SWIM_RISE = 0.12;
    private static final double CLIMB = 0.42;
    /** A land body dives for an underwater goal only when it is this close horizontally. */
    private static final double DIVE_WITHIN = 3;

    /** Forms that travel through the air. Paper's {@code Flying} marker is deprecated for removal, hence by name. */
    private static final Set<String> FLYING_FORMS = Set.of(
            "bat", "bee", "parrot", "allay", "vex", "blaze", "ghast", "happy_ghast", "phantom");
    /** Swimmers that are not {@link WaterMob}. */
    private static final Set<String> SWIMMING_FORMS = Set.of("guardian", "turtle", "axolotl", "drowned", "frog");
    private static final Set<Material> HAZARDS = Set.of(
            Material.LAVA, Material.FIRE, Material.SOUL_FIRE, Material.MAGMA_BLOCK, Material.CACTUS,
            Material.SWEET_BERRY_BUSH, Material.WITHER_ROSE, Material.POWDER_SNOW, Material.POINTED_DRIPSTONE);

    private Locomotion() {}

    /** Whether a body in this form travels through the air. */
    static boolean flies(EntityType form) {
        return FLYING_FORMS.contains(form.getKey().getKey());
    }

    /** Whether a body in this form is at home under water. */
    static boolean swims(EntityType form) {
        Class<? extends Entity> c = form.getEntityClass();
        return (c != null && WaterMob.class.isAssignableFrom(c)) || SWIMMING_FORMS.contains(form.getKey().getKey());
    }

    /**
     * Switches the body between flying and ground travel. Flying needs Citizens' own pathfinder: the
     * vanilla one cannot follow an entity through the air.
     */
    static void setFlight(Body b, boolean on) {
        if (b.npc.isFlyable() == on) return;
        b.npc.setFlyable(on);
        // Citizens' flyable flag only picks the pathfinder; without this a hovering body sinks.
        b.npc.getOrAddTrait(Gravity.class).setHasGravity(!on);
        usePathfinder(b, on ? PathfinderType.CITIZENS : b.groundPathfinder);
    }

    /**
     * The navigator speed modifier for a flying leg. Citizens' flying strategy multiplies the body's
     * velocity by {@code baseSpeed * modifier} every tick, so the product has to stay below 1 or the
     * body accelerates without end; {@value #FLIGHT_GAIN} gives about 5 blocks a second.
     *
     * @param speed the caller's speed multiplier (1 = normal)
     */
    static float flightModifier(NavigatorParameters params, float speed) {
        float gain = Math.clamp(FLIGHT_GAIN + 0.03f * (speed - 1f), 0.75f, 0.93f);
        return gain / Math.max(0.05f, params.baseSpeed());
    }

    /** Puts the body in the travel mode its form calls for (after a spawn, a restore or a shape change). */
    static void applyForm(Body b) {
        setFlight(b, flies(b.form));
    }

    /** Sets the pathfinder the body's next paths are planned with. */
    static void usePathfinder(Body b, PathfinderType type) {
        b.npc.getNavigator().getDefaultParameters().pathfinderType(type);
    }

    /** The pathfinder to fall back on when the body's usual one finds no way. */
    static PathfinderType otherPathfinder(Body b) {
        return b.groundPathfinder.isCitizens() ? PathfinderType.MINECRAFT : PathfinderType.CITIZENS;
    }

    /** Stops a flier where it is: with no gravity nothing else takes its momentum away. */
    static void halt(Body b) {
        LivingEntity e = b.living();
        if (e != null && b.npc.isFlyable()) e.setVelocity(new Vector());
    }

    /** Lets a body that flew for one trip walk again, once it has ground under it. */
    static void land(Body b) {
        if (!b.npc.isFlyable() || flies(b.form)) return;
        LivingEntity e = b.living();
        if (e == null || !midAir(e.getLocation())) setFlight(b, false);
    }

    /** No ground or water at or shortly below {@code l}. Unloaded terrain counts as ground. */
    static boolean midAir(Location l) {
        World w = l.getWorld();
        int x = l.getBlockX(), z = l.getBlockZ();
        if (w == null || !w.isChunkLoaded(x >> 4, z >> 4)) return false;
        int top = Math.min(l.getBlockY(), w.getMaxHeight() - 1);
        for (int y = top; y >= Math.max(w.getMinHeight(), top - AIR_GAP); y--) {
            Block b = w.getBlockAt(x, y, z);
            if (!b.isPassable() || b.isLiquid()) return false;
        }
        return true;
    }

    /**
     * Whether {@code e} is up in the air: flying, gliding, hovering or falling a long way. Bukkit's
     * on-ground flag is not used; it goes stale for entities that are moved or have no gravity.
     */
    static boolean airborne(Entity e) {
        return midAir(e.getLocation());
    }

    static boolean inWater(Location l) {
        World w = l.getWorld();
        if (w == null || !w.isChunkLoaded(l.getBlockX() >> 4, l.getBlockZ() >> 4)) return false;
        return isWater(l.getBlock());
    }

    /** In water too deep to stand in: the navigators only bob there, so the body is steered by hand. */
    static boolean afloat(Location l) {
        return inWater(l) && isWater(l.getBlock().getRelative(BlockFace.DOWN));
    }

    /**
     * Whether the body has to be swum by hand where it is: deep water for a land body, any water for
     * a water mob. The navigators only float a body there.
     */
    static boolean mustSwim(Body b, Location pos) {
        if (b.npc.isFlyable()) return false;
        return swims(b.form) ? inWater(pos) : afloat(pos);
    }

    /**
     * One step of swimming toward {@code goal}: sets the body's velocity for the next ticks. A land
     * body swims at the surface, dives only when the goal itself is under water close by, and climbs
     * out where a bank blocks the way. A water mob stays under.
     */
    static void swimStep(LivingEntity e, Location pos, Location goal, boolean aquatic) {
        double dx = goal.getX() - pos.getX(), dz = goal.getZ() - pos.getZ();
        double flat = Math.hypot(dx, dz);
        double ux = flat < 0.05 ? 0 : dx / flat, uz = flat < 0.05 ? 0 : dz / flat;
        World w = pos.getWorld();
        int x = pos.getBlockX(), y = pos.getBlockY(), z = pos.getBlockZ();
        double speed = SWIM_SPEED;
        double vy;
        if (aquatic || (flat < DIVE_WITHIN && inWater(goal))) {
            vy = Math.clamp((goal.getY() - pos.getY()) * 0.2, -SWIM_RISE, SWIM_RISE);
            if (aquatic && vy > 0 && !isWater(w.getBlockAt(x, y + 1, z))) vy = 0;
        } else if (bankAhead(w, pos, ux, uz)) {
            vy = CLIMB;
            speed = SWIM_SPEED / 2;
        } else {
            vy = isWater(w.getBlockAt(x, (int) Math.floor(pos.getY() + 1.2), z)) ? SWIM_RISE : 0;
        }
        e.setFallDistance(0);
        e.setVelocity(new Vector(ux * speed, vy, uz * speed));
    }

    /** Whether the block ahead is a bank the body can climb onto: solid, with two free blocks above it within reach. */
    private static boolean bankAhead(World w, Location pos, double ux, double uz) {
        int ax = (int) Math.floor(pos.getX() + ux * 0.8), az = (int) Math.floor(pos.getZ() + uz * 0.8);
        if ((ax == pos.getBlockX() && az == pos.getBlockZ()) || !w.isChunkLoaded(ax >> 4, az >> 4)) return false;
        int y = pos.getBlockY();
        for (int top = y; top <= Math.min(y + 2, w.getMaxHeight() - 3); top++) {
            Block ground = w.getBlockAt(ax, top, az);
            if (ground.isPassable()) continue;
            Block feet = w.getBlockAt(ax, top + 1, az), head = w.getBlockAt(ax, top + 2, az);
            if (feet.isPassable() && !isWater(feet) && head.isPassable()) return true;
        }
        return false;
    }

    private static boolean isWater(Block b) {
        Material t = b.getType();
        return t == Material.WATER || t == Material.BUBBLE_COLUMN || t == Material.KELP || t == Material.KELP_PLANT
                || t == Material.SEAGRASS || t == Material.TALL_SEAGRASS
                || (b.getBlockData() instanceof Waterlogged wl && wl.isWaterlogged());
    }

    /**
     * The spot nearest {@code target} where a body can be put down: two free blocks, something to
     * stand on (or water to float in, or nothing at all for a body that flies), no hazard, and at
     * least {@code keepAway} blocks from the target itself. Null when there is none within
     * {@link #SPOT_RADIUS} blocks.
     */
    static Location safeSpot(Location target, boolean canFly, boolean aquatic, double keepAway) {
        World w = target.getWorld();
        int tx = target.getBlockX(), ty = target.getBlockY(), tz = target.getBlockZ();
        Location best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dx = -SPOT_RADIUS; dx <= SPOT_RADIUS; dx++) {
            for (int dz = -SPOT_RADIUS; dz <= SPOT_RADIUS; dz++) {
                int x = tx + dx, z = tz + dz;
                if (!w.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int dy = -SPOT_RADIUS; dy <= SPOT_RADIUS; dy++) {
                    int y = ty + dy;
                    if (y <= w.getMinHeight() || y >= w.getMaxHeight() - 1) continue;
                    // Height differences count double: a spot beside the target beats one above or below it.
                    double score = dx * dx + dz * dz + 4.0 * dy * dy;
                    if (score >= bestScore) continue;
                    double cx = x + 0.5, cz = z + 0.5;
                    if (keepAway > 0 && Math.hypot(cx - target.getX(), cz - target.getZ()) < keepAway) continue;
                    if (!standable(w, x, y, z, canFly, aquatic)) continue;
                    bestScore = score;
                    best = new Location(w, cx, y, cz, target.getYaw(), 0);
                }
            }
        }
        return best;
    }

    private static boolean standable(World w, int x, int y, int z, boolean canFly, boolean aquatic) {
        Block feet = w.getBlockAt(x, y, z);
        Block head = w.getBlockAt(x, y + 1, z);
        if (!free(feet) || !free(head)) return false;
        boolean wet = isWater(feet);
        if (aquatic) return wet;
        Block below = w.getBlockAt(x, y - 1, z);
        if (HAZARDS.contains(below.getType()) || Tag.CAMPFIRES.isTagged(below.getType())) return false;
        if (wet) return !isWater(head); // floats at the surface, head out of the water
        return canFly || below.getType().isSolid();
    }

    private static boolean free(Block b) {
        Material t = b.getType();
        return b.isPassable() && !HAZARDS.contains(t) && t != Material.NETHER_PORTAL && t != Material.END_PORTAL;
    }
}
