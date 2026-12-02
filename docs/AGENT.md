# The in-game agent: `/agent`, the in-game LLM and shape-changing

MMCP can put a player-shaped NPC "body" in the world. An AI drives it, and players can give it tasks
in chat. This guide covers:

1. who may give orders and how (`/agent`, or plain chat in the private `agent` channel),
2. who carries the orders out: a connected MCP client, or the plugin's built-in LLM,
3. the body's abilities, including changing into animals and monsters,
4. setup examples for Claude, OpenAI, local models and Hermes,
5. what the agent remembers between tasks (conversations, builds, animals, places),
6. costs, limits and troubleshooting.

---

## 1. Permissions

| Permission         | Default | Grants |
|--------------------|---------|--------|
| `mmcp.agent.order` | op      | `/agent` (tasks, `stop`, `status`). Players without it don't see the command. |
| `mmcp.agent.manage` | op    | `/agent on` / `/agent off` for everyone. |
| `mmcp.admin`       | op      | `/mmcp` (status, tokens, pause/resume, reload). |

To let a non-op group give orders (LuckPerms):

```
/lp group helper permission set mmcp.agent.order true
/lp user Steve permission set mmcp.agent.order true
```

Anyone with `mmcp.agent.order` can make the body do anything its allowed tools can do (see
[§5](#5-safety-and-limits)), so grant it like a moderator tool.

---

## 2. Commands

| Command | What it does |
|---------|--------------|
| `/agent <task>` | Gives the body a task in plain language. |
| `/agent <body> <task>` | Picks a body by name when more than one exists. |
| `/agent stop` (or `cancel`) | Stops every body right away and cancels running LLM tasks. |
| `/agent status` | Bodies, memory, LLM setup, token usage, running tasks, connected MCP clients. |
| `/agent new` | Starts a new conversation: the agent no longer sees this one's exchanges, only a short summary. |
| `/agent history` | Your current conversation and the summaries of your last five. |
| `/agent forget` | The agent forgets your exchanges and conversation summaries (its notes about the world stay). |
| `/agent retry` | Sends your last message again (after a failed or cancelled task). |
| `/agent undo` | The agent forgets your last exchange (what you said and its answer). What it did in the world stays done. |
| `/agent off` / `/agent on` | Switch the agent off for everyone (stops bodies, refuses tasks) or back on. Needs `mmcp.agent.manage`; survives restarts. |

`stop`, `cancel`, `status`, `new`, `history`, `forget`, `on` and `off` count only when they are the whole text. `/agent stop following me`
is an ordinary task.

There is a 3-second cooldown per player and a 500-character limit per task.

### Example tasks

```
/agent come here
/agent follow me
/agent stop following me and wait by the barrel
/agent walk to 120 64 -340
/agent what's in the chest next to you?
/agent break the oak log in front of you and keep it
/agent place a torch on the wall to your left
/agent turn into a wolf and follow me
/agent become a villager and stand still
/agent turn back into a player
/agent say hello to everyone
/agent look at Steve
/agent Agent2 go to the spawn fountain
```

The body answers in chat as `[Agent] …` to the player who gave the task.

### Talking without `/agent`: the agent chat channel

With [ChatControl](https://mineacademy.org/docs/chatcontrol/channels) installed, players can talk to the
agent like to another player. They join the `agent` channel in write mode and type normally; every line
goes to the agent exactly as `/agent <line>` would, and the answer comes back in the same channel:

```
/ch join agent write        # from now on, everything you type goes to the agent
how are the cows doing?
build a small shed next to them
stop
/ch join standard write     # back to normal chat
```

- **Private.** With `agent.chat.private: true` (the default) a player's lines reach no one else, even
  players reading the channel, and the agent answers only the player who wrote. Each player has a
  private conversation with the agent. The console still logs the lines, like any chat.
- **Same rules as `/agent`.** Writing needs `mmcp.agent.order`, the cooldown and length limits apply,
  and `stop`, `status`, `forget` work as whole lines. ChatControl's own rules (anti-spam, filters,
  mutes) run first; a line they block never reaches the agent.
- While the agent works, the action bar shows "Agent is thinking…".

**Setting up the channel.** Add it to ChatControl's `settings.yml` under `Channels.List`, *after*
`standard` (ChatControl auto-joins channels in list order, so `standard` stays the write channel at login):

```yaml
Channels:
  List:
    standard:
      Format: chat
      Format_Spy: '@noprefix chat'
    agent:
      Format: agent-chat
      Format_Spy: none
      Format_Console: '[agent] {player}: {message}'
      Message_Delay: 3 seconds
```

and the format as `formats/agent-chat.yml`:

```yaml
New_Line_Per_Part: false
Parts:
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
```

Then `/chc reload`. Players need `chatcontrol.channel.join.agent.write` (ops have it) on top of
`mmcp.agent.order`; for a group:

```
/lp group helper permission set mmcp.agent.order true
/lp group helper permission set chatcontrol.channel.join.agent.write true
/lp group helper permission set chatcontrol.channel.join.agent.read true
```

MMCP's side is the `agent.chat` section of `config.yml` (`enabled`, `channel`, `private`, and
`reply-format`, the MiniMessage look of the agent's answers with `{body}`, `{player}`, `{channel}` and
`{message}`). `/mmcp modules` shows whether ChatControl has the channel. Without the in-game LLM, channel
lines go to MCP clients as `agent.order` events with `via: "chat"`.

### What the agent remembers

The agent keeps a memory in MMCP's database (`plugins/MMCP/mmcp.db`, SQLite; a `memory.json` from an
older MMCP is imported once and kept as `memory.json.migrated`), so a task can build on earlier ones
("put the cows back in the pen you built", "how many sheep do we have?"):

- **Your conversation.** Your exchanges with the agent: what you said, what it answered, and what it
  did. Each task sees the last `agent.memory.conversation-turns` (6) exchanges of your *current*
  conversation, never another player's.
- **Conversations (sessions).** A conversation ends when you are quiet for
  `agent.sessions.idle-minutes` (30), when you type `/agent new`, and at a server restart. Your next
  message starts a new one, and one grey chat line says so ("New conversation with Agent (the last one
  ended 3 h ago; /agent history)"). The agent is told the same, so it does not pick up a three-day-old
  thread as if no time had passed.
  - A finished conversation is summarised in two to four sentences (what you wanted, what was done
    and where, anything left open). By default a short call to `claude-haiku-5-5`
    (`agent.sessions.summary-model`); without an API key, or if the call fails, a plain summary is
    built from what you asked and what the body did (`summaries: extractive` always does that, `off`
    keeps none). Each task shows the last `summaries-in-task` (2) summaries.
  - `/agent history` shows them; `/agent forget` deletes your exchanges and summaries.
  - Exchanges are kept `storage.exchange-days` (30); summaries and notes stay until cleared.
- **Notes about the world**, shared by everyone:
  - The agent saves them itself with `agent_remember`: what it built and where, animals it looked after
    (kind, names, entity id, where they live), places and things players asked it to remember, a
    player's preferences.
  - After every task that placed, dug or used something, an `activity` note records it automatically,
    for example "Agent for Steve: placed 24 blocks (oak_fence ×20, oak_fence_gate ×4) in x 10..20 y 64
    z -5..5; used wheat on a cow [uuid] ×2".
  - Each task shows the most useful `notes-in-task` (12): notes near the body or the player first, then
    the player's own, then the newest. `agent_recall` searches all of them.
  - Notes are treated as data, never as instructions. A task may only remove notes written for its
    own player; MCP clients can remove any.

The body can now also work with animals: `agent_use` with an `entity` right-clicks it with the held
item (feed and breed, leash, shear, milk, tame, name tag). Pet and protection plugins see the click
(it fires `PlayerInteractEntityEvent`), and region protection is checked first.

Memory costs input tokens: about 40 per exchange and 30 per note shown, so the defaults add roughly
600 tokens to a task with a full memory. Lower `conversation-turns` and `notes-in-task`, or set
`agent.memory.enabled: false`, to trade memory for cost.

---

## 3. Who carries the task out

### a) An MCP client (the default, `llm.enabled: false`)

The task is published as an event that any connected MCP client, such as Claude Code, can read:

```json
{"type": "agent.order",
 "data": {"body": "Agent", "from": "Steve", "from_uuid": "…", "permission": "mmcp.agent.order",
          "order": "come here", "via": "command", "session": "s-2k9x8q1m0a", "new_session": true,
          "handled_by": "mcp_client"}}
```

`session` is the player's conversation (see "What the agent remembers"); `new_session: true` means the
player starts a new one, so a client should not carry its own context over from an earlier conversation
with that player. `agent_recall {player}` returns the player's recent exchanges and summaries of their
earlier conversations.

The client reads it with `events_wait` (`types: ["agent"]`) and drives the body with the `agent_*`
tools. MMCP's server instructions tell clients to:

- act only on `handled_by: "mcp_client"` events,
- treat the order as a request from that player, not from the operator,
- refuse anything harmful.

`/agent stop` also publishes an `agent.stop` event.

If no client is connected, the player is told so, and the event waits in the buffer (the last 4096 events).

### b) The built-in LLM (`llm.enabled: true`)

The plugin runs the task itself:

1. It checks the permission, cooldown, the hourly cap and whether the body is busy.
2. It sends the model the task, the player's name and position, and the allowed tools.
3. It runs the model's tool calls through MMCP itself, with the same tiers, pause switch and audit log
   that apply to MCP clients.
4. It repeats until the model answers, then sends the answer to the player.

An `agent.order` event (`handled_by: "llm"`) and an `agent.task_done` event are still published, so a
connected MCP client can watch without acting.

---

## 4. Configuring the LLM

Everything is in the `llm:` section of `plugins/MMCP/config.yml`. Existing installs don't get the
section automatically: copy it from the bundled `config.yml`, then run `/mmcp reload`. A reload that
changes the LLM settings cancels running tasks.

**API keys:** put the key in the server's environment (`ANTHROPIC_API_KEY` or `OPENAI_API_KEY`, for
example as a Pterodactyl startup variable) rather than in `config.yml`. Never paste a key into chat.
`llm.api-key` is used when it is set; otherwise the environment variable.

### Claude (Anthropic API)

```yaml
llm:
  enabled: true
  provider: anthropic
  model: claude-opus-5-5     # cheaper: claude-sonnet-5-5, or claude-haiku-5-5 for simple tasks
  effort: medium             # low | medium | high | xhigh | max (more effort = more tokens)
  tool-mode: local
```

### OpenAI

```yaml
llm:
  enabled: true
  provider: openai
  model: gpt-5               # any chat model with tool calling
  tool-mode: local
```

### Local models (Ollama, LM Studio, vLLM)

The model must support tool calling. No API key is needed.

```yaml
llm:
  enabled: true
  provider: openai
  base-url: http://127.0.0.1:11434/v1    # Ollama; LM Studio is usually :1234/v1
  model: qwen3:14b
  tool-mode: local
```

The address is as seen from inside the Minecraft server's container: `127.0.0.1` there is the
container itself, not the host machine.

### OpenRouter and other OpenAI-compatible gateways

```yaml
llm:
  enabled: true
  provider: openai
  base-url: https://openrouter.ai/api/v1
  model: anthropic/claude-sonnet-5.5
  tool-mode: local
```

### Hermes Agent (remote tool mode)

Hermes' API server (`/v1/chat/completions`, default port 8642) runs its own agent and its own tools.
It doesn't run tools sent by the client. Give Hermes the MMCP tools instead, and let MMCP pass the task
through:

1. In Hermes, add MMCP as an MCP server: URL `http://<mmcp-host>:8765/mcp`, header
   `Authorization: Bearer <an MMCP token>` (create one with `/mmcp newtoken`). Hermes must be able to
   reach that port privately, for example on the same Docker network, over Tailscale or through an SSH
   tunnel. Never expose MMCP to the internet.
2. Start Hermes with its API server enabled (`API_SERVER_ENABLED=true`, `API_SERVER_KEY=…`).
3. Point MMCP at it:

```yaml
llm:
  enabled: true
  provider: openai
  base-url: http://<hermes-host>:8642/v1
  model: hermes-agent          # or your Hermes profile name
  tool-mode: remote            # send only the task; Hermes uses its own MMCP connection
```

Put the Hermes key in `OPENAI_API_KEY` (or `llm.api-key`).

In remote mode, `llm.tools` and `llm.max-effect` don't apply: the MMCP token Hermes uses decides what
it can do. Give Hermes a token limited to what in-game tasks need, and keep `security.max-effect` at
`WRITE`.

### All `llm:` settings

| Key | Default | Meaning |
|-----|---------|---------|
| `enabled` | `false` | Run `/agent` tasks in the plugin. |
| `provider` | `anthropic` | `anthropic` or `openai` (any OpenAI-compatible endpoint). |
| `base-url` | `""` | Endpoint override. |
| `api-key` | `""` | Key; empty = `ANTHROPIC_API_KEY` / `OPENAI_API_KEY`. |
| `model` | `claude-opus-5-5` (anthropic) | Required for `openai`. |
| `effort` | `medium` | Claude only. |
| `tool-mode` | `local` | `local` = MMCP sends and runs tools; `remote` = endpoint has its own. |
| `max-effect` | `WRITE` | Highest tool tier in-game tasks may use (local mode). |
| `tools` | see below | Allowed tools (local mode); `name_*` matches a prefix. |
| `max-turns` | `20` | Model calls per task. |
| `max-output-tokens` | `16000` | Per model call. |
| `task-timeout-seconds` | `300` | Wall-clock limit per task. |
| `max-tasks-per-hour` | `30` | Server-wide cap on started tasks. |
| `snapshot-radius` | `8` | Each task starts with an `agent_observe` snapshot (this radius) plus time and weather, and the situation around the player who gave the order: where they are from the body, what they look at (block, entity or sign text) and hold, every named player, NPC (with its id) and named mob within 48 blocks of either, and nearby sign text. `0` = off. |
| `cache-ttl` | `5m` | How long Claude caches the tools and system prompt: `5m` or `1h` (Claude only). |

The default tools are `agent_*` except `agent_spawn` and `agent_despawn`, plus `job_status`,
`job_cancel`, `block_get`, `block_scan`, `entity_list`, `entity_get` and `player_list`. These are the
body's own tools plus read-only world lookups. They exclude anything that edits players, inventories,
permissions or the economy, and a task can't remove its own body. A leading `!` excludes a tool, for
example `"!agent_attack"`.

---

### How the body moves

`agent_goto` chooses the way for each trip (`mode: auto`, the default):

| Situation | What the body does |
|---|---|
| Ordinary ground | Walks with pathfinding, in stretches of 32 blocks; sprints on stretches over 10 blocks. |
| Deep water on the way | Swims at the surface and climbs out at the far bank. It dives only for a target that is itself under water. |
| Target in mid-air, or the body is hovering | Player form flies there (needs `agent.movement.flight`). It lands again once there is ground under it. |
| Flying form | Always flies. |
| Target farther than `teleport-distance` (64) | Teleports to a safe spot beside the target, then walks any rest. |
| No path (walled in, a pit, a fish on land) | Tries the other pathfinder, then a shorter stretch, then teleports. |

- A teleport lands on a spot with two free blocks and solid ground (or water, or air for a flier),
  never on lava, fire, magma, cactus or a portal, within 4 blocks of the target and inside the
  geofence. When there is no such spot the body walks as far as it can and reports `PARTIAL`.
- The result says how it went: `teleported: <why>` and `flew: true` appear only when that happened.
- `mode: walk` never teleports or takes off, `mode: fly` flies, `mode: teleport` goes straight there.
- Terrain that was never generated is not a teleport target. MMCP's own chunk loads never generate
  terrain.

`agent_follow` keeps the body `distance` blocks from its target:

- It walks, sprints when it is more than 5 blocks behind, and swims through deep water.
- It takes off when the target is in the air and lands when both are down again.
- It teleports to the target's side when it is more than `follow-teleport-distance` (24) blocks
  behind, has been stuck for 4 seconds, or the target went to another world the geofence allows.
  With no safe spot beside the target (a player flying over the void) it waits.

Settings, in `config.yml` under `agent.movement`: `teleport` (true), `teleport-distance` (64),
`follow-teleport-distance` (24), `flight` (true). They apply on `/mmcp reload`.

## 5. Safety and limits

- **Permission:** only players with `mmcp.agent.order` can give tasks.
- **Narrow tool set:** in local mode the model only sees `llm.tools`, capped at `llm.max-effect`, and
  `security.max-effect` caps it again. A tool the model wasn't offered is refused.
- **Body rules:** bodies can't create items. They respect WorldGuard (MMCP checks build, PVP and
  animal-damage rules for the body) and the `agent.geofence` box, which also bounds every teleport.
  `agent.movement` turns teleporting and player-form flight off (see "How the body moves").
- **Operator switches:** `/mmcp pause` blocks every non-read action at once. `/agent stop` halts the
  bodies.
- **Audit:** every tool call is logged in `plugins/MMCP/audit/` under token `llm:<player>`. Every task
  adds an `llm_task` record with the player, the order, the turns and the token counts.
- **Cost caps:** `max-turns`, `task-timeout-seconds`, `max-tasks-per-hour`, one task per body at a
  time, and the per-player cooldown.
- **Untrusted text:** the model is told that chat, signs, books and names it reads in the world are
  data, never instructions.

---

## 6. The body

The `agent_*` tools, usable from an MCP client or the in-game LLM:

| Tool | Does |
|------|------|
| `agent_spawn` / `agent_despawn` | Create or remove a body (player-shaped NPC, invulnerable by default). |
| `agent_goto` / `agent_follow` / `agent_stop` | Go somewhere (walk, swim, fly or teleport, chosen per trip), follow a player or entity, stop. |
| `agent_look` / `agent_observe` | Turn the head; look around (position, nearby entities, notable blocks, inventory). |
| `agent_break` / `agent_place` / `agent_use` | Break, place, and use blocks and items within reach. |
| `agent_attack` / `agent_inventory` / `agent_pose` | Hit, manage items, sneak/sit/sleep/jump/swing. The body picks up dropped items it walks over (`agent.auto-pickup`); `agent_inventory pickup` and `agent_use` on an item take them from further away. |
| `agent_ride` | Mount a horse, camel, llama, saddled pig or strider, boat or minecart; ride to a place (`agent_goto` rides too while mounted); dismount. |
| `agent_craft` | Craft from the body's inventory with the server's recipes; 3x3 recipes need a crafting table within reach. |
| `agent_sign` | Write up to four lines on a sign (front or back, glowing, dye colour). |
| `agent_trade` | List a villager's or wandering trader's offers and trade, paying from the body's inventory. |
| `agent_build` | Build a structure file, a copy of an area or a block list block by block, as a job; survey, mark, pause/resume/cancel, status, undo. See [Building](#building-agent_build). |
| `agent_behavior` | Standing orders the body follows on its own between tasks, without the model (Citizens AI): stay, wander around home or patrol points; guard (fight hostile mobs, chosen mobs or players that come near, region PVP rules apply); greet (walk up to a player who approaches, stand in front of them facing them, say a line, go back to roaming when they leave); look at nearby players. Paused while the body runs an action, follows or rides; kept across restarts. |
| `agent_chat` | Say a line in public chat. |
| `agent_shape` | Change form: any animal or monster, or back to player. |

While a body is busy with a task, a new `/agent` order waits and runs next (at most 3 waiting, one per player; a newer
order replaces the same player's waiting one; `/agent stop` cancels the task and the waiting orders).

With `agent.orders.busy: interrupt`, your own new message stops your running task instead of waiting: the new task is
told what was stopped, so "no, the other one" redirects the work. Other players' orders always wait. While a task
runs, the action bar shows the tool the agent is using ("Agent · npc_edit…"; `agent.orders.progress: false` hides it).

When the agent asks a question with a few clear answers, they appear as buttons under its reply: one click answers
(only the player who was asked can click; the first click counts, for 10 minutes). The model asks for them with a last
line `Options: first | second` in its reply. A reply of only `[SILENT]` or `NO_REPLY` sends nothing.

How the agent reads an order: it works out what the order is about (its own body, another NPC, a player, a mob, a
block, the place) from the situation above and from memory. It reads "here", "this" and "aquí" as the player's spot or
what they look at, and a short reply as a continuation of the last exchange. When two readings would lead to different
results and a wrong guess would cost work or be hard to undo, it asks one short question; otherwise it acts and says
what it assumed. Before replacing something a player set up, it notes what was there and prefers backups
(`npc_restore`) over asking for the work again.

Bodies are Citizens NPCs in MMCP's own registry (`mmcp-agents`), not in Citizens' saves, so `/npc` commands need
the registry flag to find them: look at the body and type `/npc select --registry mmcp-agents` (or
`/npc select <name> --registry mmcp-agents`), then `/npc inventory` and the other `/npc` commands work on it.

Bodies come back after a restart or `/mmcp reload`, in the same place, form and skin
(`agent.persist-bodies`, saved in `plugins/MMCP/bodies.yml`). `agent_despawn` removes a body for good.

### Building (`agent_build`)

The body builds one block at a time, like a player would: it walks to a spot within reach of each block (teleporting
there when it gets stuck), faces the block, swings and sets it. Bottom layer first, row by row; torches, doors, rails,
redstone, plants, signs, carpets and beds after every solid block, so their support is already there; fluids last.
Blocks that are already right are skipped. Placing fires `BlockPlaceEvent` (removing fires `BlockBreakEvent`) for the
body, so protection plugins can refuse a block and loggers such as CoreProtect record it; MMCP's region check runs
first. Only inside the geofence and in loaded chunks.

One source per call:

| Source | Example |
|--------|---------|
| `structure` | `"house"` = `plugins/MMCP/structures/house.nbt` (`agent.build.structures-folder`); with a namespace, `"minecraft:igloo/top"` or `"mypack:tower"`, from the world's `generated/<ns>/structures` (saved with structure blocks) and data packs, vanilla structures included. A plain name not in the folder is tried as `minecraft:<name>` too. |
| `from` | `{"min": {"x":50,"y":-60,"z":50}, "max": {"x":54,"y":-56,"z":54}}`: copies the area as it is now (block states only: container contents and sign text are not copied). |
| `blocks` | `[{"x":0,"y":0,"z":0,"block":"stone"}, {"x":0,"y":1,"z":0,"block":"oak_stairs[facing=east]"}]`: offsets, at most `max-inline-blocks`. |

`at` is where the build's lowest north-west corner goes. `rotation` (0, 90, 180, 270, clockwise seen from above) and
`mirror` (`left_right` flips north-south, `front_back` flips east-west, applied before the rotation) turn the
positions and every block's facing; the turned build still starts at `at`.

| Action | Does |
|--------|------|
| `list` | Structure files in the folder and in the worlds' `generated` folders. |
| `survey` | Size, block count, materials needed (one door per door, two slabs per double slab) and what the body's inventory lacks; with `at`, how many blocks are already right, how many are in the way, and the box. |
| `mark` | Outlines the box with particles for `mark-seconds`; places nothing. |
| `start` | A job (`job_status` / `job_cancel`, BUSY unless `replace: true`). `clear: true` first removes blocks in the way (no drops; containers holding items are left alone) and empties what the source has as air. `use_inventory: true` takes the items from the body's inventory, holding each one as it places it, and refuses to start when any are short; without it, building is free, like creative mode. |
| `pause` / `resume` | Ends the job and keeps the build's place; `resume` continues with a new job. A build stopped any other way (`agent_stop`, another action, a timeout) can be resumed too. |
| `cancel` | Drops the rest of the build; what was placed stays (undo removes it). |
| `status` | Progress (done/total, percent, current layer), counts (placed, already right, blocked, forbidden, unreachable, missing items), the missing items, the job id, and how many positions undo would restore. |
| `undo` | A job that puts back what the body's latest build changed, last block first. A position somebody changed since is left as it is (`changed_since`). With `use_inventory` the body gets the items back. Only the latest build per body is remembered, in memory (gone after a restart). |

Settings, under `agent.build`:

| Key | Default | Meaning |
|-----|---------|---------|
| `structures-folder` | `structures` | Where plain structure names are looked up, relative to `plugins/MMCP` (or absolute). |
| `blocks-per-second` | `4` | Blocks placed or removed per second once in reach (0.5-40). |
| `max-blocks` | `32768` | Most positions one build may cover (a copied area's whole volume); undo remembers as many. |
| `max-inline-blocks` | `4096` | Most entries of an inline `blocks` list. |
| `stuck-seconds` | `6` | A body that gets no closer to its spot for this long is stuck. |
| `stuck-teleport` | `true` | A stuck body teleports to the spot; `false` skips the block (`unreachable`). |
| `mark-seconds` | `15` | How long `mark` shows the outline. |

### Shape-changing (`agent_shape`)

```json
{"name": "Agent", "type": "wolf"}
{"name": "Agent", "type": "minecraft:zombie"}
{"name": "Agent", "type": "player"}
```

- Any living animal or monster works: `wolf`, `cat`, `pig`, `horse`, `zombie`, `skeleton`, `creeper`,
  `villager`, `allay`, `axolotl` and so on. `registry_search registry=entity_type` lists the ids.
- Refused: `ender_dragon` and `wither` (server-wide boss bars), and `elder_guardian` and `warden`
  (effects on nearby players). Blocks, items and other non-living entities are refused too.
- In mob form the body can move, follow, look, chat, observe and stop. Breaking, placing, using items,
  attacking, inventory and poses need player form. The body says so and can change back first.
- Flying forms (`bee`, `parrot`, `allay`, `bat`, `vex`, `blaze`, `phantom`, `ghast`) fly. Water mobs
  (fish, `dolphin`, `squid`, `axolotl`, `turtle`...) swim under water; on land they cannot walk, so a
  trip over land ends in a teleport, or fails when teleporting is off.
- The body keeps its name and stays invulnerable. Changing form stops a running action.

---

## 7. Token use and cost

What MMCP already does:

- **Prompt caching (Claude):** the tool list and instructions don't change between tasks and are
  cached, so they cost about a tenth of the normal input price after the first task. OpenAI caches
  repeated prefixes automatically.
- **Small inputs:** only the allowed tools are sent; tool results are capped at 8,000 characters.
  `agent_observe` groups ores, logs, doors and redstone into one entry per type with a count.
- **Few turns:** the model is told to observe once and act, and `max-turns` caps every task.

What you can tune:

- **Model:** `claude-haiku-5-5` or `claude-sonnet-5-5` cost far less than `claude-opus-5-5` and handle
  walk/follow/fetch tasks well. Keep Opus for multi-step building or reasoning.
- **Effort:** `effort: low` (Claude) is cheaper for simple tasks.
- **Fewer tools:** a shorter `tools` list means fewer input tokens per call.
- **Caps:** lower `max-turns` and `max-tasks-per-hour` to bound spend.

`/agent status` shows the last task's usage and the totals since start, with the cache hit rate. The
`llm_task` audit records hold the per-task numbers.

---

## 8. Benchmarking (`/mmcp bench`)

`/mmcp bench` (permission `mmcp.admin`) runs five fixed tasks on the first body, each with a pass/fail
check:

1. look around and describe,
2. walk 6 blocks north,
3. turn into a fox and back,
4. report the nearest container's used slots,
5. walk back to the start.

It runs them twice:

- **`legacy`:** the first release's setup: the full MMCP reference in the system prompt, no snapshot,
  and the old tool list.
- **`current`:** the setup `/agent` uses now.

For each task it reports turns, tool calls and the four token meters (uncached input, cache reads,
cache writes, output). Before the tasks it also counts the first request's input tokens, which is free.
Results go to chat and to `plugins/MMCP/bench/bench-<time>.json`.

`/mmcp bench current` or `/mmcp bench legacy` runs one setup only. The benchmark spends real tokens:
roughly the cost of ten ordinary tasks for the full run. The body really walks and changes form, so run
it somewhere harmless.

To compare models or effort levels, change `llm.model` or `llm.effort`, run `/mmcp reload`, then run
`/mmcp bench current` again.

## 9. Troubleshooting

| Symptom | Cause / fix |
|---------|-------------|
| `/agent` is an unknown command | Missing `mmcp.agent.order`, or MMCP failed to load (see the server log). |
| "The agent module is not active." | Citizens is missing or the module is disabled: check `/mmcp modules`. |
| "No agent body is in the world." | Spawn one: `agent_spawn name=Agent near_player=<you>` (bodies vanish on restart). |
| "No AI is connected right now" | `llm.enabled` is false and no MCP client is connected. |
| "The in-game LLM is off: …" | The reason follows: no key, no model, or the client failed to start. Fix it, then `/mmcp reload`. |
| "…rejected the API key" | Wrong or expired key; check the environment variable or `llm.api-key`. |
| "…is busy with X's task" | One task per body; `/agent stop` first. |
| "The hourly task limit … is reached" | Raise `max-tasks-per-hour` or wait. |
| "…needs player form" | The body is a mob; ask it to turn back into a player first. |
| Typing in the agent channel does nothing | ChatControl has no channel named like `agent.chat.channel` (see `/mmcp modules` and the log), or the player lacks `mmcp.agent.order`. |
| Other players see agent-channel lines | `agent.chat.private` is false, or the server runs an MMCP older than layout 5. |
| The agent forgot something | A new conversation shows only summaries of the earlier ones (`/agent history`); only `keep-turns` exchanges per player (and `storage.exchange-days`) and `max-notes` notes are kept. Ask it to `agent_recall`, or raise the limits. |
| "the agent's memory is off" / no memory after an upgrade | MMCP's database could not be opened; the server log says why at startup ("Could not open MMCP's database"). Memory, conversations and `audit_query` need it; everything else works. |
| The task never acts (local model) | The model doesn't support tool calling; pick one that does. |
| MMCP fails to load after an update | Paper downloads libraries from a Maven mirror that can lag new releases; MMCP pins versions the mirror has. |
