# Installation

From a plain Paper server to a running MMCP with its first token, in one restart.

## Requirements

Paper 26.3 on Java 25, and on first start, access to Paper's Maven Central mirror (MMCP downloads its libraries
from there). Citizens is optional and gives the AI its body (`agent_*` tools and `/agent`); without it the agent
module reports itself missing and everything else works. ChatControl is only needed for the private `agent` chat
channel.

## Get the jars

Download `MMCP.jar` from [GitHub Releases](https://github.com/angwdev/mmcp/releases); each release has a
`SHA256SUMS` file to check it against. For each of your plugins that has an integration, also get its
`mmcp-<id>.jar` (`mmcp-luckperms.jar`, `mmcp-worldguard.jar`, ...) from the
[mmcp-modules release](https://github.com/angwdev/mmcp-modules/releases) with the same version number. Put the
jars in `plugins/` and restart.

## Paper plugin or Bukkit plugin

Up to v0.2.0, MMCP is a Bukkit-style plugin (`plugin.yml`), and Paper's `libraries:` loader downloads its pinned
runtime libraries.

(next release) The default jar is a Paper plugin (`paper-plugin.yml`). Its loader, `MmcpLoader`, reads the
pinned list `mmcp-libraries.txt` from the jar and resolves it through Paper's Maven Central mirror. Citizens is
an optional dependency that loads first and shares its classpath with the agent code. (next release) The old
layout is still available from source with `./gradlew jar -PpaperPlugin=false`.

Either way nothing is shaded: the server downloads the MCP SDK, Jetty, Jackson, Reactor and the Anthropic and
OpenAI SDKs on first start and caches them, and module plugins (`depend: [MMCP]`) load after MMCP.

## First start

MMCP downloads its libraries, writes `plugins/MMCP/config.yml` (see [Configuration](Configuration)) and creates
the first bearer token. It writes the token once to `plugins/MMCP/token.txt` (owner-only), never to the log.
Tokens start with `mmcp_`. Copy it and delete the file; MMCP keeps only a SHA-256 hash in `tokens.yml`.

The endpoint now listens on `http://<bind>:8765/mcp` (default bind `0.0.0.0`). It is plain HTTP, so keep it off
the internet: use a VPN such as Tailscale, an SSH tunnel, or a container port bound to a private address.
[MCP Clients](MCP-Clients) shows how to connect. The defaults are cautious:

| Setting | Default | What it means |
|---|---|---|
| `security.max-effect` | `WRITE` | No token can use DESTRUCTIVE or ADMIN tools until you raise this. |
| `llm.enabled` | `false` | `/agent` tasks go to connected MCP clients, not to a built-in LLM. |
| `agent.max-bodies` | `2` | At most two bodies can exist at once. |

## More tokens

In game or from the console, with `mmcp.admin` (ops by default):

```
/mmcp newtoken                  # up to security.max-effect
/mmcp newtoken readonly         # READ tools only
/mmcp newtoken role builder     # only what the role "builder" in config.yml allows
/mmcp token                     # list token ids, scopes and roles
/mmcp revoke <id>               # revoke one
```

From the console a new token only goes to `token.txt`; an op in game also gets a click-to-copy button. Details
in [Security and Roles](Security-and-Roles#tokens).

## What MMCP keeps in `plugins/MMCP/`

| File or folder | What |
|---|---|
| `config.yml` | Settings. An upgrade that adds keys first writes a backup `config.yml.bak-<time>`. |
| `tokens.yml` | Token ids, SHA-256 hashes, scopes and roles. |
| `token.txt` | A newly created token, written once. Delete it after copying. |
| `state.yml` | Switches that survive a restart: `/mmcp pause` and `/agent off`. |
| `mmcp.db` | SQLite database: agent memory, conversations, the audit index. |
| `audit/` | The audit log, one JSONL file per day. Never deleted by MMCP. |
| `backups/<id>/` | Snapshots modules take before they change another plugin's files. |
| `bodies.yml` | Agent bodies to restore after a restart or reload. |
| `bench/` | Results of `/mmcp bench`. |
| `structures/` | (next release) Structure files for `agent_build`. |

## Updating

Replace `MMCP.jar` and the module jars and restart. MMCP adds new settings to your `config.yml` and keeps your
values; see [Configuration](Configuration#config-version-and-upgrades).
