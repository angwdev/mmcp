package net.angw.mmcp.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

class CommandPolicyTest {
    private final CommandPolicy block = new CommandPolicy(false,
            Set.of("stop", "restart", "reload", "rl", "op", "deop", "mmcp"), Set.of());
    private final CommandPolicy allow = new CommandPolicy(true, Set.of(), Set.of("say", "time", "execute"));

    @Test
    void normalizes() {
        assertEquals("time set day", CommandPolicy.normalize("  //time   set\tday "));
    }

    @Test
    void blocksRootsWithAndWithoutNamespace() {
        assertFalse(block.check("stop").allowed());
        assertFalse(block.check("/STOP").allowed());
        assertFalse(block.check("minecraft:stop").allowed());
        assertFalse(block.check("bukkit:rl").allowed());
        assertFalse(block.check("op Steve").allowed());
        assertTrue(block.check("say hi").allowed());
        assertTrue(block.check("stopwatch create x").allowed(), "prefix of a blocked root is not the root");
    }

    @Test
    void unwrapsExecuteRun() {
        assertFalse(block.check("execute as @a run op @s").allowed());
        assertFalse(block.check("execute run execute at @p run minecraft:deop Steve").allowed());
        assertFalse(block.check("minecraft:execute if entity @a run stop").allowed());
        assertTrue(block.check("execute as @a run say hi").allowed());
    }

    @Test
    void checksEveryPossibleRunSplit() {
        // "run" appearing earlier as an argument must not hide a later real target.
        assertFalse(block.check("execute as @a[tag=run] run reload").allowed());
    }

    @Test
    void unwrapsReturnRun() {
        assertFalse(block.check("return run op Steve").allowed());
        assertFalse(block.check("minecraft:return run stop").allowed());
        assertFalse(block.check("execute as @a run return run op @s").allowed());
        assertTrue(block.check("return run say hi").allowed());
        assertFalse(allow.check("return run say hi").allowed(), "'return' itself is not on the allowlist");
    }

    @Test
    void deepNestingIsCheckedToTheEndAndQuickly() {
        // 60 levels: the old depth cap let the innermost command through, and the walk grew exponentially.
        String deep = "execute run ".repeat(60);
        long t0 = System.nanoTime();
        assertFalse(block.check(deep + "stop").allowed());
        assertTrue(block.check(deep + "say hi").allowed());
        assertTrue(System.nanoTime() - t0 < 2_000_000_000L, "nested execute chains must not blow up");
    }

    @Test
    void allowlistIsStrict() {
        assertTrue(allow.check("say hello").allowed());
        assertFalse(allow.check("give @p diamond").allowed());
        assertTrue(allow.check("execute as @a run say hi").allowed());
        assertFalse(allow.check("execute as @a run give @s diamond").allowed());
    }

    @Test
    void rejectsEmptyAndMultiline() {
        assertFalse(block.check("   ").allowed());
        assertFalse(block.check("/").allowed());
    }

    @Test
    void refusesMultiLineCommands() {
        assertFalse(block.check("say hi\nop Steve").allowed(), "a second line must not ride along as arguments");
        assertFalse(block.check("say hi\rstop").allowed());
    }
}
