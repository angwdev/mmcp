package net.angw.mmcp.agent;

import net.angw.mmcp.core.Tunables;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntSupplier;
import net.angw.mmcp.MmcpConfig;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.core.ChunkTickets;
import net.angw.mmcp.core.Directions;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.core.EventBus;
import net.angw.mmcp.core.JobManager;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.Untrusted;
import net.angw.mmcp.module.Module;
import net.angw.mmcp.tools.JobTools;
import net.angw.mmcp.tools.Worlds;
import net.citizensnpcs.api.CitizensAPI;
import net.citizensnpcs.api.event.CitizensReloadEvent;
import net.citizensnpcs.api.event.DespawnReason;
import net.citizensnpcs.api.event.NPCDamageByEntityEvent;
import net.citizensnpcs.api.event.NPCDeathEvent;
import net.citizensnpcs.api.event.NPCDespawnEvent;
import net.citizensnpcs.api.event.NPCLeftClickEvent;
import net.citizensnpcs.api.event.NPCRightClickEvent;
import net.citizensnpcs.api.event.SpawnReason;
import net.citizensnpcs.api.npc.NPC;
import net.citizensnpcs.api.npc.NPCRegistry;
import net.citizensnpcs.trait.SkinTrait;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.scheduler.BukkitTask;

/**
 * The AI's in-world body: Citizens player NPCs in a private in-memory registry. One mode
 * (IDLE|FOLLOW) plus at most one foreground action per body; a second action is BUSY unless
 * replace: true. MMCP enforces protection itself (spike S4), holds chunk tickets around each body
 * (S5) and blocks pause-when-empty while a body exists.
 */
public final class AgentModule implements Module, net.angw.mmcp.core.AgentOrders {
    static final String REGISTRY = "mmcp-agents";

    record ChunkKey(String world, int x, int z) {}

    private final Services s;
    /** Riding, crafting, signs, trading; agent_goto hands a mounted body's trip to it. */
    private WorldActions world;
    private final Map<String, Body> bodies = new ConcurrentHashMap<>();
    private final Set<ChunkKey> ticketed = new HashSet<>();
    private final IntSupplier tickHolder = bodies::size;
    private final Follow follow;
    private final Path namesFile;
    private final Path bodiesFile;
    private NPCRegistry registry;
    /** What bodies.yml last held, which save is the newest, and which one reached the disk. */
    private String savedBodies;
    private long saveVersion;
    private long writtenVersion;
    private BukkitTask task;
    private int tickCounter;
    private Map<String, int[]> geofence = Map.of();
    /**
     * Saved bodies that could not be spawned again (their world is not loaded, the limit or the fence
     * changed), by lower-case name: kept in bodies.yml until they are restored or despawned. Main thread.
     */
    private final Map<String, Map<String, Object>> unrestored = new LinkedHashMap<>();

    public AgentModule(Services s) {
        this.s = s;
        this.follow = new Follow(this, s);
        this.namesFile = s.plugin().getDataPath().resolve("agents.yml");
        this.bodiesFile = s.plugin().getDataPath().resolve("bodies.yml");
    }

    @Override
    public String id() {
        return "agent";
    }

    @Override
    public void probe() {
        if (CitizensAPI.getNPCRegistry() == null) throw new IllegalStateException("Citizens is not ready");
        CitizensAPI.getTraitFactory();
        try {
            Interact.probe();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Paper internals changed (interaction): " + e, e);
        }
    }

    @Override
    public void enable() {
        registry = CitizensAPI.createInMemoryNPCRegistry(REGISTRY);
        geofence = parseGeofence(s.config().geofence());
        s.keepTicking(tickHolder);
        task = Bukkit.getScheduler().runTaskTimer(s.plugin(), this::tick, Tunables.get().bodyTick(), Tunables.get().bodyTick());
        s.control().onPause(() -> Bukkit.getScheduler().runTask(s.plugin(), this::haltAll));
        s.on(id(), NPCDespawnEvent.class, ev -> {
            Body b = bodyOf(ev.getNPC());
            if (b == null) return;
            b.lastDespawnReason = ev.getReason().name();
            if (ev.getReason() != DespawnReason.PLUGIN && ev.getReason() != DespawnReason.REMOVAL
                    && ev.getReason() != DespawnReason.PENDING_RESPAWN) {
                s.events().publish("agent.despawned", Map.of("body", b.name, "reason", ev.getReason().name()));
            }
        });
        s.on(id(), NPCDamageByEntityEvent.class, ev -> {
            Body b = bodyOf(ev.getNPC());
            if (b == null) return;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("body", b.name);
            m.put("by", who(ev.getDamager()));
            m.put("damage", Serializers.round(ev.getDamage()));
            m.put("cancelled", ev.isCancelled());
            s.events().publish("agent.damaged", m);
        });
        s.on(id(), NPCRightClickEvent.class, ev -> {
            Body b = bodyOf(ev.getNPC());
            if (b != null) s.events().publish("agent.clicked", Map.of("body", b.name, "by", who(ev.getClicker()), "button", "right"));
        });
        s.on(id(), NPCLeftClickEvent.class, ev -> {
            Body b = bodyOf(ev.getNPC());
            if (b != null) s.events().publish("agent.clicked", Map.of("body", b.name, "by", who(ev.getClicker()), "button", "left"));
        });
        s.on(id(), NPCDeathEvent.class, ev -> {
            Body b = bodyOf(ev.getNPC());
            if (b != null) s.events().publish("agent.died", Map.of("body", b.name));
        });
        // Citizens.reload() restarts its PlayerUpdateTask with an empty list; only spawn() adds a player
        // NPC back, so a player-form body would stay visible but never move again.
        s.on(id(), CitizensReloadEvent.class, ev -> Bukkit.getScheduler().runTask(s.plugin(), this::respawnAfterCitizensReload));
        s.setAgentOrders(this);
        // A few ticks later, not the next one: after /mmcp reload, Citizens drops the old bodies from its player tick
        // only when that task next runs, and a body spawned with the same UUID before then cancels the drop
        // ("Player registered twice with different NPC instances").
        if (s.config().persistBodies()) Bukkit.getScheduler().runTaskLater(s.plugin(), () -> restoreBodies(0), 5);
    }

    @Override
    public void disable() {
        saveBodies(true); // positions as they are now, before the bodies go
        if (s.agentOrders() == this) s.setAgentOrders(null);
        if (task != null) task.cancel();
        for (Body b : bodies.values()) {
            JobManager.Job j = b.action;
            if (j != null) j.fail(new ToolError(ErrorCode.SERVER_STOPPING, "The agent module was disabled."));
        }
        bodies.clear();
        s.stopKeepingTicking(tickHolder);
        if (registry != null) {
            registry.despawnNPCs(DespawnReason.PLUGIN);
            registry.deregisterAll();
            CitizensAPI.removeNamedNPCRegistry(REGISTRY);
            registry = null;
        }
        for (ChunkKey k : ticketed) s.tickets().release(new ChunkTickets.Key(k.world(), k.x(), k.z()));
        ticketed.clear();
    }

    @Override
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bodies", bodies.keySet().stream().sorted().toList());
        m.put("max_bodies", s.config().maxBodies());
        m.put("protection", s.hooks().protectionSources());
        m.put("geofence", geofence.isEmpty() ? "none" : geofence.keySet());
        return m;
    }

    private Body bodyOf(NPC npc) {
        for (Body b : bodies.values()) if (b.npc == npc) return b;
        return null;
    }

    private static Object who(Entity e) {
        if (e == null) return "unknown";
        if (e instanceof Player p) return p.getName();
        if (e instanceof Projectile pr && pr.getShooter() instanceof Entity sh) return who(sh) + " (" + e.getType().getKey().getKey() + ")";
        return e.getType().getKey().getKey();
    }

    // ------------------------------------------------------------------ body tick (main thread)

    private void tick() {
        tickCounter++;
        for (Body b : bodies.values()) {
            LivingEntity e = b.living();
            if (b.savedStanding != null && world != null && e != null) {
                Standing.Plan p = Standing.Plan.fromSave(b.savedStanding);
                if (p != null) world.applyStanding(b, p);
                else s.logger().warning("body " + b.name + ": its saved behaviour could not be restored (world gone?)");
                b.savedStanding = null;
            }
            // A trip that began outside the fence is the way back in: it alone may run out there.
            boolean returning = b.driver != null && b.busy() && b.driver.returningToFence();
            if (e != null && !returning && !insideGeofence(e.getLocation())) {
                JobManager.Job j = b.action;
                if (j != null && j.isRunning()) {
                    stopDriver(b);
                    j.fail(new ToolError(ErrorCode.FORBIDDEN, "The body left the geofence; action stopped."));
                }
                b.npc.getNavigator().cancelNavigation();
            }
            if (b.driver != null) {
                JobManager.Job j = b.action;
                if (j != null && j.isRunning()) {
                    try {
                        b.driver.tick();
                    } catch (RuntimeException | LinkageError ex) {
                        s.logger().warning("agent driver failed: " + ex);
                        stopDriver(b);
                        j.fail(new ToolError(ErrorCode.INTERNAL, "Action failed: " + ex));
                    }
                } else {
                    // The job ended without the driver (cancel, deadline, stall): its stop hook runs a tick
                    // later and only for the driver still in place, so the driver is stopped here.
                    stopDriver(b);
                }
            }
            if (b.mode == Body.Mode.FOLLOW && !b.busy()) follow.swim(b);
            if (e instanceof Player p && Tunables.get().autoPickup()) autoPickup(p);
        }
        if (tickCounter % 300 == 0 && !bodies.isEmpty()) saveBodies(); // every 30 s
        if (tickCounter % 5 == 0) {
            refreshTickets();
            for (Body b : bodies.values()) if (b.mode == Body.Mode.FOLLOW && !b.busy()) follow.tick(b);
        }
    }

    /**
     * agent.auto-pickup: like a player, a body takes the dropped items it touches (a player's pickup box: its own box
     * grown by 1 block sideways and half a block up and down), inside the geofence only. Items the body threw itself
     * (agent_inventory drop, e.g. to give them to a player) stay where they are.
     */
    private void autoPickup(Player body) {
        if (body.isDead()) return;
        for (Entity x : body.getNearbyEntities(1, 0.5, 1)) {
            if (x instanceof Item it && !body.getUniqueId().equals(it.getThrower()) && insideGeofence(it.getLocation())) {
                Pickup.take(body, it);
            }
        }
    }

    MmcpConfig.Movement movement() {
        return s.config().movement();
    }

    /**
     * Main thread. Takes the body's driver away and stops it (navigation, the dig in progress, extra
     * chunk tickets). The driver's job is ended by the caller. A driver that fails to stop is logged.
     */
    private void stopDriver(Body b) {
        Body.Driver d = b.driver;
        b.driver = null;
        if (d == null) return;
        try {
            d.stop();
        } catch (RuntimeException | LinkageError ex) {
            s.logger().warning("agent driver did not stop cleanly: " + ex);
        }
    }

    /** Main thread. Ends the body's running action, if any, as REPLACED, with its driver stopped first. */
    void replaceAction(Body b) {
        stopDriver(b);
        if (b.busy()) s.jobs().replace(b.action);
    }

    /** Whether a geofence is configured at all. */
    boolean fenced() {
        return !geofence.isEmpty();
    }

    /** Main thread. Ends follow mode and any navigation; a body that flew for a trip gets its feet back. */
    void standStill(Body b) {
        b.stopFollowing();
        if (!b.busy()) stopDriver(b); // the caller cancelled the action: its driver goes now, not a tick later
        if (!b.npc.isSpawned()) return;
        b.npc.getNavigator().cancelNavigation();
        if (b.entity() != null) b.entity().setSprinting(false);
        Locomotion.halt(b);
        Locomotion.land(b);
    }

    void ensureTickets(Body b) {
        refreshTickets();
    }

    /** Ticket each body's chunk + neighbours and any chunks its action needs; release the rest. */
    private void refreshTickets() {
        Set<ChunkKey> want = new HashSet<>();
        for (Body b : bodies.values()) {
            Location l = b.living() != null ? b.living().getLocation() : b.npc.getStoredLocation();
            if (l != null && l.getWorld() != null) {
                int cx = l.getBlockX() >> 4, cz = l.getBlockZ() >> 4;
                for (int x = cx - 1; x <= cx + 1; x++) for (int z = cz - 1; z <= cz + 1; z++) want.add(new ChunkKey(l.getWorld().getName(), x, z));
            }
            want.addAll(b.extraTickets);
        }
        for (ChunkKey k : want) {
            if (ticketed.contains(k)) continue;
            World w = Bukkit.getWorld(k.world());
            if (w != null && w.isChunkGenerated(k.x(), k.z())) {
                s.tickets().acquire(w, k.x(), k.z());
                ticketed.add(k);
            }
        }
        for (ChunkKey k : new ArrayList<>(ticketed)) {
            if (want.contains(k)) continue;
            s.tickets().release(new ChunkTickets.Key(k.world(), k.x(), k.z()));
            ticketed.remove(k);
        }
    }

    private void respawnAfterCitizensReload() {
        List<String> done = new ArrayList<>();
        for (Body b : bodies.values()) {
            if (!b.npc.isSpawned() || !(b.npc.getEntity() instanceof Player)) continue;
            Location at = b.npc.getEntity().getLocation();
            b.npc.despawn(DespawnReason.PENDING_RESPAWN);
            if (b.npc.spawn(at)) done.add(b.name);
            else s.plugin().getLogger().warning("Could not respawn agent body " + b.name + " after a Citizens reload.");
        }
        if (!done.isEmpty()) s.plugin().getLogger().info("Respawned agent bodies after a Citizens reload: " + String.join(", ", done));
    }

    private void haltAll() {
        for (Body b : bodies.values()) {
            JobManager.Job j = b.action;
            if (j != null) s.jobs().cancel(j.id());
            standStill(b);
        }
    }

    // ------------------------------------------------------------------ in-game orders (/agent)

    @Override
    public Target resolve(String text) {
        if (bodies.isEmpty()) throw ToolError.notFound("No agent body is in the world.");
        String t = text.strip();
        int sp = t.indexOf(' ');
        if (sp > 0) {
            Body named = bodies.get(t.substring(0, sp).toLowerCase(Locale.ROOT));
            if (named != null) return new Target(named.name, t.substring(sp + 1).strip());
        }
        if (bodies.size() == 1) return new Target(bodies.values().iterator().next().name, t);
        throw ToolError.invalid("Several bodies exist; start with a name: /agent <body> <task> (" + String.join(", ", bodies()) + ")");
    }

    @Override
    public void halt(String name) {
        Body b = bodies.get(name.toLowerCase(Locale.ROOT));
        if (b == null) return;
        JobManager.Job j = b.action;
        if (j != null && j.isRunning()) s.jobs().cancel(j.id());
        standStill(b);
    }

    @Override
    public List<String> bodies() {
        return bodies.values().stream().map(b -> b.name).sorted().toList();
    }

    @Override
    public Map<String, Object> snapshot(String name, int radius) {
        Body b = body(name);
        // Without events: the task, not old events, is what matters here, and the unread ones stay
        // unread for the next agent_observe.
        Map<String, Object> m = describe(b, radius, null, false);
        m.remove("spawned");
        if (m.get("inventory") instanceof Map<?, ?> inv && inv.get("totals") instanceof Map<?, ?> t && t.isEmpty()) {
            m.put("inventory", "empty");
        }
        LivingEntity e = b.living();
        if (e != null) {
            World w = e.getWorld();
            long t = w.getTime();
            m.put("time", (t >= 13000 && t < 23000 ? "night" : "day") + " (" + t + ")");
            m.put("weather", w.isThundering() ? "thunder" : w.hasStorm() ? "rain" : "clear");
            List<Map<String, Object>> npcs = namedNpcs(e, 48, 15);
            if (!npcs.isEmpty()) m.put("npcs_around", npcs);
        }
        return m;
    }

    /**
     * Citizens NPCs (other plugins' and the server's, not bodies) within {@code range} blocks, nearest first: players
     * call them by name ("make Dame stop"), and a name that is also a word ("dame" is Spanish for "give me") is only
     * understood when the model knows the NPC exists. Names are the owner's text, so they are marked untrusted.
     */
    private static List<Map<String, Object>> namedNpcs(LivingEntity e, double range, int max) {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            Location l = e.getLocation();
            List<NPC> found = new ArrayList<>();
            for (NPC n : CitizensAPI.getNPCRegistry()) {
                Entity x = n.isSpawned() ? n.getEntity() : null;
                if (x != null && x.getWorld() == l.getWorld() && x.getLocation().distanceSquared(l) <= range * range) found.add(n);
            }
            found.sort(Comparator.comparingDouble(n -> n.getEntity().getLocation().distanceSquared(l)));
            for (NPC n : found) {
                if (out.size() >= max) break;
                Location xl = n.getEntity().getLocation();
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("npc_id", n.getId());
                o.put("name", Untrusted.wrap("npc_name", n.getName()));
                o.put("distance", Math.round(xl.distance(l)));
                o.put("at", Map.of("x", xl.getBlockX(), "y", xl.getBlockY(), "z", xl.getBlockZ()));
                out.add(o);
            }
        } catch (RuntimeException | LinkageError ex) {
            // Citizens busy reloading: the snapshot goes without it
        }
        return out;
    }

    @Override
    public Location location(String name) {
        Body b = bodies.get(name.toLowerCase(Locale.ROOT));
        LivingEntity e = b == null ? null : b.living();
        return e == null ? null : e.getLocation();
    }

    @Override
    public String form(String name) {
        Body b = bodies.get(name.toLowerCase(Locale.ROOT));
        return b == null ? null : b.form.getKey().getKey();
    }

    // ------------------------------------------------------------------ geofence

    private static Map<String, int[]> parseGeofence(ConfigurationSection sec) {
        Map<String, int[]> out = new HashMap<>();
        if (sec == null) return out;
        for (String world : sec.getKeys(false)) {
            List<Integer> v = sec.getIntegerList(world);
            if (v.size() == 4) {
                out.put(world, new int[]{Math.min(v.get(0), v.get(2)), Math.min(v.get(1), v.get(3)),
                        Math.max(v.get(0), v.get(2)), Math.max(v.get(1), v.get(3))});
            }
        }
        return out;
    }

    boolean insideGeofence(Location l) {
        if (geofence.isEmpty()) return true;
        int[] box = geofence.get(l.getWorld().getName());
        if (box == null) return false;
        return l.getX() >= box[0] && l.getZ() >= box[1] && l.getX() <= box[2] + 1 && l.getZ() <= box[3] + 1;
    }

    void requireGeofence(Location l) {
        if (!insideGeofence(l)) {
            throw new ToolError(ErrorCode.FORBIDDEN, "That location is outside the agent geofence.",
                    "Allowed: " + (geofence.isEmpty() ? "anywhere" : geofence.entrySet().stream()
                            .map(e -> e.getKey() + " x" + e.getValue()[0] + ".." + e.getValue()[2] + " z" + e.getValue()[1] + ".." + e.getValue()[3]).toList()));
        }
    }

    // ------------------------------------------------------------------ persistence (bodies.yml)

    /**
     * Main thread. Saves every body's place, form and skin; a despawned body is no longer listed. A saved
     * body that could not be restored stays listed as it was.
     */
    private void saveBodies() {
        saveBodies(false);
    }

    /** Main thread: something saved with the bodies changed; written soon, not only every 30 s. */
    void bodiesChanged() {
        saveBodies();
    }

    /** A loaded section as plain nested maps and lists, the shape Standing.Plan.fromSave reads. */
    private static Map<String, Object> deep(ConfigurationSection c) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : c.getKeys(false)) {
            Object v = c.get(k);
            if (v instanceof ConfigurationSection cs) v = deep(cs);
            else if (v instanceof List<?> l) v = l.stream().map(x -> x instanceof Map<?, ?> mm ? new LinkedHashMap<>(mm) : x).toList();
            out.put(k, v);
        }
        return out;
    }

    /**
     * The file is built here and written on a worker, and only when something changed: this runs
     * every 30 s for as long as a body exists. {@code now} writes before returning (shutdown).
     */
    private void saveBodies(boolean now) {
        if (!s.config().persistBodies()) return;
        YamlConfiguration y = new YamlConfiguration();
        Set<String> written = new HashSet<>();
        for (Body b : bodies.values()) {
            LivingEntity e = b.living();
            Location l = e != null ? e.getLocation() : b.npc.getStoredLocation();
            if (l == null || l.getWorld() == null) continue;
            written.add(b.name.toLowerCase(Locale.ROOT));
            String k = "bodies." + b.name.toLowerCase(Locale.ROOT) + ".";
            y.set(k + "name", b.name);
            y.set(k + "world", l.getWorld().getName());
            y.set(k + "x", Serializers.round(l.getX()));
            y.set(k + "y", Serializers.round(l.getY()));
            y.set(k + "z", Serializers.round(l.getZ()));
            y.set(k + "yaw", Serializers.round(l.getYaw()));
            y.set(k + "form", b.form.getKey().getKey());
            if (b.skin != null) y.set(k + "skin", b.skin);
            if (b.vulnerable) y.set(k + "vulnerable", true);
            if (b.standing != null) y.set(k + "behavior", b.standing.plan().toSave());
            else if (b.savedStanding != null) y.set(k + "behavior", b.savedStanding);
        }
        for (Map.Entry<String, Map<String, Object>> en : unrestored.entrySet()) {
            if (written.contains(en.getKey())) continue; // spawned again since
            en.getValue().forEach((field, value) -> y.set("bodies." + en.getKey() + "." + field, value));
        }
        String text = y.saveToString();
        if (text.equals(savedBodies)) return;
        savedBodies = text;
        long version = ++saveVersion;
        if (now) {
            writeBodies(text, version);
            return;
        }
        try {
            s.workers().executor().execute(() -> writeBodies(text, version));
        } catch (RejectedExecutionException e) {
            writeBodies(text, version); // the workers are already down
        }
    }

    /** Any thread. A newer save that got here first wins; the temp file keeps a crash from truncating the real one. */
    private void writeBodies(String text, long version) {
        synchronized (bodiesFile) {
            if (version < writtenVersion) return;
            writtenVersion = version;
            try {
                Path tmp = bodiesFile.resolveSibling(bodiesFile.getFileName() + ".tmp");
                Files.writeString(tmp, text);
                Files.move(tmp, bodiesFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                s.logger().warning("could not save bodies.yml: " + e.getMessage());
            }
        }
    }

    /**
     * Main thread, after enable: spawns the bodies saved in bodies.yml again. After /mmcp reload, an old body entity
     * still in the world is waited for (up to 2 s) so the new one never shares its UUID with a live entity.
     */
    private void restoreBodies(int attempt) {
        if (registry == null || !Files.exists(bodiesFile)) return;
        ConfigurationSection sec = YamlConfiguration.loadConfiguration(bodiesFile.toFile()).getConfigurationSection("bodies");
        if (sec == null) return;
        if (attempt < 40) {
            for (String key : sec.getKeys(false)) {
                ConfigurationSection c = sec.getConfigurationSection(key);
                if (c == null || bodies.containsKey(key.toLowerCase(Locale.ROOT))) continue;
                UUID old = knownUuid(c.getString("name", key));
                if (old != null && Bukkit.getEntity(old) != null) {
                    Bukkit.getScheduler().runTaskLater(s.plugin(), () -> restoreBodies(attempt + 1), 1);
                    return;
                }
            }
        }
        List<String> restored = new ArrayList<>();
        for (String key : sec.getKeys(false)) {
            ConfigurationSection c = sec.getConfigurationSection(key);
            String id = key.toLowerCase(Locale.ROOT);
            if (c == null || bodies.containsKey(id)) continue;
            String name = c.getString("name", key);
            // Until it spawns, the entry is kept: the next save must not drop a body this start could not bring back.
            unrestored.put(id, new LinkedHashMap<>(c.getValues(false)));
            World w = Bukkit.getWorld(c.getString("world", ""));
            if (w == null) {
                s.logger().warning("body " + name + " not restored: its world is not loaded; it stays in bodies.yml");
                continue;
            }
            if (bodies.size() >= s.config().maxBodies()) {
                s.logger().warning("body " + name + " not restored: agent.max-bodies is reached; it stays in bodies.yml");
                continue;
            }
            Location at = new Location(w, c.getDouble("x"), c.getDouble("y"), c.getDouble("z"), (float) c.getDouble("yaw"), 0);
            if (!insideGeofence(at)) {
                s.logger().warning("body " + name + " not restored: it is outside the geofence; it stays in bodies.yml");
                continue;
            }
            try {
                EntityType form = parseForm(c.getString("form", "player"));
                w.getChunkAt(at.getBlockX() >> 4, at.getBlockZ() >> 4); // loads it for the spawn
                UUID uuid = uuidFor(name);
                NPC npc = registry.createNPC(EntityType.PLAYER, uuid, Math.abs(uuid.hashCode() % 1_000_000), name);
                npc.data().set(NPC.Metadata.SHOULD_SAVE, false);
                boolean vulnerable = c.getBoolean("vulnerable", false);
                npc.setProtected(!vulnerable);
                String skin = c.getString("skin");
                if (skin != null) npc.getOrAddTrait(SkinTrait.class).setSkinName(skin);
                if (form != EntityType.PLAYER) npc.setBukkitEntityType(form);
                Body b = new Body(name, uuid, npc);
                b.skin = skin;
                b.vulnerable = vulnerable;
                b.form = form;
                if (c.isConfigurationSection("behavior")) b.savedStanding = deep(c.getConfigurationSection("behavior"));
                Locomotion.applyForm(b);
                b.eventCursor = s.events().lastSeq();
                bodies.put(name.toLowerCase(Locale.ROOT), b);
                npc.spawn(at, SpawnReason.PLUGIN);
                unrestored.remove(id);
                restored.add(name);
            } catch (RuntimeException e) {
                s.logger().warning("could not restore body " + name + " (it stays in bodies.yml): " + e.getMessage());
            }
        }
        if (!restored.isEmpty()) {
            refreshTickets();
            s.logger().info("Restored agent bodies: " + String.join(", ", restored));
        }
    }

    // ------------------------------------------------------------------ names

    /** The UUID a body of this name had before, or null; never creates one. */
    private synchronized UUID knownUuid(String name) {
        if (!Files.exists(namesFile)) return null;
        String u = YamlConfiguration.loadConfiguration(namesFile.toFile()).getString("bodies." + name.toLowerCase(Locale.ROOT));
        try {
            return u == null ? null : UUID.fromString(u);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private synchronized UUID uuidFor(String name) {
        YamlConfiguration y = Files.exists(namesFile) ? YamlConfiguration.loadConfiguration(namesFile.toFile()) : new YamlConfiguration();
        String key = "bodies." + name.toLowerCase(Locale.ROOT);
        String u = y.getString(key);
        if (u != null) return UUID.fromString(u);
        // Version-2 UUIDs are what Citizens uses for NPCs; never collides with a real (v4) player.
        UUID id = UUID.randomUUID();
        id = new UUID((id.getMostSignificantBits() & ~0xF000L) | 0x2000L, id.getLeastSignificantBits());
        y.set(key, id.toString());
        try {
            y.save(namesFile.toFile());
        } catch (IOException e) {
            s.logger().warning("could not save agents.yml: " + e.getMessage());
        }
        return id;
    }

    // ------------------------------------------------------------------ lookup helpers

    Body body(String name) {
        Body b = bodies.get(name.toLowerCase(Locale.ROOT));
        if (b == null) {
            throw ToolError.notFound("No body named '" + name + "'",
                    bodies.isEmpty() ? "Spawn one with agent_spawn." : "Bodies: " + bodies.keySet());
        }
        return b;
    }

    /** The body's player entity; actions with hands (break, place, use, attack, inventory, pose) need player form. */
    static Player requireSpawned(Body b) {
        Player e = b.entity();
        if (e == null && b.living() != null) {
            throw new ToolError(ErrorCode.FORBIDDEN, "Body '" + b.name + "' is a " + b.form.getKey().getKey()
                    + " right now; this action needs player form.", "agent_shape with type: player first.");
        }
        if (e == null) {
            throw new ToolError(ErrorCode.NOT_FOUND, "Body '" + b.name + "' is not spawned"
                    + (b.lastDespawnReason == null ? "" : " (despawned: " + b.lastDespawnReason + ")"),
                    "agent_despawn and agent_spawn it again.");
        }
        return e;
    }

    /** The body's entity in any form: enough for walking, following, looking, chatting and observing. */
    static LivingEntity requireLiving(Body b) {
        LivingEntity e = b.living();
        if (e == null) requireSpawned(b); // throws the not-spawned error
        return e;
    }

    /**
     * Starts the body's single foreground action, replacing or refusing an existing one. The job's
     * stop hook is bound to this action's own driver, never to whatever the body runs later.
     */
    JobManager.Job startAction(Body b, String kind, boolean replace, long timeoutMs, long stallMs,
                               Function<JobManager.Job, Body.Driver> driverFactory) {
        if (b.busy() && !replace) {
            throw new ToolError(ErrorCode.BUSY, "Body '" + b.name + "' is busy with " + b.action.id() + ".",
                    "Wait with job_status, stop it with agent_stop, or pass replace: true.");
        }
        // The old driver is stopped here: once the new one is in place, the old job's stop hook passes it by.
        replaceAction(b);
        AtomicReference<Body.Driver> own = new AtomicReference<>();
        JobManager.Job j = s.jobs().start(kind, b.name, timeoutMs, stallMs, st -> Bukkit.getScheduler().runTask(s.plugin(), () -> {
            // A replaced action's navigation was already superseded; only stop the current one.
            Body.Driver d = own.get();
            if (d != null && b.driver == d) {
                d.stop();
                b.driver = null;
            }
        }));
        Body.Driver d = driverFactory.apply(j);
        own.set(d);
        b.action = j;
        b.driver = d;
        return j;
    }

    // ------------------------------------------------------------------ tools

    @Override
    public List<ToolDef> tools() {
        List<ToolDef> out = new ArrayList<>();
        out.add(ToolDef.builder("agent_spawn")
                .title("Agent: spawn body")
                .description("""
                        Spawns your in-world body: a player-shaped NPC (not a real player, not in the player list) that \
                        you control with the other agent_* tools. Place it at x/y/z (y omitted = on the surface) or next to \
                        an online player. The name must not belong to a real player. Bodies are invulnerable unless \
                        vulnerable: true. If the body already exists it is returned unchanged.""")
                .schema(Schema.object()
                        .req("name", Schema.string("Body name, 3-16 letters, digits or _"))
                        .prop("x", Schema.number(null)).prop("y", Schema.number(null)).prop("z", Schema.number(null))
                        .prop("world", Worlds.worldArg())
                        .prop("near_player", Schema.string("Spawn next to this online player instead of x/y/z"))
                        .prop("skin", Schema.string("Use this Minecraft account's skin (default: the body name)"))
                        .prop("vulnerable", Schema.bool("Can take damage (default false)")))
                .effect(Effect.WRITE)
                .handler(this::spawn));
        out.add(ToolDef.builder("agent_despawn")
                .title("Agent: despawn body")
                .description("Removes a body from the world (stops its action). The name keeps the same identity if spawned again.")
                .schema(Schema.object().req("name", Schema.string("Body name")))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> {
                    String name = a.nonBlank("name");
                    s.mainThread().call(() -> {
                        String key = name.toLowerCase(Locale.ROOT);
                        if (!bodies.containsKey(key) && unrestored.remove(key) != null) {
                            saveBodies(); // a saved body that never came back: forgotten now
                            return null;
                        }
                        Body b = body(name);
                        JobManager.Job j = b.action;
                        if (j != null) s.jobs().cancel(j.id());
                        stopDriver(b);
                        bodies.remove(key);
                        unrestored.remove(key);
                        b.npc.destroy();
                        refreshTickets();
                        saveBodies(); // an explicit despawn is not brought back
                        return null;
                    });
                    return ToolResult.of(Map.of("despawned", name));
                }));
        out.add(ToolDef.builder("agent_goto")
                .title("Agent: go to")
                .description("""
                        Moves the body to x/y/z (or to where a player currently is). It picks the way itself: it walks \
                        (sprinting on long stretches), swims through water, flies if its form can or the target is in \
                        mid-air, and teleports to a safe spot beside the target when that is far away or no path leads \
                        there (the result then has teleported: <why>). mode forces one way. Only existing terrain is \
                        used. Result outcome: ARRIVED, PARTIAL (stopped short; remaining = blocks left) or UNREACHABLE. \
                        Returns {job_id, state: RUNNING} if not done within wait_seconds; continue with job_status. \
                        A body runs one action at a time: BUSY unless replace: true.""")
                .schema(Schema.object()
                        .req("name", Schema.string("Body name"))
                        .prop("x", Schema.number(null)).prop("y", Schema.number(null)).prop("z", Schema.number(null))
                        .prop("player", Schema.string("Go to this online player's current position instead"))
                        .prop("mode", Schema.enumOf("auto (default) picks; walk never teleports or flies", "auto", "walk", "fly", "teleport"))
                        .prop("margin", Schema.number("Arrival distance in blocks (default 1.5)").range(0.5, 16))
                        .prop("speed", Schema.number("Speed multiplier (default 1.0)").range(0.3, 2.0))
                        .prop("replace", Schema.bool("Replace the body's current action"))
                        .prop("wait_seconds", JobTools.waitSchema()))
                .effect(Effect.WRITE)
                .longRunning()
                .handler(this::goTo));
        out.add(ToolDef.builder("agent_stop")
                .title("Agent: stop")
                .description("Stops the body's current action and follow mode; it stands still.")
                .schema(Schema.object().req("name", Schema.string("Body name")))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> {
                    String name = a.nonBlank("name");
                    Map<String, Object> r = s.mainThread().call(() -> {
                        Body b = body(name);
                        Map<String, Object> m = new LinkedHashMap<>();
                        JobManager.Job j = b.action;
                        if (j != null && j.isRunning()) {
                            s.jobs().cancel(j.id());
                            m.put("cancelled_job", j.id());
                        }
                        standStill(b);
                        m.put("mode", "IDLE");
                        return m;
                    });
                    return ToolResult.of(r);
                }));
        out.add(ToolDef.builder("agent_shape")
                .title("Agent: change form")
                .description("""
                        Changes what the body is: any living animal or monster (e.g. wolf, pig, zombie, creeper, villager, \
                        allay) or back to player. In mob form the body can move (agent_goto, agent_follow), look, chat, \
                        observe and stop; breaking, placing, using items, attacking, inventory and poses need player form. \
                        Flying forms (bee, parrot, allay, bat, phantom...) fly; water mobs swim and are slow on land. \
                        It keeps its name and stays invulnerable; a running action is stopped. Bosses and mobs whose \
                        presence affects players (ender_dragon, wither, elder_guardian, warden) are refused.""")
                .schema(Schema.object()
                        .req("name", Schema.string("Body name"))
                        .req("type", Schema.string("Entity type, e.g. minecraft:wolf, zombie or player")))
                .effect(Effect.WRITE)
                .handler(this::shape));
        AgentActions actions = new AgentActions(this, s);
        out.addAll(actions.tools());
        world = new WorldActions(this, actions, s);
        out.addAll(world.tools());
        out.addAll(new MemoryTools(this, s).tools());
        out.add(ToolDef.builder("agent_observe")
                .title("Agent: observe")
                .description("""
                        One-call snapshot of a body: position/facing, health, food, mode, current action, held item and \
                        inventory summary, the block it stands on and looks at, nearby entities and notable blocks \
                        (ores, logs, doors and redstone grouped per type: the nearest one plus a count) \
                        (containers, doors, beds, workstations, ores, logs, liquids, signs) nearest first with distance and \
                        direction relative to its facing (ahead/left/behind-right...) plus absolute coordinates, and \
                        events since the last observe (chat, players, hits on the body). Without name: lists bodies.""")
                .schema(Schema.object()
                        .prop("name", Schema.string("Body name (omit to list bodies)"))
                        .prop("radius", Schema.integer("Entity scan radius (default 16)").range(1, 48)))
                .effect(Effect.READ)
                .handler(this::observe));
        return out;
    }

    // ------------------------------------------------------------------ spawn

    private ToolResult spawn(Args a, CallContext ctx) throws Exception {
        String name = a.nonBlank("name");
        if (!name.matches("[A-Za-z0-9_]{3,16}")) throw ToolError.invalid("Body names are 3-16 letters, digits or _");
        String key = name.toLowerCase(Locale.ROOT);
        Map<String, Object> existing = s.mainThread().call(() -> {
            Body b = bodies.get(key);
            return b == null ? null : describe(b, 16, ctx);
        });
        if (existing != null) return ToolResult.of(existing, "Body already exists.");
        Location at = s.mainThread().call(() -> {
            if (bodies.size() >= s.config().maxBodies()) {
                throw new ToolError(ErrorCode.LIMIT_EXCEEDED, "At most " + s.config().maxBodies() + " bodies may exist.");
            }
            if (Bukkit.getPlayerExact(name) != null || Bukkit.getOfflinePlayerIfCached(name) != null) {
                throw ToolError.invalid("'" + name + "' is a real player's name; choose another body name.");
            }
            if (a.has("near_player")) {
                Player p = Bukkit.getPlayerExact(a.string("near_player"));
                if (p == null) throw ToolError.notFound("Player '" + a.string("near_player") + "' is not online");
                Location l = p.getLocation().clone();
                l.add(l.getDirection().setY(0).normalize().multiply(2));
                return onGround(l);
            }
            if (!a.has("x") || !a.has("z")) throw ToolError.invalid("Give x and z (and optionally y), or near_player");
            World w = Worlds.world(a);
            return new Location(w, a.number("x"), a.has("y") ? a.number("y") : Double.NaN, a.number("z"));
        });
        requireGeofence(at);
        World w = at.getWorld();
        Worlds.ensureLoaded(s, w, new int[][]{{at.getBlockX(), at.getBlockZ()}}, true);
        UUID uuid = uuidFor(name);
        CompletableFuture<Entity> spawned = new CompletableFuture<>();
        AtomicReference<Map<String, Object>> raced = new AtomicReference<>();
        Body body = s.mainThread().call(() -> {
            // Both checks again, in the hop that creates the body: the ones above ran before the chunk
            // was loaded, and a second agent_spawn can have passed them in the meantime.
            Body other = bodies.get(key);
            if (other != null) {
                raced.set(describe(other, 16, ctx));
                return null;
            }
            if (bodies.size() >= s.config().maxBodies()) {
                throw new ToolError(ErrorCode.LIMIT_EXCEEDED, "At most " + s.config().maxBodies() + " bodies may exist.");
            }
            if (Double.isNaN(at.getY())) at.setY(w.getHighestBlockYAt(at.getBlockX(), at.getBlockZ()) + 1);
            if (at.getX() == Math.floor(at.getX())) at.add(0.5, 0, 0.5);
            Worlds.checkY(w, at.getBlockY());
            NPC npc = registry.createNPC(EntityType.PLAYER, uuid, Math.abs(uuid.hashCode() % 1_000_000), name);
            npc.data().set(NPC.Metadata.SHOULD_SAVE, false);
            npc.setProtected(!a.bool("vulnerable", false));
            String skin = a.optString("skin", null);
            if (skin != null) npc.getOrAddTrait(SkinTrait.class).setSkinName(skin);
            Body b = new Body(name, uuid, npc);
            b.skin = skin;
            b.vulnerable = a.bool("vulnerable", false);
            b.eventCursor = s.events().lastSeq();
            bodies.put(key, b);
            unrestored.remove(key); // a saved body of this name that never came back is replaced by this one
            npc.spawn(at, SpawnReason.PLUGIN, spawned::complete);
            return b;
        });
        if (body == null) return ToolResult.of(raced.get(), "Body already exists.");
        try {
            spawned.get(10, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            s.mainThread().call(() -> {
                bodies.remove(key);
                body.npc.destroy();
                return null;
            });
            throw new ToolError(ErrorCode.INTERNAL, "Citizens did not spawn the body within 10 s.");
        }
        Map<String, Object> d = s.mainThread().call(() -> {
            refreshTickets();
            saveBodies();
            return describe(body, 16, ctx);
        });
        return ToolResult.of(d, "Spawned body " + name + ".");
    }

    /**
     * Main thread. {@code l} brought down to what is under it (a flying or falling player's height is no place for a
     * body), then moved to the nearest spot a body can stand on, if there is one close by.
     */
    static Location onGround(Location l) {
        World w = l.getWorld();
        int x = l.getBlockX(), z = l.getBlockZ();
        int floor = Math.max(w.getMinHeight() + 1, l.getBlockY() - 128);
        for (int y = l.getBlockY(); y > floor; y--) {
            org.bukkit.block.Block below = w.getBlockAt(x, y - 1, z);
            if (!below.isPassable() || below.isLiquid()) {
                l.setY(y);
                break;
            }
        }
        Location spot = Locomotion.safeSpot(l, false, false, 0);
        return spot != null ? spot : l;
    }

    // ------------------------------------------------------------------ shape

    /** Forms refused for bodies: boss bars or effects that reach real players. */
    private static final Set<EntityType> REFUSED_FORMS = Set.of(
            EntityType.ENDER_DRAGON, EntityType.WITHER, EntityType.ELDER_GUARDIAN, EntityType.WARDEN);

    static EntityType parseForm(String raw) {
        String id = raw.strip().toLowerCase(Locale.ROOT);
        if (id.startsWith("minecraft:")) id = id.substring("minecraft:".length());
        NamespacedKey key = NamespacedKey.fromString("minecraft:" + id);
        EntityType type = key == null ? null : Registry.ENTITY_TYPE.get(key);
        if (type == null) throw new ToolError(ErrorCode.INVALID_ARGUMENT, "Unknown entity type '" + raw + "'", "registry_search registry=entity_type");
        if (type != EntityType.PLAYER && (!type.isAlive() || !type.isSpawnable() || type == EntityType.ARMOR_STAND)) {
            throw ToolError.invalid("'" + id + "' is not a living mob; bodies can only take animal, monster or player form.");
        }
        if (REFUSED_FORMS.contains(type)) {
            throw new ToolError(ErrorCode.FORBIDDEN, "Bodies may not take the form of " + id + " (it affects other players).");
        }
        return type;
    }

    private ToolResult shape(Args a, CallContext ctx) throws Exception {
        String name = a.nonBlank("name");
        EntityType type = parseForm(a.nonBlank("type"));
        Body body = s.mainThread().call(() -> {
            Body b = body(name);
            requireLiving(b);
            if (b.form == type) return b;
            JobManager.Job j = b.action;
            if (j != null && j.isRunning()) s.jobs().cancel(j.id());
            standStill(b);
            b.form = type;
            Locomotion.applyForm(b); // a bee flies, a wolf walks
            b.npc.setBukkitEntityType(type); // Citizens respawns the NPC in its new form
            return b;
        });
        // The respawn may land a tick later; wait for it briefly.
        for (int i = 0; i < 40; i++) {
            boolean done = s.mainThread().call(() -> body.living() != null && body.living().getType() == type);
            if (done) break;
            Thread.sleep(50);
        }
        // A short result: the caller knows the surroundings already, and every token here is paid for again
        // on each later turn of an in-game task.
        Map<String, Object> d = s.mainThread().call(() -> {
            refreshTickets();
            saveBodies();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", body.name);
            m.put("form", body.form.getKey().getKey());
            LivingEntity e = body.living();
            if (e != null) m.put("position", Serializers.pos(e.getLocation()));
            if (Locomotion.flies(body.form)) m.put("flies", true);
            if (Locomotion.swims(body.form)) m.put("swims", true);
            return m;
        });
        return ToolResult.of(d, "Body " + name + " is now a " + type.getKey().getKey() + ".");
    }

    // ------------------------------------------------------------------ goto

    private ToolResult goTo(Args a, CallContext ctx) throws Exception {
        String name = a.nonBlank("name");
        double margin = a.optDouble("margin", 1.5);
        float speed = (float) a.optDouble("speed", 1.0);
        GotoDriver.Mode mode = GotoDriver.Mode.parse(a.optString("mode", "auto"));
        MmcpConfig.Movement mv = movement();
        if (mode == GotoDriver.Mode.TELEPORT && !mv.teleport()) {
            throw new ToolError(ErrorCode.FORBIDDEN, "Bodies may not teleport on this server (agent.movement.teleport is off).",
                    "Use mode: auto or walk.");
        }
        JobManager.Job job = s.mainThread().call(() -> {
            Body b = body(name);
            LivingEntity e = requireLiving(b);
            // A mounted body travels on its mount.
            if (e.getVehicle() != null && world != null) return world.rideTo(a);
            Location target;
            if (a.has("player")) {
                Player p = Bukkit.getPlayerExact(a.string("player"));
                if (p == null) throw ToolError.notFound("Player '" + a.string("player") + "' is not online");
                target = p.getLocation();
            } else {
                if (!a.has("x") || !a.has("y") || !a.has("z")) throw ToolError.invalid("Give x, y and z, or player");
                target = new Location(e.getWorld(), a.number("x"), a.number("y"), a.number("z"));
                if (a.number("x") == Math.floor(a.number("x"))) target.add(0.5, 0, 0.5);
            }
            if (target.getWorld() != e.getWorld()) throw ToolError.invalid("The target is in another world");
            requireGeofence(target);
            if (mode == GotoDriver.Mode.FLY && !mv.flight() && !Locomotion.flies(b.form)) {
                throw new ToolError(ErrorCode.FORBIDDEN, "Bodies in " + b.form.getKey().getKey()
                        + " form may not fly on this server (agent.movement.flight is off).", "Use mode: auto or walk.");
            }
            double dist = e.getLocation().distance(target);
            if (dist > 1000) throw new ToolError(ErrorCode.LIMIT_EXCEEDED, "Targets more than 1000 blocks away are refused (" + Math.round(dist) + ").");
            // The part that is walked is what takes time; a teleport covers the rest at once.
            double walked = mode == GotoDriver.Mode.TELEPORT || (mode == GotoDriver.Mode.AUTO && mv.teleport())
                    ? Math.min(dist, mv.teleportDistance()) : dist;
            long timeout = (long) Math.min(600_000, Math.max(30_000, 15_000 + walked * 600 / Math.max(0.3, speed)));
            b.stopFollowing();
            return startAction(b, "agent_goto", a.bool("replace", false), timeout, 20_000,
                    j -> new GotoDriver(this, b, j, target, margin, speed, mode));
        });
        return JobTools.respond(s, job, a);
    }

    // ------------------------------------------------------------------ observe

    private ToolResult observe(Args a, CallContext ctx) {
        int radius = a.intIn("radius", 16, 1, 48);
        String name = a.optString("name", null);
        Map<String, Object> out = s.mainThread().call(() -> {
            if (name == null) {
                List<Map<String, Object>> list = new ArrayList<>();
                for (Body b : bodies.values()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", b.name);
                    m.put("spawned", b.npc.isSpawned());
                    m.put("form", b.form.getKey().getKey());
                    LivingEntity e = b.living();
                    if (e != null) m.put("position", Serializers.pos(e.getLocation()));
                    m.put("mode", b.mode.name());
                    if (b.busy()) m.put("action", b.action.id());
                    list.add(m);
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("bodies", list);
                m.put("max_bodies", s.config().maxBodies());
                return m;
            }
            return describe(body(name), radius, ctx);
        });
        return ToolResult.of(out);
    }

    /** Main thread. The body as {@code ctx}'s caller may see it, with the events it has not read yet. */
    Map<String, Object> describe(Body b, int radius, CallContext ctx) {
        return describe(b, radius, ctx, true);
    }

    /**
     * An in-game task (token "llm:&lt;player&gt;", acting for that player) is not shown what another player
     * asked the agent: orders may come from the private agent chat channel.
     */
    static boolean visibleTo(CallContext ctx, EventBus.Event ev) {
        if (!ev.type().equals("agent.order") && !ev.type().equals("agent.task_done")) return true;
        String asker = MemoryTools.taskPlayer(ctx);
        if (asker == null) return true; // an MCP client
        Object from = ev.data().get("from");
        Object fromUuid = ev.data().get("from_uuid");
        return (ctx.actor() != null && ctx.actor().toString().equals(fromUuid)) || (from instanceof String f && f.equalsIgnoreCase(asker));
    }

    /**
     * Main thread.
     *
     * @param events also return the body's unread events and mark them read
     */
    private Map<String, Object> describe(Body b, int radius, CallContext ctx, boolean events) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", b.name);
        m.put("spawned", b.npc.isSpawned());
        m.put("mode", b.mode.name());
        if (b.followTarget != null) m.put("following", b.followTarget);
        JobManager.Job j = b.action;
        if (j != null && j.isRunning()) m.put("action", j.describe());
        m.put("form", b.form.getKey().getKey());
        LivingEntity e = b.living();
        if (e == null) {
            if (b.lastDespawnReason != null) m.put("despawn_reason", b.lastDespawnReason);
            return m;
        }
        Location l = e.getLocation();
        m.put("position", Serializers.posWithRotation(l));
        m.put("facing", Directions.compass(-Math.sin(Math.toRadians(l.getYaw())), Math.cos(Math.toRadians(l.getYaw()))));
        m.put("health", Serializers.round(e.getHealth()));
        if (e instanceof Player p) m.put("food", p.getFoodLevel());
        m.put("invulnerable", b.npc.isProtected());
        if (b.npc.isFlyable()) m.put("flying", true);
        if (b.standing != null) {
            m.put("behavior", b.standing.plan().toMap());
            m.put("behavior_doing", b.standing.doing());
        }
        if (e.getVehicle() != null) {
            Entity v = e.getVehicle();
            m.put("riding", Map.of("type", v.getType().getKey().getKey(), "uuid", v.getUniqueId().toString()));
        }
        if (Locomotion.inWater(l)) m.put("in_water", true);
        if (e instanceof Player p) {
            Map<String, Object> held = Serializers.item(p.getInventory().getItemInMainHand());
            if (held != null) m.put("held", held);
        }
        List<Map<String, Object>> near = new ArrayList<>();
        List<Entity> ents = new ArrayList<>(e.getNearbyEntities(radius, radius, radius));
        ents.sort(Comparator.comparingDouble(x -> x.getLocation().distanceSquared(l)));
        for (Entity x : ents) {
            if (near.size() >= 20) break;
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("type", x.getType().getKey().getKey());
            if (x instanceof Player p) {
                em.put("name", p.getName());
                if (p.hasMetadata("NPC")) em.put("npc", true);
            } else if (x.customName() != null) {
                em.put("name", Untrusted.wrap("entity_name", Serializers.plain(x.customName())));
            }
            em.put("uuid", x.getUniqueId().toString());
            Location xl = x.getLocation();
            em.putAll(Directions.describe(l.getX(), l.getY(), l.getZ(), l.getYaw(), xl.getX(), xl.getY(), xl.getZ()));
            em.put("at", Map.of("x", xl.getBlockX(), "y", xl.getBlockY(), "z", xl.getBlockZ()));
            if (x instanceof LivingEntity le) em.put("health", Serializers.round(le.getHealth()));
            s.hooks().describeEntity(x, em);
            near.add(em);
        }
        m.put("nearby_entities", near);
        m.putAll(Perception.extra(e, Math.min(radius, 8)));
        if (!events) return m;
        // Unread events since the last observe of this body.
        var page = s.events().poll(b.eventCursor, null, 25);
        List<Map<String, Object>> unread = page.events().stream().filter(ev -> visibleTo(ctx, ev)).map(EventBus.Event::toMap).toList();
        if (!unread.isEmpty()) m.put("events", unread);
        if (page.dropped()) m.put("events_dropped", true);
        b.eventCursor = page.next();
        return m;
    }
}
