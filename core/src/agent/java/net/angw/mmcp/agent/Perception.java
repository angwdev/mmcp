package net.angw.mmcp.agent;

import net.angw.mmcp.core.Tunables;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.angw.mmcp.core.Directions;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.api.Untrusted;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.util.RayTraceResult;

/** Perception shaped for a model: nearest-first, capped, relative + absolute positions. Main thread. */
final class Perception {
    private Perception() {}

    private static final Set<String> GROUPED_KINDS = Set.of("ore", "log", "door", "redstone");

    static Map<String, Object> extra(LivingEntity e, int radius) {
        Map<String, Object> m = new LinkedHashMap<>();
        Location l = e.getLocation();
        World w = e.getWorld();
        Block under = l.clone().subtract(0, 0.1, 0).getBlock();
        m.put("standing_on", under.getType().getKey().toString());
        RayTraceResult rt = e.rayTraceBlocks(6);
        if (rt != null && rt.getHitBlock() != null) {
            Block hb = rt.getHitBlock();
            Map<String, Object> look = new LinkedHashMap<>();
            look.put("type", hb.getType().getKey().toString());
            look.put("at", Map.of("x", hb.getX(), "y", hb.getY(), "z", hb.getZ()));
            if (rt.getHitBlockFace() != null) look.put("face", rt.getHitBlockFace().name().toLowerCase());
            look.put("dist", Serializers.round(e.getEyeLocation().distance(hb.getLocation().add(0.5, 0.5, 0.5))));
            m.put("looking_at", look);
        }
        // Inventory summary (player form only): hotbar + totals by type.
        if (!(e instanceof Player player)) return m;
        PlayerInventory inv = player.getInventory();
        List<Object> hotbar = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            ItemStack it = inv.getItem(i);
            hotbar.add(it == null || it.isEmpty() ? null : it.getType().getKey().getKey() + (it.getAmount() > 1 ? " x" + it.getAmount() : ""));
        }
        Map<String, Integer> totals = new LinkedHashMap<>();
        for (ItemStack it : inv.getStorageContents()) if (it != null && !it.isEmpty()) totals.merge(it.getType().getKey().getKey(), it.getAmount(), Integer::sum);
        Map<String, Object> invm = new LinkedHashMap<>();
        invm.put("held_slot", inv.getHeldItemSlot());
        invm.put("hotbar", hotbar);
        invm.put("totals", totals);
        m.put("inventory", invm);

        // Notable blocks.
        List<Object[]> found = new ArrayList<>();
        int bx = l.getBlockX(), by = l.getBlockY(), bz = l.getBlockZ();
        for (int x = bx - radius; x <= bx + radius; x++) {
            for (int z = bz - radius; z <= bz + radius; z++) {
                if (!w.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = Math.max(w.getMinHeight(), by - radius); y <= Math.min(w.getMaxHeight() - 1, by + radius); y++) {
                    Block b = w.getBlockAt(x, y, z);
                    String kind = kind(b.getType());
                    if (kind == null) continue;
                    double dx = x + 0.5 - l.getX(), dy = y + 0.5 - l.getY(), dz = z + 0.5 - l.getZ();
                    found.add(new Object[]{dx * dx + dy * dy + dz * dz, b, kind});
                }
            }
        }
        found.sort((p, q) -> Double.compare((double) p[0], (double) q[0]));
        List<Map<String, Object>> notable = new ArrayList<>();
        Map<String, Integer> liquids = new LinkedHashMap<>();
        // Bulk kinds (an ore vein, a tree, a row of doors) collapse to the nearest block of each type plus
        // a count, so one vein doesn't fill the list: the output stays small for clients and in-game LLMs.
        Map<String, Map<String, Object>> grouped = new HashMap<>();
        for (Object[] f : found) {
            Block b = (Block) f[1];
            String kind = (String) f[2];
            String type = b.getType().getKey().getKey();
            if (kind.equals("liquid")) {
                liquids.merge(type, 1, Integer::sum);
                continue;
            }
            boolean bulk = GROUPED_KINDS.contains(kind);
            if (bulk && grouped.containsKey(type)) {
                grouped.get(type).merge("count", 1, (x, y) -> (Integer) x + (Integer) y);
                continue;
            }
            if (notable.size() >= Tunables.get().observeMaxNotable()) continue;
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("type", type);
            n.put("kind", kind);
            if (bulk) {
                n.put("count", 1);
                grouped.put(type, n);
            }
            n.put("at", Map.of("x", b.getX(), "y", b.getY(), "z", b.getZ()));
            n.putAll(Directions.describe(l.getX(), l.getY(), l.getZ(), l.getYaw(), b.getX() + 0.5, b.getY() + 0.5, b.getZ() + 0.5));
            BlockState st = b.getState(false);
            if (st instanceof Sign sign) {
                StringBuilder sb = new StringBuilder();
                for (var c : sign.getSide(Side.FRONT).lines()) sb.append(Serializers.plain(c)).append(' ');
                String text = sb.toString().strip();
                if (!text.isEmpty()) n.put("text", Untrusted.wrap("sign", text));
            } else if (st instanceof Container c) {
                int used = 0;
                for (ItemStack it : c.getInventory().getContents()) if (it != null && !it.isEmpty()) used++;
                n.put("used_slots", used);
            }
            notable.add(n);
        }
        m.put("notable_blocks", notable);
        if (!liquids.isEmpty()) m.put("liquids_nearby", liquids);
        return m;
    }

    private static String kind(Material t) {
        if (t.isAir()) return null;
        if (t == Material.WATER || t == Material.LAVA) return "liquid";
        if (Tag.SHULKER_BOXES.isTagged(t) || t == Material.CHEST || t == Material.TRAPPED_CHEST || t == Material.BARREL
                || t == Material.HOPPER || t == Material.DISPENSER || t == Material.DROPPER || t == Material.ENDER_CHEST) return "container";
        if (t == Material.FURNACE || t == Material.BLAST_FURNACE || t == Material.SMOKER || t == Material.CRAFTING_TABLE
                || t == Material.ANVIL || t == Material.CHIPPED_ANVIL || t == Material.DAMAGED_ANVIL || t == Material.ENCHANTING_TABLE
                || t == Material.SMITHING_TABLE || t == Material.BREWING_STAND || t == Material.GRINDSTONE || t == Material.STONECUTTER
                || t == Material.LOOM || t == Material.CARTOGRAPHY_TABLE || t == Material.FLETCHING_TABLE || t == Material.CAULDRON) return "workstation";
        if (Tag.DOORS.isTagged(t) || Tag.TRAPDOORS.isTagged(t) || Tag.FENCE_GATES.isTagged(t)) return "door";
        if (Tag.BEDS.isTagged(t)) return "bed";
        if (Tag.ALL_SIGNS.isTagged(t)) return "sign";
        if (Tag.LOGS.isTagged(t)) return "log";
        if (t.getKey().getKey().endsWith("_ore") || t == Material.ANCIENT_DEBRIS) return "ore";
        if (t == Material.SPAWNER || t == Material.TRIAL_SPAWNER || t == Material.NETHER_PORTAL || t == Material.END_PORTAL
                || t == Material.LADDER || t == Material.TNT) return "special";
        if (Tag.BUTTONS.isTagged(t) || t == Material.LEVER || Tag.PRESSURE_PLATES.isTagged(t)) return "redstone";
        return null;
    }
}
