package net.angw.mmcp.core;

import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.CallContext;
import java.util.LinkedHashMap;
import java.util.Map;
import net.angw.mmcp.Services;

/**
 * Wraps a DESTRUCTIVE action: without {@code confirm_token} the call returns a preview and a token
 * bound to the exact arguments; with it, the action runs (subject to the per-minute rate limit).
 */
public final class TwoStep {
    private TwoStep() {}

    @FunctionalInterface
    public interface Preview {
        Map<String, Object> preview(Args args, CallContext ctx) throws Exception;
    }

    /** Adds the confirm_token property to a destructive tool's schema. */
    public static Schema.ObjectSchema schema(Schema.ObjectSchema s) {
        return s.prop(ConfirmTokens.ARG, Schema.string(
                "Leave out on the first call to get a preview and a token; pass it back with identical arguments to execute."));
    }

    public static ToolDef.Handler handler(Services s, String tool, Preview preview, ToolDef.Handler execute) {
        return (args, ctx) -> {
            String token = args.optString(ConfirmTokens.ARG, null);
            if (token == null) {
                Map<String, Object> p = preview.preview(args, ctx);
                long ttl = s.config().confirmTtlSeconds() * 1000L;
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("confirm_required", true);
                out.put("preview", p);
                out.put(ConfirmTokens.ARG, s.confirms().issue(tool, args.raw(), ttl));
                out.put("expires_in_s", ttl / 1000);
                out.put("next", "Call " + tool + " again with the same arguments plus confirm_token to execute.");
                return ToolResult.of(out, "Preview only — nothing changed yet.");
            }
            s.confirms().consume(tool, args.raw(), token);
            s.confirms().rate(s.config().destructivePerMinute());
            return execute.handle(args, ctx);
        };
    }
}
