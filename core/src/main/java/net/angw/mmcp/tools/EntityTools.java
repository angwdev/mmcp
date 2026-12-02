package net.angw.mmcp.tools;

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
import java.util.function.Predicate;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.EntityHook;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.Untrusted;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Ageable;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Tameable;
import org.bukkit.entity.Villager;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;

/** entity_list / entity_get / entity_spawn / entity_modify / entity_remove. */
public final class EntityTools {
    private EntityTools() {}

    /** Spawning these is destructive or executable: ADMIN via command_run. */
    static final Set<EntityType> REFUSED_SPAWN = Set.of(EntityType.WITHER, EntityType.ENDER_DRAGON, EntityType.TNT,
            EntityType.TNT_MINECART, EntityType.COMMAND_BLOCK_MINECART, EntityType.END_CRYSTAL, EntityType.PLAYER,
            EntityType.LIGHTNING_BOLT, EntityType.FIREBALL, EntityType.WITHER_SKULL, EntityType.SMALL_FIREBALL,
            EntityType.DRAGON_FIREBALL, EntityType.WIND_CHARGE, EntityType.BREEZE_WIND_CHARGE, EntityType.SPAWNER_MINECART);

    public static List<ToolDef> create(Services s) {
        List<ToolDef> out = new ArrayList<>();
        out.add(ToolDef.builder("entity_list")
                .title("List entities")
                .description("""
                        Lists entities in a world (or near a point / player / body), nearest first when a center is \
                        given. Filter by types and custom-name text. group_by: type | chunk returns counts instead — \
                        the quickest way to find what is lagging the server (e.g. 400 items in one chunk). Custom names are untrusted.""")
                .schema(Schema.object()
                        .prop("world", Worlds.worldArg())
                        .prop("types", Schema.array(Schema.string(null), "Entity types, e.g. [\"zombie\", \"item\"]"))
                        .prop("near", Schema.blockPos("Center point"))
                        .prop("near_entity", Schema.string("Center on this online player or agent body"))
                        .prop("radius", Schema.number("Radius around the center (default 32)").range(1, 512))
                        .prop("name_contains", Schema.string("Only entities whose custom name contains this"))
                        .prop("group_by", Schema.enumOf("Return counts instead of entities", "type", "chunk"))
                        .prop("limit", Schema.integer("Max entities (default 50)").range(1, 500)))
                .effect(Effect.READ)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> list(a)))));

        out.add(ToolDef.builder("entity_get")
                .title("Entity details")
                .description("Full details of one entity by UUID: position, motion, health and attributes, equipment, AI and flags, tags, passengers, owner, villager profession, item stack.")
                .schema(Schema.object().req("uuid", Schema.string("Entity UUID")))
                .effect(Effect.READ)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> details(entity(a.string("uuid")))))));

        out.add(ToolDef.builder("entity_spawn")
                .title("Spawn entities")
                .description("""
                        Spawns up to 16 entities of one type at x/y/z with optional custom name, no_ai, invulnerable, \
                        persistent, glowing, silent and scoreboard tags. Withers, ender dragons, TNT, end crystals, \
                        command-block minecarts and projectiles are refused (ADMIN).""")
                .schema(Schema.object()
                        .req("type", Schema.string("Entity type, e.g. minecraft:villager"))
                        .req("x", Schema.number(null)).req("y", Schema.number(null)).req("z", Schema.number(null))
                        .prop("world", Worlds.worldArg())
                        .prop("count", Schema.integer("How many (default 1)").range(1, 16))
                        .prop("name", Schema.string("Custom name (MiniMessage)"))
                        .prop("no_ai", Schema.bool(null)).prop("invulnerable", Schema.bool(null))
                        .prop("persistent", Schema.bool("Never despawn naturally")).prop("glowing", Schema.bool(null))
                        .prop("silent", Schema.bool(null))
                        .prop("tags", Schema.array(Schema.string(null), "Scoreboard tags"))
                        .prop("load_chunks", Worlds.loadChunksArg()))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> {
                    EntityType type = entityType(a.string("type"));
                    if (REFUSED_SPAWN.contains(type) || !type.isSpawnable() || type.getEntityClass() == null) {
                        throw new ToolError(ErrorCode.TIER_DENIED, "Spawning " + type.getKey() + " is not allowed at WRITE.",
                                "Use command_run with /summon if ADMIN is enabled.");
                    }
                    World w = s.mainThread().call(() -> Worlds.world(a));
                    Location at = new Location(w, a.number("x"), a.number("y"), a.number("z"));
                    Worlds.ensureLoaded(s, w, new int[][]{{at.getBlockX(), at.getBlockZ()}}, a.bool("load_chunks", false));
                    int count = a.intIn("count", 1, 1, 16);
                    boolean[] peaceful = new boolean[1];
                    List<Map<String, Object>> made = s.mainThread().call(() -> {
                        Worlds.checkY(w, at.getBlockY());
                        peaceful[0] = w.getDifficulty() == Difficulty.PEACEFUL;
                        List<Map<String, Object>> list = new ArrayList<>();
                        for (int i = 0; i < count; i++) {
                            Entity e = w.spawn(at, type.getEntityClass(), en -> {
                                if (a.has("name")) {
                                    en.customName(ChatTools.miniMessage(a.string("name")));
                                    en.setCustomNameVisible(true);
                                }
                                if (a.has("invulnerable")) en.setInvulnerable(a.bool("invulnerable", false));
                                if (a.has("glowing")) en.setGlowing(a.bool("glowing", false));
                                if (a.has("silent")) en.setSilent(a.bool("silent", false));
                                if (a.has("persistent")) en.setPersistent(a.bool("persistent", false));
                                if (en instanceof LivingEntity le) {
                                    if (a.has("no_ai")) le.setAI(!a.bool("no_ai", false));
                                }
                                if (en instanceof Mob mob && a.bool("persistent", false)) mob.setPersistenceRequired(true);
                                for (String t : a.stringList("tags")) en.addScoreboardTag(t);
                            });
                            list.add(brief(e, null));
                        }
                        return list;
                    });
                    Map<String, Object> res = new LinkedHashMap<>();
                    res.put("spawned", made);
                    if (peaceful[0] && Enemy.class.isAssignableFrom(type.getEntityClass())) {
                        res.put("warning", "The world is on peaceful difficulty: hostile mobs are removed immediately.");
                    }
                    return ToolResult.of(res);
                }));

        out.add(ToolDef.builder("entity_modify")
                .title("Modify an entity")
                .description("""
                        Changes one entity by UUID: name (MiniMessage; empty string clears), glowing, invulnerable, ai, \
                        silent, gravity, persistent, health, fire_seconds, teleport {x,y,z,world?,yaw?,pitch?}, velocity \
                        {x,y,z}, add_tags/remove_tags, and equipment {slot: item} for mobs (slots: hand, off_hand, head, \
                        chest, legs, feet; item string or null). Players: use player_action.""")
                .schema(Schema.object()
                        .req("uuid", Schema.string("Entity UUID"))
                        .prop("name", Schema.string(null)).prop("glowing", Schema.bool(null)).prop("invulnerable", Schema.bool(null))
                        .prop("ai", Schema.bool(null)).prop("silent", Schema.bool(null)).prop("gravity", Schema.bool(null))
                        .prop("persistent", Schema.bool(null))
                        .prop("health", Schema.number(null).min(0))
                        .prop("fire_seconds", Schema.integer(null).range(0, 3600))
                        .prop("teleport", Schema.object().req("x", Schema.number(null)).req("y", Schema.number(null)).req("z", Schema.number(null))
                                .prop("world", Schema.string(null)).prop("yaw", Schema.number(null)).prop("pitch", Schema.number(null)).asSchema())
                        .prop("velocity", Schema.object().req("x", Schema.number(null)).req("y", Schema.number(null)).req("z", Schema.number(null)).asSchema())
                        .prop("add_tags", Schema.array(Schema.string(null), null))
                        .prop("remove_tags", Schema.array(Schema.string(null), null))
                        .prop("equipment", Schema.anyObject("slot -> item string (or null to clear)")))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    Entity e = entity(a.string("uuid"));
                    if (e instanceof Player) throw ToolError.invalid("Use player_action for players and agent_* for bodies");
                    refuseHarmToProtected(e, a, ctx);
                    if (a.has("health") || a.has("teleport") || a.has("name") || a.has("ai")) {
                        s.hooks().requireEntityAllowed(e, EntityHook.Action.CHANGE, ctx);
                    }
                    if (a.has("name")) {
                        String n = a.string("name");
                        e.customName(n.isEmpty() ? null : ChatTools.miniMessage(n));
                        e.setCustomNameVisible(!n.isEmpty());
                    }
                    if (a.has("glowing")) e.setGlowing(a.bool("glowing", false));
                    if (a.has("invulnerable")) e.setInvulnerable(a.bool("invulnerable", false));
                    if (a.has("silent")) e.setSilent(a.bool("silent", false));
                    if (a.has("gravity")) e.setGravity(a.bool("gravity", true));
                    if (a.has("persistent")) e.setPersistent(a.bool("persistent", false));
                    if (a.has("fire_seconds")) e.setFireTicks(a.integer("fire_seconds") * 20);
                    if (e instanceof LivingEntity le) {
                        if (a.has("ai")) le.setAI(a.bool("ai", true));
                        if (a.has("health")) {
                            AttributeInstance max = le.getAttribute(Attribute.MAX_HEALTH);
                            double cap = max == null ? 20 : max.getValue();
                            le.setHealth(Math.min(cap, a.number("health")));
                        }
                        Args eq = a.optObject("equipment");
                        if (eq != null) {
                            EntityEquipment ee = le.getEquipment();
                            if (ee == null) throw ToolError.invalid("This entity has no equipment");
                            for (var en : eq.raw().entrySet()) {
                                EquipmentSlot slot = slot(en.getKey());
                                ItemStack it = en.getValue() == null ? null : InventoryTools.parseItem(String.valueOf(en.getValue()), 1);
                                ee.setItem(slot, it);
                            }
                        }
                    } else if (a.has("ai") || a.has("health") || a.has("equipment")) {
                        throw ToolError.invalid("ai/health/equipment apply to living entities only");
                    }
                    for (String t : a.stringList("add_tags")) e.addScoreboardTag(t);
                    for (String t : a.stringList("remove_tags")) e.removeScoreboardTag(t);
                    Args v = a.optObject("velocity");
                    if (v != null) e.setVelocity(new Vector(v.number("x"), v.number("y"), v.number("z")));
                    Args tp = a.optObject("teleport");
                    if (tp != null) {
                        World w = tp.has("world") ? Worlds.world(tp.string("world")) : e.getWorld();
                        Location to = new Location(w, tp.number("x"), tp.number("y"), tp.number("z"),
                                (float) tp.optDouble("yaw", e.getLocation().getYaw()), (float) tp.optDouble("pitch", e.getLocation().getPitch()));
                        if (!w.isChunkLoaded(to.getBlockX() >> 4, to.getBlockZ() >> 4)) throw Worlds.notLoaded(w, to.getBlockX(), to.getBlockZ());
                        e.teleport(to);
                    }
                    return details(e);
                }))));

        out.add(ToolDef.builder("entity_remove")
                .title("Remove entities")
                .description("""
                        Removes entities by UUID list (max 64) or by types within a radius of a point (max 256). Never \
                        removes players, agent bodies, NPCs, tamed animals with an owner or custom-named entities \
                        (those are skipped and reported; use command_run /kill as ADMIN). Typical use: clearing dropped \
                        items or mob farms found with entity_list group_by.""")
                .schema(Schema.object()
                        .prop("uuids", Schema.array(Schema.string(null), "Entity UUIDs").maxItems(64))
                        .prop("types", Schema.array(Schema.string(null), "With near+radius: entity types to remove"))
                        .prop("near", Schema.blockPos("Center point"))
                        .prop("radius", Schema.number("Radius (max 64)").range(1, 64))
                        .prop("world", Worlds.worldArg()))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    List<Entity> targets = new ArrayList<>();
                    if (a.has("uuids")) {
                        for (String u : a.stringList("uuids")) targets.add(entity(u));
                    } else if (a.has("types") && a.has("near")) {
                        World w = Worlds.world(a);
                        Args c = a.object("near");
                        double r = a.optDouble("radius", 16);
                        Set<EntityType> types = new HashSet<>();
                        for (String t : a.stringList("types")) types.add(entityType(t));
                        Location center = new Location(w, c.integer("x") + 0.5, c.integer("y"), c.integer("z") + 0.5);
                        for (Entity e : w.getNearbyEntities(center, r, r, r)) if (types.contains(e.getType())) targets.add(e);
                        if (targets.size() > 256) throw new ToolError(ErrorCode.LIMIT_EXCEEDED, targets.size() + " entities match; narrow the area (max 256).");
                    } else {
                        throw ToolError.invalid("Give uuids, or types + near (+ radius)");
                    }
                    List<String> removed = new ArrayList<>();
                    List<Map<String, Object>> skipped = new ArrayList<>();
                    Map<String, Integer> byType = new HashMap<>();
                    for (Entity e : targets) {
                        String why = protectedReason(e);
                        if (why == null) why = s.hooks().entityRefusal(e, EntityHook.Action.REMOVE, ctx);
                        if (why != null) {
                            skipped.add(Map.of("uuid", e.getUniqueId().toString(), "type", e.getType().getKey().getKey(), "why", why));
                            continue;
                        }
                        byType.merge(e.getType().getKey().getKey(), 1, Integer::sum);
                        removed.add(e.getUniqueId().toString());
                        e.remove();
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("removed", removed.size());
                    m.put("by_type", byType);
                    if (!skipped.isEmpty()) m.put("skipped", skipped);
                    return m;
                }))));
        return out;
    }

    /**
     * entity_remove never removes NPCs, pets or named entities below ADMIN; entity_modify must not be the way around
     * it (health 0, a teleport into the void, or clearing the name so that entity_remove then accepts it).
     */
    private static void refuseHarmToProtected(Entity e, Args a, CallContext ctx) {
        String why = protectedReason(e);
        if (why == null || ctx.scope() == Effect.ADMIN) return;
        boolean named = why.equals("custom-named");
        String refused = a.has("health") && a.number("health") <= 0 ? "health 0"
                : a.has("teleport") ? "teleport"
                : a.has("name") && (!named || a.string("name").isEmpty()) ? (named ? "clearing its name" : "name")
                : a.has("ai") && !named ? "ai"
                : null;
        if (refused == null) return;
        throw new ToolError(ErrorCode.TIER_DENIED, "This entity is protected (" + why + "): " + refused + " needs ADMIN.",
                "Other changes (glowing, tags, equipment, a health above 0) still work.");
    }

    static String protectedReason(Entity e) {
        if (e instanceof Player p) return p.hasMetadata("NPC") ? "NPC / agent body" : "player";
        if (e.hasMetadata("NPC")) return "NPC";
        if (e instanceof Tameable t && t.getOwnerUniqueId() != null) return "tamed (has an owner)";
        if (e.customName() != null) return "custom-named";
        return null;
    }

    // ------------------------------------------------------------------ helpers (main thread)

    static Entity entity(String uuid) {
        UUID u;
        try {
            u = UUID.fromString(uuid.trim());
        } catch (IllegalArgumentException e) {
            throw ToolError.invalid("'" + uuid + "' is not a UUID");
        }
        Entity e = Bukkit.getEntity(u);
        if (e == null) throw ToolError.notFound("No loaded entity " + uuid, "It may have despawned or be in an unloaded chunk.");
        return e;
    }

    static EntityType entityType(String id) {
        String k = id.trim().toLowerCase(Locale.ROOT);
        NamespacedKey key = k.contains(":") ? NamespacedKey.fromString(k) : NamespacedKey.minecraft(k);
        EntityType t = key == null ? null : Registry.ENTITY_TYPE.get(key);
        if (t == null) throw new ToolError(ErrorCode.INVALID_ARGUMENT, "Unknown entity type '" + id + "'", "registry_search registry=entity_type");
        return t;
    }

    static EquipmentSlot slot(String s) {
        return switch (s.toLowerCase(Locale.ROOT)) {
            case "hand", "mainhand", "main_hand" -> EquipmentSlot.HAND;
            case "off_hand", "offhand" -> EquipmentSlot.OFF_HAND;
            case "head", "helmet" -> EquipmentSlot.HEAD;
            case "chest", "chestplate" -> EquipmentSlot.CHEST;
            case "legs", "leggings" -> EquipmentSlot.LEGS;
            case "feet", "boots" -> EquipmentSlot.FEET;
            default -> throw ToolError.invalid("Unknown equipment slot '" + s + "'");
        };
    }

    static Map<String, Object> brief(Entity e, Location from) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("uuid", e.getUniqueId().toString());
        m.put("type", e.getType().getKey().getKey());
        Component cn = e.customName();
        if (e instanceof Player p) m.put("name", p.getName());
        else if (cn != null) m.put("name", Untrusted.wrap("entity_name", Serializers.plain(cn)));
        Location l = e.getLocation();
        m.put("at", Map.of("x", Serializers.round(l.getX()), "y", Serializers.round(l.getY()), "z", Serializers.round(l.getZ())));
        if (from != null) m.put("dist", Serializers.round(l.distance(from)));
        if (e instanceof LivingEntity le) m.put("health", Serializers.round(le.getHealth()));
        if (e instanceof Item it) m.put("item", Serializers.item(it.getItemStack()));
        if (e.hasMetadata("NPC")) m.put("npc", true);
        return m;
    }

    private static Map<String, Object> list(Args a) {
        World w;
        Location center = null;
        if (a.has("near_entity")) {
            Player p = BlockScanFill.findPlayerOrBody(a.string("near_entity"));
            center = p.getLocation();
            w = p.getWorld();
        } else {
            w = Worlds.world(a);
            if (a.has("near")) {
                Args c = a.object("near");
                center = new Location(w, c.integer("x") + 0.5, c.integer("y"), c.integer("z") + 0.5);
            }
        }
        Set<EntityType> types = new HashSet<>();
        for (String t : a.stringList("types")) types.add(entityType(t));
        String nameText = a.optString("name_contains", null);
        double radius = a.optDouble("radius", 32);
        String wanted = nameText == null ? null : nameText.toLowerCase(Locale.ROOT);
        Predicate<Entity> keep = e -> (types.isEmpty() || types.contains(e.getType()))
                && (wanted == null || (e.customName() != null
                && Serializers.plain(e.customName()).toLowerCase(Locale.ROOT).contains(wanted)));
        List<Entity> ents = new ArrayList<>();
        Iterable<Entity> source = center != null ? w.getNearbyEntities(center, radius, radius, radius) : w.getEntities();
        for (Entity e : source) if (keep.test(e)) ents.add(e);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("world", w.getName());
        m.put("total", ents.size());
        String group = a.optString("group_by", null);
        if (group != null) {
            Map<String, Integer> counts = new HashMap<>();
            for (Entity e : ents) {
                String k = group.equals("chunk")
                        ? (e.getLocation().getBlockX() >> 4) + "," + (e.getLocation().getBlockZ() >> 4)
                        : e.getType().getKey().getKey();
                counts.merge(k, 1, Integer::sum);
            }
            Map<String, Integer> sorted = new LinkedHashMap<>();
            counts.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(50)
                    .forEach(e -> sorted.put(e.getKey(), e.getValue()));
            m.put(group.equals("chunk") ? "by_chunk (cx,cz)" : "by_type", sorted);
            return m;
        }
        if (center != null) {
            // One distance per entity, not two Location copies per comparison.
            Location c = center;
            Map<Entity, Double> far = new HashMap<>(ents.size() * 2);
            Location at = new Location(w, 0, 0, 0);
            for (Entity e : ents) far.put(e, e.getLocation(at).distanceSquared(c));
            ents.sort(Comparator.comparingDouble(far::get));
        }
        int limit = a.intIn("limit", 50, 1, 500);
        List<Map<String, Object>> list = new ArrayList<>();
        for (Entity e : ents) {
            if (list.size() >= limit) break;
            list.add(brief(e, center));
        }
        m.put("entities", list);
        return m;
    }

    static Map<String, Object> details(Entity e) {
        Map<String, Object> m = brief(e, null);
        m.put("world", e.getWorld().getName());
        m.put("position", Serializers.posWithRotation(e.getLocation()));
        Vector v = e.getVelocity();
        if (v.lengthSquared() > 1e-4) m.put("velocity", Map.of("x", Serializers.round(v.getX()), "y", Serializers.round(v.getY()), "z", Serializers.round(v.getZ())));
        m.put("ticks_lived", e.getTicksLived());
        m.put("on_ground", e.isOnGround());
        if (e.isMarkedInvulnerable()) m.put("invulnerable", true);
        if (e.isGlowing()) m.put("glowing", true);
        if (e.isSilent()) m.put("silent", true);
        if (!e.hasGravity()) m.put("gravity", false);
        m.put("persistent", e.isPersistent());
        if (e.getFireTicks() > 0) m.put("fire_ticks", e.getFireTicks());
        if (!e.getScoreboardTags().isEmpty()) m.put("tags", List.copyOf(e.getScoreboardTags()));
        if (!e.getPassengers().isEmpty()) m.put("passengers", e.getPassengers().stream().map(x -> x.getUniqueId().toString()).toList());
        if (e.getVehicle() != null) m.put("vehicle", e.getVehicle().getUniqueId().toString());
        if (e instanceof LivingEntity le) {
            AttributeInstance max = le.getAttribute(Attribute.MAX_HEALTH);
            if (max != null) m.put("max_health", Serializers.round(max.getValue()));
            m.put("ai", le.hasAI());
            if (!le.getActivePotionEffects().isEmpty()) {
                m.put("effects", le.getActivePotionEffects().stream().map(pe -> Map.of("effect", pe.getType().getKey().getKey(),
                        "amplifier", pe.getAmplifier(), "seconds", pe.getDuration() / 20)).toList());
            }
            EntityEquipment eq = le.getEquipment();
            if (eq != null && !(e instanceof Player)) {
                Map<String, Object> gear = new LinkedHashMap<>();
                for (EquipmentSlot sl : List.of(EquipmentSlot.HAND, EquipmentSlot.OFF_HAND, EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET)) {
                    Map<String, Object> it = Serializers.item(eq.getItem(sl));
                    if (it != null) gear.put(sl.name().toLowerCase(Locale.ROOT), it);
                }
                if (!gear.isEmpty()) m.put("equipment", gear);
            }
        }
        if (e instanceof Mob mob && mob.getTarget() != null) m.put("target", mob.getTarget().getUniqueId().toString());
        if (e instanceof Ageable ag) m.put("adult", ag.isAdult());
        if (e instanceof Tameable t && t.getOwnerUniqueId() != null) m.put("owner", t.getOwnerUniqueId().toString());
        if (e instanceof Villager vi) {
            m.put("profession", vi.getProfession().getKey().getKey());
            m.put("villager_level", vi.getVillagerLevel());
        }
        return m;
    }
}
