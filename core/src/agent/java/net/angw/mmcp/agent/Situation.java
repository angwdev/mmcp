package net.angw.mmcp.agent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.angw.mmcp.api.Untrusted;
import net.angw.mmcp.core.Directions;
import net.angw.mmcp.core.Serializers;
import net.citizensnpcs.api.CitizensAPI;
import net.citizensnpcs.api.npc.NPC;
import net.kyori.adventure.text.Component;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.entity.AnimalTamer;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Tameable;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.RayTraceResult;

/**
 * What a task needs besides the body's own view to understand an order the way the player meant it: where the player
 * is and what they look at and hold ("this", "here", "that one", "aquí"), every named player, NPC and mob around
 * either of them (an order that names something, even with a name that is also an ordinary word), and the text of
 * nearby signs (what the place is: a shop, a farm, a warning). Names and sign text are other people's writing, so they
 * come marked untrusted. Main thread.
 */
final class Situation {
    private Situation() {}

    private static final double NAMED_RANGE = 48;
    private static final int MAX_NAMED = 20;
    private static final int SIGN_RADIUS = 6;
    private static final int MAX_SIGNS = 8;
    private static final double LOOK_RANGE = 10;

    static void add(Map<String, Object> m, LivingEntity body, Player asker, Set<String> bodyNames) {
        boolean withPlayer = asker != null && asker.isOnline();
        if (withPlayer) m.put("asking_player", player(body, asker));
        List<Map<String, Object>> named = named(body, withPlayer ? asker : null, bodyNames);
        if (!named.isEmpty()) m.put("named_around", named);
        List<Map<String, Object>> signs = signs(body, withPlayer ? asker : null);
        if (!signs.isEmpty()) m.put("signs_near", signs);
    }

    // ------------------------------------------------------------------ the player

    private static Map<String, Object> player(LivingEntity body, Player p) {
        Map<String, Object> m = new LinkedHashMap<>();
        Location pl = p.getLocation();
        m.put("name", p.getName());
        m.put("at", pos(pl));
        if (pl.getWorld() == body.getWorld()) {
            Location bl = body.getLocation();
            Map<String, Object> rel = Directions.describe(bl.getX(), bl.getY(), bl.getZ(), bl.getYaw(), pl.getX(), pl.getY(), pl.getZ());
            m.put("from_you", rel);
        } else {
            m.put("world", pl.getWorld().getName() + " (not your world)");
        }
        m.put("facing", Directions.compass(-Math.sin(Math.toRadians(pl.getYaw())), Math.cos(Math.toRadians(pl.getYaw()))));
        Map<String, Object> look = lookingAt(p, body);
        if (look != null) m.put("looking_at", look);
        ItemStack held = p.getInventory().getItemInMainHand();
        if (!held.isEmpty()) m.put("holding", held.getType().getKey().getKey() + (held.getAmount() > 1 ? " x" + held.getAmount() : ""));
        if (p.getGameMode() != GameMode.SURVIVAL) m.put("mode", p.getGameMode().name().toLowerCase(Locale.ROOT));
        if (p.isFlying()) m.put("flying", true);
        World w = pl.getWorld();
        if (w.getHighestBlockYAt(pl.getBlockX(), pl.getBlockZ()) > p.getEyeLocation().getY()) m.put("under_roof", true);
        m.put("biome", w.getBiome(pl).getKey().getKey());
        return m;
    }

    /** The block or entity under the player's crosshair, the way "this" or "that one" points. */
    private static Map<String, Object> lookingAt(Player p, LivingEntity body) {
        Location eye = p.getEyeLocation();
        RayTraceResult rt = p.getWorld().rayTrace(eye, eye.getDirection(), LOOK_RANGE, FluidCollisionMode.NEVER, true, 0.2,
                x -> x != p);
        if (rt == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        if (rt.getHitEntity() != null) {
            Entity x = rt.getHitEntity();
            m.put("entity", describe(x, body));
            m.put("dist", Serializers.round(eye.distance(x.getLocation())));
        } else if (rt.getHitBlock() != null) {
            Block b = rt.getHitBlock();
            m.put("block", b.getType().getKey().getKey());
            m.put("at", Map.of("x", b.getX(), "y", b.getY(), "z", b.getZ()));
            m.put("dist", Serializers.round(eye.distance(b.getLocation().add(0.5, 0.5, 0.5))));
            String text = signText(b);
            if (text != null) m.put("sign_text", Untrusted.wrap("sign", text));
        } else {
            return null;
        }
        return m;
    }

    // ------------------------------------------------------------------ named things

    private static List<Map<String, Object>> named(LivingEntity body, Player p, Set<String> bodyNames) {
        Map<UUID, Entity> found = new LinkedHashMap<>();
        for (Entity x : body.getNearbyEntities(NAMED_RANGE, NAMED_RANGE, NAMED_RANGE)) found.put(x.getUniqueId(), x);
        if (p != null && p.getWorld() == body.getWorld()) {
            for (Entity x : p.getNearbyEntities(NAMED_RANGE, NAMED_RANGE, NAMED_RANGE)) found.putIfAbsent(x.getUniqueId(), x);
        }
        Location bl = body.getLocation();
        Location pl = p == null ? null : p.getLocation();
        List<Entity> list = new ArrayList<>();
        for (Entity x : found.values()) {
            if (x == body || x == p || !hasName(x)) continue;
            list.add(x);
        }
        list.sort(Comparator.comparingDouble(x -> nearest(x, bl, pl)));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Entity x : list) {
            if (out.size() >= MAX_NAMED) break;
            Map<String, Object> d = describe(x, body);
            Location xl = x.getLocation();
            d.put("from_you", Directions.describe(bl.getX(), bl.getY(), bl.getZ(), bl.getYaw(), xl.getX(), xl.getY(), xl.getZ()));
            if (xl.distanceSquared(bl) <= 32 * 32) d.put("you_see_it", body.hasLineOfSight(x));
            if (pl != null && pl.getWorld() == xl.getWorld()) d.put("from_player", Math.round(xl.distance(pl)));
            out.add(d);
        }
        return out;
    }

    private static boolean hasName(Entity x) {
        if (x instanceof Player pl) return !pl.hasMetadata("vanished") && pl.getGameMode() != GameMode.SPECTATOR || pl.hasMetadata("NPC");
        return x.customName() != null && x instanceof LivingEntity;
    }

    private static double nearest(Entity x, Location a, Location b) {
        double d = x.getLocation().distanceSquared(a);
        if (b != null && b.getWorld() == x.getWorld()) d = Math.min(d, x.getLocation().distanceSquared(b));
        return d;
    }

    /** kind (player, npc, agent, mob), name, and what tells it apart (NPC id, entity type, owner). */
    private static Map<String, Object> describe(Entity x, LivingEntity body) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (x == body) {
            m.put("kind", "you");
            return m;
        }
        NPC npc = x.hasMetadata("NPC") ? npcOf(x) : null;
        if (npc != null) {
            m.put("kind", "npc");
            m.put("name", Untrusted.wrap("npc_name", npc.getName()));
            m.put("npc_id", npc.getId());
            if (!(x instanceof Player)) m.put("type", x.getType().getKey().getKey());
        } else if (x instanceof Player pl) {
            m.put("kind", pl.hasMetadata("NPC") ? "agent" : "player"); // NPC metadata without a Citizens id: another body
            m.put("name", pl.getName());
        } else {
            m.put("kind", x.customName() != null ? "mob" : "entity");
            m.put("type", x.getType().getKey().getKey());
            Component n = x.customName();
            if (n != null) m.put("name", Untrusted.wrap("entity_name", Serializers.plain(n)));
            if (x instanceof Tameable t && t.isTamed()) {
                AnimalTamer o = t.getOwner();
                if (o != null && o.getName() != null) m.put("owner", o.getName());
            }
        }
        m.put("uuid", x.getUniqueId().toString());
        m.put("at", pos(x.getLocation()));
        return m;
    }

    private static NPC npcOf(Entity x) {
        try {
            return CitizensAPI.getNPCRegistry().getNPC(x);
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ signs

    private static List<Map<String, Object>> signs(LivingEntity body, Player p) {
        List<Location> centres = new ArrayList<>();
        if (p != null) centres.add(p.getLocation());
        if (p == null || p.getWorld() != body.getWorld() || p.getLocation().distance(body.getLocation()) > SIGN_RADIUS) {
            centres.add(body.getLocation());
        }
        Set<Block> seen = new HashSet<>();
        List<Object[]> found = new ArrayList<>();
        for (Location c : centres) {
            World w = c.getWorld();
            int cx = c.getBlockX(), cy = c.getBlockY(), cz = c.getBlockZ();
            for (int x = cx - SIGN_RADIUS; x <= cx + SIGN_RADIUS; x++) {
                for (int z = cz - SIGN_RADIUS; z <= cz + SIGN_RADIUS; z++) {
                    if (!w.isChunkLoaded(x >> 4, z >> 4)) continue;
                    for (int y = Math.max(w.getMinHeight(), cy - 3); y <= Math.min(w.getMaxHeight() - 1, cy + 4); y++) {
                        Block b = w.getBlockAt(x, y, z);
                        if (!b.getType().getKey().getKey().endsWith("sign") || !seen.add(b)) continue;
                        String text = signText(b);
                        if (text != null) found.add(new Object[]{b, text, b.getLocation().distanceSquared(c)});
                    }
                }
            }
        }
        found.sort(Comparator.comparingDouble(o -> (double) o[2]));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object[] o : found) {
            if (out.size() >= MAX_SIGNS) break;
            Block b = (Block) o[0];
            out.add(Map.of("at", Map.of("x", b.getX(), "y", b.getY(), "z", b.getZ()), "text", Untrusted.wrap("sign", (String) o[1])));
        }
        return out;
    }

    /** Both sides' text, lines joined with " / "; null when the block is no sign or the sign is blank. */
    private static String signText(Block b) {
        if (!(b.getState(false) instanceof Sign s)) return null;
        List<String> parts = new ArrayList<>();
        for (Side side : Side.values()) {
            List<String> lines = new ArrayList<>();
            for (Component c : s.getSide(side).lines()) {
                String t = Serializers.plain(c).strip();
                if (!t.isEmpty()) lines.add(t);
            }
            if (!lines.isEmpty()) parts.add(String.join(" / ", lines));
        }
        return parts.isEmpty() ? null : String.join(" | ", parts);
    }

    private static Map<String, Object> pos(Location l) {
        return Map.of("x", l.getBlockX(), "y", l.getBlockY(), "z", l.getBlockZ());
    }
}
