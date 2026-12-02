package net.angw.mmcp.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import net.angw.mmcp.api.Effect;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

class PermissionsTest {

    private static Map<String, Permissions.Role> roles() throws Exception {
        YamlConfiguration y = new YamlConfiguration();
        y.loadFromString("""
                roles:
                  builder:
                    max-effect: WRITE
                    tools: [block_*, ei_*, "!ei_remove"]
                  moderator:
                    max-effect: ADMIN
                    tools: [player_*, command_run]
                    commands: [kick, mute]
                  everything:
                    max-effect: DESTRUCTIVE
                  root:
                    max-effect: ADMIN
                  "Bad Name!":
                    max-effect: ADMIN
                """);
        return Permissions.parse(y.getConfigurationSection("roles"), null);
    }

    @Test
    void parsesRolesAndSkipsBadNames() throws Exception {
        Map<String, Permissions.Role> r = roles();
        assertEquals(Set.of("builder", "moderator", "everything", "root"), r.keySet());
        assertEquals(Effect.WRITE, r.get("builder").maxEffect());
        assertNull(r.get("everything").tools(), "no tools list = every tool of the tier");
        assertNull(r.get("builder").commands(), "no commands list = the policy alone");
    }

    @Test
    void oneRoleLimitsToolsAndTier() throws Exception {
        Permissions.Grant g = Permissions.resolve(List.of("builder"), roles());
        assertTrue(g.hasRoles());
        assertEquals(Effect.WRITE, g.maxEffect());
        assertTrue(g.allowsTool("block_set", Effect.WRITE));
        assertTrue(g.allowsTool("ei_item", Effect.WRITE));
        assertFalse(g.allowsTool("ei_remove", Effect.DESTRUCTIVE));
        assertFalse(g.allowsTool("command_run", Effect.ADMIN));
    }

    @Test
    void severalRolesAddUp() throws Exception {
        Permissions.Grant g = Permissions.resolve(List.of("builder", "moderator"), roles());
        assertEquals(Effect.ADMIN, g.maxEffect(), "the highest tier");
        assertTrue(g.allowsTool("command_run", Effect.ADMIN));
        assertTrue(g.allowsTool("block_set", Effect.WRITE));
        // A "!" in one role does not veto another role's grant: ei_remove is still refused because no role grants it.
        assertFalse(g.allowsTool("ei_remove", Effect.DESTRUCTIVE));
        assertEquals(Set.of("kick", "mute"), g.commands(), "builder (WRITE) cannot run commands, so it does not lift the limit");
        // An ADMIN role without a commands list does lift it.
        Permissions.Grant open = Permissions.resolve(List.of("moderator", "root"), roles());
        assertNull(open.commands());
        Permissions.Grant all = Permissions.resolve(List.of("everything", "builder"), roles());
        assertTrue(all.allowsTool("anything_at_all", Effect.DESTRUCTIVE));
    }

    @Test
    void eachRoleGrantsOnlyUpToItsOwnTier() throws Exception {
        Permissions.Grant g = Permissions.resolve(List.of("builder", "moderator"), roles());
        // builder lists ei_* but is WRITE; moderator is ADMIN but does not list ei_*: nobody grants the ADMIN ei tool.
        assertFalse(g.allowsTool("ei_activator_commands", Effect.ADMIN));
        assertTrue(g.allowsTool("ei_activator", Effect.WRITE));
        assertTrue(g.offersToAgent("block_set", Effect.WRITE, List.of("agent_*")));
        assertFalse(g.offersToAgent("agent_goto", Effect.WRITE, List.of("agent_*")), "both roles list their own tools");
        Permissions.Grant e = Permissions.resolve(List.of("everything"), roles());
        assertTrue(e.offersToAgent("agent_goto", Effect.WRITE, List.of("agent_*")), "a role without tools keeps llm.tools");
        assertFalse(e.offersToAgent("block_set", Effect.WRITE, List.of("agent_*")));
    }

    @Test
    void deletedRoleFailsClosed() throws Exception {
        Permissions.Grant g = Permissions.resolve(List.of("gone"), roles());
        assertTrue(g.hasRoles());
        assertEquals(Effect.READ, g.maxEffect());
        assertFalse(g.allowsTool("player_list", Effect.READ));
        assertEquals(Permissions.Grant.NONE, Permissions.resolve(List.of(), roles()));
    }

    @Test
    void roleCommandsNarrowThePolicy() throws Exception {
        CommandPolicy p = new CommandPolicy(false, Set.of("op", "stop"), Set.of(), true);
        Permissions.Grant mod = Permissions.resolve(List.of("moderator"), roles());
        assertTrue(CommandPolicy.limit(p.check("kick Steve"), mod).allowed());
        assertTrue(CommandPolicy.limit(p.check("minecraft:kick Steve"), mod).allowed());
        assertFalse(CommandPolicy.limit(p.check("give Steve diamond"), mod).allowed());
        assertFalse(CommandPolicy.limit(p.check("execute as Steve run give Steve diamond"), mod).allowed(), "execute chains too");
        assertFalse(CommandPolicy.limit(p.check("op Steve"), mod).allowed(), "the policy still applies");
        assertTrue(CommandPolicy.limit(p.check("give Steve diamond"), Permissions.Grant.NONE).allowed());
    }

    @Test
    void storedLinesSameAsRun() {
        CommandPolicy same = new CommandPolicy(false, Set.of("op"), Set.of(), true);
        assertTrue(same.checkDeferred("give <p> diamond 1", true).allowed(), "blocklist mode: like command_run");
        assertFalse(same.checkDeferred("op <p>", true).allowed());
        CommandPolicy strict = new CommandPolicy(false, Set.of("op"), Set.of("say"), false);
        assertFalse(strict.checkDeferred("give <p> diamond 1", true).allowed(), "stored-lines: allowlist");
        assertTrue(strict.checkDeferred("say hi", true).allowed());
    }

    @Test
    void namesFromAList() {
        assertEquals(List.of("builder", "moderator"), Permissions.names("Builder, moderator builder"));
    }

    @Test
    void malformedListsGrantNothingAndOneWordIsAList() throws Exception {
        YamlConfiguration y = new YamlConfiguration();
        y.loadFromString("""
                roles:
                  scalar:
                    max-effect: ADMIN
                    tools: [command_run]
                    commands: kick
                  mapped:
                    max-effect: ADMIN
                    commands: {kick: true}
                """);
        Map<String, Permissions.Role> r = Permissions.parse(y.getConfigurationSection("roles"), null);
        assertEquals(Set.of("kick"), r.get("scalar").commands(), "a single word is a one-entry list");
        Permissions.Role bad = r.get("mapped");
        assertEquals(Effect.READ, bad.maxEffect(), "a malformed list must not mean 'no limit'");
        assertEquals(List.of(), bad.tools());
        assertEquals(Set.of(), bad.commands());
    }
}
