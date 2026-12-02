package net.angw.mmcp.core;

import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ErrorCode;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Two-step confirmation for DESTRUCTIVE tools. The first call gets a short-lived token bound to a
 * hash of (tool, canonical arguments without the token); the second call must present it with
 * identical arguments. Tokens are single-use. Also enforces the per-minute destructive rate.
 */
public final class ConfirmTokens {
    public static final String ARG = "confirm_token";
    private static final SecureRandom RANDOM = new SecureRandom();

    private record Pending(String binding, long expires) {}

    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Deque<Long> executions = new ArrayDeque<>();
    private final LongSupplier clock;

    public ConfirmTokens() {
        this(System::currentTimeMillis);
    }

    public ConfirmTokens(LongSupplier clock) {
        this.clock = clock;
    }

    public String issue(String tool, Map<String, Object> args, long ttlMs) {
        long now = clock.getAsLong();
        pending.values().removeIf(p -> p.expires < now);
        String token = "c_" + HexFormat.of().formatHex(randomBytes(12));
        pending.put(token, new Pending(binding(tool, args), now + ttlMs));
        return token;
    }

    /** Consumes the token; throws CONFIRM_INVALID if missing, expired or bound to other arguments. */
    public void consume(String tool, Map<String, Object> args, String token) {
        Pending p = token == null ? null : pending.remove(token);
        if (p == null || p.expires < clock.getAsLong()) {
            throw new ToolError(ErrorCode.CONFIRM_INVALID, "The confirm_token is unknown, already used or expired.",
                    "Call the tool again without confirm_token to get a fresh preview and token.");
        }
        if (!p.binding.equals(binding(tool, args))) {
            throw new ToolError(ErrorCode.CONFIRM_INVALID, "The arguments differ from the previewed call.",
                    "Repeat exactly the previewed arguments, or request a new preview.");
        }
    }

    /** Throws RATE_LIMITED when more than perMinute destructive executions happened in 60 s. */
    public synchronized void rate(int perMinute) {
        long now = clock.getAsLong();
        while (!executions.isEmpty() && now - executions.peekFirst() > 60_000) executions.removeFirst();
        if (executions.size() >= perMinute) {
            throw new ToolError(ErrorCode.RATE_LIMITED, "Destructive-action rate limit reached (" + perMinute + "/min).",
                    "Wait a minute; an operator can change limits.destructive-per-minute.");
        }
        executions.addLast(now);
    }

    static String binding(String tool, Map<String, Object> args) {
        Map<String, Object> copy = new TreeMap<>();
        if (args != null) args.forEach((k, v) -> {
            if (!ARG.equals(k)) copy.put(k, canonical(v));
        });
        return AuditLog.sha256(tool + "\n" + Json.write(copy));
    }

    private static Object canonical(Object v) {
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> t = new TreeMap<>();
            m.forEach((k, x) -> t.put(String.valueOf(k), canonical(x)));
            return t;
        }
        if (v instanceof List<?> l) return l.stream().map(ConfirmTokens::canonical).toList();
        if (v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue()) && Math.abs(n.doubleValue()) < 1e15) {
            return n.longValue();
        }
        return v;
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }
}
