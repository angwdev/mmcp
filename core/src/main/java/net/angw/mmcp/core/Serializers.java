package net.angw.mmcp.core;

import net.angw.mmcp.api.Untrusted;
import net.angw.mmcp.api.Values;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.WritableBookMeta;
import org.bukkit.inventory.meta.ItemMeta;

/** Shared, compact renderings of Bukkit objects for tool output. */
public final class Serializers {

    private Serializers() {}

    public static String plain(Component c) {
        return Values.plain(c);
    }

    public static Map<String, Object> pos(Location l) {
        return Values.pos(l);
    }

    public static Map<String, Object> posWithRotation(Location l) {
        return Values.posWithRotation(l);
    }

    public static Map<String, Object> blockPos(Block b) {
        return Values.blockPos(b);
    }

    /**
     * Item in MMCP's one item format: {@code minecraft:type[components]} (ItemFactory#createItemStack
     * syntax) plus count. Player-written text (custom name, lore, book pages) is removed from the
     * string and returned separately inside the untrusted wrapper.
     */
    public static Map<String, Object> item(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        ItemStack clean = stack.clone();
        String name = null;
        String lore = null;
        String pages = null;
        if (clean.hasItemMeta()) {
            ItemMeta meta = clean.getItemMeta();
            if (meta.hasCustomName()) name = plain(meta.customName());
            else if (meta.hasItemName()) name = plain(meta.itemName());
            if (meta.hasLore() && meta.lore() != null) {
                StringBuilder sb = new StringBuilder();
                for (Component c : meta.lore()) sb.append(plain(c)).append('\n');
                lore = sb.toString().strip();
            }
            meta.customName(null);
            meta.lore(null);
            if (meta.hasItemName()) meta.itemName(null);
            // Everything a player wrote in a book (signed: title, author, pages; book and quill: pages) goes into
            // 'pages', inside the untrusted wrapper, never into the item string.
            StringBuilder sb = new StringBuilder();
            if (meta instanceof BookMeta book) {
                if (book.title() != null) sb.append("Title: ").append(plain(book.title())).append('\n');
                if (book.author() != null) sb.append("Author: ").append(plain(book.author())).append('\n');
                if (book.hasPages()) for (Component c : book.pages()) sb.append(plain(c)).append("\n---\n");
                meta = book.title(null).author(null).pages(List.of());
            } else if (meta instanceof WritableBookMeta quill && quill.hasPages()) {
                for (String page : quill.getPages()) sb.append(page).append("\n---\n");
                quill.setPages(List.of());
            }
            if (!sb.isEmpty()) pages = sb.length() > 4000 ? sb.substring(0, 4000) + "…" : sb.toString();
            clean.setItemMeta(meta);
        }
        String comps = clean.hasItemMeta() ? clean.getItemMeta().getAsComponentString() : "";
        m.put("item", clean.getType().getKey() + (comps == null || comps.equals("[]") ? "" : comps));
        m.put("count", stack.getAmount());
        if (name != null) m.put("name", Untrusted.wrap("item_name", name));
        if (lore != null) m.put("lore", Untrusted.wrap("item_lore", lore));
        if (pages != null) m.put("pages", Untrusted.wrap("book", pages));
        return m;
    }

    /** "minecraft:oak_stairs[facing=east]" -> "[facing=east]" (empty if no properties). */
    public static String blockProps(BlockData data) {
        String full = data.getAsString();
        int i = full.indexOf('[');
        return i < 0 ? "" : full.substring(i);
    }

    public static double round(double d) {
        return Values.round(d);
    }
}
