package net.angw.mmcp.api;

import java.util.Map;

/**
 * MMCP's command policy ({@code commands:} in config.yml) for addon tools.
 *
 * <p>Use {@link #checkDeferred} for every command line an addon stores to run later (NPC click commands, item
 * activators, scripts): such lines run with console or player power when a player triggers them, long after the
 * MCP call, so they get the stricter check.
 */
public interface Commands {

    record Decision(boolean allowed, String normalized, String reason) {}

    /**
     * The check {@code command_run} applies: blocklist or allowlist mode, execute chains, one line only.
     *
     * @deprecated it cannot see who is asking, so it ignores roles; MMCP refuses every line through it while roles are
     *             configured. Use {@link #check(CallContext, String)}.
     */
    @Deprecated
    Decision check(String line);

    /**
     * The check for a line stored to run later. Everything {@link #check} refuses, and with
     * {@code commands.stored-lines: allowlist}, when {@code asServer} (it will run as console or with op), every command
     * root must be on {@code commands.allowlist}, whatever the mode. With {@code stored-lines: same-as-run} (the default)
     * it is the same as {@link #check}.
     *
     * @deprecated it cannot see who is asking, so it ignores roles; MMCP refuses every line through it while roles are
     *             configured. Use {@link #checkDeferred(CallContext, String, boolean)}.
     */
    @Deprecated
    Decision checkDeferred(String line, boolean asServer);

    /** {@link #check} narrowed to the caller's roles (roles: in MMCP's config.yml). Since API 1.1. */
    default Decision check(CallContext ctx, String line) {
        return check(line);
    }

    /**
     * {@link #checkDeferred} narrowed to the caller's roles: with a role that lists commands, every command root must be
     * among them. Prefer this in tools: it is the check that knows who is asking. Since API 1.1.
     */
    default Decision checkDeferred(CallContext ctx, String line, boolean asServer) {
        return checkDeferred(line, asServer);
    }

    /**
     * Runs one line as the console and returns {@code {command, dispatched, output}} with the output wrapped as
     * untrusted. Only an ADMIN tool may call it ({@link ErrorCode#FORBIDDEN} otherwise); the line must pass
     * {@link #check}. Blocks for the configured output-capture window.
     */
    Map<String, Object> run(CallContext ctx, String line) throws Exception;
}
