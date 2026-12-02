package net.angw.mmcp.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.function.IntSupplier;
import java.util.stream.Stream;
import net.angw.mmcp.api.Backups;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.ToolError;

/**
 * File snapshots for one owner (an addon) under {@code <root>/<owner>/<id>/}: a {@code manifest.properties} and the
 * copies in {@code files/}, at their server-relative paths. Paths must stay inside the server directory, symlinks
 * included. A snapshot whose files all match the newest one byte for byte is not stored again.
 */
public final class BackupStore implements Backups {
    private static final DateTimeFormatter ID = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);

    private final Path server;
    private final Path dir;
    private final IntSupplier keep;

    /**
     * @param server the server directory (paths are relative to it)
     * @param root   {@code plugins/MMCP/backups}
     * @param owner  addon id (one folder per owner)
     * @param keep   how many snapshots to keep (at least 1)
     */
    public BackupStore(Path server, Path root, String owner, IntSupplier keep) {
        this.server = server.toAbsolutePath().normalize();
        this.dir = root.resolve(owner);
        this.keep = keep;
    }

    @Override
    public synchronized Backup save(String label, List<String> files) throws IOException {
        if (files.isEmpty()) throw ToolError.invalid("A backup needs at least one file.");
        Map<String, Path> sources = new LinkedHashMap<>();
        for (String f : files) sources.put(clean(f), resolve(f));
        Map<String, String> hashes = new LinkedHashMap<>();
        for (var e : sources.entrySet()) hashes.put(e.getKey(), Files.isRegularFile(e.getValue()) ? sha256(e.getValue()) : null);

        List<Backup> existing = list();
        if (!existing.isEmpty() && sameContent(existing.getFirst(), hashes)) return existing.getFirst();

        Instant now = Instant.now();
        String id = ID.format(now);
        Path snap = dir.resolve(id);
        for (int n = 1; Files.exists(snap); n++) snap = dir.resolve(id = ID.format(now) + "-" + n);
        Path filesDir = snap.resolve("files");
        Files.createDirectories(filesDir);
        List<String> stored = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        Properties m = new Properties();
        m.setProperty("label", label == null ? "" : label);
        m.setProperty("time", now.toString());
        int i = 0;
        for (var e : sources.entrySet()) {
            String rel = e.getKey();
            String hash = hashes.get(rel);
            if (hash == null) {
                missing.add(rel);
                m.setProperty("missing." + i, rel);
            } else {
                Path dest = filesDir.resolve(rel);
                Files.createDirectories(dest.getParent());
                Files.copy(e.getValue(), dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                stored.add(rel);
                m.setProperty("file." + i, rel);
                m.setProperty("sha256." + i, hash);
            }
            i++;
        }
        try (OutputStream out = Files.newOutputStream(snap.resolve("manifest.properties"))) {
            m.store(out, "MMCP backup");
        }
        prune();
        return new Backup(id, label == null ? "" : label, now, List.copyOf(stored), List.copyOf(missing));
    }

    private boolean sameContent(Backup newest, Map<String, String> hashes) throws IOException {
        Map<String, String> old = hashes(newest.id());
        return old.equals(hashes);
    }

    /** file → sha256 (null for a file recorded as missing) of a stored snapshot. */
    private Map<String, String> hashes(String id) throws IOException {
        Properties m = manifest(dir.resolve(id));
        Map<String, String> out = new LinkedHashMap<>();
        if (m == null) return out;
        for (int i = 0; ; i++) {
            String f = m.getProperty("file." + i);
            String miss = m.getProperty("missing." + i);
            if (f == null && miss == null) break;
            if (f != null) out.put(f, m.getProperty("sha256." + i));
            else out.put(miss, null);
        }
        return out;
    }

    private void prune() throws IOException {
        int k = Math.max(1, keep.getAsInt());
        List<Path> snaps = snapshots();
        for (int i = k; i < snaps.size(); i++) deleteTree(snaps.get(i));
    }

    /** Snapshot folders, newest first. */
    private List<Path> snapshots() throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> Files.isRegularFile(p.resolve("manifest.properties")))
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                    .toList();
        }
    }

    @Override
    public synchronized List<Backup> list() {
        List<Backup> out = new ArrayList<>();
        try {
            for (Path p : snapshots()) {
                Backup b = read(p);
                if (b != null) out.add(b);
            }
        } catch (IOException e) {
            throw new ToolError(ErrorCode.INTERNAL, "Could not list backups: " + e.getMessage());
        }
        return out;
    }

    @Override
    public synchronized Optional<Backup> get(String id) {
        if (id == null || !id.matches("[0-9A-Za-z-]+")) return Optional.empty();
        try {
            return Optional.ofNullable(read(dir.resolve(id)));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private Backup read(Path snap) throws IOException {
        Properties m = manifest(snap);
        if (m == null) return null;
        List<String> files = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (int i = 0; ; i++) {
            String f = m.getProperty("file." + i);
            String miss = m.getProperty("missing." + i);
            if (f == null && miss == null) break;
            if (f != null) files.add(f);
            else missing.add(miss);
        }
        Instant time;
        try {
            time = Instant.parse(m.getProperty("time", ""));
        } catch (RuntimeException e) {
            time = Instant.EPOCH;
        }
        return new Backup(snap.getFileName().toString(), m.getProperty("label", ""), time, List.copyOf(files), List.copyOf(missing));
    }

    private static Properties manifest(Path snap) throws IOException {
        Path f = snap.resolve("manifest.properties");
        if (!Files.isRegularFile(f)) return null;
        Properties m = new Properties();
        m.load(new StringReader(Files.readString(f, StandardCharsets.ISO_8859_1)));
        return m;
    }

    @Override
    public Path file(Backup backup, String file) {
        String rel = clean(file);
        if (!backup.files().contains(rel)) return null;
        return dir.resolve(backup.id()).resolve("files").resolve(rel);
    }

    @Override
    public synchronized void restore(Backup backup, String file) throws IOException {
        String rel = clean(file);
        Path target = resolve(rel);
        if (backup.missing().contains(rel)) {
            Files.deleteIfExists(target);
            return;
        }
        Path src = file(backup, rel);
        if (src == null || !Files.isRegularFile(src)) throw ToolError.notFound("Backup " + backup.id() + " has no copy of " + rel + ".");
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".mmcp-restore");
        Files.copy(src, tmp, StandardCopyOption.REPLACE_EXISTING);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Normalised server-relative path with '/' separators; INVALID_ARGUMENT for anything that leaves the server. */
    String clean(String file) {
        if (file == null || file.isBlank()) throw ToolError.invalid("Empty backup path.");
        Path p = Path.of(file.replace('\\', '/')).normalize();
        if (p.isAbsolute() || p.startsWith("..") || p.toString().isEmpty()) {
            throw ToolError.invalid("Backup path must be relative to the server directory: " + file);
        }
        return p.toString().replace('\\', '/');
    }

    /** The absolute path, checked against symlinks that lead out of the server directory. */
    private Path resolve(String file) throws IOException {
        Path p = server.resolve(clean(file)).normalize();
        if (!p.startsWith(server)) throw ToolError.invalid("Backup path leaves the server directory: " + file);
        Path real = server.toRealPath();
        Path existing = p;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.getParent();
        if (existing != null && !existing.toRealPath().startsWith(real)) {
            throw ToolError.invalid("Backup path leaves the server directory through a link: " + file);
        }
        return p;
    }

    private static String sha256(Path f) throws IOException {
        try (InputStream in = Files.newInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void deleteTree(Path p) throws IOException {
        try (Stream<Path> s = Files.walk(p)) {
            for (Path x : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(x);
        }
    }
}
