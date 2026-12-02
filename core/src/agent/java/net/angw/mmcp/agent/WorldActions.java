package net.angw.mmcp.agent;

import io.papermc.paper.event.player.PlayerTradeEvent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.EntityHook;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Protection;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.core.JobManager;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.tools.JobTools;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.DyeColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.entity.AbstractVillager;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.entity.minecart.RideableMinecart;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.inventory.CraftingRecipe;
import org.bukkit.inventory.ItemCraftResult;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.util.Vector;

/** agent_ride, agent_craft, agent_sign, agent_trade: what a player does with mounts, recipes, signs and villagers. */
final class WorldActions {
    /** Villager experience needed for levels 2-5 (index = current level). */
    private static final int[] LEVEL_XP = {0, 10, 70, 150, 250};
    private static final int MAX_SIGN_LINE = 90;

    private final AgentModule m;
    private final AgentActions act;
    private final Services s;

    WorldActions(AgentModule m, AgentActions act, Services s) {
        this.m = m;
        this.act = act;
        this.s = s;
    }

    List<ToolDef> tools() {
        List<ToolDef> out = new ArrayList<>();
        out.add(ToolDef.builder("agent_ride")
                .title("Agent: ride")
                .description("""
                        Riding, as a player does:
                        - mount {entity}: sit on a horse, donkey, mule, llama, camel, saddled pig or strider, boat or \
                        minecart within reach (an untamed horse may buck the body off)
                        - goto {x,y,z | player, margin?, speed?}: ride there (a job, like agent_goto). The mount climbs \
                        one block, drops up to three, turns around obstacles; a boat stays on water, a strider may cross \
                        lava. agent_goto also rides while mounted.
                        - push: give a minecart a push the way the body faces (it follows its rails)
                        - dismount: get off
                        Result outcome for goto: ARRIVED or PARTIAL (remaining blocks; dismount and walk the rest).""")
                .schema(AgentActions.named()
                        .req("action", Schema.enumOf("What to do", "mount", "goto", "push", "dismount"))
                        .prop("entity", Schema.string("UUID of the mount or vehicle (mount)"))
                        .prop("x", Schema.number(null)).prop("y", Schema.number(null)).prop("z", Schema.number(null))
                        .prop("player", Schema.string("Ride to this online player instead of x/y/z"))
                        .prop("margin", Schema.number("Arrival distance in blocks (default 2)").range(0.5, 16))
                        .prop("speed", Schema.number("Speed multiplier (default 1.0)").range(0.3, 2.0))
                        .prop("replace", Schema.bool("Replace the body's current action"))
                        .prop("wait_seconds", JobTools.waitSchema()))
                .effect(Effect.WRITE)
                .longRunning()
                .handler(this::ride));

        out.add(ToolDef.builder("agent_craft")
                .title("Agent: craft")
                .description("""
                        Crafts an item from the body's inventory with the server's recipes, as a player at a crafting \
                        grid (plugins see the craft). Small recipes (2x2) work anywhere; bigger ones need a crafting \
                        table within reach. count = how many items are wanted (crafts repeat until there are that many \
                        or ingredients run out). Smelting is not crafting: use agent_inventory put/take on a furnace.""")
                .schema(AgentActions.named()
                        .req("item", Schema.string("Item to make, e.g. minecraft:oak_planks, stick, crafting_table"))
                        .prop("count", Schema.integer("How many items (default: one craft)").range(1, 576)))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> craft(a)))));

        out.add(ToolDef.builder("agent_sign")
                .title("Agent: write on a sign")
                .description("""
                        Writes text on a sign or hanging sign within reach, as a player editing it (plugins see the \
                        change; waxed signs cannot be edited). lines: up to 4 lines of plain text (missing lines are \
                        left empty). side: front (default) or back. glowing / color like glow ink and dye.""")
                .schema(AgentActions.named().req("x", Schema.integer(null)).req("y", Schema.integer(null)).req("z", Schema.integer(null))
                        .req("lines", Schema.array(Schema.string(null), "Up to 4 lines of plain text").maxItems(4))
                        .prop("side", Schema.enumOf("Which side (default front)", "front", "back"))
                        .prop("glowing", Schema.bool("Glowing text"))
                        .prop("color", Schema.string("Dye color of the text, e.g. black, red, light_blue")))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> sign(a)))));

        out.add(ToolDef.builder("agent_trade")
                .title("Agent: trade with a villager")
                .description("""
                        Trades with a villager or wandering trader within reach, paying from the body's inventory:
                        - list: the offers (index, what it costs now, what it gives, uses left)
                        - trade {index, times?=1}: make that trade (stops early when out of stock or payment)
                        The villager gains experience and levels up like with a player.""")
                .schema(AgentActions.named().req("entity", Schema.string("UUID of the villager or wandering trader"))
                        .req("action", Schema.enumOf("What to do", "list", "trade"))
                        .prop("index", Schema.integer("Offer index from list").range(0, 63))
                        .prop("times", Schema.integer("How many times (default 1)").range(1, 64)))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> trade(a, ctx)))));
        out.add(ToolDef.builder("agent_behavior")
                .title("Agent: standing behaviour")
                .description("""
                        What the body keeps doing ON ITS OWN between tasks, without the model (Citizens AI), until \
                        changed or cleared. It steps aside while the body runs an action, follows, or rides, then \
                        carries on. Kept across restarts.
                        - set: replaces the orders. roam = stay (at home) | wander (around home within radius) | \
                        patrol (walk points in a loop, pausing pause_seconds at each). home defaults to where the \
                        body stands. guard {radius, targets}: attack what comes within radius (targets: "hostile" \
                        mobs (default), mob ids like "zombie", or "player"; region PVP rules apply). greet {radius, \
                        distance, say, hold_seconds}: when a player comes within radius, walk to stand `distance` \
                        blocks in front of them facing them, say `say` to them ({player} = their name), stay until \
                        they leave or hold_seconds pass, then go back to roaming; greets each visit once. \
                        look_at_players: face the nearest player while standing.
                        - get: the current orders and what the body is doing.
                        - clear: no orders (the body stands still).
                        Example, a shop guard that stops in front of visitors: \
                        {action: set, roam: patrol, points: [...], greet: {radius: 6, say: "Hola {player}!"}}""")
                .schema(AgentActions.named()
                        .req("action", Schema.enumOf("What to do", "set", "get", "clear"))
                        .prop("roam", Schema.enumOf("Movement (default stay)", "stay", "wander", "patrol"))
                        .prop("home", Schema.blockPos("Home spot (default: where the body stands)"))
                        .prop("radius", Schema.number("wander: how far from home (default 8)").range(2, 48))
                        .prop("points", Schema.array(Schema.blockPos(null), "patrol: 2-32 points, walked in a loop").minItems(2).maxItems(32))
                        .prop("pause_seconds", Schema.integer("patrol: wait at each point (default 3)").range(0, 600))
                        .prop("look_at_players", Schema.bool("Face the nearest player while standing (default true)"))
                        .prop("guard", Schema.object()
                                .prop("radius", Schema.number("Reaction radius (default 10)").range(2, 32))
                                .prop("targets", Schema.array(Schema.string(null), "hostile | player | mob ids (default [hostile])").maxItems(32)))
                        .prop("greet", Schema.object()
                                .prop("radius", Schema.number("A player this close is greeted (default 6)").range(2, 24))
                                .prop("distance", Schema.number("Stand this far in front of them (default 2)").range(1, 6))
                                .prop("say", Schema.string("Line said to the player; {player} = their name").maxLength(256))
                                .prop("hold_seconds", Schema.integer("Longest stop per visit (default 30)").range(3, 600))))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> behavior(a)))));
        return out;
    }

    // ------------------------------------------------------------------ standing behaviour

    private Map<String, Object> behavior(Args a) {
        Body b = m.body(a.nonBlank("name"));
        String action = a.action("action", List.of("set", "get", "clear"));
        Map<String, Object> r = new LinkedHashMap<>();
        switch (action) {
            case "clear" -> {
                clearStanding(b);
                m.bodiesChanged();
                r.put("behavior", "none");
            }
            case "set" -> {
                Player e = AgentModule.requireSpawned(b);
                Standing.Plan p = plan(e, a);
                applyStanding(b, p);
                m.bodiesChanged();
                r.put("behavior", p.toMap());
            }
            default -> {
                r.put("behavior", b.standing == null ? "none" : b.standing.plan().toMap());
                if (b.standing != null) r.put("doing", b.standing.doing());
            }
        }
        return r;
    }

    private Standing.Plan plan(Player e, Args a) {
        Location home = e.getLocation().getBlock().getLocation().add(0.5, 0, 0.5);
        if (a.has("home")) home = point(e, a.object("home"));
        m.requireGeofence(home);
        Standing.Roam roam = Standing.Roam.valueOf(a.optString("roam", "stay").toUpperCase(Locale.ROOT));
        List<Location> pts = new ArrayList<>();
        if (roam == Standing.Roam.PATROL) {
            if (!a.has("points")) throw ToolError.invalid("patrol needs points (2-32 block positions)");
            for (Args p : a.objectList("points")) pts.add(point(e, p));
            if (pts.size() < 2) throw ToolError.invalid("patrol needs at least 2 points");
            for (Location p : pts) {
                m.requireGeofence(p);
                if (p.distance(home) > 256) throw ToolError.invalid("Patrol points must be within 256 blocks of home");
            }
        }
        Standing.Guard guard = null;
        if (a.has("guard")) {
            Args g = a.object("guard");
            guard = Standing.guardOf(g.optDouble("radius", 10), g.has("targets") ? g.stringList("targets") : List.of("hostile"));
        }
        Standing.Greet greet = null;
        if (a.has("greet")) {
            Args g = a.object("greet");
            String say = g.optString("say", null);
            if (say != null && say.startsWith("/")) throw ToolError.invalid("say cannot be a command");
            greet = new Standing.Greet(g.optDouble("radius", 6), g.optDouble("distance", 2), say, g.optInt("hold_seconds", 30));
        }
        return new Standing.Plan(roam, home, a.optDouble("radius", 8), List.copyOf(pts), a.optInt("pause_seconds", 3),
                a.bool("look_at_players", true), guard, greet);
    }

    private static Location point(Player e, Args p) {
        return new Location(e.getWorld(), p.integer("x") + 0.5, p.integer("y"), p.integer("z") + 0.5);
    }

    /** Main thread: gives the body these orders (registered with its Citizens behaviour controller once). */
    void applyStanding(Body b, Standing.Plan p) {
        if (b.standing == null) {
            b.standing = new Standing(m, act, b, p);
            b.npc.getDefaultBehaviorController().addBehavior(b.standing);
        } else {
            b.standing.setPlan(p);
        }
    }

    /** Main thread. */
    void clearStanding(Body b) {
        Standing st = b.standing;
        if (st == null) return;
        st.stopMoving();
        b.npc.getDefaultBehaviorController().removeBehavior(st);
        b.standing = null;
    }

    // ------------------------------------------------------------------ ride

    private ToolResult ride(Args a, CallContext ctx) throws Exception {
        String action = a.action("action", List.of("mount", "goto", "push", "dismount"));
        if (action.equals("goto")) return JobTools.respond(s, s.mainThread().call(() -> rideTo(a)), a);
        return ToolResult.of(s.mainThread().call(() -> {
            Body b = m.body(a.nonBlank("name"));
            Player e = AgentModule.requireSpawned(b);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("action", action);
            switch (action) {
                case "mount" -> {
                    Entity v = AgentActions.entityTarget(e, a);
                    if (v == e) throw ToolError.invalid("A body cannot ride itself");
                    if (e.getVehicle() == v) {
                        r.put("riding", describe(v));
                        return r;
                    }
                    String why = RideDriver.whyNotRideable(v);
                    if (why != null) throw ToolError.invalid("Cannot ride that: " + why + ".");
                    act.requireReach(e, v.getLocation().add(0, v.getHeight() / 2, 0));
                    act.protect(e, v.getLocation(), Protection.Action.USE);
                    s.hooks().requireEntityAllowed(v, EntityHook.Action.USE, ctx);
                    m.replaceAction(b);
                    m.standStill(b);
                    if (e.isInsideVehicle()) e.leaveVehicle();
                    if (!v.addPassenger(e)) {
                        throw new ToolError(ErrorCode.FORBIDDEN, "Could not get on: the " + v.getType().getKey().getKey()
                                + " is full or a plugin did not allow it.");
                    }
                    r.put("riding", describe(v));
                }
                case "push" -> {
                    if (!(e.getVehicle() instanceof RideableMinecart cart)) throw ToolError.invalid("push is for a minecart the body sits in");
                    Vector dir = e.getLocation().getDirection().setY(0);
                    if (dir.lengthSquared() < 1e-6) dir = new Vector(0, 0, 1);
                    cart.setVelocity(dir.normalize().multiply(0.6));
                    r.put("riding", describe(cart));
                }
                case "dismount" -> {
                    Entity v = e.getVehicle();
                    if (v == null) throw ToolError.invalid("The body is not riding anything");
                    m.replaceAction(b);
                    e.leaveVehicle();
                    r.put("left", v.getType().getKey().getKey());
                    r.put("position", Serializers.pos(e.getLocation()));
                }
                default -> throw new IllegalStateException();
            }
            return r;
        }));
    }

    /** Main thread: starts riding to the target; agent_goto comes here too while the body rides. */
    JobManager.Job rideTo(Args a) {
        Body b = m.body(a.nonBlank("name"));
        Player e = AgentModule.requireSpawned(b);
        Entity v = e.getVehicle();
        if (v == null) throw new ToolError(ErrorCode.INVALID_ARGUMENT, "The body is not riding anything", "agent_ride mount first, or agent_goto on foot.");
        if (v instanceof RideableMinecart) throw new ToolError(ErrorCode.INVALID_ARGUMENT, "A minecart follows its rails", "agent_ride push, then dismount where it stops.");
        Location target;
        if (a.has("player")) {
            Player p = Bukkit.getPlayerExact(a.string("player"));
            if (p == null) throw ToolError.notFound("Player '" + a.string("player") + "' is not online");
            target = p.getLocation();
        } else {
            if (!a.has("x") || !a.has("z")) throw ToolError.invalid("Give x and z (y optional), or player");
            target = new Location(e.getWorld(), a.number("x"), a.has("y") ? a.number("y") : v.getLocation().getY(), a.number("z"));
            if (a.number("x") == Math.floor(a.number("x"))) target.add(0.5, 0, 0.5);
        }
        if (target.getWorld() != e.getWorld()) throw ToolError.invalid("The target is in another world");
        m.requireGeofence(target);
        double dist = v.getLocation().distance(target);
        if (dist > 2000) throw new ToolError(ErrorCode.LIMIT_EXCEEDED, "Targets more than 2000 blocks away are refused (" + Math.round(dist) + ").");
        double speed = a.optDouble("speed", 1.0);
        double margin = a.optDouble("margin", 2);
        double perSecond = Math.max(1, RideDriver.baseSpeed(v) * speed * 20);
        long timeout = (long) Math.min(900_000, Math.max(30_000, 15_000 + dist / perSecond * 2500));
        b.stopFollowing();
        return m.startAction(b, "agent_ride", a.bool("replace", false), timeout, 20_000,
                j -> new RideDriver(m, b, j, target, margin, speed));
    }

    private static Map<String, Object> describe(Entity v) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("type", v.getType().getKey().getKey());
        d.put("uuid", v.getUniqueId().toString());
        d.put("position", Serializers.pos(v.getLocation()));
        return d;
    }

    // ------------------------------------------------------------------ craft

    private Map<String, Object> craft(Args a) {
        Body b = m.body(a.nonBlank("name"));
        Player e = AgentModule.requireSpawned(b);
        Material want = AgentActions.material(a.string("item"));
        List<CraftingRecipe> recipes = new ArrayList<>();
        for (Recipe r : Bukkit.getRecipesFor(new ItemStack(want))) {
            if (r instanceof ShapedRecipe || r instanceof ShapelessRecipe) recipes.add((CraftingRecipe) r);
        }
        if (recipes.isEmpty()) {
            throw ToolError.notFound("No crafting recipe makes " + want.getKey(),
                    "If it is smelted, put the input and fuel in a furnace with agent_inventory put, then take the result.");
        }
        boolean table = tableNearby(e);
        int wanted = a.optInt("count", 0);
        PlayerInventory inv = e.getInventory();
        int made = 0, crafts = 0;
        String why = null;
        List<Map<String, Object>> dropped = new ArrayList<>();
        while (crafts < 64 && (wanted == 0 ? crafts == 0 : made < wanted)) {
            ItemStack[] matrix = null;
            for (CraftingRecipe r : recipes) {
                if (bigRecipe(r) && !table) {
                    if (why == null) why = "this recipe needs a crafting table within reach (place one or agent_goto to one)";
                    continue;
                }
                matrix = matrix(r, inv);
                if (matrix != null) break;
                why = "missing ingredients: " + ingredients(r);
            }
            if (matrix == null) break;
            // The ingredients leave the inventory first; whatever the craft leaves in the grid (a bucket) comes back.
            for (ItemStack it : matrix) if (it != null) inv.removeItem(it.clone());
            ItemCraftResult res = Bukkit.craftItemResult(matrix.clone(), e.getWorld(), e);
            ItemStack result = res.getResult();
            if (result == null || result.isEmpty()) {
                for (ItemStack it : matrix) if (it != null) give(e, it, dropped);
                why = "the craft was refused (a plugin cancelled it, or the recipe did not match)";
                break;
            }
            for (ItemStack it : res.getResultingMatrix()) if (it != null && !it.isEmpty()) give(e, it, dropped);
            for (ItemStack it : res.getOverflowItems()) if (it != null && !it.isEmpty()) give(e, it, dropped);
            give(e, result, dropped);
            made += result.getAmount();
            crafts++;
        }
        if (crafts == 0) throw new ToolError(why != null && why.startsWith("the craft was refused") ? ErrorCode.FORBIDDEN : ErrorCode.INVALID_ARGUMENT,
                "Cannot craft " + want.getKey().getKey() + ": " + why + ".");
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("crafted", want.getKey().toString());
        r.put("count", made);
        r.put("crafts", crafts);
        if (wanted > made && why != null) r.put("stopped", why);
        if (!dropped.isEmpty()) r.put("dropped_full_inventory", dropped);
        return r;
    }

    private static boolean bigRecipe(CraftingRecipe r) {
        if (r instanceof ShapedRecipe sr) {
            String[] shape = sr.getShape();
            if (shape.length > 2) return true;
            for (String row : shape) if (row.length() > 2) return true;
            return false;
        }
        return r instanceof ShapelessRecipe sl && sl.getChoiceList().size() > 4;
    }

    /** One craft's grid filled from the inventory (one item per cell), or null when something is missing. */
    private static ItemStack[] matrix(CraftingRecipe r, PlayerInventory inv) {
        ItemStack[] slots = inv.getStorageContents();
        int[] used = new int[slots.length];
        ItemStack[] grid = new ItemStack[9];
        if (r instanceof ShapedRecipe sr) {
            String[] shape = sr.getShape();
            Map<Character, RecipeChoice> choices = sr.getChoiceMap();
            for (int row = 0; row < shape.length; row++) {
                for (int col = 0; col < shape[row].length(); col++) {
                    RecipeChoice c = choices.get(shape[row].charAt(col));
                    if (c == null) continue;
                    ItemStack it = take(c, slots, used);
                    if (it == null) return null;
                    grid[row * 3 + col] = it;
                }
            }
        } else if (r instanceof ShapelessRecipe sl) {
            int i = 0;
            for (RecipeChoice c : sl.getChoiceList()) {
                ItemStack it = take(c, slots, used);
                if (it == null) return null;
                grid[i++] = it;
            }
        }
        return grid;
    }

    private static ItemStack take(RecipeChoice c, ItemStack[] slots, int[] used) {
        for (int i = 0; i < slots.length; i++) {
            ItemStack it = slots[i];
            if (it == null || it.isEmpty() || it.getAmount() - used[i] <= 0 || !c.test(it)) continue;
            used[i]++;
            return it.asOne();
        }
        return null;
    }

    private static String ingredients(CraftingRecipe r) {
        List<RecipeChoice> cs = r instanceof ShapedRecipe sr
                ? new ArrayList<>(sr.getChoiceMap().values().stream().filter(java.util.Objects::nonNull).toList())
                : ((ShapelessRecipe) r).getChoiceList();
        List<String> names = new ArrayList<>();
        for (RecipeChoice c : cs) {
            String n = c instanceof RecipeChoice.MaterialChoice mc ? mc.getChoices().getFirst().getKey().getKey()
                    + (mc.getChoices().size() > 1 ? " (or similar)" : "")
                    : c instanceof RecipeChoice.ExactChoice ec ? ec.getChoices().getFirst().getType().getKey().getKey() : "?";
            if (!names.contains(n)) names.add(n);
        }
        return String.join(", ", names);
    }

    private boolean tableNearby(Player e) {
        Location eye = e.getEyeLocation();
        double reach = s.config().agentReach();
        int r = (int) Math.ceil(reach);
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    Block bl = eye.getBlock().getRelative(dx, dy, dz);
                    if (bl.getType() == Material.CRAFTING_TABLE && eye.distance(bl.getLocation().add(0.5, 0.5, 0.5)) <= reach + 0.5
                            && m.insideGeofence(bl.getLocation())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Into the body's inventory; what does not fit is dropped at its feet (and reported). */
    private static void give(Player e, ItemStack it, List<Map<String, Object>> dropped) {
        for (ItemStack left : e.getInventory().addItem(it.clone()).values()) {
            e.getWorld().dropItem(e.getLocation(), left).setThrower(e.getUniqueId());
            dropped.add(Map.of("item", left.getType().getKey().toString(), "count", left.getAmount()));
        }
    }

    // ------------------------------------------------------------------ sign

    private Map<String, Object> sign(Args a) {
        Body b = m.body(a.nonBlank("name"));
        Player e = AgentModule.requireSpawned(b);
        Block blk = act.targetBlock(e, a);
        if (!(blk.getState(false) instanceof Sign sign)) throw ToolError.invalid("No sign at that position (" + blk.getType().getKey() + ")");
        if (sign.isWaxed()) throw new ToolError(ErrorCode.FORBIDDEN, "That sign is waxed: it cannot be edited.");
        act.requireBuild(e, blk.getLocation());
        Side side = "back".equals(a.optString("side", "front")) ? Side.BACK : Side.FRONT;
        List<String> raw = a.stringList("lines");
        List<Component> lines = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String t = i < raw.size() && raw.get(i) != null ? raw.get(i).replace('\n', ' ') : "";
            if (t.length() > MAX_SIGN_LINE) throw ToolError.invalid("Line " + (i + 1) + " is longer than " + MAX_SIGN_LINE + " characters");
            lines.add(Component.text(t));
        }
        DyeColor color = null;
        if (a.has("color")) {
            try {
                color = DyeColor.valueOf(a.string("color").trim().toUpperCase(Locale.ROOT).replace("MINECRAFT:", ""));
            } catch (IllegalArgumentException ex) {
                throw ToolError.invalid("Unknown dye color '" + a.string("color") + "'");
            }
        }
        b.npc.faceLocation(blk.getLocation().add(0.5, 0.5, 0.5));
        SignChangeEvent ev = new SignChangeEvent(blk, e, lines, side);
        if (!ev.callEvent()) throw new ToolError(ErrorCode.FORBIDDEN, "A plugin did not allow editing that sign.");
        SignSide ss = sign.getSide(side);
        List<String> written = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Component c = ev.line(i);
            ss.line(i, c == null ? Component.empty() : c);
            written.add(c == null ? "" : PlainTextComponentSerializer.plainText().serialize(c));
        }
        if (a.has("glowing")) ss.setGlowingText(a.bool("glowing", false));
        if (color != null) ss.setColor(color);
        sign.update(true, false);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("sign", Serializers.blockPos(blk));
        r.put("side", side.name().toLowerCase(Locale.ROOT));
        r.put("lines", written);
        return r;
    }

    // ------------------------------------------------------------------ trade

    private Map<String, Object> trade(Args a, CallContext ctx) {
        Body b = m.body(a.nonBlank("name"));
        Player e = AgentModule.requireSpawned(b);
        Entity t = AgentActions.entityTarget(e, a);
        if (!(t instanceof AbstractVillager v)) throw ToolError.invalid("That is a " + t.getType().getKey().getKey() + ", not a villager or wandering trader");
        if (t instanceof Villager vi && vi.getProfession() == Villager.Profession.NONE) throw ToolError.invalid("This villager has no profession, so it has no trades");
        act.requireReach(e, v.getEyeLocation());
        act.protect(e, v.getLocation(), Protection.Action.USE);
        s.hooks().requireEntityAllowed(v, EntityHook.Action.USE, ctx);
        if (v.isTrading()) throw new ToolError(ErrorCode.BUSY, "That villager is trading with a player right now.");
        b.npc.faceLocation(v.getEyeLocation());
        String action = a.action("action", List.of("list", "trade"));
        Map<String, Object> r = new LinkedHashMap<>();
        if (action.equals("list")) {
            List<Map<String, Object>> offers = new ArrayList<>();
            for (int i = 0; i < v.getRecipeCount(); i++) {
                MerchantRecipe mr = v.getRecipe(i);
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("index", i);
                o.put("costs", costs(mr).stream().map(WorldActions::stack).toList());
                o.put("gives", stack(mr.getResult()));
                o.put("uses_left", Math.max(0, mr.getMaxUses() - mr.getUses()));
                offers.add(o);
            }
            r.put("trader", t.getType().getKey().getKey());
            if (v instanceof Villager vi) {
                r.put("profession", vi.getProfession().getKey().getKey());
                r.put("level", vi.getVillagerLevel());
            }
            r.put("offers", offers);
            return r;
        }
        int index = a.integer("index");
        if (index < 0 || index >= v.getRecipeCount()) throw ToolError.invalid("No offer " + index + " (0-" + (v.getRecipeCount() - 1) + ")");
        int times = a.optInt("times", 1);
        PlayerInventory inv = e.getInventory();
        int done = 0;
        String stopped = null;
        List<Map<String, Object>> dropped = new ArrayList<>();
        while (done < times) {
            MerchantRecipe mr = v.getRecipe(index);
            if (mr.getUses() >= mr.getMaxUses()) {
                stopped = "out of stock";
                break;
            }
            List<ItemStack> costs = costs(mr);
            boolean paid = true;
            for (ItemStack c : costs) if (!inv.containsAtLeast(c, c.getAmount())) paid = false;
            if (!paid) {
                stopped = "the body cannot pay " + costs.stream().map(c -> c.getAmount() + " " + c.getType().getKey().getKey()).toList();
                break;
            }
            PlayerTradeEvent ev = new PlayerTradeEvent(e, v, mr, true, true);
            if (!ev.callEvent()) {
                if (done == 0) throw new ToolError(ErrorCode.FORBIDDEN, "A plugin did not allow that trade.");
                stopped = "a plugin stopped the trade";
                break;
            }
            MerchantRecipe tr = ev.getTrade();
            for (ItemStack c : costs) inv.removeItem(c.clone());
            give(e, tr.getResult(), dropped);
            if (ev.willIncreaseTradeUses()) tr.setUses(tr.getUses() + 1);
            if (v instanceof Villager vi) levelUp(vi, tr.getVillagerExperience());
            if (ev.isRewardingExp() && tr.hasExperienceReward()) {
                int xp = 3 + ThreadLocalRandom.current().nextInt(4);
                v.getWorld().spawn(v.getLocation().add(0, 0.5, 0), ExperienceOrb.class, o -> o.setExperience(xp));
            }
            done++;
        }
        if (done > 0) v.getWorld().playSound(v, Sound.ENTITY_VILLAGER_YES, 1f, 1f);
        else throw ToolError.invalid("No trade made: " + stopped + ".");
        r.put("traded", done);
        r.put("gave", stack(v.getRecipe(index).getResult()));
        if (stopped != null) r.put("stopped", stopped);
        if (!dropped.isEmpty()) r.put("dropped_full_inventory", dropped);
        return r;
    }

    /** What an offer costs now: the first item with demand and discounts applied, then the second, if any. */
    private static List<ItemStack> costs(MerchantRecipe mr) {
        List<ItemStack> out = new ArrayList<>();
        List<ItemStack> ing = mr.getIngredients();
        ItemStack first = mr.getAdjustedIngredient1();
        if (first == null && !ing.isEmpty()) first = ing.getFirst();
        if (first != null && !first.isEmpty()) out.add(first);
        if (ing.size() > 1 && ing.get(1) != null && !ing.get(1).isEmpty()) out.add(ing.get(1));
        return out;
    }

    private static Map<String, Object> stack(ItemStack it) {
        return Map.of("item", it.getType().getKey().toString(), "count", it.getAmount());
    }

    private static void levelUp(Villager v, int xp) {
        v.setVillagerExperience(v.getVillagerExperience() + xp);
        int level = v.getVillagerLevel();
        if (level < 5 && v.getVillagerExperience() >= LEVEL_XP[level]) v.increaseLevel(1);
    }
}
