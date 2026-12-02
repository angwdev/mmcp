# Tools Reference

Every tool MMCP and its modules offer, with its tier, so you can decide what a token or role should reach. The
list comes from the tool definitions in `core/src/main/java/net/angw/mmcp/tools/` and
`core/src/agent/java/net/angw/mmcp/agent/`. `tools/list` gives your client the full schemas, and `mmcp_catalog`
shows which tools are active on your server and why others are not.

Tiers: R = READ, W = WRITE, D = DESTRUCTIVE (two-step: the first call previews, the second passes
`confirm_token`), A = ADMIN. See [Security and Roles](Security-and-Roles).

Slow tools (fills, scans, body movement, builds) return a job when they take longer than `wait_seconds`; follow
it with `job_status` and stop it with `job_cancel`.

## Meta and jobs

| Tool | Tier | What it does |
|---|---|---|
| `mmcp_catalog` | R | Status (paused, tier limit, the token's scope and roles), modules and addons with state and reason, their tools, hidden tools, command hints for plugins without an integration. Call it first. |
| `job_status` | R | Long-polls a job: RUNNING with progress, or DONE / FAILED / CANCELLED / REPLACED / SERVER_STOPPING with the result. Without `job_id`, lists recent jobs. |
| `job_cancel` | W | Cancels a running job; what was already done stays done. Only the client that started it, or ADMIN. |
| `audit_query` | A | Searches the audit log: tool calls, in-game LLM tasks with token counts, session summaries, admin actions. Filters, totals and `group_by`. |

## Server and commands

| Tool | Tier | What it does |
|---|---|---|
| `server_status` | R | TPS (1/5/15 min), MSPT (average, p95, max), CPU and GC from spark when installed, memory, uptime, versions, players, per-world chunks / entities / tile entities. |
| `server_logs` | A | Tail of `logs/latest.log`, filtered by regex or substring and by level. IP addresses and MMCP tokens are masked. |
| `registry_search` | R | Finds valid ids in a game registry: block, item, entity_type, biome, enchantment, effect, potion, sound, particle, attribute, game_rule, damage_type, structure, villager_profession, and poi (next release). `include_states` shows a block's default state string. |
| `plugin_info` | R | All plugins with version and state, or one plugin's description, authors, dependencies, commands and permissions. |
| `command_search` | R | Finds commands by name, alias, plugin, description or permission. With `complete`, returns the console's tab-completions for a partial line. |
| `command_run` | A | Runs commands as the console and returns their output. Subject to the `commands:` policy and role `commands` lists. |

## Files

| Tool | Tier | What it does |
|---|---|---|
| `file_list` | A | Lists a directory under the server root. |
| `file_read` | A | Reads a UTF-8 text file by line range. Refuses secret files and redacts secret-looking values. |
| `file_write` | A | Writes text under `plugins/<plugin>/` only, with allowed extensions only. Keeps a `.bak` on overwrite and syntax-checks YAML and JSON. |

## Worlds and blocks

| Tool | Tier | What it does |
|---|---|---|
| `world_get` | R | All worlds, or one world's time, day count, weather, difficulty, spawn, border, height range and game rules. |
| `world_set` | W | Changes time, weather, difficulty, game rules (PVP is the `pvp` rule), spawn and world border. |
| `world_locate` | R | (next release) Nearest structure (id or glob), biome, or point of interest (beds, bells, job blocks, nether portals, beehives, lodestones, lightning rods) from a position, player or body, like `/locate`. Never generates chunks. Radius capped by `limits.locate-max-radius`. |
| `block_get` | R | Reads up to 16 blocks: type, state, light, biome, and tile-entity details (sign text, container contents, spawner, command-block command). |
| `block_scan` | R | Over a box: `histogram` (counts), `find` (nearest blocks matching ids or globs) or `layers` (ASCII top-down slices). `limits.scan-max-volume` caps the volume. |
| `block_set` | W | Sets up to `limits.block-set-max` single blocks from block strings. Logged to CoreProtect when installed. No command blocks. |
| `block_fill` | D | Fills a box with `replace_all`, `replace`, `keep`, `hollow` or `outline`. Previews first, then runs as a rate-limited job. |

## Entities

| Tool | Tier | What it does |
|---|---|---|
| `entity_list` | R | Entities in a world or near a point, player or body, filtered by type and name. `group_by: type \| chunk` returns counts (finding lag). |
| `entity_get` | R | Full details of one entity by UUID. |
| `entity_spawn` | W | Spawns up to 16 entities of one type with an optional name and flags. Refuses withers, dragons, TNT, end crystals, command-block minecarts and projectiles. |
| `entity_modify` | W | Changes one entity: name, flags, health, fire, teleport, velocity, tags, mob equipment. |
| `entity_remove` | W | Removes entities by UUID, or by type within a radius. Skips players, bodies, NPCs, owned pets and named entities. |

## Players and inventories

| Tool | Tier | What it does |
|---|---|---|
| `player_list` | R | Online players (world, position, game mode, health, ping), or the banned, whitelisted or op lists. |
| `player_get` | R | One player, online or offline: first and last seen, op, banned, whitelisted; when online also location, stats, effects, client brand and locale. Never IP addresses. |
| `player_action` | W | One action on an online player: teleport, game mode, heal, feed, effect, clear effects, XP level, flight. |
| `player_moderate` | D | Kick, ban (optionally timed), unban, whitelist add / remove. No op or deop (use `command_run`). |
| `inventory_get` | R | Non-empty slots of a player's or body's inventory or ender chest, or of a container block. |
| `inventory_edit` | W | Up to 16 operations (give, set, remove) on such an inventory. |

## Chat, events and scoreboard

| Tool | Tier | What it does |
|---|---|---|
| `chat_send` | W | A system message (MiniMessage) to everyone, listed players, or holders of a permission, as chat, action bar or title; (next release) also `boss_bar` (color, progress, duration) and `book` (opens a book with pages), and a `sound` with any of them. Refuses `run_command` click events. |
| `events_poll` | R | Buffered events after a cursor: chat, joins, quits, kicks, deaths, `agent.*`. |
| `events_wait` | R | Like `events_poll`, but waits up to 60 seconds for a matching event. |
| `scoreboard_get` | R | Objectives, teams and scores of the main scoreboard. |
| `scoreboard_edit` | W | Create / remove objectives and teams, set / add / reset scores, display slots, team membership. |

## Skills and docs

| Tool | Tier | What it does |
|---|---|---|
| `skill_get` | R | Returns an addon skill (a step-by-step recipe), or lists installed skills. |
| `docs_search` | R | Searches the reference docs addons bundle and returns sections with a snippet and a URI. |
| `docs_get` | R | Reads a docs page or a skill's reference file by `mmcp://` URI, optionally one section. |

## Agent body

These need Citizens and an active `agent` module, and take the body's `name`. See [In-Game Agent](In-Game-Agent).

| Tool | Tier | What it does |
|---|---|---|
| `agent_spawn` | W | Creates a body (a player-shaped NPC, invulnerable unless you ask otherwise) at a position or next to a player. |
| `agent_despawn` | W | Removes a body for good. |
| `agent_observe` | R | Snapshot: position, facing, health, food, mode, current action, held item and inventory summary, blocks underfoot and in view, nearby entities and notable blocks. |
| `agent_goto` | W | Goes to a position or player. Walks, sprints, swims, flies, or teleports beside the target when it is far or unreachable. `mode` forces one way. |
| `agent_follow` | W | Keeps `distance` from a player or entity until stopped, catching up by sprinting, flying or teleporting. |
| `agent_stop` | W | Stops the current action and follow mode. |
| `agent_look` | W | Turns head and body toward a position, an entity, or a yaw/pitch. |
| `agent_chat` | W | Says a line in public chat through the normal chat pipeline. Refuses lines starting with `/`. |
| `agent_attack` | W | Hits an entity or player within reach once. Region PVP and animal-damage rules apply. |
| `agent_break` | W | Digs a block within reach with the held item and fires the real break event. |
| `agent_place` | W | Places a block from the inventory by clicking an adjacent face, as a player would. |
| `agent_use` | W | Right-clicks a block or an entity (feed, breed, leash, shear, milk, tame, name tag, mount), or uses the held item. Picks up a dropped item entity (next release). |
| `agent_inventory` | W | The body's inventory: list, select, equip, take from or put into a container, drop. `pickup` collects nearby items (next release). |
| `agent_pose` | W | Sneak, sit, sleep, jump, swing. |
| `agent_shape` | W | Changes into a living animal or monster, or back into a player. Refuses the dragon, wither, elder guardian and warden. |
| `agent_remember` | W | Saves a note (build, animal, place, player, item, other) with an optional position, or forgets one. |
| `agent_recall` | R | Searches notes by words, kind or place. MCP clients can also read a player's recent conversation and summaries. |
| `agent_ride` | W | (next release) Mounts a horse, donkey, mule, llama, camel, saddled pig or strider, boat or minecart; rides somewhere; dismounts. |
| `agent_craft` | W | (next release) Crafts from the body's inventory with the server's recipes. 3x3 recipes need a crafting table in reach. |
| `agent_sign` | W | (next release) Writes up to four lines on a sign (front or back, glowing, dye color). |
| `agent_trade` | W | (next release) Lists a villager's or wandering trader's offers and trades, paying from the body's inventory. |
| `agent_behavior` | W | (next release) Standing orders that Citizens AI runs between tasks: stay, wander or patrol; guard; greet visitors; look at players. Kept across restarts. |
| `agent_build` | W | (next release) Builds a structure file, a copy of an area, or a block list, block by block, as a job. Actions: list, survey, mark, start, pause, resume, cancel, status, undo. |

## Module tools

The module plugins from [angwdev/mmcp-modules](https://github.com/angwdev/mmcp-modules) add 65 tools, plus 5
deprecated aliases for the old `citizens_*` and `executableitems_*` names. A module's tools appear when its jar
and its plugin are installed. (D) marks DESTRUCTIVE and (A) ADMIN; the rest are READ (`*_query`, `denizen_meta`,
`denizen_script_check`) or WRITE.

| Module | Tools |
|---|---|
| LuckPerms | `luckperms_query`, `luckperms_edit`, `luckperms_delete` (D) |
| WorldGuard | `worldguard_query`, `worldguard_edit`, `worldguard_remove` (D), `worldguard_restore` (D, next release) |
| CoreProtect | `coreprotect_query`, `coreprotect_rollback` (D) |
| WorldEdit / FAWE | `worldedit_query`, `worldedit_edit`, `worldedit_apply` (D) |
| Vault | `vault_query`, `vault_edit` |
| EssentialsX | `essentials_query`, `essentials_edit` |
| PlaceholderAPI | `placeholderapi_query` |
| mcMMO | `mcmmo_query`, `mcmmo_edit` |
| Jobs Reborn | `jobs_query`, `jobs_edit` |
| Minepacks | `minepacks_query`, `minepacks_clear` (D) |
| Sentinel | `sentinel_query`, `sentinel_edit` |
| DecentHolograms | `decentholograms_query`, `decentholograms_edit` |
| TAB | `tab_query`, `tab_edit` |
| UnlimitedNameTags | `unlimitednametags_edit` |
| squaremap | `squaremap_query`, `squaremap_edit` |
| Chunky | `chunky_query`, `chunky_edit` |
| RealisticSeasons | `realisticseasons_query`, `realisticseasons_edit` |
| ChatControl | `chatcontrol_query`, `chatcontrol_edit` |
| Floodgate | `floodgate_query`, `floodgate_edit` |
| Citizens | `npc_query`, `npc_create`, `npc_edit`, `npc_shop`, `npc_commands` (A), `npc_remove` (D), `npc_restore` (D) |
| Denizen | `denizen_meta`, `denizen_script_check`, `denizen_query`, `denizen_edit`, `denizen_script` (A), `denizen_run` (A) |
| ExecutableItems | `ei_query`, `ei_item`, `ei_activator`, `ei_give`, `ei_activator_commands` (A), `ei_remove` (D), `ei_restore` (D) |
| MyPet | `mypet_query`, `mypet_command`, `mypet_edit`, `mypet_remove` (D), `mypet_restore` (D) |

The [mmcp-modules README](https://github.com/angwdev/mmcp-modules) explains each module and its known gaps.
