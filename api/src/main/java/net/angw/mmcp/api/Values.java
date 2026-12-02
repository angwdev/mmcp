package net.angw.mmcp.api;

import io.papermc.paper.text.PaperComponents;
import java.util.LinkedHashMap;
import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Location;
import org.bukkit.block.Block;

/**
 * The shapes MMCP's own tools use in results and arguments, so addon tools answer the same way. Pure helpers: any
 * thread, as far as the Bukkit objects passed in allow.
 *
 * @since API 1.3
 */
public final class Values {
    private Values() {}

    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.builder()
            .flattener(PaperComponents.flattener())
            .build();

    /** A component as plain text (translations and keybinds flattened); "" for null. */
    public static String plain(Component c) {
        return c == null ? "" : PLAIN.serialize(c);
    }

    /** {@code {world, x, y, z}} with coordinates rounded to two decimals. */
    public static Map<String, Object> pos(Location l) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (l.getWorld() != null) m.put("world", l.getWorld().getName());
        m.put("x", round(l.getX()));
        m.put("y", round(l.getY()));
        m.put("z", round(l.getZ()));
        return m;
    }

    /** {@link #pos} plus {@code yaw} and {@code pitch}. */
    public static Map<String, Object> posWithRotation(Location l) {
        Map<String, Object> m = pos(l);
        m.put("yaw", round(l.getYaw()));
        m.put("pitch", round(l.getPitch()));
        return m;
    }

    /** {@code {world, x, y, z}} with integer block coordinates. */
    public static Map<String, Object> blockPos(Block b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("world", b.getWorld().getName());
        m.put("x", b.getX());
        m.put("y", b.getY());
        m.put("z", b.getZ());
        return m;
    }

    /** Rounded to two decimals. */
    public static double round(double d) {
        return Math.round(d * 100.0) / 100.0;
    }

    /** The optional {@code world} argument MMCP's tools take; read it with {@link AddonServices#world(String)}. */
    public static Schema worldArg() {
        return Schema.string("World name (default: the main world)");
    }
}
