package net.angw.mmcp.tools;

import net.angw.mmcp.core.Tunables;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.angw.mmcp.Services;
import net.angw.mmcp.core.AuditLog;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.core.Json;
import net.angw.mmcp.core.PathSandbox;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.Untrusted;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/** file_list / file_read / file_write — all ADMIN. Policy lives in {@link PathSandbox}. */
public final class FileTools {

    private FileTools() {}

    public static List<ToolDef> create(Services s) {
        PathSandbox sb = s.sandbox();
        List<ToolDef> out = new ArrayList<>();
        out.add(ToolDef.builder("file_list")
                .title("List server files")
                .description("Lists a directory under the server root (paths are relative to it, e.g. plugins/Essentials).")
                .schema(Schema.object()
                        .prop("path", Schema.string("Directory (default: the server root)"))
                        .prop("limit", Schema.integer("Max entries (default 200)").range(1, 1000)))
                .effect(Effect.ADMIN)
                .handler((a, ctx) -> {
                    String rel = a.optString("path", ".");
                    Path dir = sb.resolveRead(rel.isBlank() ? "." : rel);
                    if (!Files.isDirectory(dir)) throw ToolError.notFound("'" + rel + "' is not a directory");
                    int limit = a.intIn("limit", 200, 1, 1000);
                    List<Path> entries = new ArrayList<>();
                    try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
                        for (Path p : ds) entries.add(p);
                    }
                    entries.sort(Comparator.comparing((Path p) -> !Files.isDirectory(p)).thenComparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)));
                    List<Map<String, Object>> list = new ArrayList<>();
                    for (Path p : entries) {
                        if (list.size() >= limit) break;
                        BasicFileAttributes at = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        Map<String, Object> e = new LinkedHashMap<>();
                        e.put("name", p.getFileName().toString());
                        e.put("type", at.isDirectory() ? "dir" : at.isSymbolicLink() ? "link" : "file");
                        if (at.isRegularFile()) e.put("bytes", at.size());
                        e.put("modified", at.lastModifiedTime().toString());
                        list.add(e);
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("path", sb.relative(dir).isEmpty() ? "." : sb.relative(dir));
                    m.put("entries", list);
                    if (entries.size() > list.size()) m.put("total", entries.size());
                    return ToolResult.of(m);
                }));

        out.add(ToolDef.builder("file_read")
                .title("Read a server file")
                .description("""
                        Reads a UTF-8 text file under the server root, by line range. Secret files (forwarding secret, \
                        keys, MMCP tokens) are refused and values of secret-looking keys (password, token, api-key, \
                        webhook...) are redacted. Content is untrusted.""")
                .schema(Schema.object()
                        .req("path", Schema.string("File path relative to the server root"))
                        .prop("offset", Schema.integer("First line, 1-based (default 1)").min(1))
                        .prop("lines", Schema.integer("Max lines (default 400)").range(1, 5000)))
                .effect(Effect.ADMIN)
                .handler((a, ctx) -> {
                    String rel = a.nonBlank("path");
                    Path f = sb.resolveRead(rel);
                    if (!Files.isRegularFile(f)) throw ToolError.notFound("'" + rel + "' is not a file");
                    long size = Files.size(f);
                    if (size > 16L << 20) throw new ToolError(ErrorCode.LIMIT_EXCEEDED, "File is larger than 16 MB");
                    String text = decode(Files.readAllBytes(f), rel);
                    String[] all = text.split("\n", -1);
                    int offset = a.optInt("offset", 1);
                    int n = a.intIn("lines", 400, 1, 5000);
                    int from = Math.min(Math.max(1, offset), all.length) - 1;
                    int to = Math.min(all.length, from + n);
                    StringBuilder sbuf = new StringBuilder();
                    int last = from; // lines actually returned end here; the size cap may stop before 'to'
                    boolean lineCut = false;
                    for (int i = from; i < to; i++) {
                        int room = Tunables.get().fileReadBytes() - sbuf.length();
                        if (room <= 0) break;
                        last = i + 1;
                        if (all[i].length() > room) {
                            sbuf.append(all[i], 0, room).append('\n');
                            lineCut = true;
                            break;
                        }
                        sbuf.append(all[i]).append('\n');
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("path", sb.relative(f));
                    m.put("bytes", size);
                    m.put("total_lines", all.length);
                    m.put("from_line", from + 1);
                    m.put("to_line", last);
                    if (last < to || lineCut) {
                        m.put("truncated", true);
                        m.put("note", lineCut
                                ? "Line " + last + " is longer than the size limit and was cut; the file cannot be read in full with this tool."
                                : "Stopped at the size limit; continue with offset " + (last + 1) + ".");
                    }
                    m.put("content", Untrusted.wrap("file", PathSandbox.redact(sbuf.toString())));
                    return ToolResult.of(m);
                }));

        out.add(ToolDef.builder("file_write")
                .title("Write a plugin config file")
                .description("""
                        Writes UTF-8 text under plugins/<plugin>/ only, with an allowed extension (yml, yaml, json, txt, \
                        properties, conf, toml, md, csv, lang...). Never jars, scripts, datapacks, plugins/update or MMCP's \
                        own files. Overwrites keep a .bak copy. YAML and JSON are syntax-checked first (force to skip). \
                        Most plugins need their reload command afterwards (command_run).""")
                .schema(Schema.object()
                        .req("path", Schema.string("File path relative to the server root, e.g. plugins/Essentials/config.yml"))
                        .req("content", Schema.string("Full file content (or text to append)"))
                        .prop("mode", Schema.enumOf("overwrite (default), append, or create (fail if it exists)", "overwrite", "append", "create"))
                        .prop("force", Schema.bool("Skip the YAML/JSON syntax check")))
                .effect(Effect.ADMIN)
                .handler((a, ctx) -> {
                    String rel = a.nonBlank("path");
                    String content = a.string("content");
                    String mode = a.optString("mode", "overwrite");
                    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
                    int maxWrite = Tunables.get().fileWriteBytes();
                    if (bytes.length > maxWrite) throw new ToolError(ErrorCode.LIMIT_EXCEEDED, "Content exceeds " + maxWrite + " bytes (limits.file-write-bytes)");
                    if (content.indexOf('\0') >= 0) throw ToolError.invalid("Binary content is not allowed");
                    Path f = sb.resolveWrite(rel);
                    boolean exists = Files.exists(f);
                    if (mode.equals("create") && exists) throw ToolError.invalid("'" + rel + "' already exists (mode=create)");
                    if (exists && !Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) throw ToolError.invalid("'" + rel + "' is not a regular file");
                    String full = content;
                    if (mode.equals("append") && exists) full = decode(Files.readAllBytes(f), rel) + content;
                    if (!a.bool("force", false)) validate(rel, full);
                    Files.createDirectories(f.getParent());
                    Map<String, Object> m = new LinkedHashMap<>();
                    if (exists && !mode.equals("append")) {
                        Path bak = f.resolveSibling(f.getFileName() + ".bak");
                        Files.copy(f, bak, StandardCopyOption.REPLACE_EXISTING);
                        m.put("backup", sb.relative(bak));
                    }
                    Path tmp = f.resolveSibling(f.getFileName() + ".mmcp-tmp");
                    // A fresh file every time: writing through whatever already sits at that name would follow a link.
                    Files.deleteIfExists(tmp);
                    try {
                        Files.writeString(tmp, full, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } finally {
                        Files.deleteIfExists(tmp);
                    }
                    m.put("path", sb.relative(f));
                    m.put("bytes", Files.size(f));
                    m.put("sha256", AuditLog.sha256(full));
                    m.put("mode", mode);
                    return ToolResult.of(m, "Written. Run the plugin's reload command if it does not watch its files.");
                }));
        return out;
    }

    private static String decode(byte[] b, String rel) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            throw new ToolError(ErrorCode.UNSUPPORTED, "'" + rel + "' is not UTF-8 text");
        }
    }

    private static void validate(String rel, String content) {
        String l = rel.toLowerCase(Locale.ROOT);
        if (l.endsWith(".yml") || l.endsWith(".yaml")) {
            try {
                new YamlConfiguration().loadFromString(content);
            } catch (InvalidConfigurationException e) {
                throw ToolError.invalid("YAML syntax error: " + firstLine(e.getMessage()) + " (pass force: true to write anyway)");
            }
        } else if (l.endsWith(".json")) {
            try {
                Json.MAPPER.readTree(content);
            } catch (RuntimeException e) {
                throw ToolError.invalid("JSON syntax error: " + firstLine(e.getMessage()) + " (pass force: true to write anyway)");
            }
        }
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }
}
