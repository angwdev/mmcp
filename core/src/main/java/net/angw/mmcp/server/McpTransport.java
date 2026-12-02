package net.angw.mmcp.server;

import java.util.Collection;
import net.angw.mmcp.api.ToolDef;

/**
 * The one seam between MMCP and the MCP SDK's transport stack, so the SDK's 2026-07-28 stack can
 * be added beside the legacy Streamable HTTP one once it leaves preview.
 */
public interface McpTransport {
    void start() throws Exception;

    /** Replace the advertised tool set (called whenever modules load or unload). */
    void setTools(Collection<ToolDef> tools);

    /** Re-read addon skills and docs into MCP prompts and resources (called whenever they change). */
    default void syncKnowledge() {}

    int activeSessions();

    String endpoint();

    /** Stop accepting requests; never joins handler threads for longer than ~2 s. */
    void stop();
}
