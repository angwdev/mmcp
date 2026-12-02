package net.angw.mmcp.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.core.Hooks;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.PlayerInventory;

/** inventory_get / inventory_edit for players, agent bodies, ender chests and container blocks. */
public final class InventoryTools {
    private InventoryTools() {}

    static final Set<Material> EXECUTABLE_ITEMS = Set.of(Material.COMMAND_BLOCK, Material.CHAIN_COMMAND_BLOCK,
            Material.REPEATING_COMMAND_BLOCK, Material.COMMAND_BLOCK_MINECART);

    /** Parses MMCP's item format (ItemFactory#createItemStack syntax); refuses executable items. Thread-safe. */
    public static ItemStack parseItem(String s, int count) {
        String str = s.trim();
        if (carriesCommands(str)) throw commandItem();
        ItemStack it;
        try {
            it = Bukkit.getItemFactory().createItemStack(str);
        } catch (IllegalArgumentException e) {
            throw ToolError.invalid("Invalid item '" + s + "': " + e.getMessage());
        }
        if (EXECUTABLE_ITEMS.contains(it.getType())) {
            throw new ToolError(ErrorCode.TIER_DENIED, "Command blocks need ADMIN.");
        }
        // Again on what was actually built: SNBT escapes (run\\x5fcommand) are decoded by the parser, after the
        // check on the raw text above.
        ItemMeta meta = it.getItemMeta();
        if (meta != null && carriesCommands(meta.getAsComponentString())) throw commandItem();
        it.setAmount(Math.max(1, Math.min(count, it.getMaxStackSize() * 36)));
        return it;
    }

    private static boolean carriesCommands(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("run_command") || lower.contains("command_block");
    }

    private static ToolError commandItem() {
        return new ToolError(ErrorCode.TIER_DENIED, "Items that carry or place commands need ADMIN.",
                "Use command_run with /give if ADMIN is enabled.");
    }

    static Schema.ObjectSchema target(Schema.ObjectSchema s) {
        return s.prop("player", Schema.string("Online player or agent body name"))
                .prop("container", Schema.blockPos("Container block (chest, barrel, furnace, shulker box...)"))
                .prop("world", Worlds.worldArg())
                .prop("ender_chest", Schema.bool("player: their ender chest instead"));
    }

    private record Target(Inventory inv, String label, Location containerAt, Player player) {}

    /** Main thread. */
    private static Target resolve(Args a) {
        if (a.has("player") == a.has("container")) throw ToolError.invalid("Give exactly one of player or container");
        if (a.has("player")) {
            Player p = BlockScanFill.findPlayerOrBody(a.string("player"));
            if (a.bool("ender_chest", false)) return new Target(p.getEnderChest(), p.getName() + " (ender chest)", null, p);
            return new Target(p.getInventory(), p.getName(), null, p);
        }
        Args c = a.object("container");
        World w = Worlds.world(a);
        int x = c.integer("x"), y = c.integer("y"), z = c.integer("z");
        if (!w.isChunkLoaded(x >> 4, z >> 4)) throw Worlds.notLoaded(w, x, z);
        BlockState st = w.getBlockAt(x, y, z).getState(false);
        if (!(st instanceof Container ct)) throw ToolError.notFound("No container at " + x + "," + y + "," + z + " (" + st.getType().getKey() + ")");
        return new Target(ct.getInventory(), st.getType().getKey().getKey() + " at " + x + "," + y + "," + z, st.getLocation(), null);
    }

    public static List<ToolDef> create(Services s) {
        List<ToolDef> out = new ArrayList<>();
        out.add(ToolDef.builder("inventory_get")
                .title("Read an inventory")
                .description("""
                        Lists the non-empty slots of an online player's (or agent body's) inventory or ender chest, or of a \
                        container block. Player slots: 0-8 hotbar, 9-35 main, 36-39 armor (feet→head), 40 off-hand. \
                        Items use MMCP's item format; custom names, lore and book text are untrusted.""")
                .schema(target(Schema.object()))
                .effect(Effect.READ)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    Target t = resolve(a);
                    List<Map<String, Object>> slots = new ArrayList<>();
                    ItemStack[] contents = t.inv.getContents();
                    for (int i = 0; i < contents.length; i++) {
                        Map<String, Object> it = Serializers.item(contents[i]);
                        if (it == null) continue;
                        Map<String, Object> e = new LinkedHashMap<>();
                        e.put("slot", i);
                        e.putAll(it);
                        slots.add(e);
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("inventory", t.label);
                    m.put("size", contents.length);
                    m.put("slots", slots);
                    if (t.player != null && t.inv instanceof PlayerInventory pi) m.put("held_slot", pi.getHeldItemSlot());
                    return m;
                }))));

        out.add(ToolDef.builder("inventory_edit")
                .title("Edit an inventory")
                .description("""
                        Applies up to 16 operations to an inventory (player, agent body, ender chest or container):
                        - give {item, count}: add (leftovers that do not fit are reported, never dropped)
                        - set {slot, item?, count?}: put an item in a slot (omit item to empty that slot)
                        - remove {item, count}: remove up to count matching items (by type)
                        Items use MMCP's item format, e.g. "minecraft:diamond_sword[enchantments={sharpness:5}]". \
                        Command-carrying items are refused (ADMIN). Container changes are logged to CoreProtect.""")
                .schema(target(Schema.object())
                        .req("ops", Schema.array(Schema.object()
                                .req("op", Schema.enumOf("Operation", "give", "set", "remove"))
                                .prop("item", Schema.string("Item string"))
                                .prop("count", Schema.integer(null).range(1, 2304))
                                .prop("slot", Schema.integer(null).min(0)).asSchema(), "Operations, applied in order").minItems(1).maxItems(16)))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> {
                    List<Args> ops = a.objectList("ops");
                    if (ops.isEmpty() || ops.size() > 16) throw ToolError.invalid("ops must hold 1 to 16 entries");
                    // Parse items first (off-thread, fails before anything changes).
                    List<ItemStack> items = new ArrayList<>();
                    for (Args op : ops) {
                        String kind = op.string("op");
                        if (op.has("item")) items.add(parseItem(op.string("item"), op.optInt("count", 1)));
                        else if (kind.equals("give") || kind.equals("remove")) throw ToolError.invalid(kind + " needs 'item'");
                        else items.add(null);
                    }
                    return ToolResult.of(s.mainThread().call(() -> {
                        Target t = resolve(a);
                        if (t.containerAt != null) s.hooks().logContainerTransaction(Hooks.MMCP_USER, t.containerAt);
                        List<Map<String, Object>> results = new ArrayList<>();
                        for (int i = 0; i < ops.size(); i++) {
                            Args op = ops.get(i);
                            ItemStack it = items.get(i);
                            Map<String, Object> r = new LinkedHashMap<>();
                            r.put("op", op.string("op"));
                            switch (op.string("op")) {
                                case "give" -> {
                                    var left = t.inv.addItem(it.clone());
                                    int leftover = left.values().stream().mapToInt(ItemStack::getAmount).sum();
                                    r.put("added", it.getAmount() - leftover);
                                    if (leftover > 0) r.put("did_not_fit", leftover);
                                }
                                case "set" -> {
                                    int slot = op.integer("slot");
                                    if (slot >= t.inv.getSize()) throw ToolError.invalid("slot " + slot + " is out of range (size " + t.inv.getSize() + ")");
                                    // One slot holds one stack; 'give' spreads larger counts, 'set' must not exceed it.
                                    if (it.getAmount() > it.getMaxStackSize()) it.setAmount(it.getMaxStackSize());
                                    r.put("was", Serializers.item(t.inv.getItem(slot)));
                                    t.inv.setItem(slot, it);
                                    r.put("slot", slot);
                                }
                                case "remove" -> {
                                    int want = op.optInt("count", 1);
                                    int removed = 0;
                                    for (int sl = 0; sl < t.inv.getSize() && removed < want; sl++) {
                                        ItemStack cur = t.inv.getItem(sl);
                                        if (cur == null || cur.getType() != it.getType()) continue;
                                        int take = Math.min(want - removed, cur.getAmount());
                                        cur.setAmount(cur.getAmount() - take);
                                        t.inv.setItem(sl, cur.getAmount() == 0 ? null : cur);
                                        removed += take;
                                    }
                                    r.put("removed", removed);
                                }
                                default -> throw ToolError.invalid("Unknown op " + op.string("op"));
                            }
                            results.add(r);
                        }
                        if (t.player != null) t.player.updateInventory();
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("inventory", t.label);
                        m.put("results", results);
                        return m;
                    }));
                }));
        return out;
    }
}
