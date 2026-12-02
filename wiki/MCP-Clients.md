# MCP Clients

How to point an AI client at MMCP once it runs and you have a token (see [Installation](Installation)). MMCP is
a remote MCP server using the Streamable HTTP transport (MCP protocol 2025-11-25) at

```
http://<your-server>:8765/mcp
```

and every request needs `Authorization: Bearer <token>`. It is plain HTTP, so reach it over a VPN such as
Tailscale, an SSH tunnel, or a container port bound to a private address. An SSH tunnel from your workstation:

```sh
ssh -N -L 8765:127.0.0.1:8765 <user>@<your-server>
# the endpoint is now http://127.0.0.1:8765/mcp on your machine
```

If MMCP runs in a container, tunnel to the address its port is bound to instead of `127.0.0.1`.

## What a client gets

| MCP feature | What MMCP puts there |
|---|---|
| Tools | The core, agent, module and addon tools the token may use. See [Tools Reference](Tools-Reference). |
| Prompts | Skills that modules and addons ship (step-by-step recipes). Also readable with `skill_get`. |
| Resources | Docs that modules and addons ship, as `mmcp://docs/<addon>/<page>`, plus the template `mmcp://docs/{addon}/{+page}`. Also searchable with `docs_search` / `docs_get`. |
| Server instructions | How tiers, two-step confirms, untrusted text, jobs, errors and `/agent` events work. |

Tool results carry their JSON in `structuredContent` and again as text, since some clients only show text. Errors set `isError` and carry a stable `error.code` (`TIER_DENIED`, `PAUSED`, `CONFIRM_REQUIRED`,
`FORBIDDEN`, `NOT_FOUND`, `BUSY`, `CHUNK_NOT_LOADED`, ...) and a `hint`.

Call `mmcp_catalog` first: it lists the active modules, the tools your token can use, and why anything is
missing.

## Claude Code

From the command line:

```sh
export MMCP_TOKEN=mmcp_...
claude mcp add --transport http mmcp http://127.0.0.1:8765/mcp \
  --header "Authorization: Bearer $MMCP_TOKEN"
```

Or a project `.mcp.json`; Claude Code fills in `${MMCP_TOKEN}` from the environment, so the token stays out of
the file:

```json
{
  "mcpServers": {
    "mmcp": {
      "type": "http",
      "url": "http://127.0.0.1:8765/mcp",
      "headers": {
        "Authorization": "Bearer ${MMCP_TOKEN}"
      }
    }
  }
}
```

Start `claude` in that folder with `MMCP_TOKEN` set and approve the `mmcp` project server when it asks. Inside
Claude Code, `/mcp` shows whether it connected.

## Claude Desktop

Claude Desktop's config file starts local (stdio) servers, so it needs a stdio-to-HTTP bridge such as the
[`mcp-remote`](https://www.npmjs.com/package/mcp-remote) npm package (needs Node.js). In
`claude_desktop_config.json`:

```json
{
  "mcpServers": {
    "mmcp": {
      "command": "npx",
      "args": [
        "-y", "mcp-remote",
        "http://127.0.0.1:8765/mcp",
        "--allow-http",
        "--transport", "http-only",
        "--header", "Authorization:${MMCP_AUTH}"
      ],
      "env": {
        "MMCP_AUTH": "Bearer mmcp_..."
      }
    }
  }
}
```

`--allow-http` is needed because the endpoint is not HTTPS; use it only over a private network or tunnel.
`Authorization:${MMCP_AUTH}` (no space, full value in the variable) avoids argument-quoting problems some clients
have on Windows. Restart Claude Desktop after editing.

## Other MCP clients

Any client with Streamable HTTP (sometimes called "http") and custom headers works: give it the URL
`http://<your-server>:8765/mcp` and the header `Authorization: Bearer <token>`. Stdio-only clients can use a
bridge as above. Agent frameworks that accept MCP servers, such as Hermes Agent
([In-Game Agent](In-Game-Agent#using-hermes-agent-as-the-llm)), take the same URL and header.

At most `http.max-clients` (4) sessions can be open. A client that reconnects without closing its old session
gets the slot back after `http.stale-session-seconds` (120).

## Scripts in the repository

A clone of the repository has a dependency-free Node.js client (built-in `fetch`):

```sh
export MMCP_URL=http://127.0.0.1:8765/mcp   # the default
export MMCP_TOKEN=mmcp_...

node scripts/mcp.mjs --list                          # tools (R = read-only, D = destructive)
node scripts/mcp.mjs server_status                   # call a tool without arguments
node scripts/mcp.mjs block_get '{"positions":[{"x":0,"y":64,"z":0}]}'
node scripts/mcp.mjs --prompts                       # skills
node scripts/mcp.mjs --prompt <name>
node scripts/mcp.mjs --resources                     # docs resources and templates
node scripts/mcp.mjs --read mmcp://docs/<addon>/<page>
```

`scripts/smoke.mjs` is an end-to-end check against a running server that adapts to the active modules:

```sh
node scripts/smoke.mjs --read-only     # READ tools only; safe on a live server
node scripts/smoke.mjs                 # full suite, changes the world; use a test server
node scripts/smoke.mjs --shutdown      # also stops the server during a long-poll (needs MMCP_STOP_CMD)
MMCP_READONLY_TOKEN=... node scripts/smoke.mjs   # also checks that a read-only token is refused on WRITE tools
```

The full suite expects nobody online and spawns a body (the agent scenarios need Citizens).

## Receiving `/agent` orders as a client

With `llm.enabled: false` (the default), each `/agent` task becomes an `agent.order` event. A client reads them
with `events_wait` (`types: ["agent"]`), acts only on `handled_by: "mcp_client"`, and drives the body with the
`agent_*` tools. See [In-Game Agent](In-Game-Agent#an-mcp-client-default-llmenabled-false).
