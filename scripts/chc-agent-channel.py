#!/usr/bin/env python3
"""Add the MMCP 'agent' channel to a ChatControl settings.yml (after 'standard') and write formats/agent-chat.yml.
Usage (on the host, as root for a Pterodactyl volume): chc-agent-channel.py <plugins/ChatControl dir> [--enable-channels].
Idempotent: a second run changes nothing. Everything is checked before the first write; settings.yml is backed up,
then replaced in one step (temporary file + rename) with its owner and mode kept. Restart the server afterwards (not
/chc reload under an MMCP older than config layout 5)."""
import os
import re
import shutil
import stat
import sys
import time

CHANNEL = [
    "    # MMCP: players talk to the agent here (/ch join agent write). MMCP makes each line private",
    "    # (only the writer sees it) and answers in the channel. Keep it after 'standard'.",
    "    agent:",
    "      Format: agent-chat",
    "      Format_Spy: none",
    "      Format_Console: '[agent] {player}: {message}'",
    "      Message_Delay: 3 seconds",
]

FORMAT = """# -----------------------------------------------------------------------------------------
# The MMCP agent channel: players talk to the in-game agent here. MMCP shows each line only to
# the player who wrote it, and the agent answers them in the same channel.
#
# See chat.yml for documentation on all available options in the "Parts" section.
# -----------------------------------------------------------------------------------------

# If true, each section in Parts will begin on a new line automatically.
New_Line_Per_Part: false

# The parts of this format.
Parts:

  # [agent] tag; click it to go back to normal chat.
  channel:
    Message: "<dark_gray>[<dark_aqua>agent</dark_aqua>]</dark_gray> "
    Hover:
      - "<gray>Only you and the agent see this channel."
      - "<gray>Click to go back to normal chat."
    Run_Command: "/channel join standard write"

  player-name:
    Message: "<white>{player_name}</white>"

  message:
    Message: "<gray>: <white>{message}"
"""

USAGE = "usage: chc-agent-channel.py <plugins/ChatControl dir> [--enable-channels]"


def fail(message, code=1):
    print("chc-agent-channel: " + message, file=sys.stderr)
    sys.exit(code)


def is_key(line, indent, name):
    """True for the line '<indent spaces><name>:' (a comment may follow)."""
    return re.match(r"^ {%d}%s:\s*(#.*)?$" % (indent, re.escape(name)), line.rstrip("\r")) is not None


def indent_of(line):
    return len(line) - len(line.lstrip(" "))


def is_content(line):
    """A line that holds YAML (not blank, not only a comment)."""
    s = line.strip()
    return s != "" and not s.startswith("#")


def block_end(lines, start, indent, limit):
    """The index after the block opened by lines[start] (a key at `indent`): the next content line indented no deeper."""
    for i in range(start + 1, limit):
        if is_content(lines[i]) and indent_of(lines[i]) <= indent:
            return i
    return limit


def write_replacing(path, text, uid, gid, mode):
    """Writes `text` to a temporary file beside `path` and renames it over `path`: a failure leaves `path` as it was."""
    tmp = path + ".mmcp-tmp"
    try:
        with open(tmp, "w", encoding="utf-8", newline="") as f:
            f.write(text)
            f.flush()
            os.fsync(f.fileno())
        os.chown(tmp, uid, gid)
        os.chmod(tmp, mode)
        os.replace(tmp, path)
    except BaseException:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise


def main(argv):
    flags = [a for a in argv if a.startswith("--")]
    dirs = [a for a in argv if not a.startswith("--")]
    unknown = [f for f in flags if f != "--enable-channels"]
    if unknown:
        fail("unknown option %s\n%s" % (unknown[0], USAGE), 2)
    if len(dirs) != 1:
        fail(("missing the ChatControl folder" if not dirs else "more than one folder given") + "\n" + USAGE, 2)
    d = dirs[0]
    enable = "--enable-channels" in flags

    # ---- checks: nothing is written until all of them passed ----
    settings = os.path.join(d, "settings.yml")
    formats = os.path.join(d, "formats")
    fmt = os.path.join(formats, "agent-chat.yml")
    template = os.path.join(formats, "chat.yml")
    if not os.path.isdir(d):
        fail("not a folder: %s" % d)
    if not os.path.isfile(settings):
        fail("no settings.yml in %s (is this plugins/ChatControl?)" % d)
    write_format = not os.path.exists(fmt)
    if write_format:
        if not os.path.isdir(formats):
            fail("no formats/ folder in %s" % d)
        if not os.path.isfile(template):
            fail("formats/chat.yml not found: the new formats/agent-chat.yml takes its owner from it")

    with open(settings, encoding="utf-8", newline="") as f:
        text = f.read()
    eol = "\r" if "\r\n" in text else ""
    lines = text.split("\n")

    starts = [i for i, l in enumerate(lines) if is_key(l, 0, "Channels")]
    if len(starts) != 1:
        fail("settings.yml has %s top-level 'Channels:' section" % ("no" if not starts else "more than one"))
    start = starts[0]
    end = block_end(lines, start, 0, len(lines))

    enabled_at = None
    if enable:
        enabled_at = next((i for i in range(start + 1, end) if re.match(r"^  Enabled:", lines[i])), None)
        if enabled_at is None:
            fail("no 'Enabled:' key under 'Channels:' in settings.yml")

    lst = next((i for i in range(start + 1, end) if is_key(lines[i], 2, "List")), None)
    if lst is None:
        fail("no 'List:' key under 'Channels:' in settings.yml")
    lst_end = block_end(lines, lst, 2, end)

    has_agent = any(is_key(lines[i], 4, "agent") for i in range(lst + 1, lst_end))
    insert_at = None
    if not has_agent:
        std = next((i for i in range(lst + 1, lst_end) if is_key(lines[i], 4, "standard")), None)
        if std is None:
            fail("no 'standard:' channel under 'Channels.List:' in settings.yml (the agent channel goes after it)")
        std_end = block_end(lines, std, 4, lst_end)
        # After the last line of the standard channel itself: blank lines and comments inside it do not end it, and
        # the ones after it stay with whatever follows.
        last = std
        for i in range(std + 1, std_end):
            if is_content(lines[i]) or (lines[i].strip() != "" and indent_of(lines[i]) > 4):
                last = i
        insert_at = last + 1

    # ---- changes (in memory) ----
    changed = False
    if enabled_at is not None:
        m = re.match(r"^  Enabled:\s*([^#\s]*)(\s*#.*)?\r?$", lines[enabled_at])
        if m is None or m.group(1) != "true":
            comment = m.group(2) if m is not None and m.group(2) else ""
            lines[enabled_at] = "  Enabled: true" + comment + eol
            changed = True
    if insert_at is not None:
        lines[insert_at:insert_at] = [c + eol for c in CHANNEL]
        changed = True
        print("added channel 'agent' at line", insert_at + 1)
    else:
        print("channel 'agent' already present")

    # ---- writes: the format first, so settings.yml never names a format that is not there ----
    if write_format:
        st = os.stat(template)
        write_replacing(fmt, FORMAT, st.st_uid, st.st_gid, 0o644)
        print("wrote", fmt)
    else:
        print("formats/agent-chat.yml already present")

    if changed:
        st = os.stat(settings)
        backup = settings + ".bak-mmcp-" + time.strftime("%Y%m%d-%H%M%S")
        shutil.copy2(settings, backup)
        write_replacing(settings, "\n".join(lines), st.st_uid, st.st_gid, stat.S_IMODE(st.st_mode))
        print("backup:", backup)
    else:
        print("settings.yml unchanged")


if __name__ == "__main__":
    main(sys.argv[1:])
