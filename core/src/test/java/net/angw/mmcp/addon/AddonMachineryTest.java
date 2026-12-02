package net.angw.mmcp.addon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import net.angw.mmcp.api.Backups;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.MmcpApi;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.core.BackupStore;
import net.angw.mmcp.core.CommandPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AddonMachineryTest {

    @Test
    void apiVersionHandshake() {
        assertNull(AddonHost.refusal(MmcpApi.VERSION));
        assertNull(AddonHost.refusal(MmcpApi.MAJOR + ".0"));
        assertTrue(AddonHost.refusal((MmcpApi.MAJOR + 1) + ".0").contains("major versions must match"));
        assertTrue(AddonHost.refusal(MmcpApi.MAJOR + "." + (MmcpApi.MINOR + 1)).contains("update MMCP"));
        assertTrue(AddonHost.refusal("one").contains("not MAJOR.MINOR"));
        assertTrue(AddonHost.refusal((String) null).contains("not MAJOR.MINOR"));
        assertTrue(AddonHost.ID.matcher("citizens").matches());
        assertFalse(AddonHost.ID.matcher("Citizens").matches());
        assertFalse(AddonHost.ID.matcher("addon:x").matches());
    }

    @Test
    void deferredCommandsNeedTheAllowlistWhenRunAsServer() {
        CommandPolicy p = new CommandPolicy(false, Set.of("op", "stop"), Set.of("say", "give"));
        assertTrue(p.checkDeferred("warp spawn", false).allowed(), "as the player: blocklist rules only");
        assertFalse(p.checkDeferred("op Steve", false).allowed());
        assertFalse(p.checkDeferred("lp user x permission set *", true).allowed(), "as server: not on the allowlist");
        assertTrue(p.checkDeferred("give <p> bread 1", true).allowed());
        assertFalse(p.checkDeferred("execute as @a run lp user x parent add admin", true).allowed(), "execute chains are followed");
        assertFalse(p.checkDeferred("say hi\nop Steve", true).allowed(), "multi-line");
    }

    @Test
    void commandsRunOnlyFromAdminTools() {
        AddonServicesImpl.CommandsImpl cmds = new AddonServicesImpl.CommandsImpl(null);
        CallContext write = new CallContext("s", "t", Effect.ADMIN, "c", CallContext.Progress.NONE).forTool(Effect.WRITE);
        ToolError e = assertThrows(ToolError.class, () -> cmds.run(write, "say hi"));
        assertEquals(ErrorCode.FORBIDDEN, e.code());
        ToolError none = assertThrows(ToolError.class, () -> cmds.run(new CallContext("s", "t", Effect.ADMIN, "c", null), "say hi"));
        assertEquals(ErrorCode.FORBIDDEN, none.code(), "outside a tool call");
    }

    @Test
    void backupsSaveDedupeRestoreAndPrune(@TempDir Path server) throws Exception {
        Path saves = server.resolve("plugins/Citizens/saves.yml");
        Files.createDirectories(saves.getParent());
        Files.writeString(saves, "npc: one\n");
        BackupStore store = new BackupStore(server, server.resolve("plugins/MMCP/backups"), "citizens", () -> 2);

        Backups.Backup b1 = store.save("first", List.of("plugins/Citizens/saves.yml", "plugins/Citizens/shops.yml"));
        assertEquals(List.of("plugins/Citizens/saves.yml"), b1.files());
        assertEquals(List.of("plugins/Citizens/shops.yml"), b1.missing());
        assertEquals(b1.id(), store.save("again", List.of("plugins/Citizens/saves.yml", "plugins/Citizens/shops.yml")).id(),
                "unchanged files are not stored again");

        Files.writeString(saves, "npc: two\n");
        Files.writeString(server.resolve("plugins/Citizens/shops.yml"), "shop: x\n");
        Backups.Backup b2 = store.save("second", List.of("plugins/Citizens/saves.yml", "plugins/Citizens/shops.yml"));
        assertFalse(b1.id().equals(b2.id()));
        assertEquals(List.of(b2.id(), b1.id()), store.list().stream().map(Backups.Backup::id).toList());

        store.restore(b1, "plugins/Citizens/saves.yml");
        assertEquals("npc: one\n", Files.readString(saves));
        store.restore(b1, "plugins/Citizens/shops.yml");
        assertFalse(Files.exists(server.resolve("plugins/Citizens/shops.yml")), "a file missing at backup time is removed");

        Files.writeString(saves, "npc: three\n");
        store.save("third", List.of("plugins/Citizens/saves.yml"));
        assertEquals(2, store.list().size(), "keep = 2");
        assertTrue(store.get(b1.id()).isEmpty(), "the oldest was pruned");

        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(ToolError.class, () -> store.save("x", List.of("../outside.yml"))).code());
        assertEquals(ErrorCode.INVALID_ARGUMENT, assertThrows(ToolError.class, () -> store.save("x", List.of("/etc/passwd"))).code());
    }

    @Test
    void backupsRefuseSymlinksOutOfTheServer(@TempDir Path tmp) throws Exception {
        Path server = tmp.resolve("server");
        Path outside = tmp.resolve("outside");
        Files.createDirectories(server.resolve("plugins"));
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("secret.txt"), "x");
        Files.createSymbolicLink(server.resolve("plugins/link"), outside);
        BackupStore store = new BackupStore(server, server.resolve("plugins/MMCP/backups"), "a", () -> 5);
        assertEquals(ErrorCode.INVALID_ARGUMENT,
                assertThrows(ToolError.class, () -> store.save("x", List.of("plugins/link/secret.txt"))).code());
    }
}
