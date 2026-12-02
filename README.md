# MMCP

A Paper 26.3 plugin that embeds an [MCP](https://modelcontextprotocol.io) server, so an AI client
(Claude Code) can operate a live Minecraft server: the Paper/Bukkit API, the public APIs of the
installed plugins, and a Citizens player-NPC the AI drives as an in-world body.

This README covers installing, connecting, the safety model, the tool set, the repository layout,
building and testing. MMCP's integrations with other plugins (LuckPerms, WorldGuard, Citizens, Denizen
and 19 more) are separate plugins in [angwdev/mmcp-modules](https://github.com/angwdev/mmcp-modules).
`docs/ADDONS.md` explains how to write your own; the public API's javadoc is at
<https://angwdev.github.io/mmcp/> (or `./gradlew :mmcp-api:javadoc`).

## Install and connect

1. Put `MMCP.jar` in `plugins/`, plus the `mmcp-<id>.jar` of each
   [module](https://github.com/angwdev/mmcp-modules) whose plugin your server runs, and restart. On first start MMCP downloads its libraries (Maven
   Central, via Paper), writes `plugins/MMCP/config.yml`, and creates a bearer token. The token is
   **never logged**: it is written once to `plugins/MMCP/token.txt` (owner-only). Copy it and delete
   the file. Only a SHA-256 hash is kept (`tokens.yml`).
2. The endpoint is `http://<host>:8765/mcp` (Streamable HTTP, protocol 2025-11-25). Expose it
   privately only — Tailscale, an SSH tunnel, or a Docker port bound to a private address. For the
   Pterodactyl server, `scripts/tunnel.sh` forwards `127.0.0.1:8765` to the container over SSH, so
   no new port is published.
3. Register it in Claude Code. The project's `.mcp.json` already points at the tunnel:
   ```sh
   export MMCP_TOKEN=mmcp_...        # the token from token.txt
   scripts/tunnel.sh &               # live server; dev uses its Tailscale address instead
   claude                            # approve the "mmcp" project server when asked
   ```
   or `claude mcp add --transport http mmcp http://127.0.0.1:8765/mcp --header "Authorization: Bearer $MMCP_TOKEN"`.

In game (permission `mmcp.admin`, ops by default): `/mmcp status | modules | token | roles | newtoken
[readonly | role <name>[,<name>…]] | revoke <id> | pause | resume | reload`. `newtoken` shows the token to an in-game op as a
click-to-copy chat button; from the console it only writes `token.txt`.

## Safety model

- **Tiers.** Every tool is `READ`, `WRITE`, `DESTRUCTIVE` or `ADMIN`, enforced when it is called
  (not just hidden from the list). `security.max-effect` defaults to **`WRITE`**; raise it to
  `DESTRUCTIVE` or `ADMIN` deliberately. Read-only tokens (`/mmcp newtoken readonly`) only reach READ.
- **Roles (fine-grained permissions).** `roles:` in config.yml defines named roles, each with a
  `max-effect`, optional `tools` patterns (`ei_*`, `!ei_remove`) and, for ADMIN roles, optional `commands`
  (the only command roots it may run or store). A token gets roles with `/mmcp newtoken role builder,mod`;
  a player gets one through the permission `mmcp.role.<name>`, and their `/agent` tasks then use the
  role's tools (still capped by `llm.max-effect`). Several roles add up, each granting its tools only up
  to its own tier. A token whose roles were all deleted from the config can do nothing, and a role whose
  `tools` or `commands` is not a list (or one word) grants nothing until it is fixed. A player's roles are
  read once when their `/agent` task starts and kept for the whole task, even if they log off. Tokens and
  players without roles work as before. `mmcp_catalog` shows the caller's roles; the audit log records them.
- **Nothing below ADMIN executes commands or writes executable content**: command blocks, command
  minecarts, `run_command` click events, command-running region flags, PlaceholderAPI's javascript
  expansion, Denizen scripts, hologram click actions and NPC command traits are all refused below ADMIN.
  LuckPerms grants of wildcards, `luckperms.*`/`mmcp.*` or op-level nodes (or joining a group that
  has them) are treated as privilege escalation and refused at WRITE.
- **DESTRUCTIVE is two-step**: the first call returns a preview and a `confirm_token` bound to a hash
  of the exact arguments (single use, 2 min); the second call executes. Rate-limited per minute.
- **`command_run` is console-equivalent (ADMIN).** The blocklist (stop, restart, reload, op, deop,
  mmcp, …, unwrapping `execute … run` and `return run` at any depth) guards against mistakes only; `commands.mode: allowlist` is the
  only hard boundary. Lines stored to run later as the server or with op (NPC click commands, item
  abilities) get the same check by default (`commands.stored-lines: same-as-run`); `stored-lines:
  allowlist` instead requires every such root on `commands.allowlist`.
- **Files are ADMIN.** Writes only under `plugins/<plugin>/`, allow-listed text extensions, never jars,
  scripts, datapacks, `plugins/update/` or MMCP's own files, real-path checked, `.bak` on overwrite,
  YAML/JSON syntax-checked. Reads refuse secret files and redact secret-looking values.
- **Untrusted text** (chat, signs, books, item names, command output, NPC/hologram text, plugin data
  written by players) is returned as `{"untrusted": "<source>", "text": …}`; the server instructions
  tell the model never to follow instructions found in it.
- **Agent bodies**: WorldGuard exempts NPCs, so MMCP checks region protection itself before every
  break/place/use/container/attack (`FORBIDDEN` + region ids); plus a reach limit, an optional
  geofence (`agent.geofence: {world: [x1, z1, x2, z2]}`), real events so CoreProtect logs them, and no
  command mode in `agent_chat`.
- **A broken config fails closed.** If config.yml is not valid YAML at startup, MMCP starts limited to
  READ tools and logs why; `/mmcp reload` refuses a broken file and keeps the running settings. An unknown
  `security.max-effect` means READ, and an unknown `commands.mode` or `commands.stored-lines` means the
  stricter `allowlist`. A tokens.yml that is not valid YAML is never overwritten with a new token.
- **Human control**: `/mmcp pause` (persists across restarts) refuses every non-READ call, cancels
  jobs and halts bodies. Every call is written to `plugins/MMCP/audit/audit-YYYY-MM-DD.jsonl`
  (long content as hash + size). Ops are notified of DESTRUCTIVE/ADMIN calls.
- **Audit queries**: the JSONL lines are also indexed into MMCP's database (`plugins/MMCP/mmcp.db`,
  `storage.audit-days`, default 90). `audit_query` (ADMIN) filters by player, token, task, agent or MCP
  session, tool, event, outcome and time, with totals (tasks, tool calls, failures, tokens) and
  `group_by`; `/mmcp audit [who] [days]` shows the same in game. Tool calls record the MCP client's
  name, token and session id; in-game tasks record their conversation (session) and token use.
- **Endpoint**: bearer token (constant-time hash compare), per-address lockout after repeated bad
  tokens, a session cap, browser `Origin`s rejected, optional `Host` allow-list.

## In-game tasks (`/agent`)

Full guide with setup examples (Claude, OpenAI, Ollama, OpenRouter, Hermes), commands, example tasks,
shape-changing, limits and troubleshooting: [docs/AGENT.md](docs/AGENT.md).

Players with `mmcp.agent.order` (ops by default; grant it with LuckPerms) type `/agent <task>`, or
`/agent <body> <task>` when several bodies exist. `/agent stop` halts every body and cancels their
tasks; `/agent status` shows bodies, the LLM setup and running tasks. Players without the permission
don't see the command.

- **`llm.enabled: false`** (default): the task is published as an `agent.order` event
  (`handled_by: "mcp_client"`) for whichever MCP client is connected to act on.
- **`llm.enabled: true`**: the plugin runs the task itself and answers the player in chat.
  - `provider: anthropic` uses the Claude API through the official Java SDK (default model
    `claude-opus-5-5`, effort `medium`). Prompt caching covers the tools and system prompt.
    Refusal fallbacks (`fallbacks: "default"`) are on for the models that support them.
  - `provider: openai` uses any OpenAI-compatible chat-completions endpoint through the official
    OpenAI Java SDK; set `base-url` and `model`.
  - `tool-mode: local` sends only the tools in `llm.tools` (default: the body's `agent_*` tools plus a
    few reads), capped at `llm.max-effect`. `tool-mode: remote` sends no tools: for an endpoint that is
    itself an agent with MMCP added as an MCP server (e.g. Hermes' API server).
  - Limits: `max-turns`, `task-timeout-seconds`, `max-tasks-per-hour`, one task per body, a per-player
    cooldown (`agent.orders.cooldown-ms`, 3 s). Each task's tool calls are audited under token `llm:<player>`; each task gets an
    `llm_task` audit record with token usage.
  - Put the key in the server's environment (`ANTHROPIC_API_KEY` / `OPENAI_API_KEY`) rather than in
    `config.yml`. Never paste it into chat.

Every limit, timeout and size MMCP uses is a setting in `config.yml` (each with its default and range in a comment;
the movement fine-tuning is under `agent.movement.tuning`). A newer MMCP adds its new settings to an existing
`config.yml` by itself, keeping your values and a backup of the old file.

## Tools

38 core tools and 22 agent-body tools; MMCP's module plugins add 69 more (below), and other addons
their own. `mmcp_catalog` lists what is active and why anything is not.

| Area | Tools |
|---|---|
| Meta | `mmcp_catalog`, `job_status`, `job_cancel`, `audit_query`ᴬ |
| Server | `server_status` (TPS/MSPT, spark CPU/GC), `server_logs`ᴬ, `registry_search`, `plugin_info` |
| Commands | `command_run`ᴬ, `command_search` (incl. tab-completion) |
| Files | `file_list`ᴬ, `file_read`ᴬ, `file_write`ᴬ |
| World | `world_get`, `world_set` |
| Blocks | `block_get`, `block_scan` (histogram / find / ASCII layers), `block_set`, `block_fill`ᴰ |
| Entities | `entity_list` (incl. `group_by` for lag), `entity_get`, `entity_spawn`, `entity_modify`, `entity_remove` |
| Players | `player_list`, `player_get`, `player_action`, `player_moderate`ᴰ, `inventory_get`, `inventory_edit` |
| Chat & events | `chat_send`, `events_poll`, `events_wait` |
| Scoreboard | `scoreboard_get`, `scoreboard_edit` |
| Skills & docs | `skill_get`, `docs_search`, `docs_get` (what modules and addons ship) |
| Agent body | `agent_spawn`, `agent_despawn`, `agent_shape`, `agent_observe`, `agent_goto` (walks, swims, flies, teleports when too far), `agent_follow`, `agent_stop`, `agent_look`, `agent_chat`, `agent_attack`, `agent_break`, `agent_place`, `agent_use` (blocks, entities, dropped items), `agent_inventory` (picks up what it walks over), `agent_pose`, `agent_ride` (horses, camels, pigs, striders, boats, minecarts), `agent_craft`, `agent_sign`, `agent_trade` (villagers), `agent_behavior` (standing orders without the model: guard, greet, wander, patrol), `agent_remember`, `agent_recall` |
| *Module plugins (mmcp-modules):* | |
| LuckPerms | `luckperms_query`, `luckperms_edit`, `luckperms_delete`ᴰ |
| WorldGuard | `worldguard_query`, `worldguard_edit`, `worldguard_remove`ᴰ |
| CoreProtect | `coreprotect_query`, `coreprotect_rollback`ᴰ |
| WorldEdit / FAWE | `worldedit_query`, `worldedit_edit`, `worldedit_apply`ᴰ |
| Economy & players | `vault_query`, `vault_edit`, `essentials_query`, `essentials_edit`, `placeholderapi_query`, `mcmmo_query`, `mcmmo_edit`, `jobs_query`, `jobs_edit`, `minepacks_query`, `minepacks_clear`ᴰ |
| NPCs & display | `sentinel_query`, `sentinel_edit`, `decentholograms_query`, `decentholograms_edit`, `tab_query`, `tab_edit`, `unlimitednametags_edit` |
| World services | `squaremap_query`, `squaremap_edit`, `chunky_query`, `chunky_edit`, `realisticseasons_query`, `realisticseasons_edit` |
| Chat & Bedrock | `chatcontrol_query`, `chatcontrol_edit`, `floodgate_query`, `floodgate_edit` |
| Citizens, Denizen, ExecutableItems, MyPet | see the [mmcp-modules README](https://github.com/angwdev/mmcp-modules) |

ᴬ ADMIN, ᴰ DESTRUCTIVE (two-step); everything else is READ (`*_query`, `*_get`, `*_list`, …) or WRITE.
Command-only plugins (sleep-most, InventoryRollbackPlus, Jails, PortalsProMax) get syntax hints in
`mmcp_catalog`. Known gaps, reported in `mmcp_catalog`: the installed Vault fork has one currency and no
transaction log; Jobs has no boost API; TAB API changes are not persistent; squaremap markers are
in-memory.

## Modules and addons

Every plugin integration is an implementation of `net.angw.mmcp.api.Addon` built only against the public
API (`api/`, published as `net.angw:mmcp-api`), in its own plugin jar that calls
`MmcpApi.get().register(this, new MyAddon())`. It adds tools, and optionally skills (MCP prompts) and docs
(MCP resources, `docs_search`). MMCP's own are the module plugins in
[angwdev/mmcp-modules](https://github.com/angwdev/mmcp-modules) (`mmcp-luckperms.jar`, `mmcp-citizens.jar`, …),
written exactly like anyone else's: nothing in this repository knows them. `examples/addon-example/` is the
template, built with the `net.angw.mmcp.addon` Gradle plugin; `docs/ADDONS.md` explains it.

Turn one off with `disabled-addons: [<id>]` (or `disabled-modules`) in `config.yml`, then `/mmcp reload`.
Each module plugin has its own settings in `plugins/MMCP-<Name>/config.yml` (its limits and lists), written on its
first start and read again on `/mmcp reload`.
Module and addon tools beyond the defaults are not in the in-game LLM's `llm.tools`; docs/ADDONS.md says how
to add them.

## Repository layout

| Path | What | Artifact |
|---|---|---|
| `api/` | The public API addons and modules compile against (`net.angw.mmcp.api`) | `net.angw:mmcp-api` (sources, javadoc) |
| `docs-index/` | Markdown chunker, BM25 index and docs-pack builder (pure JDK) | `net.angw:mmcp-docs` |
| `build-logic/` | Gradle plugins: `net.angw.mmcp.addon` (for addon authors) and the conventions `net.angw.mmcp.java` and `.publish` | `net.angw.mmcp:build-logic` (plugin markers) |
| `core/` | The plugin: MCP server, tool registry, LLM, storage, and the agent body (`src/agent`, sees Citizens) | `core/build/libs/MMCP.jar` |
| `examples/addon-example/` | A third-party addon: its own plugin jar | `mmcp-addon-example.jar` |
| `docs/` | `ADDONS.md` (writing addons), `AGENT.md` (the in-game agent) | |
| `scripts/` | Dev and live server scripts, the MCP client and the smoke suite | |
| `gradle/libs.versions.toml` | Every external version | |

`libs/` (the Citizens jar, see Build), `dev/` (dev tokens), `notes/` (working notes) and
`scripts/dev-env.local.sh` (your hosts) are git-ignored.

## Build

```sh
scripts/fetch-libs.sh        # once: copies Citizens (the agent body compiles against it) into ./libs (git-ignored)
./gradlew jar                # -> core/build/libs/MMCP.jar and examples/*/build/libs/*.jar
./gradlew test
./gradlew :mmcp-api:javadoc  # -> api/build/docs/javadoc
./gradlew :mmcp-api:publishToMavenLocal :mmcp-docs:publishToMavenLocal && ./gradlew -p build-logic publishToMavenLocal
```

Releases: push a `v*` tag and `.github/workflows/publish.yml` publishes `mmcp-api`, `mmcp-docs` and the
Gradle plugins to GitHub Packages (`https://maven.pkg.github.com/angwdev/mmcp`, see docs/ADDONS.md for
reading from it) and the javadoc to <https://angwdev.github.io/mmcp/>. By hand: `./gradlew publish` with
`MMCP_PUBLISH_USER` / `MMCP_PUBLISH_PASSWORD` (a token with `write:packages`). CI (`ci.yml`) builds and
tests the API, the docs index and the Gradle plugins; core needs the Citizens jar in `libs/`, so it is built
and tested locally.

Runtime libraries (MCP SDK, Jetty, Jackson, Reactor) are not shaded: `plugin.yml` `libraries:` is
generated from Gradle's resolved runtime classpath, every artifact pinned. Optional plugins stay
isolated: `core/src/main` compiles against paper-api only; `core/src/agent` also sees Citizens and is
loaded by class name only once Citizens has loaded its NPCs.

## Dev server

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

The dev instances use `max-effect: ADMIN`; live keeps the default `WRITE`.

## Tests

- `./gradlew test` — 133 unit tests: core (120: command policy, path sandbox, tier enforcement, roles,
  confirm tokens, schemas, jobs, memory, sessions, audit index, LLM backends against a mock server,
  the agent's movement and perception), the API (3) and the docs index (10). The modules have their own
  (98, in mmcp-modules).
- `node scripts/smoke.mjs` — end-to-end against a running server (MMCP plus the module plugins) with zero
  players online: tools/list, core reads, one query per active module, module and addon skills and docs, read-only tokens refused
  on every WRITE and ADMIN tool, an agent scenario (spawn → goto → place → break → chat, each checked
  against observed state), a body break inside a WorldGuard region expecting `FORBIDDEN`, and the
  NPC shop, ExecutableItems and Denizen scenarios. `--read-only` runs only READ calls (safe on live);
  `--shutdown` (with `MMCP_STOP_CMD`) stops the server during a long-poll. Passes on the dev `full`
  profile (142 checks, 5 skipped: they need a real player) and `min` (21, 7 skipped).

## Live deploy

`scripts/live-deploy.sh` copies `core/build/libs/MMCP.jar` and the module jars (built in the mmcp-modules clone) into the live server's `plugins/` with the volume's
ownership; restart from the panel. Then `scripts/tunnel.sh` and, with the token from
`plugins/MMCP/token.txt`, `node scripts/smoke.mjs --read-only` against `http://127.0.0.1:8765/mcp`.

## Spike decisions

| Spike | Question | Finding | Decision |
|---|---|---|---|
| S1 | `libraries:` vs shading | Paper's library loader resolves all 21 pinned artifacts; a cold `tools/call` from Claude Code (HTTP, `${MMCP_TOKEN}` header) succeeds; server-side schema validation rejects unknown arguments. Gradle resolves Jackson 3.2.1 (pulled by the schema validator) over the SDK's 3.1.8 without issue. | Keep `libraries:`; no shading. |
| S3 | What Claude Code shows the model | Only `content` text; `structuredContent` is not shown separately. | Text content always carries the full JSON (plus optional one-line summary); `structuredContent` mirrors it for other clients. |
| S4 | Body breaking inside a WorldGuard region | Bodies carry `NPC` metadata so WorldGuard's session bypass is true (`fake-player-build-override`); breaks inside a region succeed through every route (`Player#breakBlock`, Citizens `BlockBreaker`, hand-fired event). `RegionQuery.testBuild(loc, wrapPlayer(body))` still answers correctly (false inside, true outside). | `ProtectionCheck` = WorldGuard module calls `testBuild` with the wrapped body before every break/place/use/container action and ignores the session bypass; returns `FORBIDDEN` + region ids. |
| S5 | Zero players, body walks 100 blocks | With pausing allowed, the server pauses: scheduler tasks still run (tool calls work) but worlds don't tick — the body moved 0 blocks. With `allowPausing(plugin,false)` it walks. Leaving ticketed chunks, it reached an unloaded chunk and Citizens despawned it. | Block pausing while a job runs or a body exists. Bodies hold a moving plugin chunk ticket (own chunk + neighbours); goto pre-loads (async, no generation) chunks along each waypoint before moving. |
| S6 | Navigation outcomes | Server defaults: range 100, `stationaryTicks=-1` (stuck detection off), `destinationTeleportMargin=-1`. Reachable: callback `null`, ends within ~1.1 blocks. Unreachable target / walled-in body: `STUCK` within ~50 ms. 150 blocks with range 200: callback `null` after 17 s but 96.6 blocks short. No teleports. | Set `stationaryTicks`, `stuckAction(null)`, `destinationTeleportMargin(-1)` per trip. Distance check after every callback → `ARRIVED` or `PARTIAL{remaining}`; long trips are split into ≤32-block waypoints and continue while progress is made; `STUCK` on the first leg → `UNREACHABLE`. |
| S7 | Place / door / bucket / eat | Reflection on the Mojang-mapped runtime works without paperweight-userdev: `ServerPlayerGameMode.useItemOn` places blocks and opens doors, `useItem` empties buckets (needs the body facing the target; `useItemOn` just passes), each firing the real events (`PlayerInteractEvent`, `BlockPlaceEvent`, `PlayerBucketEmptyEvent`). Eating works with Paper's `startUsingItem` + `completeUsingActiveItem` (`PlayerItemConsumeEvent`). | No paperweight. A small reflective interaction adapter, resolved in the agent module's `probe()` so a Paper change fails fast (module INCOMPATIBLE) instead of mid-action. |
| S8 | CoreProtect after body actions | Breaks (`Player#breakBlock`, Citizens breaker) and hand-fired place events are logged under the body's name. A chest take through the inventory API is **not** logged. A hand-fired `BlockBreakEvent` is logged even when nothing broke. | Rely on real events for break/place/use (no explicit logging, which would duplicate). Call `logContainerTransaction` right before container changes. Never fire `BlockBreakEvent` by hand. |
| S9 | Body chat with ChatControl + TAB | `body.chat()` runs the full Paper chat pipeline: `AsyncChatEvent` not cancelled, line reaches the console. EssentialsX creates a user record per body UUID. | `agent_chat` uses `body.chat()`; no broadcast fallback. Stable name→UUID map keeps one Essentials record per body name. Arm-swing rendering: verify manually in-game. |
| S2 | Isolation (`min`, `full` minus one) | `min` (MMCP alone) and `full` without LuckPerms / WorldGuard / Citizens all boot with no MMCP stack trace; the affected module simply reports its plugin missing. | Source-set layout and by-name module loading hold. |
| S10 | Stop during a 60 s `events_wait` and a running goto job | Both long-polls return `SERVER_STOPPING` ~1.6 s after the stop is issued; the whole server stops in ~5 s; no MMCP warnings. First run found a tool-list update hitting the closed executor during module unload, and `events_wait` returning an empty page — both fixed. | Disable order: fail hops/jobs → close event bus → stop Jetty (2 s) → modules → workers. |
| S11 | Plugin API missing at runtime | A probe hitting a missing class → module `INCOMPATIBLE`, one warning line, no stack trace. A handler hitting it at runtime → `PLUGIN_INCOMPATIBLE` error, module `DEGRADED`, other tools unaffected. | Keep: probe exercises entry points; LinkageError wrapper in the registry and in `Services.on` listeners. |

Deviation from the plan: spikes are driven through a dev-only `spike_run` MCP tool (loaded only
with `dev.spikes: true`) rather than `/mmcp spike`, so they can be run and read remotely.

## License

MIT, see `LICENSE`. Other plugins' jars are never bundled: `libs/` is filled from your own server and stays
out of git.
