package net.angw.mmcp.tools;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolError;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;

/** World and chunk helpers shared by tools. Reads never load chunks unless asked; nothing generates. */
public final class Worlds {
    private Worlds() {}

    public static Schema worldArg() {
        return Schema.string("World name (default: the main world)");
    }

    public static Schema loadChunksArg() {
        return Schema.bool("Load the chunk(s) if unloaded (never generates new terrain). Default false: unloaded areas return CHUNK_NOT_LOADED.");
    }

    /** Main thread. */
    public static World world(String name) {
        if (name == null || name.isBlank()) return Bukkit.getWorlds().getFirst();
        World w = Bukkit.getWorld(name);
        if (w == null) {
            List<String> names = Bukkit.getWorlds().stream().map(World::getName).toList();
            throw ToolError.notFound("No world '" + name + "'", "Worlds: " + names);
        }
        return w;
    }

    public static World world(Args a) {
        return world(a.optString("world", null));
    }

    public static void checkY(World w, int y) {
        if (y < w.getMinHeight() || y >= w.getMaxHeight()) {
            throw ToolError.invalid("y=" + y + " is outside " + w.getName() + "'s height range [" + w.getMinHeight() + ", " + (w.getMaxHeight() - 1) + "]");
        }
    }

    public static ToolError notLoaded(World w, int x, int z) {
        int cx = x >> 4, cz = z >> 4;
        return new ToolError(ErrorCode.CHUNK_NOT_LOADED,
                "Chunk " + cx + "," + cz + " in " + w.getName() + " (blocks x " + (cx << 4) + ".." + ((cx << 4) + 15)
                        + ", z " + (cz << 4) + ".." + ((cz << 4) + 15) + ") is not loaded.",
                "Pass load_chunks: true to load it (existing terrain only).");
    }

    /**
     * Ensures the chunks containing the given block columns are loaded, loading existing ones
     * asynchronously if allowed. Called from a handler thread, never the main thread.
     */
    public static void ensureLoaded(Services s, World w, int[][] columns, boolean allowLoad) throws Exception {
        Set<Long> needed = new LinkedHashSet<>();
        for (int[] c : columns) needed.add(((long) (c[0] >> 4) << 32) | ((c[1] >> 4) & 0xffffffffL));
        List<long[]> missing = s.mainThread().call(() -> {
            List<long[]> out = new ArrayList<>();
            for (long k : needed) {
                int cx = (int) (k >> 32), cz = (int) k;
                if (!w.isChunkLoaded(cx, cz)) out.add(new long[]{cx, cz});
            }
            return out;
        });
        if (missing.isEmpty()) return;
        if (!allowLoad) throw notLoaded(w, (int) missing.getFirst()[0] << 4, (int) missing.getFirst()[1] << 4);
        if (missing.size() > 64) throw new ToolError(ErrorCode.LIMIT_EXCEEDED, "Refusing to load " + missing.size() + " chunks in one call (max 64).");
        // With no players nearby a freshly loaded chunk unloads on the next tick: each one is held from
        // the moment it arrives (Paper completes these futures on the server thread), so the caller's
        // following main-thread hop still finds it.
        List<CompletableFuture<Chunk>> fs = s.mainThread().call(() -> {
            List<CompletableFuture<Chunk>> out = new ArrayList<>();
            for (long[] c : missing) {
                int cx = (int) c[0], cz = (int) c[1];
                out.add(w.getChunkAtAsync(cx, cz, false).thenApply(ch -> {
                    if (ch != null) s.tickets().hold(w, cx, cz, 200L);
                    return ch;
                }));
            }
            return out;
        });
        for (int i = 0; i < fs.size(); i++) {
            Chunk ch;
            try {
                ch = fs.get(i).get(20, TimeUnit.SECONDS);
            } catch (TimeoutException | ExecutionException e) {
                throw new ToolError(ErrorCode.CHUNK_NOT_LOADED, "Chunk " + missing.get(i)[0] + "," + missing.get(i)[1]
                        + " could not be loaded" + (e instanceof TimeoutException ? " within 20 s" : ": " + e.getCause()) + ".",
                        "The server may be busy; retry, or use a smaller area.");
            }
            if (ch == null) {
                throw new ToolError(ErrorCode.CHUNK_NOT_LOADED, "Chunk " + missing.get(i)[0] + "," + missing.get(i)[1]
                        + " has never been generated; MMCP does not generate terrain.");
            }
        }
    }

    /**
     * Main thread, in the hop that touches the block: refuses instead of letting {@code getBlockAt}
     * load the chunk on the server thread, should it have unloaded since {@link #ensureLoaded}.
     */
    public static void requireLoaded(World w, int x, int z) {
        if (!w.isChunkLoaded(x >> 4, z >> 4)) throw notLoaded(w, x, z);
    }
}
