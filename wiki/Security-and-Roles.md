# Security and Roles

Read this before you hand out a token or raise a limit. A read-only token can only look around; an ADMIN token
can run console commands and edit plugin files. You control this with tokens, the tier ceiling, roles, the
command policy, the pause switch and the audit log, and MMCP checks them on every call, not only by hiding tools.

## Tiers

Every tool has one tier, the most it can do:

| Tier | Meaning | Examples |
|---|---|---|
| `READ` | Looks only. | `server_status`, `block_get`, `entity_list`, `agent_observe` |
| `WRITE` | Reversible changes to the world, entities, bodies, chat, plugin data. | `block_set`, `entity_spawn`, `chat_send`, `agent_goto` |
| `DESTRUCTIVE` | Deletes or overwrites. Two steps: preview, then confirm. | `block_fill`, `player_moderate`, module `*_delete` and rollbacks |
| `ADMIN` | Runs console commands, reads and writes plugin-folder files, stores executable content. | `command_run`, `file_write`, `server_logs`, `audit_query` |

A call gets the lowest of: `security.max-effect` (default `WRITE`, applies to every token), the token's scope
(`readonly` stops at READ), the token's roles if it has any, and for in-game tasks `llm.max-effect` and
`llm.tools` (local mode) or the player's roles. A call above that fails with `TIER_DENIED`, naming the limit.
`mmcp_catalog` shows the caller's limit, roles, and which tools are hidden and why.

### DESTRUCTIVE is two-step

The first call returns a preview and a `confirm_token`, bound to a hash of the exact arguments, single-use, valid
for `security.confirm-ttl-seconds` (120). The second call, with the same arguments plus `confirm_token`, executes.
The server allows `limits.destructive-per-minute` (10) DESTRUCTIVE calls per minute.

### Nothing below ADMIN runs commands

Below ADMIN, MMCP refuses command blocks, command minecarts and `run_command` click events in chat, and the
modules refuse command-running region flags, PlaceholderAPI's javascript expansion, Denizen scripts, hologram click actions and NPC command traits.
The LuckPerms module treats grants of wildcards, `luckperms.*`, `mmcp.*` or op-level nodes (or joining a group
that has them) as privilege escalation and refuses them at WRITE.

## Tokens

MMCP creates the first token on first start. A new token is shown once: written to `plugins/MMCP/token.txt`
(owner-only) and, for an op in game, shown as a click-to-copy button. It never goes to the log. MMCP keeps only a
SHA-256 hash in `tokens.yml` and compares in constant time. `/mmcp token` lists ids, scopes or roles and creation
dates; `/mmcp revoke <id>` revokes one. `/mmcp reload` re-reads `tokens.yml`, and MMCP never overwrites one that
is not valid YAML.

| Token kind | Command | Reaches |
|---|---|---|
| Full | `/mmcp newtoken` | Everything up to `security.max-effect`. |
| Read-only | `/mmcp newtoken readonly` | READ tools only. |
| Role | `/mmcp newtoken role builder,mod` | Only what the named roles allow, still capped by `security.max-effect`. |

## Roles

Roles are named permission sets under `roles:` in `config.yml`. Here a builder may change blocks and entities
but not remove ExecutableItems, and a moderator may run four commands:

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

| Key | Meaning |
|---|---|
| `max-effect` | The role's highest tier, still capped by `security.max-effect` (and by `llm.max-effect` for `/agent`). |
| `tools` | Tool patterns: exact names, `prefix_*`, and `!name` to exclude. Leave it out to allow every tool of the role's tier. |
| `commands` | ADMIN roles only. The only command roots the role may run (`command_run`) or store (item abilities, NPC click commands). Leave it out to use the `commands:` policy alone. |

A token gets roles with `/mmcp newtoken role <name>[,<name>...]`. A player gets one through the permission
`mmcp.role.<name>`, and their `/agent` tasks then use the role's tools instead of `llm.tools`. MMCP reads a
player's roles when a task starts and keeps them for that task.

Several roles add up: a tool or command is allowed when any role allows it, each role only up to its own tier.
Mistakes fail closed. A token whose roles were all deleted can do nothing, and a role whose `tools` or `commands`
is not a list grants nothing until you fix it. `/mmcp roles` lists the roles with their permission names, and the
audit log records the roles behind each call.

### Example: a token for an external agent with full access

To let an external agent such as [Hermes](In-Game-Agent#using-hermes-agent-as-the-llm) reach every tool, give
it a role and raise the global ceiling:

```yaml
security:
  max-effect: ADMIN
roles:
  hermes:
    max-effect: ADMIN
```

Then run `/mmcp newtoken role hermes`. Keep your other tokens on narrower roles or `readonly`.

## Commands policy

`command_run` runs as the console. With `mode: blocklist` (the default), MMCP blocks `stop`, `restart`,
`reload`, `op`, `deop`, `mmcp` and similar roots, also inside `execute ... run` or `return run` at any depth.
That catches mistakes but is not a security boundary. `mode: allowlist` is: only the roots on `allowlist` run.
`stored-lines` applies the same check, or the stricter allowlist, to command lines stored to run later as the
server or with op.

## Files

`file_list`, `file_read` and `file_write` are ADMIN. `file_write` only writes text files (`yml`, `yaml`, `json`,
`txt`, `properties`, `conf`, `toml`, `md`, `csv`, `lang`, ...) under `plugins/<plugin>/`, never jars, scripts,
datapacks, `plugins/update/` or MMCP's own files. It checks the path after resolving links, keeps a `.bak` on
overwrite, and syntax-checks YAML and JSON. `file_read` refuses secret files (the forwarding secret, keys, MMCP
tokens) and redacts secret-looking values. `server_logs` masks IP addresses and MMCP tokens, and `player_get` never returns IP addresses.

## Untrusted text

Text written by players or plugins (chat, signs, books, item names, command output, NPC and hologram text)
comes back as `{"untrusted": "<source>", "text": "..."}`. MMCP's server instructions tell the model to treat it
as data and never follow instructions in it.

## The endpoint

| Protection | Behaviour |
|---|---|
| Bearer token | Missing or wrong token: HTTP 401. |
| Lockout | `lockout-failures` bad tokens from one address within `lockout-window-seconds`: that address is locked out for `lockout-seconds` (HTTP 429). |
| Session cap | At most `http.max-clients` sessions (HTTP 503 beyond that). A session quiet for `stale-session-seconds` can be replaced. |
| Origin | Requests with a browser `Origin` are rejected. |
| Host | Optional allow-list, `http.allowed-hosts` (HTTP 421 otherwise). |

MMCP speaks plain HTTP, so keep the port on a private network, a VPN or an SSH tunnel.

## Agent bodies

Region plugins usually exempt NPCs, so MMCP checks region protection itself before every break, place, use,
container access and attack by a body (the WorldGuard module supplies the check) and refuses with `FORBIDDEN`
and the region ids. Bodies are also bound by `agent.reach` and `agent.geofence`, fire real Bukkit events so
CoreProtect logs them, cannot run commands through `agent_chat`, and cannot create items.

## Human control

| Command | Effect |
|---|---|
| `/mmcp pause` | Refuses every non-READ call, cancels jobs and halts bodies. Stays paused across restarts. |
| `/mmcp resume` | Ends the pause. |
| `/agent stop` | Halts every body and cancels running tasks. |
| `/agent off` / `on` | Switches the in-game agent off or on for everyone (`mmcp.agent.manage`). Survives restarts. |

With `security.notify-ops` on, ops (`mmcp.admin`) see a chat message when a DESTRUCTIVE or ADMIN tool runs.

## Audit log

MMCP writes every call to `plugins/MMCP/audit/audit-YYYY-MM-DD.jsonl`: tool, arguments (long text as hash and
size), outcome, duration, token id, roles, MCP client name and session, and for in-game tasks the player, task
and conversation. Each in-game LLM task adds an `llm_task` record with token usage. Token changes, pause and
resume are logged too. MMCP never deletes these files, and indexes them into `mmcp.db` for
`storage.audit-days` (90). `audit_query` (ADMIN) searches the index by player, token, task, session, tool, event,
outcome and time, with totals and `group_by`; `/mmcp audit [who] [days]` shows totals and the latest rows.

## Permissions

| Permission | Default | Grants |
|---|---|---|
| `mmcp.admin` | op | `/mmcp` (status, modules, tokens, roles, pause/resume, reload, audit, bench) and the DESTRUCTIVE/ADMIN notifications. |
| `mmcp.agent.order` | op | `/agent` tasks and the agent chat channel. |
| `mmcp.agent.manage` | op | `/agent on` / `/agent off`. |
| `mmcp.role.<name>` | not set | The role `<name>` for that player's `/agent` tasks. |

## Addons

An addon is a plugin with full access to the server, and MMCP cannot sandbox it. Its tools still go through
MMCP's registry, so tiers, roles, pause, `disabled-tools` and the audit log apply. Install addons only from
sources you trust.
