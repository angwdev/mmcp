package net.angw.mmcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import net.angw.mmcp.api.Effect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TokenStoreTest {
    @TempDir
    Path dir;

    @Test
    void brokenFileIsRefusedNotTreatedAsEmpty() throws Exception {
        TokenStore t = new TokenStore(dir);
        String plain = t.create(Effect.ADMIN, false);
        String before = Files.readString(dir.resolve("tokens.yml"));
        Files.writeString(dir.resolve("tokens.yml"), before + "\n  : [unclosed\n");
        assertThrows(IOException.class, t::load);
        assertTrue(t.match(plain).isPresent(), "the tokens in memory stay when the file cannot be read");
    }

    @Test
    void badHashIsSkippedAndCounted() throws Exception {
        Files.writeString(dir.resolve("tokens.yml"), """
                tokens:
                  aa:
                    sha256: zz%s
                    scope: ADMIN
                """.formatted("0".repeat(62)));
        TokenStore t = new TokenStore(dir);
        t.load();
        assertTrue(t.isEmpty());
        assertEquals(1, t.skippedOnLoad());
    }

    @Test
    void createAndRevokeKeepMemoryAndDiskTogether() throws Exception {
        TokenStore t = new TokenStore(dir);
        String a = t.create(Effect.READ, false);
        String b = t.create(Effect.ADMIN, List.of("builder"), false);
        String idA = t.match(a).orElseThrow().id();
        assertTrue(t.revoke(idA));
        TokenStore again = new TokenStore(dir);
        again.load();
        assertEquals(1, again.list().size());
        assertTrue(again.match(b).isPresent());
        assertEquals(List.of("builder"), again.match(b).orElseThrow().roles());
    }
}
