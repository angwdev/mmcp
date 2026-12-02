package net.angw.mmcp.core;

import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ErrorCode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * File access policy for the ADMIN file tools.
 *
 * <p>Reads: anything under the server root except known secret files; values of secret-looking
 * keys are redacted. Writes: UTF-8 text with an allowed extension under {@code plugins/<name>/},
 * never jars, {@code plugins/update/}, root-level files, datapacks, scripts or
 * {@code plugins/MMCP/**}. Both are checked on the real path (symlinks resolved).
 */
public final class PathSandbox {
    private static final Set<String> WRITE_EXT = Set.of(
            "yml", "yaml", "json", "json5", "txt", "properties", "conf", "cfg", "toml", "md", "csv", "lang", "html");
    private static final List<String> SECRET_FILES = List.of(
            "forwarding.secret", "plugins/denizen/secrets.secret", "plugins/mmcp/tokens.yml", "plugins/mmcp/token.txt",
            "plugins/floodgate/key.pem");
    private static final Set<String> SECRET_EXT = Set.of("pem", "key", "jks", "p12", "keystore", "secret");
    /** Path segments that hold executable content: scripts and datapacks. */
    private static final List<String> EXECUTABLE_DIRS = List.of(
            "datapacks", "scripts", "skript", "plugins/denizen/scripts", "plugins/skript/scripts");
    private static final Set<String> SCRIPT_EXT = Set.of(
            "dsc", "sk", "js", "mjs", "py", "sh", "bat", "cmd", "ps1", "lua", "groovy", "kts", "mcfunction", "jar", "class");

    /** key: value / key=value / "key": value where key looks like a secret. */
    private static final Pattern SECRET_KEY = Pattern.compile(
            "(?im)^(\\s*[\"']?[\\w.\\-]*(password|passwd|secret|token|api[_-]?key|apikey|private[_-]?key|credential|webhook|license[_-]?key|access[_-]?key|client[_-]?secret|forwarding[_-]?secret)[\\w.\\-]*[\"']?\\s*[:=]\\s*)(.+?)\\s*$");

    private final Path root;

    public PathSandbox(Path serverRoot) {
        try {
            this.root = serverRoot.toRealPath();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public Path root() {
        return root;
    }

    /** Resolves a client path (relative to the server root) for reading. */
    public Path resolveRead(String rel) {
        Path p = resolve(rel);
        String r = relLower(p);
        for (String s : SECRET_FILES) {
            if (r.equals(s) || r.endsWith("/" + s)) throw forbidden(rel, "this file holds secrets");
        }
        if (SECRET_EXT.contains(ext(r))) throw forbidden(rel, "key material is never readable");
        return p;
    }

    /** Resolves a client path for writing and enforces the write allowlist. */
    public Path resolveWrite(String rel) {
        Path p = resolve(rel);
        String r = relLower(p);
        String[] seg = r.split("/");
        if (seg.length < 3 || !seg[0].equals("plugins")) {
            throw forbidden(rel, "writes are allowed only under plugins/<plugin>/");
        }
        if (seg[1].equals("mmcp")) throw forbidden(rel, "MMCP's own files cannot be written");
        if (seg[1].equals("update")) throw forbidden(rel, "plugins/update/ installs plugins");
        String e = ext(r);
        if (SCRIPT_EXT.contains(e)) throw forbidden(rel, "executable or script content");
        if (!WRITE_EXT.contains(e)) throw forbidden(rel, "extension '." + e + "' is not in the write allowlist " + WRITE_EXT);
        for (String d : EXECUTABLE_DIRS) {
            if (r.startsWith(d + "/") || r.contains("/" + d + "/")) throw forbidden(rel, "scripts and datapacks are not writable");
        }
        resolveRead(rel); // never overwrite a secret file either
        return p;
    }

    private Path resolve(String rel) {
        if (rel == null || rel.isBlank()) throw ToolError.invalid("'path' is required");
        if (rel.indexOf('\0') >= 0) throw ToolError.invalid("invalid path");
        Path candidate = root.resolve(rel.replace('\\', '/')).normalize();
        if (!candidate.startsWith(root)) throw forbidden(rel, "outside the server directory");
        // Resolve symlinks on the deepest existing ancestor.
        Path existing = candidate;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.getParent();
        if (existing != null) {
            try {
                Path real = existing.toRealPath();
                if (!real.startsWith(root)) throw forbidden(rel, "resolves outside the server directory");
                candidate = real.resolve(existing.relativize(candidate)).normalize();
            } catch (IOException e) {
                throw forbidden(rel, "cannot resolve path");
            }
        }
        return candidate;
    }

    public String relative(Path p) {
        return root.relativize(p).toString().replace('\\', '/');
    }

    private String relLower(Path p) {
        return relative(p).toLowerCase(Locale.ROOT);
    }

    private static String ext(String path) {
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        return dot > slash ? path.substring(dot + 1) : "";
    }

    /** A YAML block scalar indicator: the value is on the following, more indented lines. */
    private static final Pattern BLOCK_SCALAR = Pattern.compile("[|>][0-9+-]{0,3}");

    /**
     * Replaces the values of secret-looking keys, including YAML block scalars ({@code token: |} followed by indented
     * lines), whose lines are each replaced so line numbers stay the same.
     */
    public static String redact(String content) {
        String[] lines = content.split("\n", -1);
        int blockIndent = -1;
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int indent = line.length() - line.stripLeading().length();
            if (blockIndent >= 0) {
                if (line.isBlank() || indent > blockIndent) {
                    if (!line.isBlank()) {
                        lines[i] = line.substring(0, indent) + "<redacted>";
                        changed = true;
                    }
                    continue;
                }
                blockIndent = -1;
            }
            Matcher m = SECRET_KEY.matcher(line);
            if (m.matches() && BLOCK_SCALAR.matcher(m.group(3)).matches()) blockIndent = indent;
        }
        return redactInline(changed ? String.join("\n", lines) : content);
    }

    private static String redactInline(String content) {
        Matcher m = SECRET_KEY.matcher(content);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String value = m.group(3);
            String replacement = value.isEmpty() || value.equals("''") || value.equals("\"\"") ? m.group(0)
                    : m.group(1) + "<redacted>";
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static ToolError forbidden(String rel, String why) {
        return new ToolError(ErrorCode.FORBIDDEN, "'" + rel + "': " + why);
    }
}
