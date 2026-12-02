package net.angw.mmcp.api;

import java.util.Locale;

/**
 * Safety tier of a tool. A tool has exactly one tier: the maximum of everything it can do.
 * READ never mutates and never returns secrets or PII beyond what an op sees in-game.
 */
public enum Effect {
    READ,
    WRITE,
    DESTRUCTIVE,
    ADMIN;

    public boolean atMost(Effect limit) {
        return ordinal() <= limit.ordinal();
    }

    public static Effect parse(String s, Effect fallback) {
        if (s == null) return fallback;
        try {
            return valueOf(s.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }
}
