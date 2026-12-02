package net.angw.mmcp.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ControlTest {
    @TempDir
    Path dir;

    @Test
    void agentSwitchAndPausePersistIndependently() {
        Control c = new Control(dir, Logger.getAnonymousLogger());
        assertTrue(c.agentOn(), "on by default");
        c.setAgentOn(false);
        c.setPaused(true);
        Control again = new Control(dir, Logger.getAnonymousLogger());
        assertFalse(again.agentOn());
        assertTrue(again.paused());
        again.setPaused(false);
        assertFalse(new Control(dir, Logger.getAnonymousLogger()).agentOn(), "unpausing keeps the agent off");
    }
}
