package net.angw.mmcp.api;

import java.util.List;

/**
 * An addon's own settings: {@code config.yml} in its plugin's data folder. On the first start MMCP writes the
 * addon jar's bundled {@code config.yml} there (with its comments); later releases' new keys are added the same way
 * MMCP's own config is upgraded (values kept, old file backed up as {@code config.yml.bak-<time>}). The file is read
 * again on {@code /mmcp reload}, so read settings when they are used rather than caching them in {@code enable}.
 *
 * <p>Every getter takes the default to use when the key is missing or has the wrong type; the numeric ones also
 * take the allowed range and clamp to it, so a mistyped value can never turn a limit off. Thread-safe.
 *
 * @since API 1.4
 */
public interface AddonConfig {

    /** Whether the key is set in the file or in the bundled defaults. */
    boolean contains(String path);

    boolean getBoolean(String path, boolean def);

    /** {@code def} when missing; trimmed; an empty value is returned as is. */
    String getString(String path, String def);

    /** The value clamped to {@code [min, max]}; {@code def} when missing or not a number. */
    int getInt(String path, int def, int min, int max);

    /** The value clamped to {@code [min, max]}; {@code def} when missing or not a number. */
    long getLong(String path, long def, long min, long max);

    /** The value clamped to {@code [min, max]}; {@code def} when missing or not a number (NaN counts as missing). */
    double getDouble(String path, double def, double min, double max);

    /** Trimmed, blank entries dropped; {@code def} when the key is missing or not a list. */
    List<String> getStringList(String path, List<String> def);

    /** The keys directly under {@code path} ("" = the top level), in file order; empty when it is not a section. */
    List<String> keys(String path);
}
