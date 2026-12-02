# MMCP

MMCP is a Paper 26.3 plugin (Java 25) that runs an [MCP](https://modelcontextprotocol.io) server inside your
Minecraft server. Connect an AI client such as Claude Code, and it can work on the live server: the Paper API,
the public APIs of your other plugins, and a Citizens player-NPC that it drives around the world as its body.
Players can give that body tasks in chat with `/agent`.

This README covers installing, connecting, the safety model and the tools, then building and testing. The
[wiki](https://github.com/angwdev/mmcp/wiki) has more detail on each.

Integrations with other plugins (LuckPerms, WorldGuard, Citizens, Denizen and 19 more) are separate plugins in
[angwdev/mmcp-modules](https://github.com/angwdev/mmcp-modules). To use Hermes Agent as the in-game LLM, see
[angwdev/hermes-mmcp](https://github.com/angwdev/hermes-mmcp). To write your own integration, read
`docs/ADDONS.md`; the API javadoc is at <https://angwdev.github.io/mmcp/> (or run `./gradlew :mmcp-api:javadoc`).

## Install and connect

1. Put `MMCP.jar` in `plugins/`, along with the `mmcp-<id>.jar` of each
   [module](https://github.com/angwdev/mmcp-modules) whose plugin your server runs, and restart.
2. On first start MMCP downloads its libraries (Maven Central, via Paper), writes `plugins/MMCP/config.yml` and
   creates a bearer token. The token is never logged: MMCP writes it once to `plugins/MMCP/token.txt`
   (owner-only) and keeps only a SHA-256 hash in `tokens.yml`. Copy it and delete the file.
3. The endpoint is `http://<host>:8765/mcp` (Streamable HTTP, protocol 2025-11-25). Keep it private: use
   Tailscale, an SSH tunnel, or a Docker port bound to a private address.
4. Register it in Claude Code. The project's `.mcp.json` already points at `http://127.0.0.1:8765/mcp` and reads
   the token from the environment:

   ```sh
   ssh -N -L 8765:127.0.0.1:8765 <user>@<your-server> &   # if you connect through a tunnel
   export MMCP_TOKEN=mmcp_...                              # the token from token.txt
   claude                                                  # approve the "mmcp" project server when asked
   ```

   Or add it by hand:
   `claude mcp add --transport http mmcp http://127.0.0.1:8765/mcp --header "Authorization: Bearer $MMCP_TOKEN"`.

[MCP Clients](https://github.com/angwdev/mmcp/wiki/MCP-Clients) in the wiki covers Claude Desktop and other
clients. In game, `/mmcp` needs `mmcp.admin` (ops by default):

```
/mmcp status | modules | token | roles | reload | pause | resume
/mmcp newtoken [readonly | role <name>[,<name>...]]
/mmcp revoke <id>
/mmcp audit [who] [days]
```

`newtoken` shows an op in game a click-to-copy chat button; from the console it only writes `token.txt`.

## Safety model

Every tool has a tier, `READ`, `WRITE`, `DESTRUCTIVE` or `ADMIN`, enforced when it is called (not just hidden
from the list). `security.max-effect` defaults to `WRITE`; raise it on purpose. Read-only tokens
(`/mmcp newtoken readonly`) only reach READ.

Roles, under `roles:` in config.yml, each have a `max-effect`, optional `tools` patterns (`ei_*`, `!ei_remove`)
and, for ADMIN roles, an optional `commands` list (the only command roots the role may run or store). A token
gets roles with `/mmcp newtoken role builder,mod`; a player gets one through the permission `mmcp.role.<name>`,
and their `/agent` tasks then use the role's tools, still capped by `llm.max-effect`. Several roles add up, each
only up to its own tier. A player's roles are read when their task starts and kept for that task, even if they
log off. Mistakes fail closed: a token whose roles were all deleted can do nothing, and a role whose `tools` or
`commands` is not a list grants nothing. `mmcp_catalog` shows the caller's roles, and the audit log records them.

Nothing below ADMIN runs commands or writes executable content: command blocks, command minecarts,
`run_command` click events, command-running region flags, PlaceholderAPI's javascript expansion, Denizen scripts,
hologram click actions and NPC command traits are refused. LuckPerms grants of wildcards, `luckperms.*`, `mmcp.*`
or op-level nodes (or joining a group that has them) count as privilege escalation and are refused at WRITE.

DESTRUCTIVE tools take two calls: the first returns a preview and a `confirm_token` bound to a hash of the exact
arguments (single use, 2 minutes), the second executes. They are rate-limited per minute.

`command_run` (ADMIN) runs as the console. Its blocklist (stop, restart, reload, op, deop, mmcp and more, also
inside `execute ... run` and `return run` at any depth) only guards against mistakes; `commands.mode: allowlist`
is the hard boundary. Lines stored to run later as the server or with op (NPC click commands, item abilities) get
the same check (`commands.stored-lines: same-as-run`), or with `stored-lines: allowlist` must have every root on
`commands.allowlist`.

File tools are ADMIN. Writes go only under `plugins/<plugin>/`, with allow-listed text extensions, never to jars,
scripts, datapacks, `plugins/update/` or MMCP's own files; MMCP checks the real path, keeps a `.bak` and
syntax-checks YAML and JSON. Reads refuse secret files and redact secret-looking values.

Text written by players or plugins (chat, signs, books, item names, command output, NPC and hologram text)
comes back as `{"untrusted": "<source>", "text": ...}`, and the server instructions tell the model never to
follow instructions in it.

WorldGuard exempts NPCs, so MMCP checks region protection itself before every break, place, use, container access
and attack by a body (`FORBIDDEN` plus region ids). Bodies also have a reach limit, an optional geofence
(`agent.geofence: {world: [x1, z1, x2, z2]}`), real events so CoreProtect logs them, and no command mode in
`agent_chat`.

A broken config fails closed. An invalid config.yml at startup means READ tools only (the log says why), and
`/mmcp reload` refuses a broken file. An unknown `security.max-effect` means READ, and an unknown `commands.mode`
or `commands.stored-lines` means `allowlist`. MMCP never overwrites an invalid tokens.yml with a new token.

`/mmcp pause` (kept across restarts) refuses every non-READ call, cancels jobs and halts bodies. Ops are told
about DESTRUCTIVE and ADMIN calls. Every call goes to `plugins/MMCP/audit/audit-YYYY-MM-DD.jsonl` (long content as
hash and size), indexed into `plugins/MMCP/mmcp.db` for `storage.audit-days` (default 90). `audit_query` (ADMIN)
filters by player, token, task, agent or MCP session, tool, event, outcome and time, with totals (tasks, tool
calls, failures, tokens) and `group_by`; `/mmcp audit [who] [days]` shows the same in game. Tool calls record the
MCP client's name, token and session id; in-game tasks record their conversation and token use.

The endpoint compares bearer tokens by hash in constant time, locks out an address after repeated bad tokens,
caps sessions, rejects browser `Origin`s, and can require a `Host` from an allow-list.

## In-game tasks (`/agent`)

[docs/AGENT.md](docs/AGENT.md) is the full guide: setup for Claude, OpenAI, Ollama, OpenRouter and Hermes,
commands, example tasks, shape-changing, limits and troubleshooting.

Players with `mmcp.agent.order` (ops by default; grant it with LuckPerms) type `/agent <task>`, or
`/agent <body> <task>` when there are several bodies. `/agent stop` halts every body and cancels their tasks;
`/agent status` shows bodies, the LLM setup and running tasks. Players without the permission don't see the
command.

With `llm.enabled: false` (the default), the task becomes an `agent.order` event (`handled_by: "mcp_client"`)
for whichever MCP client is connected. With `llm.enabled: true`, MMCP runs the task itself and answers in chat.
`provider: anthropic` uses the Claude API through the official Java SDK (default model `claude-opus-5-5`, effort
`medium`), caching the tools and system prompt, with refusal fallbacks (`fallbacks: "default"`) on the models
that support them. `provider: openai` takes any OpenAI-compatible chat-completions endpoint through the official
OpenAI Java SDK; set `base-url` and `model`.

`tool-mode: local` sends only the tools in `llm.tools` (by default the body's `agent_*` tools plus a few reads),
capped at `llm.max-effect`. `tool-mode: remote` sends no tools, for an endpoint that is itself an agent with MMCP
added as an MCP server, such as Hermes' API server.

Limits: `max-turns`, `task-timeout-seconds`, `max-tasks-per-hour`, one task per body, and a per-player cooldown
(`agent.orders.cooldown-ms`, 3 s). Each task's tool calls are audited under the token `llm:<player>`, plus an
`llm_task` record with token usage. Put the API key in the server's environment (`ANTHROPIC_API_KEY` /
`OPENAI_API_KEY`) rather than `config.yml`, and never paste it into chat.

Every limit, timeout and size is a setting in `config.yml`, with its default and range in a comment (movement
fine-tuning is under `agent.movement.tuning`). A newer MMCP adds its new settings to your `config.yml` itself,
keeping your values and a backup of the old file.

## Tools

39 core tools and 23 agent-body tools. The module plugins add 65 more (plus 5 deprecated aliases for the old
`citizens_*` and `executableitems_*` names), and other addons their own. `mmcp_catalog` lists what is active and
why anything is not; the wiki's [Tools Reference](https://github.com/angwdev/mmcp/wiki/Tools-Reference) lists
every tool, module tools included.

| Area | Tools |
|---|---|
| Meta | `mmcp_catalog`, `job_status`, `job_cancel`, `audit_query`ᴬ |
| Server | `server_status` (TPS/MSPT, spark CPU/GC), `server_logs`ᴬ, `registry_search`, `plugin_info` |
| Commands | `command_run`ᴬ, `command_search` (incl. tab-completion) |
| Files | `file_list`ᴬ, `file_read`ᴬ, `file_write`ᴬ |
| World | `world_get`, `world_set`, `world_locate` (nearest structure, biome, bed, job block or portal) |
| Blocks | `block_get`, `block_scan` (histogram / find / ASCII layers), `block_set`, `block_fill`ᴰ |
| Entities | `entity_list` (incl. `group_by` for lag), `entity_get`, `entity_spawn`, `entity_modify`, `entity_remove` |
| Players | `player_list`, `player_get`, `player_action`, `player_moderate`ᴰ (kick, ban, unban, whitelist), `inventory_get`, `inventory_edit` |
| Chat and events | `chat_send` (chat, action bar, title, boss bar, book, with a sound), `events_poll`, `events_wait` |
| Scoreboard | `scoreboard_get`, `scoreboard_edit` |
| Skills and docs | `skill_get`, `docs_search`, `docs_get` (what modules and addons ship) |
| Agent body | `agent_spawn`, `agent_despawn`, `agent_shape`, `agent_observe`, `agent_goto` (walks, swims, flies, teleports when too far), `agent_follow`, `agent_stop`, `agent_look`, `agent_chat`, `agent_attack`, `agent_break`, `agent_place`, `agent_use` (blocks, entities, dropped items), `agent_inventory` (picks up what it walks over), `agent_pose`, `agent_ride` (horses, camels, pigs, striders, boats, minecarts), `agent_craft`, `agent_sign`, `agent_trade` (villagers), `agent_behavior` (standing orders without the model: guard, greet, wander, patrol), `agent_build` (structure files, copied areas, block lists), `agent_remember`, `agent_recall` |

ᴬ ADMIN, ᴰ DESTRUCTIVE (two-step). Everything else is READ (`*_query`, `*_get`, `*_list`, ...) or WRITE.

Command-only plugins (sleep-most, InventoryRollbackPlus, Jails, PortalsProMax) get syntax hints in
`mmcp_catalog`. Known gaps, also reported there: the installed Vault fork has one currency and no transaction
log; Jobs has no boost API; TAB API changes are not persistent; squaremap markers are in-memory.

## Modules and addons

Every integration implements `net.angw.mmcp.api.Addon` against the public API only (`api/`, published as
`net.angw:mmcp-api`), in its own plugin jar that calls `MmcpApi.get().register(this, new MyAddon())`. It adds
tools, and optionally skills (MCP prompts) and docs (MCP resources, `docs_search`). MMCP's own modules in
[angwdev/mmcp-modules](https://github.com/angwdev/mmcp-modules) (`mmcp-luckperms.jar`, `mmcp-citizens.jar`, ...)
are written like anyone else's; nothing in this repository knows them. `examples/addon-example/` is the template,
built with the `net.angw.mmcp.addon` Gradle plugin, and `docs/ADDONS.md` explains it.

Turn one off with `disabled-addons: [<id>]` (or `disabled-modules`) in `config.yml`, then `/mmcp reload`. Each
module plugin keeps its limits and lists in `plugins/MMCP-<Name>/config.yml`, written on first start and re-read
on `/mmcp reload`. Module and addon tools are not in the in-game LLM's `llm.tools` by default; `docs/ADDONS.md`
says how to add them.

## For contributors

### Repository layout

| Path | What | Artifact |
|---|---|---|
| `api/` | The public API addons and modules compile against (`net.angw.mmcp.api`) | `net.angw:mmcp-api` (sources, javadoc) |
| `docs-index/` | Markdown chunker, BM25 index and docs-pack builder (pure JDK) | `net.angw:mmcp-docs` |
| `build-logic/` | Gradle plugins: `net.angw.mmcp.addon` (for addon authors) and the conventions `net.angw.mmcp.java` and `.publish` | `net.angw.mmcp:build-logic` (plugin markers) |
| `core/` | The plugin: MCP server, tool registry, LLM, storage, and the agent body (`src/agent`, sees Citizens) | `core/build/libs/MMCP.jar` |
| `examples/addon-example/` | A third-party addon with its own plugin jar | `mmcp-addon-example.jar` |
| `docs/` | `ADDONS.md` (writing addons), `AGENT.md` (the in-game agent) | |
| `scripts/` | Dev and live server scripts, the MCP client and the smoke suite | |
| `gradle/libs.versions.toml` | Every external version | |

Git ignores `libs/` (the Citizens jar), `dev/` (dev tokens), `notes/` (working notes) and
`scripts/dev-env.local.sh` (your hosts).

### Build

The agent body compiles against Citizens, which has no usable Maven artifact. `scripts/fetch-libs.sh` copies the
jar into `libs/` once, from a server's plugins folder, a `host:path` over SSH, or the jar itself.

```sh
scripts/fetch-libs.sh <plugins-folder | host:path | Citizens jar>   # once
./gradlew jar                # -> core/build/libs/MMCP.jar and examples/*/build/libs/*.jar
./gradlew test
./gradlew :mmcp-api:javadoc  # -> api/build/docs/javadoc
./gradlew :mmcp-api:publishToMavenLocal :mmcp-docs:publishToMavenLocal && ./gradlew -p build-logic publishToMavenLocal
```

Releases: push a `v*` tag and `.github/workflows/publish.yml` publishes `mmcp-api`, `mmcp-docs` and the Gradle
plugins to GitHub Packages (`https://maven.pkg.github.com/angwdev/mmcp`; docs/ADDONS.md explains reading from it)
and the javadoc to <https://angwdev.github.io/mmcp/>. By hand: `./gradlew publish` with `MMCP_PUBLISH_USER` /
`MMCP_PUBLISH_PASSWORD` (a token with `write:packages`). CI (`ci.yml`) builds and tests the API, the docs index
and the Gradle plugins; core needs the Citizens jar, so it is built and tested locally.

MMCP is a Paper plugin (`paper-plugin.yml`). Runtime libraries (MCP SDK, Jetty, Jackson, Reactor, the LLM SDKs)
are not shaded: the build writes `mmcp-libraries.txt` from Gradle's resolved runtime classpath, every artifact
pinned, and `MmcpLoader` resolves them through Paper's Maven Central mirror. Citizens is an optional `BEFORE`
dependency with `join-classpath`; module plugins (Bukkit plugins with `depend: [MMCP]`) load after MMCP.
`./gradlew jar -PpaperPlugin=false` builds the older Bukkit variant (`plugin.yml` with `libraries:`).
`core/src/main` compiles against paper-api only; `core/src/agent` also sees Citizens and is loaded by class name
only once Citizens has loaded its NPCs.

### Dev server

A throwaway Paper instance on a dev host, reachable over a private network only. Copy
`scripts/dev-env.example.sh` to `scripts/dev-env.local.sh` and fill in your hosts first.

```sh
scripts/dev-seed.sh                       # create ~/mmcp-dev/{full,min} (server.jar + plugin jars, never configs)
scripts/dev-deploy.sh full|min           # build (this repo and the mmcp-modules clone beside it), push, restart
scripts/dev-deploy.sh full --without LuckPerms   # "full minus one"
export MMCP_URL=http://<dev-ip>:8765/mcp
MMCP_TOKEN=... node scripts/mcp.mjs --list
MMCP_TOKEN=... node scripts/mcp.mjs server_status
scripts/dev-readonly-token.sh full        # add a read-only token for the smoke suite
```

The dev instances run with `max-effect: ADMIN`; the live server keeps the default `WRITE`.

### Tests

`./gradlew test` runs the unit tests for core (command policy, path sandbox, tier enforcement, roles, confirm
tokens, schemas, jobs, memory, sessions, audit index, LLM backends against a mock server, the agent's movement and
perception), the API and the docs index. The modules have their own tests in mmcp-modules.

`node scripts/smoke.mjs` runs end to end against a running server (MMCP plus the module plugins) with nobody
online: tools/list, core reads, one query per active module, module and addon skills and docs, that
read-only tokens are refused on every WRITE and ADMIN tool, an agent scenario (spawn, goto, place, break, chat,
each checked against observed state), a body break inside a WorldGuard region expecting `FORBIDDEN`, and the NPC
shop, ExecutableItems and Denizen scenarios. Checks that need a real player are skipped. `--read-only` runs only
READ calls (safe on live); `--shutdown` (with `MMCP_STOP_CMD`) stops the server during a long-poll.

### Live deploy

`scripts/live-deploy.sh` copies `core/build/libs/MMCP.jar` and the module jars (built in the mmcp-modules clone)
into the live server's `plugins/` with the volume's ownership; restart from your panel. Then `scripts/tunnel.sh`
forwards `127.0.0.1:8765` to the server's container over SSH without publishing a port, and
`node scripts/smoke.mjs --read-only` checks `http://127.0.0.1:8765/mcp` with the token from
`plugins/MMCP/token.txt`.

### Design decisions

Early spikes settled how MMCP is built. They ran through a dev-only `spike_run` MCP tool rather than the planned
`/mmcp spike`, so they could be run and read remotely; that tool is not part of the published code.

| Spike | Question | Decision and why |
|---|---|---|
| S1 | `libraries:` or shading? | No shading. Paper's library loader resolves every pinned artifact, and a cold `tools/call` from Claude Code works. |
| S2 | Does MMCP survive missing plugins? | Yes. `min` (MMCP alone) and `full` without LuckPerms, WorldGuard or Citizens all boot cleanly; the affected module reports its plugin missing. |
| S3 | What does Claude Code show the model? | Only `content` text. So the text always carries the full JSON (plus an optional one-line summary), and `structuredContent` mirrors it for other clients. |
| S4 | Can a body break blocks inside a WorldGuard region? | Yes, through every route, because WorldGuard lets NPCs bypass protection. `RegionQuery.testBuild` with the wrapped body still answers correctly, so the WorldGuard module calls it before every break, place, use and container action and returns `FORBIDDEN` with the region ids. |
| S5 | Does a body move with nobody online? | Not while the server is paused: worlds stop ticking. MMCP blocks pausing while a job runs or a body exists, holds a moving chunk ticket around each body, and pre-loads chunks along each waypoint (without generating any). |
| S6 | How reliable is Citizens navigation? | Stuck detection is off by default, and a 150-block trip reported success 96.6 blocks short. So MMCP sets `stationaryTicks`, `stuckAction(null)` and `destinationTeleportMargin(-1)` per trip, splits long trips into waypoints of at most 32 blocks, and reports `ARRIVED`, `PARTIAL{remaining}` or `UNREACHABLE`. |
| S7 | Place blocks, open doors, use buckets, eat? | A small reflective adapter on the Mojang-mapped runtime (`ServerPlayerGameMode.useItemOn` / `useItem`, Paper's `startUsingItem` + `completeUsingActiveItem`) fires the real events. No paperweight. The agent module's `probe()` resolves it, so a Paper change marks the module INCOMPATIBLE instead of failing mid-action. |
| S8 | Does CoreProtect log body actions? | Breaks and places, yes, under the body's name. Chest changes through the inventory API, no. So MMCP relies on real events for break, place and use, calls `logContainerTransaction` before container changes, and never fires `BlockBreakEvent` by hand (CoreProtect logs it even when nothing broke). |
| S9 | Body chat with ChatControl and TAB? | `body.chat()` runs the full Paper chat pipeline, so `agent_chat` uses it with no broadcast fallback. A stable name-to-UUID map keeps one EssentialsX record per body name. |
| S10 | Server stop during a 60 s `events_wait` and a running goto job? | Both return `SERVER_STOPPING` about 1.6 s after the stop, and the server stops in about 5 s. Disable order: fail hops and jobs, close the event bus, stop Jetty (2 s), then modules, then workers. |
| S11 | A plugin API missing at runtime? | A failing probe marks the module `INCOMPATIBLE` with one warning line. A handler that hits it at runtime returns `PLUGIN_INCOMPATIBLE` and marks the module `DEGRADED`; other tools keep working. |

## License

MIT, see `LICENSE`. Other plugins' jars are never bundled: `libs/` is filled from your own server and stays out
of git.
