package net.angw.mmcp.core;

import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.CallContext;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import net.angw.mmcp.MmcpConfig;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolRegistryTest {
    @TempDir
    Path dir;
    ToolRegistry reg;
    Control control;
    AtomicReference<MmcpConfig> cfg = new AtomicReference<>();
    AuditLog audit;

    static MmcpConfig config(String maxEffect, List<String> disabledTools) {
        YamlConfiguration y = new YamlConfiguration();
        y.set("security.max-effect", maxEffect);
        y.set("disabled-tools", disabledTools);
        return MmcpConfig.from(y);
    }

    static ToolDef tool(String name, Effect e) {
        return ToolDef.builder(name).description("t").effect(e).handler((a, c) -> ToolResult.ok("ran"));
    }

    static CallContext ctx(Effect scope) {
        return new CallContext("s", "t", scope, "test", CallContext.Progress.NONE);
    }

    @BeforeEach
    void setUp() {
        cfg.set(config("WRITE", List.of()));
        control = new Control(dir, Logger.getAnonymousLogger());
        audit = new AuditLog(dir.resolve("audit"), Logger.getAnonymousLogger());
        reg = new ToolRegistry(cfg::get, control, new MainThread(null, 1000), audit, Logger.getAnonymousLogger());
        reg.registerAll(List.of(tool("r", Effect.READ), tool("w", Effect.WRITE), tool("d", Effect.DESTRUCTIVE), tool("a", Effect.ADMIN)));
    }

    /** The audit writer is asynchronous: close it so the temp dir can be deleted. */
    @AfterEach
    void tearDown() {
        audit.close();
    }

    private ErrorCode call(String name, Effect scope) {
        ToolRegistry.Outcome o = reg.call(name, Map.of(), ctx(scope));
        return o.error() == null ? null : o.error().code();
    }

    @Test
    void maxEffectIsEnforcedAtCallTime() {
        assertNull(call("r", Effect.ADMIN));
        assertNull(call("w", Effect.ADMIN));
        assertEquals(ErrorCode.TIER_DENIED, call("d", Effect.ADMIN));
        assertEquals(ErrorCode.TIER_DENIED, call("a", Effect.ADMIN));
        cfg.set(config("ADMIN", List.of()));
        assertNull(call("a", Effect.ADMIN));
    }

    @Test
    void tokenScopeIsEnforcedAtCallTime() {
        assertNull(call("r", Effect.READ));
        assertEquals(ErrorCode.TIER_DENIED, call("w", Effect.READ));
    }

    @Test
    void visibilityMatchesEnforcement() {
        ToolDef w = reg.all().stream().filter(t -> t.name().equals("w")).findFirst().orElseThrow();
        assertTrue(reg.visible(w, Effect.ADMIN));
        assertFalse(reg.visible(w, Effect.READ));
    }

    @Test
    void disabledToolsAreRefused() {
        cfg.set(config("ADMIN", List.of("w")));
        assertEquals(ErrorCode.TOOL_DISABLED, call("w", Effect.ADMIN));
    }

    @Test
    void pauseAllowsOnlyReads() {
        control.setPaused(true);
        assertNull(call("r", Effect.ADMIN));
        assertEquals(ErrorCode.PAUSED, call("w", Effect.ADMIN));
        control.setPaused(false);
        assertNull(call("w", Effect.ADMIN));
    }

    @Test
    void pauseStatePersists() {
        control.setPaused(true);
        assertTrue(new Control(dir, Logger.getAnonymousLogger()).paused());
    }

    @Test
    void linkageErrorBecomesPluginIncompatibleAndDegradesModule() {
        AtomicReference<String> degraded = new AtomicReference<>();
        reg.onDegraded((m, t) -> degraded.set(m));
        reg.registerAll(List.of(ToolDef.builder("boom").description("t").effect(Effect.READ).module("lp")
                .handler((a, c) -> { throw new NoSuchMethodError("gone()"); })));
        assertEquals(ErrorCode.PLUGIN_INCOMPATIBLE, call("boom", Effect.ADMIN));
        assertEquals("lp", degraded.get());
    }

    @Test
    void unknownToolAndInternalErrors() {
        assertEquals(ErrorCode.NOT_FOUND, call("nope", Effect.ADMIN));
        reg.registerAll(List.of(ToolDef.builder("npe").description("t").effect(Effect.READ)
                .handler((a, c) -> { throw new NullPointerException("x"); })));
        assertEquals(ErrorCode.INTERNAL, call("npe", Effect.ADMIN));
    }

    @Test
    void unregisterModuleRemovesItsTools() {
        reg.registerAll(List.of(ToolDef.builder("m1").description("t").effect(Effect.READ).module("m").handler((a, c) -> null)));
        assertEquals(1, reg.byModule("m").size());
        reg.unregisterModule("m");
        assertEquals(0, reg.byModule("m").size());
    }

    @Test
    void batchedChangesNotifyListenersOnce() {
        AtomicInteger notices = new AtomicInteger();
        reg.addListener(all -> notices.incrementAndGet());
        reg.batch(() -> {
            reg.registerAll(List.of(tool("x1", Effect.READ).withModule("m1")));
            reg.registerAll(List.of(tool("x2", Effect.READ).withModule("m2")));
            reg.unregisterModule("m1");
            assertEquals(0, notices.get(), "nothing is announced while the batch is open");
        });
        assertEquals(1, notices.get());
        reg.batch(() -> {});
        assertEquals(1, notices.get(), "a batch that changed nothing announces nothing");
    }

    @Test
    void rejectedCallsAreReportedWithoutRunningTheTool() {
        ToolRegistry.Outcome o = reg.reject("w", Map.of("x", 1), ctx(Effect.ADMIN), ToolError.invalid("x: must be a string"));
        assertEquals(ErrorCode.INVALID_ARGUMENT, o.error().code());
        assertNull(o.result());
    }
}
