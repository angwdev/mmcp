# Changelog and Releases

What each release contains and what the next one brings. Check here before you update.

Downloads and full notes are on [GitHub Releases](https://github.com/angwdev/mmcp/releases); each release has
`MMCP.jar` and `SHA256SUMS`. The matching integrations come out in
[mmcp-modules](https://github.com/angwdev/mmcp-modules/releases) with the same version number, and each tag
publishes the addon artifacts (`mmcp-api`, `mmcp-docs`, the `net.angw.mmcp.addon` Gradle plugin) to GitHub
Packages. All releases need Paper 26.3 and Java 25; Citizens is optional (the agent body needs it).

## Next release (unreleased)

In the repository but not released yet. The rest of this wiki marks these (next release).

The agent body:

- `agent_ride`: mount horses, donkeys, mules, llamas, camels, saddled pigs, striders, boats and minecarts, ride
  somewhere, dismount. `agent_goto` rides while mounted. Setting `agent.riding-speed`.
- `agent_craft`, `agent_sign`, `agent_trade`.
- `agent_behavior`: standing orders that Citizens AI runs between tasks (stay, wander, patrol, guard, greet, look
  at players), kept across restarts.
- `agent_build`: builds structure files, copies of an area or block lists block by block as a job, with survey,
  mark, pause/resume, status and undo. Settings under `agent.build`.
- Bodies pick up items they walk over (`agent.auto-pickup`); `agent_inventory pickup` and `agent_use` on an item
  entity do it on request.
- The body aims from its eyes; bodies are restored a few ticks after enable (avoids a duplicate Citizens
  registration).

`/agent` and the in-game LLM:

- Orders sent while a body is busy wait (up to 3, one per player). `agent.orders.busy: interrupt` lets a
  player's new message replace their own running task.
- `/agent retry` and `/agent undo`.
- Progress in the action bar (`agent.orders.progress`).
- Answer buttons: a reply ending in `Options: a | b` shows clickable choices.
- Task snapshots describe the ordering player's situation: position relative to the body, what they look at and
  hold, named players, NPCs and mobs within 48 blocks, nearby signs.

Tools:

- `world_locate` (READ): nearest structure, biome or point of interest. `registry_search` gains `poi`. Setting
  `limits.locate-max-radius`.
- `chat_send`: `boss_bar` and `book` display modes and a `sound`.

Build and packaging:

- MMCP is a Paper plugin (`paper-plugin.yml`); its own loader resolves the libraries through Paper's Maven
  Central mirror. `-PpaperPlugin=false` builds the previous Bukkit-style jar.
- Config layout 12; MMCP adds the new keys to existing files itself.

## v0.2.0

Released 2026-12-02. API 1.4, config layout 9.

- Every limit, timeout and size that used to be a constant is a setting in `config.yml`, with its default and
  range in a comment (HTTP, timeouts, events, jobs, audit, limits, `agent.orders`, `agent.movement.tuning`,
  `agent.memory`, `agent.sessions`, `llm`). Defaults are the old values; existing configs get the new keys
  automatically, with a backup.
- Addon settings: `AddonServices.config()` gives an addon its own `config.yml`, upgraded with new keys and
  re-read on `/mmcp reload`.
- `/mmcp reload` also re-reads `tokens.yml`.
- The example addon reads its greeting from its own config.
- Module plugins got their own settings: mmcp-modules v0.2.0 (requires this release).

## v0.1.0

Released 2026-12-02. First release. API 1.3, config layout 8.

- `MMCP.jar`: the MCP server, 38 core tools, the agent body with 17 tools, the optional in-game LLM (Anthropic
  and OpenAI-compatible providers), memory and conversations, the ChatControl agent channel, roles, and the audit
  log and index.
- Integrations with LuckPerms, WorldGuard, Citizens, Denizen, MyPet and 18 more, as separate plugins in
  mmcp-modules v0.1.0.
- `net.angw:mmcp-api` 0.1.0, `net.angw:mmcp-docs` 0.1.0 and the `net.angw.mmcp.addon` Gradle plugin on GitHub
  Packages, with the javadoc at <https://angwdev.github.io/mmcp/>.

## Versioning

Plugin releases are tagged `vMAJOR.MINOR.PATCH`. The addon API has its own `MAJOR.MINOR` (`MmcpApi.VERSION`):
an addon loads when its major matches the server's and its minor is not newer, and minor versions only add.
`config-version` is the config layout number; MMCP upgrades older layouts itself (see
[Configuration](Configuration#config-version-and-upgrades)).
