package net.angw.mmcp.addon;

import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** MMCP's logger with a {@code [<module>]} prefix, for a module packed into MMCP.jar (an addon has its plugin's). */
final class ModuleLogger extends Logger {
    private final String prefix;

    ModuleLogger(Logger parent, String id) {
        super(parent.getName() + "." + id, null);
        setParent(parent);
        setUseParentHandlers(true);
        this.prefix = "[" + id + "] ";
    }

    @Override
    public void log(LogRecord r) {
        r.setMessage(prefix + r.getMessage());
        super.log(r);
    }
}
