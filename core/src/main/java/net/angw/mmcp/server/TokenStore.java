package net.angw.mmcp.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import net.angw.mmcp.api.Effect;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Bearer tokens, stored only as SHA-256 hashes in {@code tokens.yml}. A newly generated token is
 * written once to {@code token.txt} (owner-only permissions) and never to the console log.
 */
public final class TokenStore {
    public static final String PREFIX = "mmcp_";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** @param roles role names from config.yml roles: (empty = no roles: the scope alone applies) */
    public record Token(String id, byte[] hash, Effect scope, Instant created, List<String> roles) {}

    private final Path file;
    private final Path plainFile;
    /** Replaced as a whole, so a request never sees a half-loaded list. */
    private volatile List<Token> tokens = List.of();
    private volatile int skipped;

    public TokenStore(Path dataDir) {
        this.file = dataDir.resolve("tokens.yml");
        this.plainFile = dataDir.resolve("token.txt");
    }

    public Path plainFile() {
        return plainFile;
    }

    /**
     * Reads tokens.yml. A file that is not valid YAML throws and leaves the tokens in memory as they were: read as
     * "no tokens", it would be overwritten by the next token created. Entries that cannot be used are skipped and
     * counted in {@link #skippedOnLoad}.
     */
    public synchronized void load() throws IOException {
        List<Token> loaded = new ArrayList<>();
        int bad = 0;
        if (Files.exists(file)) {
            YamlConfiguration y = new YamlConfiguration();
            try {
                y.load(file.toFile());
            } catch (InvalidConfigurationException e) {
                throw new IOException("tokens.yml is not valid YAML: " + e.getMessage(), e);
            }
            ConfigurationSection s = y.getConfigurationSection("tokens");
            for (String id : s == null ? List.<String>of() : s.getKeys(false)) {
                ConfigurationSection t = s.getConfigurationSection(id);
                String hex = t == null ? null : t.getString("sha256");
                if (hex == null || !hex.matches("[0-9a-fA-F]{64}")) {
                    bad++;
                    continue;
                }
                loaded.add(new Token(id, HexFormat.of().parseHex(hex),
                        Effect.parse(t.getString("scope"), Effect.READ),
                        created(t.get("created")), List.copyOf(t.getStringList("roles"))));
            }
        }
        tokens = List.copyOf(loaded);
        skipped = bad;
    }

    /** Entries of tokens.yml the last {@link #load} could not use. */
    public int skippedOnLoad() {
        return skipped;
    }

    /** YAML may hand back an unquoted timestamp as a Date; anything unparsable becomes EPOCH. */
    private static Instant created(Object v) {
        if (v instanceof Date d) return d.toInstant();
        if (v != null) {
            try {
                return Instant.parse(v.toString());
            } catch (DateTimeParseException ignored) {
                // fall through
            }
        }
        return Instant.EPOCH;
    }

    public boolean isEmpty() {
        return tokens.isEmpty();
    }

    public List<Token> list() {
        return tokens;
    }

    /**
     * Creates a token and returns its plaintext. {@code scope} ADMIN means "up to max-effect";
     * READ makes a read-only token.
     */
    public synchronized String create(Effect scope, boolean replaceAll) throws IOException {
        return create(scope, List.of(), replaceAll);
    }

    /** A token limited by {@code roles} (see config.yml roles:); its scope is the most the server allows. */
    public synchronized String create(Effect scope, List<String> roles, boolean replaceAll) throws IOException {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String plain = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        List<Token> next = new ArrayList<>(replaceAll ? List.of() : tokens);
        String id;
        do {
            id = Long.toHexString(RANDOM.nextLong() & 0xffffffffL);
        } while (idTaken(next, id));
        next.add(new Token(id, sha256(plain), scope, Instant.now(), List.copyOf(roles)));
        // Disk first: if the write fails, memory still matches the file.
        save(next);
        tokens = List.copyOf(next);
        writePlain(plain, roles.isEmpty() ? scope.name().toLowerCase(Locale.ROOT) + " scope" : "roles " + String.join(", ", roles));
        return plain;
    }

    public synchronized boolean revoke(String id) throws IOException {
        List<Token> next = new ArrayList<>(tokens);
        if (!next.removeIf(t -> t.id().equals(id))) return false;
        save(next);
        tokens = List.copyOf(next);
        return true;
    }

    private static boolean idTaken(List<Token> list, String id) {
        for (Token t : list) if (t.id().equals(id)) return true;
        return false;
    }

    public Optional<Token> byId(String id) {
        if (id == null) return Optional.empty();
        for (Token t : tokens) if (t.id().equals(id)) return Optional.of(t);
        return Optional.empty();
    }

    /** Constant-time match against every stored hash. */
    public Optional<Token> match(String presented) {
        if (presented == null) return Optional.empty();
        byte[] h = sha256(presented.trim());
        Token found = null;
        for (Token t : tokens) {
            if (MessageDigest.isEqual(h, t.hash())) found = t;
        }
        return Optional.ofNullable(found);
    }

    private void save(List<Token> tokens) throws IOException {
        YamlConfiguration y = new YamlConfiguration();
        y.options().setHeader(List.of("MMCP bearer tokens (SHA-256 hashes only). Manage with /mmcp newtoken | revoke."));
        for (Token t : tokens) {
            String base = "tokens." + t.id();
            y.set(base + ".sha256", HexFormat.of().formatHex(t.hash()));
            y.set(base + ".scope", t.scope().name());
            y.set(base + ".created", t.created().toString());
            if (!t.roles().isEmpty()) y.set(base + ".roles", t.roles());
        }
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling("tokens.yml.tmp");
        writePrivate(tmp, y.saveToString());
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private void writePlain(String plain, String what) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("# MMCP bearer token (" + what + "), created " + Instant.now());
        lines.add("# Copy it into your MCP client, then delete this file. Only a hash is kept by the server.");
        lines.add(plain);
        writePrivate(plainFile, String.join("\n", lines) + "\n");
    }

    /** Writes a file only its owner can read. It is created that way, never readable by others even briefly. */
    private static void writePrivate(Path p, String text) throws IOException {
        Files.deleteIfExists(p);
        try {
            Files.createFile(p, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            // non-POSIX filesystem: the server's own directory permissions are all there is
        }
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    public static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
