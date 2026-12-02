package net.angw.mmcp.tools;

import io.papermc.paper.entity.poi.PoiSearchResult;
import io.papermc.paper.entity.poi.PoiType;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.core.Directions;
import net.angw.mmcp.core.Serializers;
import org.bukkit.Keyed;
import org.bukkit.Location;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.entity.Player;
import org.bukkit.generator.structure.Structure;
import org.bukkit.util.BiomeSearchResult;
import org.bukkit.util.StructureSearchResult;

/**
 * world_locate: the nearest structure (village, ancient city...), biome, or point of interest (beds, job blocks,
 * bells, portals, beehives) from a point, a player or an agent body, as /locate does: through the world's own
 * structure and biome data and its POI index, so it finds what a block scan cannot reach without loading terrain.
 * Structure searches only look at already explored chunks' structure starts plus the generator's plan, never
 * generate new chunks (findUnexplored stays false). Main thread.
 */
public final class LocateTool {
    private LocateTool() {}

    /** Structures one glob may expand to (each is a separate search). */
    private static final int MAX_STRUCTURES = 12;
    private static final int POI_MAX_RADIUS = 256;

    public static ToolDef create(Services s) {
        return ToolDef.builder("world_locate")
                .title("Locate structures, biomes, beds and job blocks")
                .description("""
                        Finds the nearest structure, biome or point of interest, like /locate. From x/y/z, an online \
                        player or agent body (around_entity), or the world spawn. One of:
                        - structure: id or glob (village_plains, "village_*", ancient_city, stronghold, "*ruined_portal*")
                        - biome: ids or globs ("cherry_grove", "*ocean")
                        - poi: point-of-interest ids or globs, up to 10 nearest within 256 blocks: home (beds), \
                        meeting (bells), the job blocks (armorer, butcher, cartographer, cleric, farmer, fisherman, \
                        fletcher, leatherworker, librarian, mason, shepherd, toolsmith, weaponsmith), nether_portal, \
                        beehive, bee_nest, lodestone, lightning_rod.
                        Results: position, distance and compass direction from the origin. Large structure or biome \
                        searches can take a moment (radius up to limits.locate-max-radius).""")
                .schema(Schema.object()
                        .prop("structure", Schema.string("Structure id or glob"))
                        .prop("biome", Schema.array(Schema.string(null), "Biome ids or globs"))
                        .prop("poi", Schema.array(Schema.string(null), "Point-of-interest ids or globs"))
                        .prop("world", Worlds.worldArg())
                        .prop("x", Schema.integer(null)).prop("y", Schema.integer(null)).prop("z", Schema.integer(null))
                        .prop("around_entity", Schema.string("Search from this online player or agent body"))
                        .prop("radius", Schema.integer("Search radius in blocks (default 1600; poi: 64)").range(16, 30_000)))
                .effect(Effect.READ)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> locate(a, s.config().locateMaxRadius()))));
    }

    private static Map<String, Object> locate(Args a, int maxRadius) {
        int kinds = (a.has("structure") ? 1 : 0) + (a.has("biome") ? 1 : 0) + (a.has("poi") ? 1 : 0);
        if (kinds != 1) throw ToolError.invalid("Give exactly one of structure, biome or poi");
        Location origin = origin(a);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", Serializers.pos(origin));
        if (a.has("poi")) {
            int radius = Math.min(a.intIn("radius", 64, 16, 30_000), POI_MAX_RADIUS);
            out.put("radius", radius);
            out.put("found", poi(origin, a.stringList("poi"), radius));
            return out;
        }
        int radius = Math.min(a.intIn("radius", 1600, 16, 30_000), maxRadius);
        out.put("radius", radius);
        if (a.has("structure")) {
            List<Structure> list = matching(RegistryKey.STRUCTURE, List.of(a.string("structure")));
            if (list.isEmpty()) throw notFound("structure", a.string("structure"), "village_plains, ancient_city, stronghold, \"village_*\"");
            if (list.size() > MAX_STRUCTURES) {
                throw ToolError.invalid("'" + a.string("structure") + "' matches " + list.size() + " structures; narrow it (at most "
                        + MAX_STRUCTURES + ")");
            }
            Map<String, Object> best = null;
            double bestDist = Double.MAX_VALUE;
            for (Structure st : list) {
                StructureSearchResult r = origin.getWorld().locateNearestStructure(origin, st, Math.max(1, radius / 16), false);
                if (r == null) continue;
                double d = flat(origin, r.getLocation());
                if (d < bestDist) {
                    bestDist = d;
                    best = place(origin, r.getLocation());
                    best.put("structure", RegistryAccess.registryAccess().getRegistry(RegistryKey.STRUCTURE).getKeyOrThrow(st).getKey());
                }
            }
            out.put("found", best == null ? List.of() : List.of(best));
        } else {
            List<Biome> biomes = matching(RegistryKey.BIOME, a.stringList("biome"));
            if (biomes.isEmpty()) throw notFound("biome", String.join(", ", a.stringList("biome")), "plains, cherry_grove, \"*ocean\"");
            BiomeSearchResult r = origin.getWorld().locateNearestBiome(origin, radius, 32, 64, biomes.toArray(Biome[]::new));
            if (r == null) {
                out.put("found", List.of());
            } else {
                Map<String, Object> m = place(origin, r.getLocation());
                m.put("biome", RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME).getKeyOrThrow(r.getBiome()).getKey());
                out.put("found", List.of(m));
            }
        }
        if (((List<?>) out.get("found")).isEmpty()) out.put("note", "Nothing within " + radius + " blocks" + (radius >= maxRadius
                ? " (the most limits.locate-max-radius allows)." : "; try a larger radius."));
        return out;
    }

    private static List<Map<String, Object>> poi(Location origin, List<String> patterns, int radius) {
        List<PoiType> types = matching(RegistryKey.POINT_OF_INTEREST_TYPE, patterns);
        if (types.isEmpty()) throw notFound("poi", String.join(", ", patterns), "home, meeting, librarian, nether_portal");
        List<PoiSearchResult> found = new ArrayList<>(origin.getWorld().locateAllPoiInRange(origin, types::contains, radius));
        found.sort(Comparator.comparingDouble(r -> r.location().distanceSquared(origin)));
        List<Map<String, Object>> out = new ArrayList<>();
        for (PoiSearchResult r : found) {
            if (out.size() >= 10) break;
            Map<String, Object> m = place(origin, r.location());
            m.put("poi", RegistryAccess.registryAccess().getRegistry(RegistryKey.POINT_OF_INTEREST_TYPE).getKeyOrThrow(r.poiType()).getKey());
            m.put("block", r.location().getBlock().getType().getKey().getKey());
            out.add(m);
        }
        return out;
    }

    private static <T extends Keyed> List<T> matching(RegistryKey<T> key, List<String> patterns) {
        Registry<T> reg = RegistryAccess.registryAccess().getRegistry(key);
        List<T> out = new ArrayList<>();
        for (T t : reg) {
            String id = t.getKey().getKey();
            for (String p : patterns) {
                String q = p.toLowerCase(Locale.ROOT).replace("minecraft:", "").strip();
                if (q.contains("*") ? BlockMatcher.glob(q, id) : q.equals(id)) {
                    out.add(t);
                    break;
                }
            }
        }
        return out;
    }

    private static Location origin(Args a) {
        if (a.has("around_entity")) {
            Player p = BlockScanFill.findPlayerOrBody(a.string("around_entity"));
            return p.getLocation();
        }
        World w = Worlds.world(a);
        if (a.has("x") && a.has("z")) {
            int y = a.has("y") ? a.integer("y") : w.getHighestBlockYAt(a.integer("x"), a.integer("z"));
            return new Location(w, a.integer("x"), y, a.integer("z"));
        }
        if (a.has("x") || a.has("z")) throw ToolError.invalid("Give both x and z (y is optional)");
        return w.getSpawnLocation();
    }

    private static Map<String, Object> place(Location origin, Location at) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", Serializers.pos(at));
        m.put("dist", Math.round(flat(origin, at)));
        m.put("compass", Directions.compass(at.getX() - origin.getX(), at.getZ() - origin.getZ()));
        return m;
    }

    private static double flat(Location a, Location b) {
        return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
    }

    private static ToolError notFound(String kind, String what, String examples) {
        return new ToolError(ErrorCode.NOT_FOUND, "No " + kind + " matches '" + what + "'",
                "Examples: " + examples + ". registry_search lists valid ids.");
    }
}
