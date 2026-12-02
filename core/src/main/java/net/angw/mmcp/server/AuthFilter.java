package net.angw.mmcp.server;

import net.angw.mmcp.core.Tunables;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Logger;
import net.angw.mmcp.MmcpConfig;

/**
 * Bearer-token gate in front of the MCP servlet: constant-time token match (via hashes), per
 * address lockout after repeated failures, and a cap on concurrent MCP sessions. Never logs
 * tokens or request bodies.
 */
public final class AuthFilter implements Filter {
    public static final String ATTR_TOKEN_ID = "mmcp.tokenId";
    public static final String ATTR_SCOPE = "mmcp.scope";
    private static final String SESSION_HEADER = "Mcp-Session-Id";

    private final TokenStore tokens;
    private final Supplier<MmcpConfig> config;
    private final Logger logger;
    private final Map<String, Failures> failures = new ConcurrentHashMap<>();
    private final Map<String, Long> sessions = new ConcurrentHashMap<>();

    private static final class Failures {
        final Deque<Long> times = new ArrayDeque<>();
        volatile long lockedUntil;
    }

    public AuthFilter(TokenStore tokens, Supplier<MmcpConfig> config, Logger logger) {
        this.tokens = tokens;
        this.config = config;
        this.logger = logger;
    }

    public int activeSessions() {
        expire(System.currentTimeMillis());
        return sessions.size();
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest req = (HttpServletRequest) request;
        HttpServletResponse res = (HttpServletResponse) response;
        MmcpConfig cfg = config.get();
        long now = System.currentTimeMillis();
        String addr = req.getRemoteAddr();

        Failures f = failures.get(addr);
        if (f != null && f.lockedUntil > now) {
            reject(res, 429, "too many failed attempts; locked out");
            return;
        }

        String auth = req.getHeader("Authorization");
        String presented = auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) ? auth.substring(7).trim() : null;
        Optional<TokenStore.Token> token = tokens.match(presented);
        if (token.isEmpty()) {
            fail(addr, now, cfg);
            res.setHeader("WWW-Authenticate", "Bearer realm=\"mmcp\"");
            reject(res, 401, "missing or invalid bearer token");
            return;
        }
        failures.remove(addr);

        String sid = req.getHeader(SESSION_HEADER);
        expire(now);
        boolean known = sid != null && !sid.isBlank() && sessions.containsKey(sid);
        if (known && "DELETE".equals(req.getMethod())) {
            sessions.remove(sid);
        } else if (known) {
            sessions.put(sid, now);
        } else if ("POST".equals(req.getMethod()) && sessions.size() >= cfg.maxClients() && !evictStale(now)) {
            // Any POST without a session we know may open one (a made-up session id on initialize included).
            reject(res, 503, "MMCP client limit reached (" + cfg.maxClients() + ")");
            return;
        }

        req.setAttribute(ATTR_TOKEN_ID, token.get().id());
        req.setAttribute(ATTR_SCOPE, token.get().scope().name());
        chain.doFilter(request, response);

        String issued = res.getHeader(SESSION_HEADER);
        if (issued != null && !"DELETE".equals(req.getMethod())) sessions.put(issued, now);
    }

    /**
     * Frees the slot of the session that has been quiet longest, if it has been quiet for two minutes: a client that
     * reconnected without closing its old session (a crash, a server restart) must not lock everyone out for
     * idle-minutes. Returns whether a slot was freed.
     */
    private boolean evictStale(long now) {
        Map.Entry<String, Long> oldest = null;
        for (Map.Entry<String, Long> e : sessions.entrySet()) {
            if (oldest == null || e.getValue() < oldest.getValue()) oldest = e;
        }
        return oldest != null && now - oldest.getValue() > Tunables.get().staleSessionMs() && sessions.remove(oldest.getKey(), oldest.getValue());
    }

    private void expire(long now) {
        long idle = config.get().idleMinutes() * 60_000L;
        sessions.values().removeIf(t -> now - t > idle);
    }

    private void fail(String addr, long now, MmcpConfig cfg) {
        Failures f = failures.computeIfAbsent(addr, a -> new Failures());
        synchronized (f) {
            f.times.addLast(now);
            long window = cfg.lockoutWindowSeconds() * 1000L;
            while (!f.times.isEmpty() && now - f.times.peekFirst() > window) f.times.removeFirst();
            if (f.times.size() >= cfg.lockoutFailures()) {
                f.lockedUntil = now + cfg.lockoutSeconds() * 1000L;
                f.times.clear();
                logger.warning("MMCP: locked out " + addr + " for " + cfg.lockoutSeconds() + "s after repeated bad tokens");
            }
        }
        // Bounded, but never by forgetting an address that is locked out right now.
        if (failures.size() > 10_000) failures.values().removeIf(x -> x.lockedUntil <= now);
    }

    private static void reject(HttpServletResponse res, int status, String message) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"" + message.replace("\"", "'") + "\"}");
    }
}
