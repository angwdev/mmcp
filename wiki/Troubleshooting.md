# Troubleshooting

Find the symptom or error you see. If it is not here, `/mmcp status`, `/mmcp modules` and `mmcp_catalog` usually
show what is wrong.

## Connecting

| Symptom | Cause and fix |
|---|---|
| HTTP 401 | Missing or wrong token. The header must be `Authorization: Bearer mmcp_...`. `/mmcp token` lists ids only; if in doubt, create a new token. |
| HTTP 429 "locked out" | Too many bad tokens from your address. Fix the token and wait `lockout-seconds` (300). |
| HTTP 503 "client limit reached" | `http.max-clients` sessions are open. Close a client, wait `stale-session-seconds`, or raise the limit (restart). |
| HTTP 421 | `http.allowed-hosts` is set and the `Host` header you send is not on it. |
| Connection refused | Wrong host or port, the port is not forwarded into the container, or `http.bind` is `127.0.0.1` and you connect from elsewhere. `/mmcp status` shows the endpoint. |
| Requests from a browser page fail | Browser `Origin`s are rejected on purpose. |
| The client shows few tools | The token's scope or roles, or `security.max-effect`, hide them. `mmcp_catalog` lists hidden tools and why. |
| Claude Desktop does not show MMCP | It needs a bridge for HTTP servers with a bearer header; see [MCP Clients](MCP-Clients#claude-desktop). |

## Tool errors

| Error code | Meaning |
|---|---|
| `TIER_DENIED` | The tool's tier is above your limit (global, token or role). |
| `PAUSED` | Someone ran `/mmcp pause`; only READ tools work until `/mmcp resume`. |
| `CONFIRM_REQUIRED` | A DESTRUCTIVE tool: call again with the same arguments plus the preview's `confirm_token`. |
| `FORBIDDEN` | Region protection, the geofence, the command policy, an ownership rule, or a refused action. The message says which. |
| `CHUNK_NOT_LOADED` | Reads do not load chunks unless you pass `load_chunks: true`. |
| `BUSY` | The body or job is busy. Pass `replace: true` where offered, or `job_cancel`. |
| `TIMEOUT_NOT_STARTED` | Nothing happened; safe to retry. |
| `TIMEOUT_MAY_COMPLETE` | It may still complete. Read the state again before retrying. |
| `PLUGIN_UNAVAILABLE` / `PLUGIN_INCOMPATIBLE` | The target plugin is missing or its API changed. `/mmcp modules` shows the module as `DEGRADED` or `INCOMPATIBLE`. |

## Startup

| Symptom | Cause and fix |
|---|---|
| MMCP fails to load after an update | Its libraries come through Paper's Maven Central mirror, which can lag new releases. The log names the artifact that failed; MMCP pins versions the mirror has. |
| Only READ tools after startup | `config.yml` is not valid YAML; the log says why. Fix it, then `/mmcp reload`. |
| No token in `token.txt` | MMCP creates a first token only when `tokens.yml` is empty. Use `/mmcp newtoken`. |
| `/mmcp reload` reports new settings | A newer MMCP added keys. Your values are kept, and the old file is in `config.yml.bak-<time>`. |
| A module shows `PLUGIN_MISSING`, `WAITING` or `INCOMPATIBLE` | `/mmcp modules` or `mmcp_catalog` shows the reason. |

## The in-game agent

| Symptom | Cause and fix |
|---|---|
| `/agent` is an unknown command | The player lacks `mmcp.agent.order`, or MMCP did not load. |
| "The agent module is not active." | Citizens is missing or the `agent` module is disabled (`/mmcp modules`). |
| "No agent body is in the world." | Spawn one with `agent_spawn` from an MCP client. |
| "No AI is connected right now" | `llm.enabled` is false and no MCP client is connected. |
| "The in-game LLM is off: ..." | The reason follows (no key, no model, client failed to start). Fix it, then `/mmcp reload`. |
| "...rejected the API key" | Wrong or expired key in the environment variable or `llm.api-key`. |
| "...is busy with X's task" | One task per body. `/agent stop`, or wait. Orders queue instead (next release). |
| "The hourly task limit ... is reached" | Raise `llm.max-tasks-per-hour` or wait. |
| "...needs player form" | The body is a mob; ask it to turn back into a player. |
| A task never acts (local model) | The model does not support tool calling. |
| The agent forgot something | A new conversation only sees summaries of earlier ones (`/agent history`); see also `keep-turns`, `storage.exchange-days`, `max-notes`. Ask it to use `agent_recall`. |
| "The agent's memory is off." | MMCP could not open `mmcp.db`; the startup log says why. Memory, conversations and `audit_query` need it. |
| Typing in the agent channel does nothing | ChatControl has no channel named `agent.chat.channel`, or the player lacks `mmcp.agent.order` or ChatControl's channel permission. |
| Other players see agent-channel lines | `agent.chat.private` is false. |
| `/npc` commands don't find the body | Bodies live in the `mmcp-agents` registry: `/npc select --registry mmcp-agents`. |
| The body does nothing with nobody online | Should not happen: while a body exists or a job runs, MMCP keeps the server from pausing and holds chunk tickets. Check `/mmcp status` and that MMCP is not paused. |
| Hermes answers but does nothing in the world | In remote tool mode Hermes needs its own MMCP connection and a token whose roles reach the tools it needs. See [In-Game Agent](In-Game-Agent#using-hermes-agent-as-the-llm). |

## FAQ

**Can I expose MMCP to the internet?**
No. It is plain HTTP with bearer tokens; keep it on a private network, a VPN or an SSH tunnel.

**How do I let an AI do everything?**
Raise `security.max-effect` to `ADMIN` and give it a full token or an ADMIN role. For a hard limit on console
commands, also set `commands.mode: allowlist`. See [Security and Roles](Security-and-Roles).

**How do I give a helper limited powers?**
Define a role with a narrow `tools` list, and grant the player `mmcp.role.<name>` or create a role token.

**Does the agent need an API key?**
Only with `llm.enabled: true` and a hosted provider. With the default (`false`), a connected MCP client does the
work. Local OpenAI-compatible servers need no key.

**Does MMCP need Citizens?**
Only for the agent body.

**Where are the integrations for LuckPerms, WorldGuard and the rest?**
In [angwdev/mmcp-modules](https://github.com/angwdev/mmcp-modules), one jar each. Install those whose plugin
your server runs.

**What does it cost?**
`/agent status` shows the last task's token use and totals with the cache hit rate; `llm_task` audit records hold
per-task numbers. Cheaper models, `effort: low`, a shorter `llm.tools`, lower `max-turns` and lower memory counts
cost less.

**Is anything sent to a third party?**
Only with the built-in LLM on: the task, the snapshot, the memory shown to the task and tool results go to the
provider you configured. MCP clients see whatever their token can read.
