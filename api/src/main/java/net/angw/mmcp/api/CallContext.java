package net.angw.mmcp.api;

import java.util.UUID;

/**
 * Per-call context handed to tool handlers.
 *
 * @param sessionId  MCP session id (may be null)
 * @param tokenId    id of the bearer token used (never the token itself)
 * @param scope      maximum effect this token may reach
 * @param clientName client implementation name from initialize, if known
 * @param progress   progress reporter for long tools (no-op when the client sent no token)
 * @param actor      the player an in-game task ({@code /agent}) runs for; null for MCP clients. A tool that acts on a
 *                   player's own things (pets, homes) limits itself to the actor's when this is set.
 * @param toolEffect the tier of the tool being run, set by MMCP's registry; null outside a tool call
 */
public record CallContext(String sessionId, String tokenId, Effect scope, String clientName, Progress progress,
                          UUID actor, Effect toolEffect) {

    public CallContext(String sessionId, String tokenId, Effect scope, String clientName, Progress progress) {
        this(sessionId, tokenId, scope, clientName, progress, null, null);
    }

    /** The same context for a call of a tool with {@code effect}. */
    public CallContext forTool(Effect effect) {
        return new CallContext(sessionId, tokenId, scope, clientName, progress, actor, effect);
    }

    /** The same context acting for {@code player}. */
    public CallContext withActor(UUID player) {
        return new CallContext(sessionId, tokenId, scope, clientName, progress, player, toolEffect);
    }

    /**
     * The owner rule for in-game tasks: refuses with {@link ErrorCode#FORBIDDEN} when this is an {@code /agent} task
     * whose roles stay below ADMIN and {@code owner} is not the player it runs for. MCP clients (no actor) and ADMIN
     * tasks pass. Call it once the target player is known and before anything changes.
     *
     * @param what the thing being changed, as the message names it ("pets", "homes")
     * @since API 1.3
     */
    public void requireOwner(UUID owner, String what) {
        if (actor == null || scope == Effect.ADMIN || actor.equals(owner)) return;
        throw new ToolError(ErrorCode.FORBIDDEN, "An in-game task can only change the asking player's own " + what + ".",
                "Changing another player's " + what + " takes an MCP client or a role that reaches ADMIN.");
    }

    /** Whether this is an {@code /agent} task whose roles stay below ADMIN (the calls {@link #requireOwner} limits). */
    public boolean limitedInGame() {
        return actor != null && scope != Effect.ADMIN;
    }

    @FunctionalInterface
    public interface Progress {
        void report(double progress, Double total, String message);

        Progress NONE = (p, t, m) -> {};
    }
}
