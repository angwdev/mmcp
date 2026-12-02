package net.angw.mmcp.agent;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import net.angw.mmcp.core.JobManager;
import net.citizensnpcs.api.ai.PathfinderType;
import net.citizensnpcs.api.npc.NPC;
import org.bukkit.Location;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;

/** One AI-driven body. Mutated on the main thread only. */
final class Body {
    enum Mode { IDLE, FOLLOW }

    final String name;
    final UUID uuid;
    final NPC npc;
    Mode mode = Mode.IDLE;
    String followTarget;
    double followDistance = 3;
    /** Where the body stood at the last follow check, and for how many checks it has not moved while behind. */
    Location followLastPos;
    int followStalled;
    /** The pathfinder this body walks with; flying switches to Citizens' own and back. */
    final PathfinderType groundPathfinder;
    /** The single foreground action, if any. */
    volatile JobManager.Job action;
    /** Driver ticked every body tick while the action runs. */
    Driver driver;
    /** Extra chunks the current action needs kept loaded (e.g. the next waypoint). */
    final Set<AgentModule.ChunkKey> extraTickets = new HashSet<>();
    /** Event-bus cursor for agent_observe's unread events. */
    volatile long eventCursor;
    volatile String lastDespawnReason;
    /** What the body currently looks like (agent_shape); PLAYER unless changed. */
    volatile EntityType form = EntityType.PLAYER;
    /** Remembered so the body can be restored after a restart. */
    volatile String skin;
    volatile boolean vulnerable;
    /** Standing orders (agent_behavior), running in the NPC's Citizens behaviour controller; null = none. */
    Standing standing;
    /** Orders read from bodies.yml, applied on the first body tick (the tools are not built yet at restore). */
    java.util.Map<?, ?> savedStanding;

    Body(String name, UUID uuid, NPC npc) {
        this.name = name;
        this.uuid = uuid;
        this.npc = npc;
        this.groundPathfinder = npc.getNavigator().getDefaultParameters().pathfinderType();
    }

    /** Back to standing still: no follow target and no follow bookkeeping. */
    void stopFollowing() {
        mode = Mode.IDLE;
        followTarget = null;
        followLastPos = null;
        followStalled = 0;
    }

    /** The body's entity while it is spawned in player form; null otherwise. */
    Player entity() {
        return npc.isSpawned() && npc.getEntity() instanceof Player p ? p : null;
    }

    /** The body's entity in any form (player or mob) while spawned. */
    LivingEntity living() {
        return npc.isSpawned() && npc.getEntity() instanceof LivingEntity le ? le : null;
    }

    boolean busy() {
        JobManager.Job j = action;
        return j != null && j.isRunning();
    }

    /** A foreground action driven from the body tick. */
    interface Driver {
        /** Main thread, every body tick (2 ticks). */
        void tick();

        /**
         * Main thread: the action is over, however it ended (done, cancel, replace, deadline, shutdown).
         * May be called more than once; only the first call does anything.
         */
        void stop();

        /**
         * Whether this action brings a body that stands outside the geofence back inside. Such an
         * action runs out there; every other action is stopped as soon as the body leaves.
         */
        default boolean returningToFence() {
            return false;
        }
    }
}
