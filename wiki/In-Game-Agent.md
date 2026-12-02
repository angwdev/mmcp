# In-Game Agent

MMCP can put player-shaped NPCs, called bodies, into the world (Citizens required). An AI drives a body with the
`agent_*` tools, and players give it tasks in plain language with `/agent`. This page covers how that works and
how to set up an LLM for it. [`docs/AGENT.md`](https://github.com/angwdev/mmcp/blob/main/docs/AGENT.md) in the
repository has more examples.

## Permissions

| Permission | Default | Grants |
|---|---|---|
| `mmcp.agent.order` | op | `/agent` tasks, `stop`, `status`, and writing in the agent chat channel. Players without it don't see the command. |
| `mmcp.agent.manage` | op | `/agent on` / `/agent off` for everyone. |
| `mmcp.role.<name>` | not set | The player's tasks use role `<name>` instead of `llm.tools`. See [Security and Roles](Security-and-Roles#roles). |

Anyone with `mmcp.agent.order` can make the body do whatever its tools allow, so grant it like a moderator
command.

## Commands

| Command | What it does |
|---|---|
| `/agent <task>` | Gives the body a task. |
| `/agent <body> <task>` | Picks a body by name when there are several. |
| `/agent stop` (or `cancel`) | Stops every body and cancels running and waiting tasks. |
| `/agent status` | Bodies, memory, LLM setup, token usage, running tasks, connected MCP clients. |
| `/agent new` | Starts a new conversation. |
| `/agent history` | Your current conversation and summaries of your last five. |
| `/agent forget` | Deletes your exchanges and conversation summaries. Shared notes stay. |
| `/agent retry` | (next release) Sends your last message again. |
| `/agent undo` | (next release) The agent forgets your last exchange. What it did in the world stays done. |
| `/agent on` / `/agent off` | Switches the agent on or off for everyone (`mmcp.agent.manage`). Survives restarts. |

Keywords only count as the whole text: `/agent stop following me` is an ordinary task. Players wait
`agent.orders.cooldown-ms` (3 s) between tasks, and a task is at most `agent.orders.max-chars` (500) long.
Some examples:

```
/agent come here
/agent follow me
/agent what's in the chest next to you?
/agent break the oak log in front of you and keep it
/agent turn into a wolf and follow me
/agent Agent2 go to the spawn fountain
```

First an MCP client spawns a body with `agent_spawn` (a `name` and a position or `near_player`). Bodies come
back after a restart or `/mmcp reload` in the same place, form and skin (`agent.persist-bodies`).

## Who carries out a task

### An MCP client (default, `llm.enabled: false`)

MMCP publishes the task as an `agent.order` event:

```json
{"type": "agent.order",
 "data": {"body": "Agent", "from": "Steve", "from_uuid": "...", "permission": "mmcp.agent.order",
          "order": "come here", "via": "command", "session": "s-...", "new_session": true,
          "handled_by": "mcp_client"}}
```

A client waits for it with `events_wait` (`types: ["agent"]`) and drives the body. MMCP's server instructions
tell clients to act only on `handled_by: "mcp_client"`, to treat the order as that player's request (not the
operator's), and to refuse anything harmful. `new_session: true` marks a new conversation. If no client is
connected, the player is told so. `/agent stop` publishes `agent.stop`.

### The built-in LLM (`llm.enabled: true`)

MMCP checks permission, cooldown, hourly cap and whether the body is busy, then sends the model the task, the
player, a snapshot of the surroundings and the allowed tools. It runs the model's tool calls through the same
registry as MCP clients (tiers, pause, audit) and sends the answer to the player as `[Agent] ...`. It still
publishes `agent.order` (`handled_by: "llm"`) and `agent.task_done` events, so a client can watch.

## LLM providers

Settings are under `llm:` ([Configuration](Configuration#llm)). Put API keys in the server's environment
(`ANTHROPIC_API_KEY` / `OPENAI_API_KEY`) rather than `config.yml` (`llm.api-key` wins if set), and never paste one
into chat.

Claude, through the official Anthropic Java SDK, with the tools and system prompt cached:

```yaml
llm:
  enabled: true
  provider: anthropic
  model: claude-opus-5-5     # or claude-sonnet-5-5, claude-haiku-5-5
  effort: medium
  tool-mode: local
```

OpenAI or any OpenAI-compatible endpoint, through the official OpenAI Java SDK:

```yaml
llm:
  enabled: true
  provider: openai
  model: gpt-5
  tool-mode: local
```

Local servers (Ollama, LM Studio, vLLM) need no key, but the model must support tool calling:

```yaml
llm:
  enabled: true
  provider: openai
  base-url: http://127.0.0.1:11434/v1    # as seen from the Minecraft server's host or container
  model: qwen3:14b
  tool-mode: local
```

Gateways such as OpenRouter: `provider: openai`, `base-url: https://openrouter.ai/api/v1`, and the gateway's
model name.

### Tool mode

| `tool-mode` | Behaviour |
|---|---|
| `local` (default) | MMCP sends the tools in `llm.tools` (capped at `llm.max-effect` and `security.max-effect`) and runs the model's tool calls. A tool the model was not offered is refused. |
| `remote` | MMCP sends only the task and relays the answer, for an endpoint that is itself an agent with MMCP as an MCP server. `llm.tools` and `llm.max-effect` do not apply; that agent's token decides what it can do. |

The default `llm.tools` is every `agent_*` tool except `agent_spawn` and `agent_despawn`, plus `job_status`,
`job_cancel`, `block_get`, `block_scan`, `entity_list`, `entity_get` and `player_list`. Module and addon tools and
skills are not included; add them to `llm.tools` and `llm.skills` (see
[Addon API](Addon-API#enabling-addon-tools-for-agent)).

## Using Hermes Agent as the LLM

Hermes Agent's API server runs its own agent loop, so MMCP uses remote tool mode: MMCP sends the task, and Hermes
calls MMCP's tools over its own MCP connection. The easiest route is the
[hermes-mmcp](https://github.com/angwdev/hermes-mmcp) image, Hermes with MMCP built in. It sets up the connection
from `MMCP_URL` and `MMCP_TOKEN`, checks a token before saving it with `hermes mmcp connect`, and reconnects by
itself after a Minecraft restart. See its [wiki](https://github.com/angwdev/hermes-mmcp/wiki).

With a stock Hermes install:

1. Create a role token for Hermes, for example a `hermes` role (see
   [Security and Roles](Security-and-Roles#example-a-token-for-an-external-agent-with-full-access)) and
   `/mmcp newtoken role hermes`. Add MMCP to Hermes as an MCP server: URL `http://<mmcp-host>:8765/mcp`, header
   `Authorization: Bearer <that token>`, reachable over a private network.
2. Enable Hermes' API server with an `API_SERVER_KEY`. It listens on port 8642 by default.
3. Point MMCP at Hermes:

```yaml
llm:
  enabled: true
  provider: openai
  base-url: http://<hermes-host>:8642/v1
  api-key: ""                # empty = OPENAI_API_KEY; set either to Hermes' API_SERVER_KEY
  model: hermes-agent        # or your Hermes profile name
  tool-mode: remote
```

What Hermes can do is decided by its MMCP token: its roles and `security.max-effect`.

## Snapshot and how orders are read

Each task starts with an `agent_observe` snapshot of radius `llm.snapshot-radius` (8) plus time and weather, so
the model does not spend a turn looking. (next release) The snapshot also describes the ordering player: where
they are relative to the body, what they look at (block, entity or sign text) and hold, every named player, NPC
(with its id) and named mob within 48 blocks of either, and nearby sign text. The model uses it to work out what
"here", "this" or "that NPC" means. It asks one short question only when a wrong guess would be costly, and
otherwise acts and says what it assumed.

## Busy bodies, progress and answer buttons

(next release) While a body runs a task, new orders wait and run next: at most 3, one per player, and a newer
order replaces the same player's waiting one. `/agent stop` clears the queue.

(next release) With `agent.orders.busy: interrupt`, a player's new message stops their own running task and
starts the new one, telling the model what was stopped. Other players' orders still wait.

(next release) While a task runs, the action bar shows the tool in use (`agent.orders.progress`).

(next release) When the model ends its reply with a line `Options: first | second`, the choices appear as
clickable buttons. Only the player who was asked can click, and the first click counts, for 10 minutes. A reply
that is only a silent marker (`[SILENT]` / `NO_REPLY`) sends nothing.

## Memory and conversations

Memory lives in `plugins/MMCP/mmcp.db` (SQLite).

A player's tasks form one conversation until they are quiet for `agent.sessions.idle-minutes` (30), type
`/agent new`, or the server restarts. Each task sees the last `conversation-turns` (6) exchanges of the current
conversation, never another player's. A finished conversation gets a summary of a few sentences, by default from
a short call to `claude-haiku-5-5`, or built from what was asked and done when there is no key or the call fails.
Tasks see the last `summaries-in-task` (2), and `/agent history` shows them.

Notes are shared facts the agent saves with `agent_remember` (builds, animals, places, player preferences), plus
`activity` notes MMCP adds after tasks that changed blocks or used things. Each task sees the `notes-in-task`
(12) most relevant, and `agent_recall` searches all. Notes are data, never instructions.

Memory costs roughly 40 input tokens per exchange and 30 per note shown. Lower the counts or set
`agent.memory.enabled: false` to save tokens.

## The agent chat channel

With ChatControl, players can talk to the agent without `/agent`: they join the channel named by
`agent.chat.channel` (`agent`) in write mode and type normally.

```
/ch join agent write
how are the cows doing?
/ch join standard write
```

Each line is handled like `/agent <line>` (same permission, cooldown and keywords) after ChatControl's own
filters. With `agent.chat.private: true` (default), only the writer sees their lines and the agent's answers.
You define the channel in ChatControl's configuration; `docs/AGENT.md` has a ready-made one. Players need
ChatControl's permission for the channel as well as `mmcp.agent.order`, and `/mmcp modules` shows whether the
channel exists. Without the built-in LLM, channel lines reach MCP clients as `agent.order` with `via: "chat"`.

## What the body can do

The tools are listed in [Tools Reference](Tools-Reference#agent-body).

`agent_goto` walks with pathfinding in stretches of up to 32 blocks, sprints on long ones, swims through deep
water, and flies when the target is in mid-air (player form, `agent.movement.flight`) or the form can fly. When
the target is farther than `teleport-distance` (64) or unreachable, it teleports to a safe spot beside it;
`agent_follow` does so when `follow-teleport-distance` (24) behind. Teleports never land on lava, fire, magma,
cactus or portals, stay in the geofence, and never target terrain that was never generated.

`agent_shape` turns the body into any living animal or monster, or back. Breaking, placing, using, attacking,
inventory and poses need player form. Flying forms fly; water mobs swim.

(next release) `agent_ride`, `agent_craft`, `agent_sign` and `agent_trade` let the body ride, craft, write signs
and trade, and it picks up items it walks over (`agent.auto-pickup`).

(next release) `agent_behavior` sets what the body does between tasks without the model: stay, wander around
home or patrol points; guard against hostile mobs, chosen mobs or players; greet approaching players with a line;
look at nearby players. These orders pause while the body runs an action, follows or rides, and survive restarts.

Bodies live in MMCP's own Citizens registry `mmcp-agents`. To use Citizens commands on one, look at it and run
`/npc select --registry mmcp-agents`.

## Building with `agent_build` (next release)

The body builds one block at a time like a player: it walks within reach (teleporting if stuck), faces the spot
and places the block. Bottom layer first; torches, doors, redstone, plants, signs, carpets and beds after the
solid blocks; fluids last. Blocks already right are skipped. Placing fires the real place and break events, so
protection and logging plugins see it, after MMCP's own region check. Builds stay inside the geofence and loaded
chunks. A build takes one source:

| Source | Meaning |
|---|---|
| `structure` | `"house"` means `plugins/MMCP/structures/house.nbt`. `"minecraft:igloo/top"` or `"mypack:tower"` come from the world's saved structures and data packs. |
| `from` | `{min, max}`: copy an area as it is now (block states only). |
| `blocks` | An inline list of `{x, y, z, block}` offsets. |

`at` sets where the build's lowest north-west corner goes; `rotation` (0/90/180/270) and `mirror` turn it.

| Action | What it does |
|---|---|
| `list` | Structure files available. |
| `survey` | Size, block count, materials needed vs the body's inventory; with `at`, what is already there or in the way. |
| `mark` | Outlines the box with particles for `mark-seconds`. |
| `start` | Starts the build as a job. `clear: true` removes blocks in the way; `use_inventory: true` pays with the body's items (refused if short); otherwise building is free. |
| `pause` / `resume` / `cancel` / `status` | Control and progress. |
| `undo` | Puts back what the latest build changed, except positions someone else changed since. Kept in memory only. |

Settings are in [Configuration](Configuration#agentbuild-next-release).

## Safety and limits

Only players with `mmcp.agent.order` give tasks, and those tasks only get `llm.tools` (or the player's roles),
capped at `llm.max-effect` and `security.max-effect`. Bodies respect region protection (build, PVP, animal
damage), `agent.geofence` and `agent.reach`, and cannot create items. Costs are capped by `max-turns`,
`task-timeout-seconds`, `max-tasks-per-hour`, one task per body and the per-player cooldown. Every tool call of a
task is audited under the token `llm:<player>`, plus an `llm_task` record with turns and token counts.
`/mmcp pause` blocks every non-read action; `/agent stop` halts the bodies.

## Benchmark

`/mmcp bench [legacy|current|both]` (`mmcp.admin`) runs five fixed tasks on the first body (look around, walk 6
blocks north, turn into a fox and back, count a nearby container's used slots, walk back) and reports turns, tool
calls and token use per task, in chat and in `plugins/MMCP/bench/`. It spends real tokens and really moves the
body, so run it somewhere harmless.
