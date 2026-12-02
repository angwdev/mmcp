package net.angw.mmcp.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Protection;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.core.JobManager;
import net.angw.mmcp.core.Tunables;
import net.citizensnpcs.util.PlayerAnimation;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.SoundGroup;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.util.BoundingBox;

/**
 * agent_build start / resume / undo: the body works through a {@link Run} block by block. For each block it walks to a
 * spot within reach (teleporting there when it gets stuck, if allowed), faces the block, swings and sets it, at
 * agent.build.blocks-per-second. Blocks already right are skipped. Placing fires BlockPlaceEvent (removing fires
 * BlockBreakEvent) for the body, so protection plugins can refuse and loggers see it; MMCP's own region check runs
 * first. Main thread.
 */
final class BuildDriver implements Body.Driver {

    enum State { RUNNING, PAUSED, DONE, CANCELLED }

    /** One position to set: {@code want} there; an undo step only if the block is still {@code expect}. */
    record Step(int x, int y, int z, BlockData want, BlockData expect, BlockState tile) {}

    /** What was at a position before a build changed it, and what the build put there. */
    record Prev(BlockData before, BlockState tile, BlockData placed) {}

    /** A build or an undo, with its progress. Outlives its job: a paused run is resumed with a new job. Main thread. */
    static final class Run {
        final boolean undo;
        final String source;
        final World world;
        final int[] min, max;
        final List<Step> steps;
        final boolean clear, useInventory;
        /** Build: what each touched position held before, in the order touched (undo replays it backwards). */
        final LinkedHashMap<Long, Prev> touched = new LinkedHashMap<>();
        int index;
        State state = State.RUNNING;
        String note;
        JobManager.Job job;
        int placed, removed, already, blocked, forbidden, unreachable, missing, changed, teleports;
        final Map<String, Integer> missingItems = new LinkedHashMap<>();

        Run(boolean undo, String source, World world, int[] min, int[] max, List<Step> steps, boolean clear, boolean useInventory) {
            this.undo = undo;
            this.source = source;
            this.world = world;
            this.min = min;
            this.max = max;
            this.steps = steps;
            this.clear = clear;
            this.useInventory = useInventory;
        }

        Map<String, Object> describe() {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("kind", undo ? "undo" : "build");
            r.put("state", state.name());
            if (note != null) r.put("note", note);
            r.put("source", source);
            r.put("done", index);
            r.put("total", steps.size());
            r.put("percent", BuildPlan.percent(index, steps.size()));
            if (index < steps.size()) {
                r.put("layer", (steps.get(index).y() - min[1] + 1) + "/" + (max[1] - min[1] + 1));
            }
            r.put("min", List.of(min[0], min[1], min[2]));
            r.put("max", List.of(max[0], max[1], max[2]));
            Map<String, Object> c = new LinkedHashMap<>();
            if (placed > 0) c.put(undo ? "restored" : "placed", placed);
            if (removed > 0) c.put("removed", removed);
            if (already > 0) c.put("already_right", already);
            if (blocked > 0) c.put("blocked", blocked);
            if (forbidden > 0) c.put("forbidden", forbidden);
            if (unreachable > 0) c.put("unreachable", unreachable);
            if (missing > 0) c.put("missing_items", missing);
            if (changed > 0) c.put("changed_since", changed);
            if (teleports > 0) c.put("teleports", teleports);
            r.put("counts", c);
            if (!missingItems.isEmpty()) r.put("missing", BuildPlan.top(BuildPlan.tally(missingItems.entrySet()), 12));
            if (useInventory) r.put("use_inventory", true);
            return r;
        }
    }

    private static final int MAX_SKIPS_PER_TICK = 512;

    private final AgentModule m;
    private final Services s;
    private final Body body;
    private final JobManager.Job job;
    private final Run run;
    private final double reach;
    private final double perTick;
    private double budget;
    /** Where the body is walking to for the current step, and since when it got no closer. */
    private Location goal;
    private int goalFor = -1;
    private double goalBest;
    private int sinceBetter;
    private int ticks;
    private int missingTicks;
    private int loadWait;
    private int stepTeleports;
    private boolean stopped;

    BuildDriver(AgentModule m, Services s, Body body, JobManager.Job job, Run run) {
        this.m = m;
        this.s = s;
        this.body = body;
        this.job = job;
        this.run = run;
        this.reach = s.config().agentReach();
        this.perTick = Tunables.get().build().blocksPerSecond() * Tunables.get().bodyTick() / 20.0;
        this.budget = 1;
        run.job = job;
        run.state = State.RUNNING;
        run.note = null;
    }

    @Override
    public void tick() {
        Player e = body.entity();
        if (e == null) {
            if (++missingTicks > 50) {
                stop();
                job.fail(new ToolError(ErrorCode.INTERNAL, "The body despawned while building; agent_build resume continues."), run.describe());
            }
            return;
        }
        missingTicks = 0;
        job.heartbeat();
        if (++ticks % 10 == 0) job.progress(progress());
        budget = Math.min(budget + perTick, Math.max(1, perTick * 2));
        int skips = 0;
        while (run.index < run.steps.size()) {
            Step st = run.steps.get(run.index);
            ticket(st);
            if (!run.world.isChunkLoaded(st.x() >> 4, st.z() >> 4)) {
                // Its chunk was just ticketed: give it a few seconds to load, then leave the block out.
                if (++loadWait < 100) return;
                run.unreachable++;
                next();
                continue;
            }
            loadWait = 0;
            Block blk = run.world.getBlockAt(st.x(), st.y(), st.z());
            if (!m.insideGeofence(blk.getLocation())) {
                run.forbidden++;
                next();
                continue;
            }
            String skip = whySkip(st, blk);
            if (skip != null) {
                switch (skip) {
                    case "already" -> run.already++;
                    case "changed" -> run.changed++;
                    default -> run.blocked++;
                }
                next();
                if (++skips >= MAX_SKIPS_PER_TICK) return;
                continue;
            }
            Location center = blk.getLocation().add(0.5, 0.5, 0.5);
            if (blocksBody(e, st) || e.getEyeLocation().distance(center) > reach) {
                approach(e, blk);
                return;
            }
            if (budget < 1) return;
            budget -= 1;
            work(e, st, blk, center);
            next();
        }
        finish();
    }

    private void next() {
        run.index++;
        goal = null;
        goalFor = -1;
        stepTeleports = 0;
    }

    /** Keeps the current block's chunk loaded (the body's own chunks are kept by the module). */
    private void ticket(Step st) {
        AgentModule.ChunkKey k = new AgentModule.ChunkKey(run.world.getName(), st.x() >> 4, st.z() >> 4);
        if (body.extraTickets.size() == 1 && body.extraTickets.contains(k)) return;
        body.extraTickets.clear();
        body.extraTickets.add(k);
        m.ensureTickets(body);
    }

    /** Why this step needs no work (already / changed) or cannot be done (blocked); null = do it. */
    private String whySkip(Step st, Block blk) {
        BlockData now = blk.getBlockData();
        if (now.matches(st.want())) return "already";
        if (run.undo) return st.expect() != null && !now.matches(st.expect()) ? "changed" : null;
        boolean wantAir = st.want().getMaterial().isAir();
        boolean empty = blk.isEmpty() || (blk.isReplaceable() && !wantAir) || (blk.isLiquid() && !wantAir);
        if (wantAir && blk.isEmpty()) return "already";
        if (!empty && !run.clear) return "blocked";
        if (!empty && blk.getState(false) instanceof Container c && !c.getInventory().isEmpty()) return "blocked";
        if (!empty && blk.getType().getHardness() < 0) return "blocked"; // bedrock, barriers, portals
        return null;
    }

    /** A solid block that would go where the body stands. */
    private static boolean blocksBody(Player e, Step st) {
        if (!st.want().getMaterial().isSolid()) return false;
        BoundingBox box = new BoundingBox(st.x(), st.y(), st.z(), st.x() + 1, st.y() + 1, st.z() + 1);
        return e.getBoundingBox().overlaps(box);
    }

    /** Walks to a spot within reach of {@code blk} (or out of its way); teleports there when stuck. */
    private void approach(Player e, Block blk) {
        if (goalFor != run.index || goal == null) {
            goal = standSpot(e, blk);
            goalFor = run.index;
            if (goal == null) {
                run.unreachable++;
                next();
                return;
            }
            goalBest = Double.MAX_VALUE;
            sinceBetter = 0;
            walkTo(goal);
        }
        double d = e.getLocation().distance(goal);
        if (d < goalBest - 0.4) {
            goalBest = d;
            sinceBetter = 0;
        } else {
            sinceBetter++;
        }
        boolean navigating = body.npc.getNavigator().isNavigating();
        if (d < 0.9) {
            // There, yet the block is still out of reach or the body still in its way: settle onto the spot itself.
            if (!navigating) teleport(e);
            return;
        }
        int stuckTicks = Tunables.get().build().stuckSeconds() * 20 / Tunables.get().bodyTick();
        if (sinceBetter > stuckTicks || (!navigating && sinceBetter > 10)) {
            if (!Tunables.get().build().stuckTeleport()) {
                body.npc.getNavigator().cancelNavigation();
                run.unreachable++;
                next();
                return;
            }
            teleport(e);
        } else if (!navigating && sinceBetter == 3) {
            walkTo(goal);
        }
    }

    private void walkTo(Location spot) {
        body.npc.getNavigator().setTarget(spot);
        // Local parameters are reset by setTarget: set them after it.
        body.npc.getNavigator().getLocalParameters().distanceMargin(0.5).pathDistanceMargin(0.5);
    }

    private void teleport(Player e) {
        if (++stepTeleports > 2) {
            // Teleported there and still cannot reach it: leave this block out.
            body.npc.getNavigator().cancelNavigation();
            run.unreachable++;
            next();
            return;
        }
        body.npc.getNavigator().cancelNavigation();
        e.setFallDistance(0);
        e.setSprinting(false);
        body.npc.teleport(goal, PlayerTeleportEvent.TeleportCause.PLUGIN);
        run.teleports++;
        goalBest = 0;
        sinceBetter = 0;
        goalFor = -2; // the next tick picks a spot again if this one did not do
    }

    /**
     * Where the body can stand to reach {@code target}: two free blocks over something solid, not on the target
     * itself, inside the geofence, with the target within reach of the eyes. The spot nearest the body wins, with spots
     * inside the build's box counting a little farther (the body could stand in the way of later blocks).
     */
    private Location standSpot(Player e, Block target) {
        World w = target.getWorld();
        Location here = e.getLocation();
        double cx = target.getX() + 0.5, cy = target.getY() + 0.5, cz = target.getZ() + 0.5;
        int r = (int) Math.ceil(reach);
        Location best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dy = -r - 1; dy <= 1; dy++) {
            int y = target.getY() + dy;
            if (y <= w.getMinHeight() || y >= w.getMaxHeight() - 2) continue;
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    int x = target.getX() + dx, z = target.getZ() + dz;
                    if (dx == 0 && dz == 0 && (dy == 0 || dy == -1)) continue;
                    double ex = x + 0.5 - cx, ey = y + 1.62 - cy, ez = z + 0.5 - cz;
                    if (ex * ex + ey * ey + ez * ez > (reach - 0.4) * (reach - 0.4)) continue;
                    if (!w.isChunkLoaded(x >> 4, z >> 4)) continue;
                    double score = here.distanceSquared(new Location(w, x + 0.5, y, z + 0.5));
                    boolean inBox = x >= run.min[0] && x <= run.max[0] && z >= run.min[2] && z <= run.max[2]
                            && y >= run.min[1] && y <= run.max[1];
                    if (inBox) score += 9;
                    if (score >= bestScore) continue;
                    if (!standable(w, x, y, z)) continue;
                    Location l = new Location(w, x + 0.5, y, z + 0.5);
                    if (!m.insideGeofence(l)) continue;
                    bestScore = score;
                    best = l;
                }
            }
        }
        if (best != null) {
            double fx = cx - best.getX(), fz = cz - best.getZ();
            best.setYaw((float) Math.toDegrees(Math.atan2(-fx, fz)));
        }
        return best;
    }

    private static boolean standable(World w, int x, int y, int z) {
        Block feet = w.getBlockAt(x, y, z), head = w.getBlockAt(x, y + 1, z), below = w.getBlockAt(x, y - 1, z);
        if (!feet.isPassable() || feet.isLiquid() || !head.isPassable() || head.isLiquid()) return false;
        Material b = below.getType();
        return b.isSolid() && b != Material.MAGMA_BLOCK && b != Material.CAMPFIRE && b != Material.SOUL_CAMPFIRE;
    }

    /** One block: face it, swing, set it, with the events and the sound of a player placing or digging it. */
    private void work(Player e, Step st, Block blk, Location center) {
        body.npc.getNavigator().cancelNavigation();
        Look.at(body, center);
        PlayerAnimation.ARM_SWING.play(e);
        if (run.undo) {
            undoStep(e, st, blk);
            return;
        }
        BlockData now = blk.getBlockData();
        boolean wantAir = st.want().getMaterial().isAir();
        boolean empty = blk.isEmpty() || (blk.isReplaceable() && !wantAir) || (blk.isLiquid() && !wantAir);
        // Region protection (MMCP's hooks) first; the events below give plugins their own say.
        try {
            s.hooks().requireAllowed(e, blk.getLocation(), wantAir || !empty ? Protection.Action.BREAK : Protection.Action.PLACE);
            if (!wantAir && !empty) s.hooks().requireAllowed(e, blk.getLocation(), Protection.Action.PLACE);
        } catch (ToolError err) {
            run.forbidden++;
            return;
        }
        long key = BuildPlan.key(st.x(), st.y(), st.z());
        BlockState before = blk.getState();
        if (!empty) {
            if (!remove(e, blk, now)) {
                run.forbidden++;
                return;
            }
            remember(key, before, blk.getBlockData());
            run.removed++;
            if (wantAir) return;
            before = blk.getState();
        }
        ItemStack item = null;
        if (run.useInventory) {
            Material need = BuildTools.itemFor(st.want());
            if (need != null) {
                int slot = slotOf(e.getInventory(), need);
                if (slot < 0) {
                    run.missing++;
                    run.missingItems.merge(need.getKey().getKey(), BuildTools.itemCount(st.want()), Integer::sum);
                    return;
                }
                item = AgentActions.holdMatching(e, need.getKey().toString());
            }
        }
        BlockData want = st.want().clone();
        blk.setBlockData(want, false);
        ItemStack inHand = item != null ? item : new ItemStack(placeItem(want));
        BlockPlaceEvent ev = new BlockPlaceEvent(blk, before, blk.getRelative(BlockFace.DOWN), inHand, e, true, EquipmentSlot.HAND);
        if (!ev.callEvent() || !ev.canBuild()) {
            before.update(true, false);
            run.forbidden++;
            return;
        }
        if (item != null) {
            int n = BuildTools.itemCount(st.want());
            consume(e.getInventory(), item.getType(), n);
        }
        remember(key, before, want);
        run.placed++;
        sound(blk, want, true);
    }

    private void undoStep(Player e, Step st, Block blk) {
        BlockData was = blk.getBlockData();
        boolean toAir = st.want().getMaterial().isAir();
        try {
            s.hooks().requireAllowed(e, blk.getLocation(), toAir ? Protection.Action.BREAK : Protection.Action.PLACE);
        } catch (ToolError err) {
            run.forbidden++;
            return;
        }
        if (toAir) {
            if (!remove(e, blk, was)) {
                run.forbidden++;
                return;
            }
        } else {
            BlockState before = blk.getState();
            blk.setBlockData(st.want(), false);
            if (st.tile() != null) st.tile().update(true, false);
            BlockPlaceEvent ev = new BlockPlaceEvent(blk, before, blk.getRelative(BlockFace.DOWN),
                    new ItemStack(placeItem(st.want())), e, true, EquipmentSlot.HAND);
            if (!ev.callEvent() || !ev.canBuild()) {
                before.update(true, false);
                run.forbidden++;
                return;
            }
            sound(blk, st.want(), true);
        }
        if (run.useInventory && st.expect() != null) {
            // The build paid for what it placed: taking it down gives the item back.
            Material it = BuildTools.itemFor(st.expect());
            if (it != null) {
                ItemStack back = new ItemStack(it, BuildTools.itemCount(st.expect()));
                for (ItemStack left : e.getInventory().addItem(back).values()) e.getWorld().dropItem(e.getLocation(), left);
            }
        }
        run.placed++;
    }

    /** Removes the block as the body digging it, without drops; false if a plugin cancels the break. */
    private boolean remove(Player e, Block blk, BlockData was) {
        BlockBreakEvent ev = new BlockBreakEvent(blk, e);
        ev.setDropItems(false);
        ev.setExpToDrop(0);
        if (!ev.callEvent()) return false;
        blk.setBlockData(Material.AIR.createBlockData(), false);
        sound(blk, was, false);
        return true;
    }

    private void remember(long key, BlockState before, BlockData placed) {
        Prev old = run.touched.get(key);
        if (old != null) {
            run.touched.put(key, new Prev(old.before(), old.tile(), placed));
            return;
        }
        if (run.touched.size() >= Tunables.get().build().maxBlocks()) return;
        BlockState tile = before instanceof org.bukkit.block.TileState ? before : null;
        run.touched.put(key, new Prev(before.getBlockData(), tile, placed));
    }

    private static Material placeItem(BlockData d) {
        Material m = d.getPlacementMaterial();
        return m.isItem() && !m.isAir() ? m : Material.STONE;
    }

    private static void sound(Block blk, BlockData d, boolean place) {
        if (d.getMaterial().isAir()) return;
        SoundGroup g = d.getSoundGroup();
        blk.getWorld().playSound(blk.getLocation().add(0.5, 0.5, 0.5), place ? g.getPlaceSound() : g.getBreakSound(),
                (g.getVolume() + 1) / 2f, g.getPitch() * 0.8f);
    }

    static int slotOf(PlayerInventory inv, Material m) {
        if (inv.getItemInMainHand().getType() == m) return inv.getHeldItemSlot();
        for (int i = 0; i < 36; i++) {
            ItemStack it = inv.getItem(i);
            if (it != null && it.getType() == m) return i;
        }
        return -1;
    }

    /** Takes {@code n} of {@code m} from the inventory, the main hand first. */
    private static void consume(PlayerInventory inv, Material m, int n) {
        List<Integer> slots = new ArrayList<>();
        slots.add(inv.getHeldItemSlot());
        for (int i = 0; i < 36; i++) slots.add(i);
        for (int i : slots) {
            if (n <= 0) return;
            ItemStack it = inv.getItem(i);
            if (it == null || it.getType() != m) continue;
            int take = Math.min(n, it.getAmount());
            it.setAmount(it.getAmount() - take);
            inv.setItem(i, it.getAmount() <= 0 ? null : it);
            n -= take;
        }
    }

    private Map<String, Object> progress() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("done", run.index);
        p.put("total", run.steps.size());
        p.put("percent", BuildPlan.percent(run.index, run.steps.size()));
        if (run.index < run.steps.size()) p.put("layer", (run.steps.get(run.index).y() - run.min[1] + 1) + "/" + (run.max[1] - run.min[1] + 1));
        p.put(run.undo ? "restored" : "placed", run.placed);
        return p;
    }

    private void finish() {
        stop();
        run.state = State.DONE;
        Map<String, Object> r = run.describe();
        if (!run.undo) r.put("undo_available", run.touched.size());
        job.complete(r);
    }

    @Override
    public void stop() {
        if (stopped) return;
        stopped = true;
        // Replaced, cancelled from outside, stalled or out of time: the run waits to be resumed.
        if (run.state == State.RUNNING && run.index < run.steps.size()) {
            run.state = State.PAUSED;
            if (run.note == null) run.note = "interrupted (" + job.state().name().toLowerCase(java.util.Locale.ROOT) + "); agent_build resume continues";
        }
        body.extraTickets.clear();
        if (body.npc.isSpawned()) body.npc.getNavigator().cancelNavigation();
    }
}
