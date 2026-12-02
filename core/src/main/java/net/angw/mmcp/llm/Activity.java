package net.angw.mmcp.llm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Turns a task's tool calls into one line about what the body changed in the world ("placed 24 blocks
 * (oak_planks ×16, oak_fence ×8) in x 10..20 y 64..66 z -5..5; fed a cow"), so the agent remembers its
 * builds and the animals it handled even when the model saved no note itself.
 */
final class Activity {
    private Activity() {}

    /** The line and a point it is about (the middle of what was built, else the first place touched). */
    record Summary(String text, String world, int x, int y, int z) {}

    private static final class Box {
        int n;
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        final Map<String, Integer> kinds = new LinkedHashMap<>();

        void add(int x, int y, int z, String kind) {
            n++;
            minX = Math.min(minX, x);
            minY = Math.min(minY, y);
            minZ = Math.min(minZ, z);
            maxX = Math.max(maxX, x);
            maxY = Math.max(maxY, y);
            maxZ = Math.max(maxZ, z);
            if (kind != null) kinds.merge(kind, 1, Integer::sum);
        }

        String where() {
            if (n == 1) return "at " + minX + " " + minY + " " + minZ;
            return "in x " + range(minX, maxX) + " y " + range(minY, maxY) + " z " + range(minZ, maxZ);
        }

        private static String range(int a, int b) {
            return a == b ? String.valueOf(a) : a + ".." + b;
        }

        String kinds() {
            if (kinds.isEmpty()) return "";
            List<String> parts = new ArrayList<>();
            kinds.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(5)
                    .forEach(e -> parts.add(e.getKey() + (e.getValue() > 1 ? " ×" + e.getValue() : "")));
            if (kinds.size() > 5) parts.add("…");
            return " (" + String.join(", ", parts) + ")";
        }
    }

    /** Null when the task changed nothing (it only walked, looked or talked). */
    static Summary summarize(List<ToolBridge.Call> calls, String bodyWorld) {
        Box placed = new Box();
        Box dug = new Box();
        List<String> other = new ArrayList<>();
        String world = null;
        int[] first = null;
        for (ToolBridge.Call c : calls) {
            if (c.error()) continue;
            Map<String, Object> a = c.args();
            Map<?, ?> d = c.data() instanceof Map<?, ?> m ? m : Map.of();
            switch (c.name()) {
                case "agent_place" -> {
                    if (!Boolean.TRUE.equals(d.get("placed")) || !(d.get("block") instanceof Map<?, ?> b)) continue;
                    int[] p = pos(b);
                    if (p == null) continue;
                    world = str(b.get("world"), world);
                    placed.add(p[0], p[1], p[2], blockName(d.get("now")));
                }
                case "agent_break" -> {
                    int[] p = pos(a);
                    if (p == null) continue;
                    dug.add(p[0], p[1], p[2], null);
                    if (first == null) first = p;
                }
                case "agent_use" -> {
                    if (d.get("entity") instanceof Map<?, ?> e) {
                        String item = d.get("item") instanceof String s ? s : null;
                        other.add((item == null ? "used " : "used " + item + " on ") + entity(e)
                                + (d.get("result") instanceof String r && !r.equals("success") ? " (" + r + ")" : ""));
                    }
                }
                case "agent_attack" -> {
                    String type = str(d.get("type"), "entity");
                    other.add((Boolean.TRUE.equals(d.get("dead")) ? "killed a " : "hit a ") + type);
                }
                case "agent_inventory" -> {
                    String action = str(a.get("action"), "");
                    int[] p = pos(a);
                    if (p != null && (action.equals("put") || action.equals("take"))) {
                        String item = str(a.get("item"), "items");
                        other.add((action.equals("put") ? "put " + item + " into" : "took " + item + " from")
                                + " the container at " + p[0] + " " + p[1] + " " + p[2]);
                        if (first == null) first = p;
                    }
                }
                default -> {
                    // moving, looking, talking and reading change nothing worth remembering here
                }
            }
        }
        List<String> parts = new ArrayList<>();
        if (placed.n > 0) parts.add("placed " + placed.n + " block" + (placed.n == 1 ? "" : "s") + placed.kinds() + " " + placed.where());
        if (dug.n > 0) parts.add("dug " + dug.n + " block" + (dug.n == 1 ? "" : "s") + " " + dug.where());
        dedupe(other).forEach(parts::add);
        if (parts.isEmpty()) return null;
        String w = world != null ? world : bodyWorld;
        int[] at = placed.n > 0
                ? new int[]{(placed.minX + placed.maxX) / 2, placed.minY, (placed.minZ + placed.maxZ) / 2}
                : first;
        String text = String.join("; ", parts);
        if (at == null || w == null) return new Summary(text, null, 0, 0, 0);
        return new Summary(text, w, at[0], at[1], at[2]);
    }

    /** "fed a cow", "fed a cow" → "fed a cow ×2", keeping first-seen order. */
    private static List<String> dedupe(List<String> in) {
        Map<String, Integer> n = new LinkedHashMap<>();
        for (String s : in) n.merge(s, 1, Integer::sum);
        List<String> out = new ArrayList<>();
        n.forEach((s, c) -> out.add(c > 1 ? s + " ×" + c : s));
        return out;
    }

    private static String entity(Map<?, ?> e) {
        String type = str(e.get("type"), "entity");
        String name = null;
        if (e.get("name") instanceof Map<?, ?> u && u.get("text") instanceof String t) name = t;
        else if (e.get("name") instanceof String t) name = t;
        String id = str(e.get("uuid"), null);
        StringBuilder sb = new StringBuilder("a ").append(type);
        if (name != null && !name.isBlank()) {
            String clean = name.replaceAll("[\\p{Cntrl}\"]", "").strip();
            sb.append(" named \"").append(clean.length() > 32 ? clean.substring(0, 32) : clean).append('"');
        }
        if (id != null) sb.append(" [").append(id).append(']');
        return sb.toString();
    }

    private static int[] pos(Map<?, ?> m) {
        if (m.get("x") instanceof Number x && m.get("y") instanceof Number y && m.get("z") instanceof Number z) {
            return new int[]{x.intValue(), y.intValue(), z.intValue()};
        }
        return null;
    }

    /** "minecraft:oak_stairs[facing=east]" → "oak_stairs". */
    static String blockName(Object blockData) {
        if (!(blockData instanceof String s) || s.isEmpty()) return null;
        int br = s.indexOf('[');
        String id = br >= 0 ? s.substring(0, br) : s;
        return (id.startsWith("minecraft:") ? id.substring(10) : id).toLowerCase(Locale.ROOT);
    }

    private static String str(Object o, String def) {
        return o == null ? def : String.valueOf(o);
    }
}
