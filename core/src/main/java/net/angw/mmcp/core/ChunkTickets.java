package net.angw.mmcp.core;

import java.util.HashMap;
import java.util.Map;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

/**
 * Reference-counted plugin chunk tickets. Bukkit's plugin tickets are a single flag per plugin and
 * chunk, so independent users inside MMCP (agent bodies, fill jobs, a tool's short read) would
 * otherwise release each other's chunks. Main thread only.
 */
public final class ChunkTickets {
    public record Key(String world, int x, int z) {}

    private final Plugin plugin;
    private final Map<Key, Integer> counts = new HashMap<>();

    public ChunkTickets(Plugin plugin) {
        this.plugin = plugin;
    }

    public void acquire(World w, int cx, int cz) {
        Key k = new Key(w.getName(), cx, cz);
        int n = counts.merge(k, 1, Integer::sum);
        if (n == 1) w.addPluginChunkTicket(cx, cz, plugin);
    }

    public void release(World w, int cx, int cz) {
        Key k = new Key(w.getName(), cx, cz);
        Integer n = counts.get(k);
        if (n == null) return;
        if (n <= 1) {
            counts.remove(k);
            w.removePluginChunkTicket(cx, cz, plugin);
        } else {
            counts.put(k, n - 1);
        }
    }

    public void release(Key k) {
        World w = Bukkit.getWorld(k.world());
        if (w != null) release(w, k.x(), k.z());
        else counts.remove(k);
    }

    /** Holds the chunk for {@code ticks}, then releases (lets a follow-up read find it loaded). */
    public void hold(World w, int cx, int cz, long ticks) {
        acquire(w, cx, cz);
        Bukkit.getScheduler().runTaskLater(plugin, () -> release(w, cx, cz), ticks);
    }

    public int size() {
        return counts.size();
    }

    public void releaseAll() {
        for (Key k : Map.copyOf(counts).keySet()) {
            World w = Bukkit.getWorld(k.world());
            if (w != null) w.removePluginChunkTicket(k.x(), k.z(), plugin);
        }
        counts.clear();
    }
}
