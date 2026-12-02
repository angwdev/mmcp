package net.angw.mmcp.agent;

import java.util.LinkedHashMap;
import java.util.Map;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.core.JobManager;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.api.ToolError;
import net.citizensnpcs.api.ai.tree.Behavior;
import net.citizensnpcs.api.ai.tree.StatusMapper;
import net.citizensnpcs.api.npc.BlockBreaker;
import net.citizensnpcs.util.PlayerAnimation;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * agent_break: Citizens' BlockBreaker animates the dig at the held tool's speed, then breaks the
 * block through Player#breakBlock so the real BlockBreakEvent fires (protection plugins and
 * CoreProtect see it — spike S8). Protection was already checked by MMCP (S4).
 */
final class BreakDriver implements Body.Driver {
    private final Body body;
    private final JobManager.Job job;
    private final Block block;
    private final Material before;
    private final Behavior behavior;
    private volatile boolean done;
    private volatile Boolean breakResult;
    private int swing;
    private int missingTicks;
    private boolean stopped;

    BreakDriver(Body body, JobManager.Job job, Block block, double reach) {
        this.body = body;
        this.job = job;
        this.block = block;
        this.before = block.getType();
        Player e = body.entity();
        ItemStack tool = e.getInventory().getItemInMainHand();
        BlockBreaker.BlockBreakerConfiguration cfg = new BlockBreaker.BlockBreakerConfiguration()
                .radius(reach)
                .item(tool == null || tool.isEmpty() ? null : tool)
                .callback(() -> done = true);
        cfg.blockBreaker((b, item) -> breakResult = e.breakBlock(b));
        BlockBreaker breaker = body.npc.getBlockBreaker(block, cfg);
        this.behavior = StatusMapper.singleUse(breaker);
        body.npc.getDefaultBehaviorController().addBehavior(behavior);
        body.npc.faceLocation(block.getLocation().add(0.5, 0.5, 0.5));
    }

    @Override
    public void tick() {
        Player e = body.entity();
        if (e == null) {
            if (++missingTicks > 50) {
                stop();
                job.fail(new ToolError(ErrorCode.INTERNAL, "The body despawned while breaking."));
            }
            return;
        }
        missingTicks = 0;
        job.heartbeat();
        if (!done) {
            if (++swing % 3 == 0) PlayerAnimation.ARM_SWING.play(e);
            return;
        }
        stop();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("block", Serializers.blockPos(block));
        r.put("was", before.getKey().toString());
        r.put("now", block.getType().getKey().toString());
        boolean broken = block.getType() != before;
        r.put("broken", broken);
        if (!broken) {
            r.put("note", Boolean.FALSE.equals(breakResult)
                    ? "the break was cancelled by a plugin (BlockBreakEvent)"
                    : "the block did not break (out of reach, unbreakable, or replaced)");
        }
        job.complete(r);
    }

    @Override
    public void stop() {
        if (stopped) return;
        stopped = true;
        body.npc.getDefaultBehaviorController().removeBehavior(behavior);
    }
}
