package net.angw.mmcp.api;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Snapshots of server files taken before an addon changes them, under {@code plugins/MMCP/backups/<addon>/<id>/}.
 * Paths are relative to the server directory (e.g. {@code plugins/Citizens/saves.yml}) and must stay inside it.
 * A snapshot identical to the newest one is not stored again; the newest {@code backups.keep} per addon are kept.
 */
public interface Backups {

    /**
     * @param id    sortable id, e.g. {@code 20261201-001530-123}
     * @param label what the change was about, e.g. {@code npc_shop 12}
     * @param files server-relative paths in the snapshot (a file that did not exist is listed in {@code missing})
     */
    record Backup(String id, String label, Instant time, List<String> files, List<String> missing) {}

    /** Copies {@code files} (server-relative) into a new snapshot. A missing file is recorded as missing. */
    Backup save(String label, List<String> files) throws IOException;

    /** Newest first. */
    List<Backup> list();

    Optional<Backup> get(String id);

    /** Where a file of the snapshot is stored, to read from; null if the snapshot does not hold it. */
    Path file(Backup backup, String file);

    /** Copies one file of the snapshot back to its place (atomic replace); a file recorded as missing is deleted. */
    void restore(Backup backup, String file) throws IOException;
}
