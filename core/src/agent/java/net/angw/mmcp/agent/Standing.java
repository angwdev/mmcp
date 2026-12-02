package net.angw.mmcp.agent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.angw.mmcp.api.Protection;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.core.Serializers;
import net.citizensnpcs.api.ai.Navigator;
import net.citizensnpcs.api.ai.goals.MoveToGoal;
import net.citizensnpcs.api.ai.goals.TargetNearbyEntityGoal;
import net.citizensnpcs.api.ai.goals.WanderGoal;
import net.citizensnpcs.api.ai.speech.SpeechContext;
import net.citizensnpcs.api.ai.tree.Behavior;
import net.citizensnpcs.api.ai.tree.BehaviorStatus;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

/**
 * What a body keeps doing on its own between tasks, without asking the model: guard (fight what comes near), greet
 * (walk up to a player who approaches, stand in front of them facing them, optionally say a line), and move about
 * (stay at home, wander around home, or patrol a route), looking at nearby players while it stands. Built on
 * Citizens' AI: a {@link Behavior} in the NPC's behaviour controller that hands the work to Citizens' goals
 * ({@link TargetNearbyEntityGoal} with its attack strategy, {@link WanderGoal}, {@link MoveToGoal}) and its speech.
 * It steps aside while the body has an action, follows someone, rides, or stands outside the geofence, and picks up
 * again afterwards (a patrol continues at the point it was heading for). Citizens runs it every tick, main thread.
 */
final class Standing implements Behavior {
    enum Roam { STAY, WANDER, PATROL }

    record Guard(double radius, Set<EntityType> types, boolean players) {}

    record Greet(double radius, double distance, String say, int holdSeconds) {}

    /** The standing orders; {@code home} is where STAY stands and WANDER circles. */
    record Plan(Roam roam, Location home, double radius, List<Location> points, int pauseSeconds, boolean look,
                Guard guard, Greet greet) {
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("roam", roam.name().toLowerCase(Locale.ROOT));
            m.put("home", Serializers.pos(home));
            if (roam == Roam.WANDER) m.put("radius", radius);
            if (roam == Roam.PATROL) {
                m.put("points", points.stream().map(Serializers::pos).toList());
                m.put("pause_seconds", pauseSeconds);
            }
            m.put("look_at_players", look);
            if (guard != null) {
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("radius", guard.radius());
                List<String> t = new ArrayList<>();
                if (guard.types().isEmpty()) t.add("hostile");
                guard.types().forEach(x -> t.add(x.getKey().getKey()));
                if (guard.players()) t.add("player");
                g.put("targets", t);
                m.put("guard", g);
            }
            if (greet != null) {
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("radius", greet.radius());
                g.put("distance", greet.distance());
                if (greet.say() != null) g.put("say", greet.say());
                g.put("hold_seconds", greet.holdSeconds());
                m.put("greet", g);
            }
            return m;
        }

        /** For bodies.yml: plain values only. */
        Map<String, Object> toSave() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("roam", roam.name());
            m.put("home", loc(home));
            m.put("radius", radius);
            m.put("points", points.stream().map(Plan::loc).toList());
            m.put("pause", pauseSeconds);
            m.put("look", look);
            if (guard != null) {
                List<String> t = new ArrayList<>(guard.types().stream().map(x -> x.getKey().getKey()).toList());
                if (guard.players()) t.add("player");
                m.put("guard", Map.of("radius", guard.radius(), "targets", t));
            }
            if (greet != null) {
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("radius", greet.radius());
                g.put("distance", greet.distance());
                if (greet.say() != null) g.put("say", greet.say());
                g.put("hold", greet.holdSeconds());
                m.put("greet", g);
            }
            return m;
        }

        private static Map<String, Object> loc(Location l) {
            return Map.of("world", l.getWorld().getName(), "x", Serializers.round(l.getX()), "y", Serializers.round(l.getY()),
                    "z", Serializers.round(l.getZ()));
        }

        /** Reads {@link #toSave()} back; null when it no longer makes sense (world gone). */
        @SuppressWarnings("unchecked")
        static Plan fromSave(Map<?, ?> m) {
            try {
                Location home = locOf((Map<?, ?>) m.get("home"));
                if (home == null) return null;
                List<Location> pts = new ArrayList<>();
                if (m.get("points") instanceof List<?> l) {
                    for (Object o : l) {
                        Location p = o instanceof Map<?, ?> pm ? locOf(pm) : null;
                        if (p != null) pts.add(p);
                    }
                }
                Guard guard = null;
                if (m.get("guard") instanceof Map<?, ?> g) {
                    guard = guardOf(num(g.get("radius"), 10), (List<String>) g.get("targets"));
                }
                Greet greet = null;
                if (m.get("greet") instanceof Map<?, ?> g) {
                    greet = new Greet(num(g.get("radius"), 6), num(g.get("distance"), 2),
                            g.get("say") == null ? null : String.valueOf(g.get("say")), (int) num(g.get("hold"), 30));
                }
                Roam roam = Roam.valueOf(String.valueOf(m.get("roam")));
                if (roam == Roam.PATROL && pts.size() < 2) roam = Roam.STAY;
                return new Plan(roam, home, num(m.get("radius"), 8), pts, (int) num(m.get("pause"), 3),
                        !Boolean.FALSE.equals(m.get("look")), guard, greet);
            } catch (RuntimeException e) {
                return null;
            }
        }

        private static Location locOf(Map<?, ?> m) {
            if (m == null) return null;
            World w = Bukkit.getWorld(String.valueOf(m.get("world")));
            return w == null ? null : new Location(w, num(m.get("x"), 0), num(m.get("y"), 0), num(m.get("z"), 0));
        }

        private static double num(Object o, double def) {
            return o instanceof Number n ? n.doubleValue() : def;
        }
    }

    /** "hostile" (default), "player", or entity type ids. */
    static Guard guardOf(double radius, List<String> targets) {
        Set<EntityType> types = new java.util.HashSet<>();
        boolean players = false;
        for (String t : targets == null ? List.<String>of() : targets) {
            String k = t.trim().toLowerCase(Locale.ROOT).replace("minecraft:", "");
            if (k.equals("hostile") || k.isEmpty()) continue;
            if (k.equals("player") || k.equals("players")) {
                players = true;
                continue;
            }
            org.bukkit.NamespacedKey key = org.bukkit.NamespacedKey.fromString("minecraft:" + k);
            EntityType et = key == null ? null : org.bukkit.Registry.ENTITY_TYPE.get(key);
            if (et == null || !et.isAlive()) throw ToolError.invalid("Unknown guard target '" + t + "' (hostile, player, or a mob id like zombie)");
            types.add(et);
        }
        return new Guard(radius, Set.copyOf(types), players);
    }

    private enum Doing { NONE, GUARD, GREET, HOME }

    private static final int SCAN_TICKS = 10;
    private static final int GUARD_MAX_TICKS = 20 * 60;
    private static final double LOOK_RADIUS = 8;

    private final AgentModule m;
    private final AgentActions act;
    private final Body b;
    private Plan plan;
    private WanderGoal wander;
    private boolean wandering;
    private Doing doing = Doing.NONE;
    private TargetNearbyEntityGoal guardGoal;
    private int guardTicks;
    private MoveToGoal leg;
    private int patrolIndex;
    private int pauseLeft;
    private UUID greeting;
    private long greetUntil;
    private Location greetSpot;
    /** Players greeted on this visit: greeted again only after they have gone away. */
    private final Map<UUID, Boolean> greeted = new HashMap<>();
    private int ticks;
    private String last = "idle";

    Standing(AgentModule m, AgentActions act, Body b, Plan plan) {
        this.m = m;
        this.act = act;
        this.b = b;
        setPlan(plan);
    }

    Plan plan() {
        return plan;
    }

    /** Main thread. New orders: whatever the old ones were doing stops. */
    void setPlan(Plan p) {
        stopMoving();
        this.plan = p;
        doing = Doing.NONE;
        guardGoal = null;
        greeting = null;
        greeted.clear();
        patrolIndex = 0;
        pauseLeft = 0;
        wandering = false;
        if (p.roam() == Roam.WANDER) {
            Location home = p.home();
            double r = p.radius();
            wander = WanderGoal.builder(b.npc).xrange((int) Math.ceil(r)).yrange(4).delay(60).pathfind(true)
                    .filter(block -> block.getWorld() == home.getWorld()
                            && block.getLocation().add(0.5, 0, 0.5).distanceSquared(home) <= r * r
                            && m.insideGeofence(block.getLocation()))
                    .build();
        } else {
            wander = null;
        }
    }

    /** What it is doing now, for agent_observe. */
    String doing() {
        if (!active()) return "paused";
        return last;
    }

    // ------------------------------------------------------------------ Behavior

    @Override
    public boolean shouldExecute() {
        return plan != null && active();
    }

    /**
     * Never cancels navigation: it is called when an action, a follow or a ride takes over, and those set their
     * own path. New orders and agent_behavior clear stop the movement themselves.
     */
    @Override
    public void reset() {
        doing = Doing.NONE;
        guardGoal = null;
        leg = null;
        wandering = false;
        if (wander != null) wander.reset();
    }

    @Override
    public BehaviorStatus run() {
        if (plan == null || !active()) return BehaviorStatus.FAILURE;
        LivingEntity e = b.living();
        Navigator nav = b.npc.getNavigator();
        ticks++;

        if (doing == Doing.GUARD) {
            if (guardGoal != null && guardGoal.run() == BehaviorStatus.RUNNING && ++guardTicks < GUARD_MAX_TICKS) {
                last = "guarding";
                return BehaviorStatus.RUNNING;
            }
            if (nav.isNavigating()) nav.cancelNavigation();
            guardGoal = null;
            doing = Doing.NONE;
        }

        if (ticks % SCAN_TICKS == 0 || doing == Doing.NONE) {
            if (plan.guard() != null && targetNear(e) != null) {
                stopMoving();
                guardGoal = TargetNearbyEntityGoal.builder(b.npc).aggressive(true).radius(plan.guard().radius())
                        .targetFilter(this::guardable).build();
                if (guardGoal.shouldExecute()) {
                    doing = Doing.GUARD;
                    guardTicks = 0;
                    last = "guarding";
                    return BehaviorStatus.RUNNING;
                }
                guardGoal = null;
            }
            if (plan.greet() != null) {
                forgetGone(e);
                if (doing != Doing.GREET) {
                    Player p = greetCandidate(e);
                    if (p != null) startGreet(e, p);
                }
            }
        }

        if (doing == Doing.GREET) {
            tickGreet(e, nav);
        } else {
            roam(e, nav);
        }
        if (plan.look() && doing != Doing.GREET && !nav.isNavigating() && ticks % SCAN_TICKS == 0) lookAtNearest(e);
        return BehaviorStatus.RUNNING;
    }

    /** Spawned, in its own hands (no action, follow or ride), and inside the geofence. */
    private boolean active() {
        LivingEntity e = b.living();
        return e != null && !e.isDead() && !b.busy() && b.mode == Body.Mode.IDLE && e.getVehicle() == null
                && m.insideGeofence(e.getLocation());
    }

    /** Main thread: stops what the standing orders set moving (not an action's path). */
    void stopMoving() {
        if (b.npc.isSpawned() && !b.busy() && b.mode == Body.Mode.IDLE && b.npc.getNavigator().isNavigating()) {
            b.npc.getNavigator().cancelNavigation();
        }
        leg = null;
        wandering = false;
        if (wander != null) wander.reset();
    }

    // ------------------------------------------------------------------ guard

    private Entity targetNear(LivingEntity e) {
        double r = plan.guard().radius();
        Entity best = null;
        double bestD = Double.MAX_VALUE;
        for (Entity x : e.getNearbyEntities(r, r, r)) {
            if (!guardable(x)) continue;
            double d = x.getLocation().distanceSquared(e.getLocation());
            if (d < bestD) {
                bestD = d;
                best = x;
            }
        }
        return best;
    }

    private boolean guardable(Entity x) {
        LivingEntity e = b.living();
        if (e == null || x == e || !(x instanceof LivingEntity le) || le.isDead() || !x.isValid()) return false;
        if (x.hasMetadata("NPC") || !m.insideGeofence(x.getLocation())) return false;
        Guard g = plan.guard();
        boolean wanted;
        if (x instanceof Player p) {
            wanted = g.players() && (p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE);
        } else {
            wanted = g.types().isEmpty() ? x instanceof Enemy : g.types().contains(x.getType());
        }
        if (!wanted) return false;
        if (e instanceof Player body) {
            try {
                act.protect(body, x.getLocation(), AgentActions.attackAction(x));
            } catch (ToolError refused) {
                return false;
            }
        } else if (x instanceof Player) {
            return false; // no protection check without a player body: leave players alone
        }
        return true;
    }

    // ------------------------------------------------------------------ greet

    private Player greetCandidate(LivingEntity e) {
        double r = plan.greet().radius();
        Player best = null;
        double bestD = Double.MAX_VALUE;
        for (Entity x : e.getNearbyEntities(r, r, r)) {
            if (!(x instanceof Player p) || p.hasMetadata("NPC") || p.hasMetadata("vanished")
                    || p.getGameMode() == GameMode.SPECTATOR || greeted.containsKey(p.getUniqueId())) {
                continue;
            }
            double d = p.getLocation().distanceSquared(e.getLocation());
            if (d < bestD) {
                bestD = d;
                best = p;
            }
        }
        return best;
    }

    private void forgetGone(LivingEntity e) {
        double far = plan.greet().radius() + 4;
        greeted.keySet().removeIf(id -> {
            Player p = Bukkit.getPlayer(id);
            return p == null || p.getWorld() != e.getWorld() || p.getLocation().distance(e.getLocation()) > far;
        });
    }

    private void startGreet(LivingEntity e, Player p) {
        stopMoving();
        doing = Doing.GREET;
        greeting = p.getUniqueId();
        greeted.put(p.getUniqueId(), true);
        greetUntil = System.currentTimeMillis() + plan.greet().holdSeconds() * 1000L;
        greetSpot = null;
        last = "greeting " + p.getName();
        String say = plan.greet().say();
        if (say != null && !say.isBlank()) {
            b.npc.speak(new SpeechContext(b.npc, say.replace("{player}", p.getName()), p));
        }
    }

    private void tickGreet(LivingEntity e, Navigator nav) {
        Player p = greeting == null ? null : Bukkit.getPlayer(greeting);
        if (p == null || p.getWorld() != e.getWorld() || System.currentTimeMillis() > greetUntil
                || p.getLocation().distance(e.getLocation()) > plan.greet().radius() + 2) {
            doing = Doing.NONE;
            greeting = null;
            if (nav.isNavigating()) nav.cancelNavigation();
            return;
        }
        // The spot in front of the player, on the body's side, at the greeting distance.
        Location pl = p.getLocation();
        Vector away = e.getLocation().toVector().subtract(pl.toVector()).setY(0);
        if (away.lengthSquared() < 1e-4) away = pl.getDirection().setY(0);
        if (away.lengthSquared() < 1e-4) away = new Vector(0, 0, 1);
        Location spot = pl.clone().add(away.normalize().multiply(plan.greet().distance()));
        boolean far = e.getLocation().distance(spot) > 1.2;
        boolean moved = greetSpot == null || greetSpot.distance(spot) > 2;
        if (far && m.insideGeofence(spot) && (moved || !nav.isNavigating())) {
            nav.setTarget(spot);
            nav.getLocalParameters().distanceMargin(0.8);
            greetSpot = spot;
        } else if (!far && nav.isNavigating()) {
            nav.cancelNavigation();
        }
        if (!nav.isNavigating()) b.npc.faceLocation(p.getEyeLocation());
    }

    // ------------------------------------------------------------------ roam

    private void roam(LivingEntity e, Navigator nav) {
        switch (plan.roam()) {
            case STAY -> {
                if (doing == Doing.HOME || e.getLocation().distance(plan.home()) > 1.5) goHome(e, nav, 1.5);
                else last = "standing";
            }
            case WANDER -> {
                if (doing == Doing.HOME || e.getLocation().distance(plan.home()) > plan.radius() + 2) {
                    goHome(e, nav, Math.max(1.5, plan.radius() / 2));
                    return;
                }
                last = "wandering";
                if (!wandering) {
                    wandering = wander.shouldExecute();
                } else if (wander.run() != BehaviorStatus.RUNNING) {
                    wandering = false;
                    wander.reset();
                }
            }
            case PATROL -> patrol(e);
        }
    }

    private void goHome(LivingEntity e, Navigator nav, double within) {
        if (e.getLocation().getWorld() != plan.home().getWorld() || e.getLocation().distance(plan.home()) <= within) {
            if (doing == Doing.HOME && nav.isNavigating()) nav.cancelNavigation();
            doing = Doing.NONE;
            return;
        }
        last = "going home";
        if (!nav.isNavigating()) {
            nav.setTarget(plan.home());
            nav.getLocalParameters().distanceMargin(Math.min(within, 1.0));
        }
        doing = Doing.HOME;
    }

    private void patrol(LivingEntity e) {
        List<Location> pts = plan.points();
        if (pauseLeft > 0) {
            pauseLeft--;
            last = "patrolling (pause at point " + patrolIndex + ")";
            if (pauseLeft == 0) patrolIndex = (patrolIndex + 1) % pts.size();
            return;
        }
        last = "patrolling to point " + patrolIndex;
        Location to = pts.get(patrolIndex % pts.size());
        if (leg == null) {
            if (e.getLocation().getWorld() == to.getWorld() && e.getLocation().distance(to) <= 1.5) {
                arrived();
                return;
            }
            leg = new MoveToGoal(b.npc, to);
            if (!leg.shouldExecute()) leg = null; // the navigator is busy this tick; try again next tick
            return;
        }
        BehaviorStatus st = leg.run();
        if (st == BehaviorStatus.RUNNING) return;
        leg = null;
        if (st == BehaviorStatus.SUCCESS) arrived();
        else patrolIndex = (patrolIndex + 1) % pts.size(); // unreachable point: on to the next
    }

    private void arrived() {
        pauseLeft = Math.max(1, plan.pauseSeconds() * 20);
    }

    // ------------------------------------------------------------------ look

    private void lookAtNearest(LivingEntity e) {
        Player best = null;
        double bestD = LOOK_RADIUS * LOOK_RADIUS;
        for (Player p : e.getWorld().getPlayers()) {
            if (p.hasMetadata("NPC") || p.getGameMode() == GameMode.SPECTATOR) continue;
            double d = p.getLocation().distanceSquared(e.getLocation());
            if (d < bestD) {
                bestD = d;
                best = p;
            }
        }
        if (best != null) b.npc.faceLocation(best.getEyeLocation());
    }
}
