package net.angw.mmcp.core;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * JSONL audit log, one file per UTC day under {@code plugins/MMCP/audit/}. Long string arguments
 * (content) are recorded as a hash and a size, never verbatim.
 */
public final class AuditLog {
    private static final int MAX_INLINE = 200;

    private final Path dir;
    private final Logger logger;
    private final ExecutorService writer;

    public AuditLog(Path dir, Logger logger) {
        this.dir = dir;
        this.logger = logger;
        this.writer = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "MMCP-audit");
            t.setDaemon(true);
            return t;
        });
    }

    public void record(String event, Map<String, Object> fields) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("ts", Instant.now().toString());
        line.put("event", event);
        line.putAll(fields);
        String json = Json.write(line);
        try {
            writer.execute(() -> append(json));
        } catch (RuntimeException ignored) {
            // shutting down
        }
    }

    private void append(String json) {
        try {
            Files.createDirectories(dir);
            Path f = dir.resolve("audit-" + LocalDate.now(ZoneOffset.UTC) + ".jsonl");
            try (Writer w = Files.newBufferedWriter(f, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                w.write(json);
                w.write('\n');
            }
        } catch (IOException e) {
            logger.log(Level.WARNING, "audit log write failed: " + e.getMessage());
        }
    }

    /** Redacts content-like arguments to {sha256, chars}. */
    public static Object summarize(Object v) {
        if (v instanceof String s) {
            if (s.length() <= MAX_INLINE && s.indexOf('\n') < 0) return s;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sha256", sha256(s));
            m.put("chars", s.length());
            return m;
        }
        if (v instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, val) -> out.put(String.valueOf(k), summarize(val)));
            return out;
        }
        if (v instanceof List<?> l) {
            if (l.size() > 32) return Map.of("items", l.size());
            return l.stream().map(AuditLog::summarize).toList();
        }
        return v;
    }

    public static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The directory the daily files are in. */
    public Path dir() {
        return dir;
    }

    /** Waits (at most {@code ms}) until every line recorded so far is on disk. */
    public void flush(long ms) {
        try {
            writer.submit(() -> {}).get(ms, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            // shutting down or slow disk: the index catches up later
        }
    }

    public void close() {
        writer.shutdown();
        try {
            writer.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
