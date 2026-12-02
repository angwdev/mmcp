package net.angw.mmcp.agent;

import net.angw.mmcp.core.Tunables;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.EntityHook;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Protection;
import net.angw.mmcp.core.JobManager;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.Untrusted;
import net.angw.mmcp.tools.JobTools;
import net.citizensnpcs.trait.SitTrait;
import net.citizensnpcs.trait.SleepTrait;
import net.citizensnpcs.util.NMS;
import net.citizensnpcs.util.PlayerAnimation;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.entity.Ageable;
import org.bukkit.entity.Animals;
import org.bukkit.entity.Entity;
import org.bukkit.entity.minecart.StorageMinecart;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.EnderCrystal;
import org.bukkit.entity.Creature;
import org.bukkit.entity.Boat;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Ambient;
import org.bukkit.entity.Allay;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Tameable;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

/** agent_follow, look, chat, attack, break, place, use, inventory, pose. */
final class AgentActions {
    private static final BlockFace[] FACES = {BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.WEST, BlockFace.EAST, BlockFace.UP};

    private final AgentModule m;
    private final Services s;

    AgentActions(AgentModule m, Services s) {
        this.m = m;
        this.s = s;
    }

    // ------------------------------------------------------------------ shared checks (main thread)

    double reach() {
        return s.config().agentReach();
    }

    Block targetBlock(Player e, Args a) {
        int x = a.integer("x"), y = a.integer("y"), z = a.integer("z");
        if (!e.getWorld().isChunkLoaded(x >> 4, z >> 4)) throw ToolError.notFound("That block's chunk is not loaded");
        Block b = e.getWorld().getBlockAt(x, y, z);
        requireReach(e, b.getLocation().add(0.5, 0.5, 0.5));
        if (!m.insideGeofence(b.getLocation())) throw new ToolError(ErrorCode.FORBIDDEN, "That block is outside the agent geofence.");
        return b;
    }

    void requireReach(Player e, Location at) {
        double d = e.getEyeLocation().distance(at);
        if (d > reach() + 0.5) {
            throw new ToolError(ErrorCode.LIMIT_EXCEEDED, String.format(Locale.ROOT, "Out of reach: %.1f blocks (reach %.1f).", d, reach()),
                    "agent_goto closer first.");
        }
    }

    void protect(Player e, Location at, Protection.Action action) {
        s.hooks().requireAllowed(e, at, action);
    }

    /** The inventory slot (0-35) of the item {@link #holdMatching} would put in the main hand: the held slot first. Changes nothing. */
    private static int slotOf(Player e, String itemId) {
        PlayerInventory inv = e.getInventory();
        Material want = material(itemId);
        if (inv.getItemInMainHand().getType() == want) return inv.getHeldItemSlot();
        for (int i = 0; i < 36; i++) {
            ItemStack it = inv.getItem(i);
            if (it != null && it.getType() == want) return i;
        }
        throw ToolError.notFound("The body has no " + want.getKey() + " in its inventory",
                "Give it one with inventory_edit (player = body name) or pick it up.");
    }

    /**
     * What the body will hold for an action: the matching item if {@code itemId} is given (found, not
     * yet moved), otherwise what is in its main hand. The checks of an action are made on this; the
     * item goes into the hand with {@link #holdMatching} once they have passed.
     */
    private static ItemStack planned(Player e, String itemId) {
        PlayerInventory inv = e.getInventory();
        return itemId == null ? inv.getItemInMainHand() : inv.getItem(slotOf(e, itemId));
    }

    /** Puts a matching item from the body's inventory in its main hand (hotbar swap if needed). */
    static ItemStack holdMatching(Player e, String itemId) {
        PlayerInventory inv = e.getInventory();
        int slot = slotOf(e, itemId);
        int hs = inv.getHeldItemSlot();
        if (slot < 9) {
            if (slot != hs) inv.setHeldItemSlot(slot);
        } else {
            ItemStack it = inv.getItem(slot);
            ItemStack hand = inv.getItem(hs);
            inv.setItem(hs, it);
            inv.setItem(slot, hand);
        }
        return inv.getItemInMainHand();
    }

    /** Foods that are also planted or placed when used on a block. */
    private static final Set<Material> PLANTED_FOOD = Set.of(
            Material.CARROT, Material.POTATO, Material.SWEET_BERRIES, Material.GLOW_BERRIES);
    /** How far vanilla lets a player use an item on a block, whatever agent.reach says. */
    private static final double VANILLA_REACH = 4.5;

    /**
     * Whether using this item can change the world the way building does: a block, a bucket, flint
     * and steel, bone meal, a spawn egg, anything thrown. Plain food and drink cannot; an empty hand
     * only operates what it clicks.
     */
    static boolean buildsWhenUsed(Material held) {
        if (held == null || held.isAir()) return false;
        if (PLANTED_FOOD.contains(held)) return true;
        return !(held.isEdible() || held == Material.POTION || held == Material.MILK_BUCKET);
    }

    /** What changing the world at {@code at} takes: inside the geofence, and the right to build there. */
    void requireBuild(Player e, Location at) {
        if (!m.insideGeofence(at)) throw new ToolError(ErrorCode.FORBIDDEN, "That would reach outside the agent geofence.");
        protect(e, at, Protection.Action.PLACE);
    }

    /**
     * The same for an item used "in the air" along {@code dir}: vanilla applies it to the block the
     * body looks at or the one in front of it (a bucket empties there, and fills from water it meets
     * first), so both need the right to build.
     */
    private void requireBuildAlong(Player e, Location eye, Vector dir) {
        if (dir.lengthSquared() < 1e-6) return;
        RayTraceResult rt = e.getWorld().rayTraceBlocks(eye, dir, Math.max(reach(), VANILLA_REACH), FluidCollisionMode.SOURCE_ONLY, false);
        Block hit = rt == null ? null : rt.getHitBlock();
        if (hit == null) return;
        requireBuild(e, hit.getLocation());
        if (rt.getHitBlockFace() != null) requireBuild(e, hit.getRelative(rt.getHitBlockFace()).getLocation());
    }

    /** A thrown ender pearl takes the body along: where the throw points must be inside the geofence. */
    private void requirePearlInsideFence(Player e) {
        if (!m.fenced()) return;
        Location eye = e.getEyeLocation();
        RayTraceResult rt = e.getWorld().rayTraceBlocks(eye, eye.getDirection(), Tunables.get().pearlRange(), FluidCollisionMode.NEVER, true);
        if (rt == null) {
            throw new ToolError(ErrorCode.FORBIDDEN, "Cannot tell where the ender pearl would land: the body looks at nothing within "
                    + (int) Tunables.get().pearlRange() + " blocks (agent.pearl-range).", "agent_look at a block inside the geofence first.");
        }
        if (!m.insideGeofence(rt.getHitPosition().toLocation(e.getWorld()))) {
            throw new ToolError(ErrorCode.FORBIDDEN, "The ender pearl would land outside the agent geofence.");
        }
    }

    static Material material(String id) {
        Material mt = Material.matchMaterial(id.trim());
        if (mt == null) throw ToolError.invalid("Unknown item '" + id + "'");
        return mt;
    }

    static Entity entityTarget(Entity e, Args a) {
        if (a.has("entity")) {
            try {
                Entity t = Bukkit.getEntity(UUID.fromString(a.string("entity")));
                if (t == null || t.getWorld() != e.getWorld()) throw ToolError.notFound("No loaded entity " + a.string("entity") + " in the body's world");
                return t;
            } catch (IllegalArgumentException ex) {
                throw ToolError.invalid("entity must be a UUID");
            }
        }
        if (a.has("player")) {
            Player p = Bukkit.getPlayerExact(a.string("player"));
            if (p == null || p.getWorld() != e.getWorld()) throw ToolError.notFound("Player '" + a.string("player") + "' is not online in the body's world");
            return p;
        }
        throw ToolError.invalid("Give entity (UUID) or player");
    }

    /** agent_use on an entity, the checks: which entity, reach and protection. Changes nothing. */
    private Entity usableEntity(Player e, Args a) {
        Entity t = entityTarget(e, a);
        if (t == e) throw ToolError.invalid("A body cannot use itself");
        requireReach(e, t.getLocation().add(0, t.getHeight() / 2, 0));
        protect(e, t.getLocation(), Protection.Action.USE);
        return t;
    }

    /** agent_use on an entity that passed {@link #usableEntity}: the plugins' say, then the vanilla right-click. */
    private void useOnEntity(Body b, Player e, Entity t, Map<String, Object> r) throws ReflectiveOperationException {
        ItemStack held = e.getInventory().getItemInMainHand();
        Location at = t instanceof LivingEntity le ? le.getEyeLocation() : t.getLocation();
        b.npc.faceLocation(at);
        // The packet path fires this event; interactOn does not, so pet and protection plugins get it here.
        PlayerInteractEntityEvent ev = new PlayerInteractEntityEvent(e, t, EquipmentSlot.HAND);
        if (!ev.callEvent()) throw new ToolError(ErrorCode.FORBIDDEN, "A plugin did not allow using that " + t.getType().getKey().getKey() + ".");
        // Read before the click: a used-up stack (a lead, a name tag) is empty afterwards.
        String item = held.isEmpty() ? null : held.getType().getKey().getKey();
        String res = Interact.useOn(e, t);
        Map<String, Object> ent = new LinkedHashMap<>();
        ent.put("uuid", t.getUniqueId().toString());
        ent.put("type", t.getType().getKey().getKey());
        Component cn = t.customName();
        if (cn != null) {
            ent.put("name", Untrusted.wrap("entity_name",
                    PlainTextComponentSerializer.plainText().serialize(cn)));
        }
        if (t instanceof Tameable tm && tm.isTamed() && tm.getOwnerUniqueId() != null) {
            ent.put("owner", tm.getOwnerUniqueId().equals(e.getUniqueId()) ? "this body" : tm.getOwnerUniqueId().toString());
        }
        if (t instanceof Ageable ag) ent.put("adult", ag.isAdult());
        if (t instanceof Animals an) ent.put("in_love", an.isLoveMode());
        if (t instanceof LivingEntity le && le.isLeashed()) ent.put("leashed", true);
        s.hooks().describeEntity(t, ent);
        r.put("entity", ent);
        if (item != null) r.put("item", item);
        r.put("result", Interact.succeeded(res) ? "success" : res.startsWith("Pass") ? "nothing happened" : res);
    }

    static Schema.ObjectSchema named() {
        return Schema.object().req("name", Schema.string("Body name"));
    }

    // ------------------------------------------------------------------ tools

    List<ToolDef> tools() {
        List<ToolDef> out = new ArrayList<>();

        out.add(ToolDef.builder("agent_follow")
                .title("Agent: follow")
                .description("""
                        Switches the body to FOLLOW mode: it stays `distance` blocks from a player or entity until \
                        agent_stop or another movement. It speeds up when it falls behind, flies along if the target \
                        flies, and teleports to the target's side when left far behind, stuck, or the target changes \
                        world. Stays inside the geofence.""")
                .schema(named().prop("player", Schema.string("Player to follow")).prop("entity", Schema.string("Entity UUID to follow"))
                        .prop("distance", Schema.number("Distance to keep (default 3)").range(1, 16)))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    Body b = m.body(a.nonBlank("name"));
                    LivingEntity e = AgentModule.requireLiving(b);
                    if (e.getVehicle() != null) throw new ToolError(ErrorCode.INVALID_ARGUMENT, "The body is riding", "agent_ride goto {player} rides to a player; agent_ride dismount to follow on foot.");
                    Entity t = entityTarget(e, a);
                    double distance = a.optDouble("distance", 3);
                    m.replaceAction(b);
                    b.stopFollowing(); // forget the last target's bookkeeping
                    b.mode = Body.Mode.FOLLOW;
                    b.followTarget = t.getUniqueId().toString();
                    b.followDistance = distance;
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("mode", "FOLLOW");
                    r.put("following", t instanceof Player p ? p.getName() : t.getType().getKey().getKey() + " " + t.getUniqueId());
                    return r;
                }))));

        out.add(ToolDef.builder("agent_look")
                .title("Agent: look")
                .description("Turns the body's head and body toward a block position, an entity/player, or explicit yaw/pitch (yaw 0 = south, 90 = west, 180 = north, 270 = east; pitch -90 up, 90 down).")
                .schema(named().prop("x", Schema.number(null)).prop("y", Schema.number(null)).prop("z", Schema.number(null))
                        .prop("player", Schema.string(null)).prop("entity", Schema.string(null))
                        .prop("yaw", Schema.number(null)).prop("pitch", Schema.number(null).range(-90, 90)))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    Body b = m.body(a.nonBlank("name"));
                    LivingEntity e = AgentModule.requireLiving(b);
                    if (a.has("yaw") || a.has("pitch")) {
                        float yaw = (float) a.optDouble("yaw", e.getLocation().getYaw());
                        float pitch = (float) a.optDouble("pitch", e.getLocation().getPitch());
                        NMS.look(e, yaw, pitch);
                    } else if (a.has("x")) {
                        b.npc.faceLocation(new Location(e.getWorld(), a.number("x"), a.number("y"), a.number("z")));
                    } else {
                        Entity t = entityTarget(e, a);
                        b.npc.faceLocation(t instanceof LivingEntity le ? le.getEyeLocation() : t.getLocation());
                    }
                    return Map.of("facing", Serializers.posWithRotation(e.getLocation()));
                }))));

        out.add(ToolDef.builder("agent_chat")
                .title("Agent: say in chat")
                .description("The body says a line in public chat, through the server's normal chat pipeline (chat plugins format it like a player's). Plain text, max 256 characters. Cannot run commands: lines starting with '/' are refused.")
                .schema(named().req("message", Schema.string(null).maxLength(256)))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> {
                    String msg = a.string("message").strip();
                    if (msg.isEmpty()) throw ToolError.invalid("message is empty");
                    if (msg.startsWith("/")) {
                        throw new ToolError(ErrorCode.FORBIDDEN, "Bodies cannot run commands; agent_chat only talks.",
                                "Use command_run (ADMIN) for commands.");
                    }
                    if (msg.length() > 256 || msg.chars().anyMatch(c -> c < 32 || c == 127 || c == 167)) {
                        throw ToolError.invalid("message must be ≤256 printable characters without § codes");
                    }
                    s.mainThread().call(() -> {
                        Body b = m.body(a.nonBlank("name"));
                        LivingEntity e = AgentModule.requireLiving(b);
                        if (e instanceof Player p) {
                            p.chat(msg);
                        } else {
                            // Mob form has no chat pipeline: broadcast it the way vanilla formats chat.
                            Bukkit.broadcast(Component.text("<" + b.name + "> " + msg));
                        }
                        return null;
                    });
                    return ToolResult.ok("Said: " + msg);
                }));

        out.add(ToolDef.builder("agent_attack")
                .title("Agent: attack")
                .description("The body hits an entity or player within reach once, with its held item (arm swing shown). Region PVP / animal-damage rules are enforced. Returns the target's health after the hit.")
                .schema(named().prop("entity", Schema.string("Target entity UUID")).prop("player", Schema.string("Target player name")))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    Body b = m.body(a.nonBlank("name"));
                    Player e = AgentModule.requireSpawned(b);
                    Entity t = entityTarget(e, a);
                    if (t == e) throw ToolError.invalid("A body cannot attack itself");
                    Location at = t instanceof LivingEntity le ? le.getEyeLocation() : t.getLocation();
                    requireReach(e, at);
                    s.hooks().requireEntityAllowed(t, EntityHook.Action.ATTACK, ctx);
                    protect(e, t.getLocation(), attackAction(t));
                    b.npc.faceLocation(at);
                    e.attack(t);
                    PlayerAnimation.ARM_SWING.play(e);
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("target", t.getUniqueId().toString());
                    r.put("type", t.getType().getKey().getKey());
                    if (t instanceof LivingEntity le) {
                        r.put("health_after", Serializers.round(le.getHealth()));
                        r.put("dead", le.isDead());
                    }
                    return r;
                }))));

        out.add(ToolDef.builder("agent_break")
                .title("Agent: break block")
                .description("""
                        The body digs out a block within reach using its held item (dig time depends on the tool). Fires \
                        the real break event, so protection plugins and CoreProtect see it; MMCP also checks region \
                        protection first (FORBIDDEN + region ids). Drops land on the ground: collect them with \
                        agent_inventory pickup. Runs as a job; BUSY unless replace: true.""")
                .schema(named().req("x", Schema.integer(null)).req("y", Schema.integer(null)).req("z", Schema.integer(null))
                        .prop("replace", Schema.bool(null)).prop("wait_seconds", JobTools.waitSchema()))
                .effect(Effect.WRITE)
                .longRunning()
                .handler((a, ctx) -> {
                    JobManager.Job job = s.mainThread().call(() -> {
                        Body b = m.body(a.nonBlank("name"));
                        Player e = AgentModule.requireSpawned(b);
                        Block blk = targetBlock(e, a);
                        if (blk.getType().isAir() || blk.isLiquid()) throw ToolError.invalid("There is nothing to break at that position (" + blk.getType().getKey() + ")");
                        protect(e, blk.getLocation(), Protection.Action.BREAK);
                        return m.startAction(b, "agent_break", a.bool("replace", false), 60_000, 15_000,
                                j -> new BreakDriver(b, j, blk, reach()));
                    });
                    return JobTools.respond(s, job, a);
                }));

        out.add(ToolDef.builder("agent_place")
                .title("Agent: place block")
                .description("""
                        The body places a block from its inventory into the empty position x/y/z (within reach), clicking \
                        an adjacent solid face like a player would — so it respects block rules, orientation and plugins. \
                        item selects which block from the body's inventory (default: what it holds).""")
                .schema(named().req("x", Schema.integer(null)).req("y", Schema.integer(null)).req("z", Schema.integer(null))
                        .prop("item", Schema.string("Block item in the body's inventory, e.g. minecraft:oak_planks")))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    Body b = m.body(a.nonBlank("name"));
                    Player e = AgentModule.requireSpawned(b);
                    Block target = targetBlock(e, a);
                    if (!target.getType().isAir() && !target.isReplaceable()) throw ToolError.invalid("That position is occupied by " + target.getType().getKey());
                    String itemId = a.has("item") ? a.string("item") : null;
                    ItemStack block = planned(e, itemId);
                    if (block == null || block.isEmpty() || !block.getType().isBlock()) throw ToolError.invalid("The body is not holding a placeable block");
                    protect(e, target.getLocation(), Protection.Action.PLACE);
                    Block against = null;
                    BlockFace face = null;
                    for (BlockFace f : FACES) {
                        Block n = target.getRelative(f);
                        if (n.getType().isSolid()) {
                            against = n;
                            face = f.getOppositeFace();
                            break;
                        }
                    }
                    if (against == null) throw ToolError.invalid("No solid neighbour to place against");
                    if (itemId != null) holdMatching(e, itemId);
                    String was = target.getBlockData().getAsString();
                    b.npc.faceLocation(target.getLocation().add(0.5, 0.5, 0.5));
                    String res;
                    // Sneaking, as a player places against a chest, a door or a crafting table: without it the
                    // click would open or toggle that neighbour instead of placing.
                    boolean sneaking = e.isSneaking();
                    e.setSneaking(true);
                    try {
                        res = Interact.useItemOn(e, against, face);
                    } catch (ReflectiveOperationException ex) {
                        throw new ToolError(ErrorCode.PLUGIN_INCOMPATIBLE, "Interaction failed: " + ex);
                    } finally {
                        e.setSneaking(sneaking);
                    }
                    PlayerAnimation.ARM_SWING.play(e);
                    String now = target.getBlockData().getAsString();
                    boolean placed = !now.equals(was);
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("block", Serializers.blockPos(target));
                    r.put("now", now);
                    r.put("placed", placed);
                    if (!Interact.succeeded(res)) r.put("note", "the server rejected the placement (" + res + ")");
                    else if (!placed) r.put("note", "nothing was placed at that position (the click changed nothing there)");
                    return r;
                }))));

        out.add(ToolDef.builder("agent_use")
                .title("Agent: use / right-click")
                .description("""
                        Right-clicks like a player: on a block within reach (doors, levers, buttons, beds, crafting \
                        tables; with an item: bone meal, flint and steel, buckets onto a block), on an entity within reach \
                        (entity UUID: feed or breed animals with their food, leash with a lead, shear sheep, milk cows, \
                        tame wolves and cats, put a name tag on, mount; a dropped item entity is picked up), or with no target uses the held item (eat or \
                        drink it, throw it, empty/fill a bucket where the body looks). item first selects that item from \
                        the body's inventory. Containers: use agent_inventory take/put instead.""")
                .schema(named().prop("x", Schema.integer(null)).prop("y", Schema.integer(null)).prop("z", Schema.integer(null))
                        .prop("entity", Schema.string("UUID of an entity to right-click"))
                        .prop("item", Schema.string("Item to hold first"))
                        .prop("face", Schema.enumOf("Block face to click (default: the face toward the body)", "up", "down", "north", "south", "east", "west")))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    Body b = m.body(a.nonBlank("name"));
                    Player e = AgentModule.requireSpawned(b);
                    // Every check is made on the item the body will hold; it goes into the hand after they passed.
                    String itemId = a.has("item") ? a.string("item") : null;
                    Material using = planned(e, itemId).getType();
                    Map<String, Object> r = new LinkedHashMap<>();
                    try {
                        if (a.has("entity") && entityTarget(e, a) instanceof Item dropped) {
                            // A dropped item: right-clicking does nothing in the game; taking it is what was meant.
                            requireReach(e, dropped.getLocation());
                            if (!m.insideGeofence(dropped.getLocation())) throw new ToolError(ErrorCode.FORBIDDEN, "That item is outside the geofence.");
                            b.npc.faceLocation(dropped.getLocation());
                            Pickup.Result res = Pickup.take(e, dropped);
                            if (res.taken() == 0) throw new ToolError(res.code(), "Could not pick that item up: " + res.reason() + ".");
                            r.put("picked_up", res.taken());
                        } else if (a.has("entity")) {
                            Entity t = usableEntity(e, a);
                            s.hooks().requireEntityAllowed(t, EntityHook.Action.USE, ctx);
                            if (itemId != null) holdMatching(e, itemId);
                            useOnEntity(b, e, t, r);
                        } else if (a.has("x")) {
                            Block blk = targetBlock(e, a);
                            boolean container = blk.getState(false) instanceof Container;
                            if (container) throw ToolError.invalid("Use agent_inventory take/put for containers");
                            protect(e, blk.getLocation(), Protection.Action.USE);
                            BlockFace face = a.has("face") ? BlockFace.valueOf(a.string("face").toUpperCase(Locale.ROOT)) : faceToward(blk, e);
                            Location center = blk.getLocation().add(0.5, 0.5, 0.5);
                            if (buildsWhenUsed(using)) {
                                // A block, a bucket or flint and steel lands in the block in front of the clicked
                                // face: that is building, there and here, not operating a lever.
                                requireBuild(e, blk.getLocation());
                                requireBuild(e, blk.getRelative(face).getLocation());
                                // If the click does nothing the item is used "in the air", looking at this block.
                                Location eye = e.getEyeLocation();
                                requireBuildAlong(e, eye, center.toVector().subtract(eye.toVector()));
                            }
                            if (itemId != null) holdMatching(e, itemId);
                            ItemStack held = e.getInventory().getItemInMainHand();
                            b.npc.faceLocation(center);
                            String res = Interact.useItemOn(e, blk, face);
                            if (!Interact.succeeded(res) && !held.isEmpty()) res = Interact.useItem(e);
                            r.put("block", Serializers.blockPos(blk));
                            r.put("now", blk.getBlockData().getAsString());
                            r.put("result", res.startsWith("Success") ? "success" : res.startsWith("Pass") ? "nothing happened" : res);
                        } else {
                            if (using.isAir()) throw ToolError.invalid("Nothing in hand to use");
                            RayTraceResult rt = e.rayTraceBlocks(reach());
                            if (rt != null && rt.getHitBlock() != null) protect(e, rt.getHitBlock().getLocation(), Protection.Action.USE);
                            boolean consumes = using.isEdible() || using == Material.POTION || using == Material.MILK_BUCKET;
                            if (!consumes) {
                                // Anything else acts on the world: a bucket where the body looks, a thrown item
                                // from where it stands. Both need what building there needs.
                                requireBuild(e, e.getLocation());
                                requireBuildAlong(e, e.getEyeLocation(), e.getEyeLocation().getDirection());
                                if (using == Material.ENDER_PEARL) requirePearlInsideFence(e);
                            }
                            if (itemId != null) holdMatching(e, itemId);
                            if (consumes) {
                                int food = e.getFoodLevel();
                                e.startUsingItem(EquipmentSlot.HAND);
                                e.completeUsingActiveItem();
                                r.put("consumed", using.getKey().toString());
                                r.put("food", food + " -> " + e.getFoodLevel());
                            } else {
                                String res = Interact.useItem(e);
                                r.put("result", res.startsWith("Success") ? "success" : res.startsWith("Pass") ? "nothing happened" : res);
                            }
                        }
                    } catch (ReflectiveOperationException ex) {
                        throw new ToolError(ErrorCode.PLUGIN_INCOMPATIBLE, "Interaction failed: " + ex);
                    }
                    PlayerAnimation.ARM_SWING.play(e);
                    Map<String, Object> h = Serializers.item(e.getInventory().getItemInMainHand());
                    r.put("held_after", h == null ? "empty" : h);
                    return r;
                }))));

        out.add(ToolDef.builder("agent_inventory")
                .title("Agent: inventory")
                .description("""
                        The body's own inventory:
                        - list: all slots (0-8 hotbar, 9-35 main, 36-39 armor, 40 off-hand) and the held slot
                        - select {slot 0-8}: change the held hotbar slot
                        - equip {item}: wear armor / put a shield in the off-hand from the inventory
                        - take {x,y,z, item?, count?}: take items from a container within reach (all if no item)
                        - put {x,y,z, item, count?}: put items into a container within reach
                        - drop {item, count?}: throw items on the ground in front of it
                        - pickup {radius?=4}: picks up dropped items within radius (1-6) without walking; the body also \
                          picks up items it walks over, like a player (agent.auto-pickup)
                        Container access respects region protection and is logged to CoreProtect.""")
                .schema(named().req("action", Schema.enumOf("Action", "list", "select", "equip", "take", "put", "drop", "pickup"))
                        .prop("slot", Schema.integer(null).range(0, 8))
                        .prop("item", Schema.string(null)).prop("count", Schema.integer(null).range(1, 2304))
                        .prop("x", Schema.integer(null)).prop("y", Schema.integer(null)).prop("z", Schema.integer(null))
                        .prop("radius", Schema.number(null).range(1, 6)))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> inventory(a)))));

        out.add(ToolDef.builder("agent_pose")
                .title("Agent: pose")
                .description("Body posture and gestures: sneak (true/false), sit (true/false), sleep (true = lie down where it stands), jump, swing (arm swing).")
                .schema(named().prop("sneak", Schema.bool(null)).prop("sit", Schema.bool(null)).prop("sleep", Schema.bool(null))
                        .prop("jump", Schema.bool(null)).prop("swing", Schema.bool(null)))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    Body b = m.body(a.nonBlank("name"));
                    Player e = AgentModule.requireSpawned(b);
                    Map<String, Object> r = new LinkedHashMap<>();
                    if (a.has("sneak")) {
                        b.npc.setSneaking(a.bool("sneak", false));
                        r.put("sneaking", a.bool("sneak", false));
                    }
                    if (a.has("sit")) {
                        b.npc.getOrAddTrait(SitTrait.class).setSitting(a.bool("sit", false) ? e.getLocation() : null);
                        r.put("sitting", a.bool("sit", false));
                    }
                    if (a.has("sleep")) {
                        b.npc.getOrAddTrait(SleepTrait.class).setSleeping(a.bool("sleep", false) ? e.getLocation() : null);
                        r.put("sleeping", a.bool("sleep", false));
                    }
                    if (a.bool("jump", false)) {
                        NMS.setShouldJump(e);
                        r.put("jumped", true);
                    }
                    if (a.bool("swing", false)) {
                        PlayerAnimation.ARM_SWING.play(e);
                        r.put("swung", true);
                    }
                    if (r.isEmpty()) throw ToolError.invalid("Nothing to do");
                    return r;
                }))));
        return out;
    }

    private static BlockFace faceToward(Block blk, Player e) {
        Vector d = e.getEyeLocation().toVector().subtract(blk.getLocation().add(0.5, 0.5, 0.5).toVector());
        double ax = Math.abs(d.getX()), ay = Math.abs(d.getY()), az = Math.abs(d.getZ());
        if (ay >= ax && ay >= az) return d.getY() > 0 ? BlockFace.UP : BlockFace.DOWN;
        if (ax >= az) return d.getX() > 0 ? BlockFace.EAST : BlockFace.WEST;
        return d.getZ() > 0 ? BlockFace.SOUTH : BlockFace.NORTH;
    }

    private Map<String, Object> inventory(Args a) {
        Body b = m.body(a.nonBlank("name"));
        Player e = AgentModule.requireSpawned(b);
        PlayerInventory inv = e.getInventory();
        String action = a.action("action", List.of("list", "select", "equip", "take", "put", "drop", "pickup"));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("action", action);
        switch (action) {
            case "list" -> {
                List<Map<String, Object>> slots = new ArrayList<>();
                ItemStack[] c = inv.getContents();
                for (int i = 0; i < c.length; i++) {
                    Map<String, Object> it = Serializers.item(c[i]);
                    if (it == null) continue;
                    Map<String, Object> sl = new LinkedHashMap<>();
                    sl.put("slot", i);
                    sl.putAll(it);
                    slots.add(sl);
                }
                r.put("held_slot", inv.getHeldItemSlot());
                r.put("slots", slots);
            }
            case "select" -> {
                inv.setHeldItemSlot(a.integer("slot"));
                r.put("held", Serializers.item(inv.getItemInMainHand()));
            }
            case "equip" -> {
                Material mt = material(a.string("item"));
                EquipmentSlot slot = mt.getEquipmentSlot();
                if (slot == EquipmentSlot.HAND) throw ToolError.invalid(mt.getKey() + " is not wearable; use select or agent_use item");
                int from = inv.first(mt);
                if (from < 0) throw ToolError.notFound("The body has no " + mt.getKey());
                ItemStack it = inv.getItem(from);
                ItemStack old = inv.getItem(slot);
                inv.setItem(slot, it);
                inv.setItem(from, old);
                r.put("equipped", Map.of("slot", slot.name().toLowerCase(Locale.ROOT), "item", mt.getKey().toString()));
            }
            case "take", "put" -> {
                Block blk = targetBlock(e, a);
                BlockState st = blk.getState(false);
                if (!(st instanceof Container ct)) throw ToolError.invalid("No container at that position (" + blk.getType().getKey() + ")");
                protect(e, blk.getLocation(), Protection.Action.CONTAINER);
                b.npc.faceLocation(blk.getLocation().add(0.5, 0.5, 0.5));
                Inventory cinv = ct.getInventory();
                // CoreProtect: log immediately before the contents change (spike S8).
                s.hooks().logContainerTransaction(e.getName(), blk.getLocation());
                Inventory from = action.equals("take") ? cinv : inv;
                Inventory to = action.equals("take") ? inv : cinv;
                Material filter = a.has("item") ? material(a.string("item")) : null;
                if (action.equals("put") && filter == null) throw ToolError.invalid("put needs item");
                int want = a.optInt("count", Integer.MAX_VALUE);
                int moved = transfer(from, to, filter, want, action.equals("put") ? 36 : from.getSize());
                PlayerAnimation.ARM_SWING.play(e);
                r.put("moved", moved);
                r.put("container", Serializers.blockPos(blk));
            }
            case "drop" -> {
                Material mt = material(a.string("item"));
                int want = a.optInt("count", 1);
                int left = want;
                for (int i = 0; i < 36 && left > 0; i++) {
                    ItemStack it = inv.getItem(i);
                    if (it == null || it.getType() != mt) continue;
                    int n = Math.min(left, it.getAmount());
                    ItemStack drop = it.clone();
                    drop.setAmount(n);
                    it.setAmount(it.getAmount() - n);
                    inv.setItem(i, it.getAmount() == 0 ? null : it);
                    Item ent = e.getWorld().dropItem(e.getEyeLocation(), drop);
                    ent.setVelocity(e.getLocation().getDirection().multiply(0.3));
                    ent.setThrower(e.getUniqueId());
                    left -= n;
                }
                r.put("dropped", want - left);
            }
            case "pickup" -> {
                double rad = a.optDouble("radius", 4);
                int picked = 0;
                int seen = 0;
                String why = null;
                for (Entity x : e.getNearbyEntities(rad, rad, rad)) {
                    if (!(x instanceof Item it) || !m.insideGeofence(it.getLocation())) continue;
                    seen++;
                    Pickup.Result res = Pickup.take(e, it);
                    picked += res.taken();
                    if (res.taken() == 0 && why == null) why = res.reason();
                }
                r.put("picked_up", picked);
                if (seen == 0) r.put("note", "No dropped items within " + rad + " blocks of the body: agent_goto closer (or nearer than 6 blocks) first.");
                else if (picked == 0 && why != null) r.put("note", "Nothing picked up: " + why + ".");
            }
            default -> throw new IllegalStateException();
        }
        return r;
    }

    private static int transfer(Inventory from, Inventory to, Material filter, int want, int fromLimit) {
        int moved = 0;
        for (int i = 0; i < Math.min(from.getSize(), fromLimit) && moved < want; i++) {
            ItemStack it = from.getItem(i);
            if (it == null || it.isEmpty() || (filter != null && it.getType() != filter)) continue;
            int n = Math.min(want - moved, it.getAmount());
            ItemStack part = it.clone();
            part.setAmount(n);
            var left = to.addItem(part);
            int notFit = left.values().stream().mapToInt(ItemStack::getAmount).sum();
            int done = n - notFit;
            it.setAmount(it.getAmount() - done);
            from.setItem(i, it.getAmount() == 0 ? null : it);
            moved += done;
            if (notFit > 0) break;
        }
        return moved;
    }

    /** The protection rule a hit on {@code t} falls under, in WorldGuard's order. */
    static Protection.Action attackAction(Entity t) {
        if (t instanceof Player) return Protection.Action.ATTACK_PLAYER;
        if (t instanceof Hanging || t instanceof ArmorStand || t instanceof EnderCrystal || t instanceof Allay
                || t instanceof StorageMinecart) {
            return Protection.Action.BUILD_ENTITY;
        }
        if (t instanceof Boat || t instanceof Minecart) return Protection.Action.DESTROY_VEHICLE;
        if (t instanceof Enemy || t instanceof Ambient) return Protection.Action.ATTACK_HOSTILE;
        if (t instanceof Creature) return Protection.Action.ATTACK_ENTITY;
        return Protection.Action.INTERACT_ENTITY;
    }
}
