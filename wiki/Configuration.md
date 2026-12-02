# Configuration

Every setting in `plugins/MMCP/config.yml`. The bundled file has the same information as comments, with each
default and range. Run `/mmcp reload` after editing; settings marked "Restart" need a restart. A deleted setting
falls back to its default, and an out-of-range value is clamped. Module plugins keep their own settings in
`plugins/MMCP-<Name>/config.yml`, documented in [mmcp-modules](https://github.com/angwdev/mmcp-modules).

## config-version and upgrades

`config-version` records the layout of your file. Leave it alone.

When a newer MMCP starts, or on `/mmcp reload`, it adds missing keys with their comments and leaves your values
and extra keys alone. It first copies the old file to `config.yml.bak-<yyyyMMdd-HHmmss>`, and `/mmcp reload`
lists the added keys. A current file is never rewritten. Two upgrades also change a value you never touched:

| Layout | Change |
|---|---|
| 3 | An unchanged old default `llm.tools` becomes the new default (tasks no longer get `agent_spawn` / `agent_despawn`). |
| 8 | An unchanged `agent.memory.keep-turns: 30` goes up to `200`. |

Layouts by release: v0.1.0 = 8, v0.2.0 = 9, (next release) = 12.

If `config.yml` is not valid YAML at startup, MMCP starts with READ tools only and logs why. `/mmcp reload`
refuses a broken file and keeps the running settings.

## http

The MCP endpoint. Every `http.*` change needs a restart.

| Key | Default | Meaning |
|---|---|---|
| `bind` | `0.0.0.0` | Address Jetty listens on. `127.0.0.1` means this machine only. |
| `port` | `8765` | TCP port. The endpoint is `http://<bind>:<port>/mcp`. |
| `allowed-hosts` | `[]` | If not empty, the `Host` header must match an entry (`host` or `host:port`), otherwise HTTP 421. |
| `max-clients` | `4` | Concurrent MCP sessions. |
| `idle-minutes` | `30` | Idle sessions expire after this. |
| `max-request-bytes` | `1048576` | Largest request body. |
| `stale-session-seconds` | `120` | When all `max-clients` slots are taken, a new client may take the slot of a session that has been quiet this long (10-86400). |

## security

| Key | Default | Meaning |
|---|---|---|
| `max-effect` | `WRITE` | Highest tier any token may use: `READ`, `WRITE`, `DESTRUCTIVE` or `ADMIN`. An unknown value counts as `READ`. |
| `lockout-failures` | `5` | Bad tokens from one address within the window before a lockout. |
| `lockout-window-seconds` | `60` | The window. |
| `lockout-seconds` | `300` | How long the lockout lasts (HTTP 429). |
| `notify-ops` | `true` | Tell online ops (`mmcp.admin`) when a DESTRUCTIVE or ADMIN tool runs. |
| `confirm-ttl-seconds` | `120` | Lifetime of a DESTRUCTIVE tool's confirm token (min 10). |

See [Security and Roles](Security-and-Roles).

## disabled-modules, disabled-tools, disabled-addons

```yaml
disabled-modules: []      # e.g. [denizen, chatcontrol]
disabled-tools: []        # e.g. [command_run, file_write, player_moderate]
disabled-addons: []       # e.g. [example]
```

Ids: `agent` (the built-in body), the module plugins (`chatcontrol`, `chunky`, `citizens`,
`coreprotect`, `decentholograms`, `denizen`, `essentials`, `executableitems`, `floodgate`, `jobs`, `luckperms`,
`mcmmo`, `minepacks`, `mypet`, `placeholderapi`, `realisticseasons`, `sentinel`, `squaremap`, `tab`,
`unlimitednametags`, `vault`, `worldedit`, `worldguard`) and any other addon. `disabled-modules` and
`disabled-addons` both accept all of them; `mmcp_catalog` shows what is disabled.

## storage

The database for agent memory, conversations and the audit index.

| Key | Default | Meaning |
|---|---|---|
| `type` | `sqlite` | Only `sqlite` for now. Restart to change. |
| `file` | `mmcp.db` | Inside `plugins/MMCP`. Restart to change. |
| `audit-days` | `90` | Days of audit rows kept in the index (1-3650). The JSONL files stay. |
| `exchange-days` | `30` | Days of players' exchanges with the agent kept (1-3650). |

## backups

| Key | Default | Meaning |
|---|---|---|
| `keep` | `50` | Snapshots kept per module or addon in `plugins/MMCP/backups/<id>/` (1-10000). |

## timeouts, events, jobs

| Key | Default | Meaning |
|---|---|---|
| `timeouts.main-thread-ms` | `5000` | Longest wait for one hop to the server thread. |
| `timeouts.worker-threads` | `4` | Threads that run tool calls (1-64). Restart. |
| `events.buffer` | `4096` | Server events kept for `events_poll` / `events_wait` (256-1000000). Restart. |
| `jobs.default-wait-seconds` | `20` | How long a tool or `job_status` waits for a job when the client gives no `wait_seconds`. |
| `jobs.max-wait-seconds` | `60` | Longest `wait_seconds` a client may ask for (1-600). |
| `jobs.keep-finished-minutes` | `10` | How long finished jobs stay visible. |

## audit

| Key | Default | Meaning |
|---|---|---|
| `max-inline-chars` | `200` | Text arguments up to this length go into the log as they are; longer ones, or any with a line break, as a hash and a size. |
| `index-every-seconds` | `10` | How often new audit lines are copied into the index. Restart. |
| `prune-every-hours` | `6` | How often expired index rows are deleted. Restart. |

## commands

For `command_run` (ADMIN) and command lines tools store to run later.

| Key | Default | Meaning |
|---|---|---|
| `mode` | `blocklist` | `blocklist` runs everything except the listed roots (a guard against mistakes, not a boundary). `allowlist` runs only the listed roots (the hard boundary). Unknown values count as `allowlist`. |
| `blocklist` | `[stop, restart, reload, rl, op, deop, mmcp, ...]` | Blocked command roots, namespaced forms included. |
| `allowlist` | `[]` | Allowed roots in `allowlist` mode, and for `stored-lines: allowlist`. |
| `capture-ms` | `400` | How long to keep collecting output from commands that answer asynchronously. |
| `stored-lines` | `same-as-run` | Lines stored to run later as the server or with op (NPC click commands, item abilities). `same-as-run` checks them like `command_run`; `allowlist` requires every root on `allowlist`. Unknown values count as `allowlist`. |

## roles

Permission sets for tokens and players, none by default. See [Security and Roles](Security-and-Roles#roles).

```yaml
roles:
  builder:
    max-effect: WRITE
    tools: [block_*, world_get, entity_*, ei_*, "!ei_remove", npc_*]
  moderator:
    max-effect: ADMIN
    tools: [player_*, essentials_*, command_run]
    commands: [kick, mute, tempban, warn]
```

## limits

| Key | Default | Meaning |
|---|---|---|
| `block-set-max` | `64` | Blocks per `block_set` call. |
| `block-fill-max` | `32768` | Blocks per `block_fill` / `worldedit_apply` call. |
| `fill-blocks-per-tick` | `4096` | Blocks changed per tick while filling (min 64). |
| `scan-max-volume` | `262144` | Largest volume `block_scan` reads in one call (min 4096). |
| `locate-max-radius` | `3200` | (next release) How far `world_locate` searches for a structure or biome (64-30000). Points of interest stop at 256 blocks. |
| `destructive-per-minute` | `10` | DESTRUCTIVE calls allowed per minute, server-wide. |
| `file-read-bytes` | `524288` | Most bytes `file_read` returns. |
| `file-write-bytes` | `262144` | Most bytes `file_write` accepts. |
| `doc-chars` | `24000` | Longest page `docs_get` returns. |
| `knowledge-file-bytes` | `4194304` | Largest skill or doc file an addon jar may ship. |

## agent

The agent body and `/agent`; see [In-Game Agent](In-Game-Agent).

| Key | Default | Meaning |
|---|---|---|
| `geofence` | `{}` | One box per world, `[minX, minZ, maxX, maxZ]`. Empty means anywhere in loaded chunks. Once any box is set, worlds without one are off-limits. Also bounds teleports. |
| `reach` | `4.5` | How far a body reaches to break, place, use or hit. |
| `max-bodies` | `2` | Bodies at once (0 = none). |
| `auto-pickup` | `true` | (next release) Bodies pick up dropped items they walk over, except items owned by someone else and items they dropped themselves. |
| `riding-speed` | `1.0` | (next release) Speed multiplier for a ridden mount (0.2-3). |
| `body-tick` | `2` | Server ticks between two body steps (1-20). Restart. |
| `observe-max-notable` | `25` | Most notable things `agent_observe` lists. |
| `pearl-range` | `64` | How far ahead a body looks for where a thrown ender pearl lands. |
| `persist-bodies` | `true` | Bring bodies back after a restart or reload (`bodies.yml`). |

A geofence for two worlds:

```yaml
agent:
  geofence:
    world: [-200, -200, 200, 200]
    world_nether: [-50, -50, 50, 50]
```

### agent.orders

| Key | Default | Meaning |
|---|---|---|
| `cooldown-ms` | `3000` | Wait between two tasks from one player. |
| `max-chars` | `500` | Longest task text (20-8000). |
| `busy` | `queue` | (next release) A player's new message while their own task runs: `queue` (runs after it) or `interrupt` (stops it, starts the new one). Other players' orders always queue. |
| `progress` | `true` | (next release) Show the player which tool the agent is using (action bar). |

### agent.movement

| Key | Default | Meaning |
|---|---|---|
| `teleport` | `true` | Let a body teleport when walking cannot get it there. |
| `teleport-distance` | `64` | `agent_goto` teleports to targets farther than this (16-1000). |
| `follow-teleport-distance` | `24` | `agent_follow` teleports when this far behind (8-128). |
| `flight` | `true` | Player-shaped bodies may fly to targets in mid-air. |
| `tuning.*` | tested values | Walking, sprinting, swimming, flying and landing: `follow-keep-away`, `follow-stall-checks`, `sprint-from`, `sprint-speed`, `leg-length`, `landing-ticks`, `flight-slack`, `swim-stall-ticks`, `swim-speed`, `swim-rise`, `climb`, `dive-within`, `landing-search-radius`, `air-gap`, `flight-gain`. Change only to fix a problem you see. |

### agent.build (next release)

| Key | Default | Meaning |
|---|---|---|
| `structures-folder` | `structures` | Where plain structure names are looked up, relative to `plugins/MMCP` or absolute. |
| `blocks-per-second` | `4` | Blocks placed or removed per second once in reach (0.5-40). |
| `max-blocks` | `32768` | Most positions one build may cover. Undo remembers as many. |
| `max-inline-blocks` | `4096` | Most entries in an inline `blocks` list. |
| `stuck-seconds` | `6` | A body that gets no closer to its spot this long is stuck. |
| `stuck-teleport` | `true` | A stuck body teleports to the spot; with `false` it skips the block. |
| `mark-seconds` | `15` | How long `mark` shows the outline. |

### agent.memory

| Key | Default | Meaning |
|---|---|---|
| `enabled` | `true` | Memory on or off. |
| `conversation-turns` | `6` | The asking player's last exchanges in the current conversation, included in each task. |
| `keep-turns` | `200` | Exchanges kept per player. |
| `notes-in-task` | `12` | Notes included in each task. |
| `max-notes` | `1000` | Notes kept; the oldest `activity` notes go first. |
| `near-radius` | `96` | Notes within this distance of the body or player count as nearby. |
| `max-note-chars` | `300` | Longest note. |
| `max-said-chars` / `max-reply-chars` / `max-did-chars` | `500` / `600` / `400` | Stored length of each part of an exchange. |
| `near-candidates` | `2000` | Notes read for a place search before sorting by distance. |

### agent.sessions

| Key | Default | Meaning |
|---|---|---|
| `enabled` | `true` | Group exchanges into conversations. |
| `idle-minutes` | `30` | A quiet gap this long ends a conversation. |
| `notice` | `true` | One grey chat line when a new conversation starts. |
| `summaries` | `llm` | `llm` (a short model call, falling back to `extractive`), `extractive` (no API call) or `off`. |
| `summary-model` | `claude-haiku-5-5` | Model for summaries; empty means `llm.model`. A `claude-*` name with another provider uses `llm.model`. |
| `summaries-in-task` | `2` | Earlier conversation summaries shown in each task. |
| `summary-max-chars`, `summary-max-output-tokens`, `summary-max-turns` | `600`, `400`, `60` | Size limits for summaries. |
| `check-every-seconds` | `60` | How often quiet conversations are closed. Restart. |

### agent.chat

| Key | Default | Meaning |
|---|---|---|
| `enabled` | `true` | Accept lines from the ChatControl channel. |
| `channel` | `agent` | Channel name in ChatControl. |
| `private` | `true` | Only the writer sees their lines and the agent's answers. |
| `reply-format` | MiniMessage | How the agent's answers look. Placeholders: `{body}`, `{player}`, `{channel}`, `{message}`. |

## llm

The built-in LLM for `/agent`, off by default. Provider examples: [In-Game Agent](In-Game-Agent#llm-providers).

| Key | Default | Meaning |
|---|---|---|
| `enabled` | `false` | Run `/agent` tasks in the plugin. |
| `provider` | `anthropic` | `anthropic` (Claude API) or `openai` (any OpenAI-compatible chat-completions endpoint). |
| `base-url` | `""` | Endpoint override. Empty means the provider's official API. |
| `api-key` | `""` | Empty means `ANTHROPIC_API_KEY` / `OPENAI_API_KEY` from the environment. |
| `model` | `claude-opus-5-5` | Required for `openai`. |
| `effort` | `medium` | Anthropic only: `low`, `medium`, `high`, `xhigh`, `max`. |
| `tool-mode` | `local` | `local`: MMCP sends tools and runs them. `remote`: the endpoint is an agent with its own MMCP connection. |
| `max-effect` | `WRITE` | Highest tier for in-game tasks in local mode. `security.max-effect` still caps it. |
| `tools` | body tools and a few reads | Tools tasks may call in local mode. `name_*` matches a prefix, `!name` excludes. |
| `snapshot-radius` | `8` | Radius of the surroundings snapshot each task starts with (4-16; 0 = off). |
| `skills` | `[]` | Module and addon skills tasks may use; adds `skill_get`. |
| `cache-ttl` | `5m` | Anthropic prompt cache lifetime: `5m` or `1h`. |
| `max-turns` | `20` | Model calls per task (1-200). |
| `max-output-tokens` | `16000` | Per model call. |
| `task-timeout-seconds` | `300` | Wall-clock limit per task (30-3600). |
| `request-timeout-seconds` | `600` | Longest wait for one model response (10-3600). |
| `max-result-chars` | `8000` | Tool results are cut to this before the model sees them. |
| `max-tasks-per-hour` | `30` | Server-wide cap on started tasks. |

A reload that changes LLM settings cancels running tasks.
