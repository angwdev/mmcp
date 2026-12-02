package net.angw.mmcp.core;

import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ErrorCode;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PathSandboxTest {
    @TempDir
    Path root;
    @TempDir
    Path outside;
    PathSandbox sb;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(root.resolve("plugins/Essentials"));
        Files.createDirectories(root.resolve("plugins/MMCP"));
        Files.createDirectories(root.resolve("plugins/Denizen/scripts"));
        Files.writeString(root.resolve("server.properties"), "motd=x\n");
        Files.writeString(outside.resolve("evil.yml"), "x: 1\n");
        Files.createSymbolicLink(root.resolve("plugins/Essentials/link.yml"), outside.resolve("evil.yml"));
        Files.createSymbolicLink(root.resolve("plugins/linkdir"), outside);
        sb = new PathSandbox(root);
    }

    private static ErrorCode code(Runnable r) {
        try {
            r.run();
            return null;
        } catch (ToolError e) {
            return e.code();
        }
    }

    @Test
    void readsInsideRoot() {
        assertDoesNotThrow(() -> sb.resolveRead("server.properties"));
        assertDoesNotThrow(() -> sb.resolveRead("plugins/Essentials/config.yml"));
    }

    @Test
    void refusesTraversalAndSymlinkEscape() {
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveRead("../etc/passwd")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveRead("plugins/../../x")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveRead("plugins/Essentials/link.yml")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveWrite("plugins/linkdir/new.yml")));
    }

    @Test
    void refusesSecretFiles() {
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveRead("forwarding.secret")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveRead("plugins/Denizen/secrets.secret")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveRead("plugins/MMCP/token.txt")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveRead("plugins/MMCP/tokens.yml")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveRead("plugins/floodgate/key.pem")));
    }

    @Test
    void writeAllowlist() {
        assertDoesNotThrow(() -> sb.resolveWrite("plugins/Essentials/config.yml"));
        assertDoesNotThrow(() -> sb.resolveWrite("plugins/Essentials/sub/dir/messages.properties"));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveWrite("server.properties")), "root-level files");
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveWrite("plugins/x.yml")), "plugins root");
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveWrite("plugins/Foo.jar")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveWrite("plugins/update/Foo.yml")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveWrite("plugins/MMCP/config.yml")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveWrite("plugins/Denizen/scripts/a.yml")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveWrite("plugins/Skript/scripts/a.sk")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveWrite("plugins/Foo/run.sh")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveWrite("plugins/Foo/data.bin")));
        assertEquals(ErrorCode.FORBIDDEN, code(() -> sb.resolveWrite("world/datapacks/x/pack.json")));
    }

    @Test
    void redactsSecretLookingKeys() {
        String in = """
                storage:
                  password: hunter2
                  username: bob
                api-key: "abc"
                discord_webhook_url: https://x
                empty-token: ''
                proxies.velocity.secret=s3cr3t
                motd: hello
                """;
        String out = PathSandbox.redact(in);
        assertFalse(out.contains("hunter2"));
        assertFalse(out.contains("abc"));
        assertFalse(out.contains("https://x"));
        assertFalse(out.contains("s3cr3t"));
        assertTrue(out.contains("username: bob"));
        assertTrue(out.contains("motd: hello"));
        assertTrue(out.contains("empty-token: ''"));
    }

    @Test
    void redactsYamlBlockScalarSecrets() {
        String in = "a: 1\ntoken: |\n  line-one-secret\n  line-two-secret\n\nb: 2\npassword: >-\n    folded-secret\nc: 3";
        String out = PathSandbox.redact(in);
        assertFalse(out.contains("secret"), out);
        assertTrue(out.contains("b: 2") && out.contains("c: 3") && out.contains("a: 1"), out);
        assertEquals(in.split("\n", -1).length, out.split("\n", -1).length, "line numbers stay the same");
    }
}
