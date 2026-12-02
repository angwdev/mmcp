# MMCP

MMCP is a plugin for Paper 26.3 (Java 25) that runs an [MCP](https://modelcontextprotocol.io) server inside
your Minecraft server. You connect an AI client such as Claude Code to it, and the AI works on the live server
through typed tools: the Paper API, the APIs of the plugins you run, and a player-shaped NPC (the body) that it
moves around the world. Players can also give the body tasks in chat with `/agent`.

This wiki is for server admins. Plugin developers who want to add tools should start at [Addon API](Addon-API).

## What you get

- An MCP endpoint at `http://<your-server>:8765/mcp` (Streamable HTTP, protocol 2025-11-25) behind bearer
  tokens, with tools, prompts (skills) and resources (docs).
- 39 core tools for the server, commands, files, worlds, blocks, entities, players, inventories, chat,
  events, scoreboards, jobs, the audit log and bundled docs. v0.2.0 has 38; the 39th is `world_locate`
  (next release). See [Tools Reference](Tools-Reference).
- A body for the AI (needs Citizens). It walks, swims, flies, follows players, breaks and places blocks,
  uses things, fights, turns into a mob and remembers what it did. It can also ride, craft, write signs, trade,
  keep standing orders and build (next release).
- `/agent <task>` for players, or a private ChatControl channel. A connected MCP client carries the task out,
  or MMCP calls an LLM itself: Anthropic, any OpenAI-compatible endpoint, or Hermes
  Agent. See [In-Game Agent](In-Game-Agent).
- A tier on every tool (READ, WRITE, DESTRUCTIVE, ADMIN), with a ceiling you set for the server, per token and
  per role, plus a pause switch, an audit log and a lockout for bad tokens. See
  [Security and Roles](Security-and-Roles).
- Integrations with LuckPerms, WorldGuard, CoreProtect, WorldEdit/FAWE, Citizens, Denizen, EssentialsX, Vault,
  ChatControl, MyPet and more, as separate plugins in
  [angwdev/mmcp-modules](https://github.com/angwdev/mmcp-modules).
- An addon API, `net.angw:mmcp-api`, for plugins that want to add their own tools, skills and docs.

MMCP is as open as you configure it. One token can be limited to reading, another can run console commands.

## Pages

- [Installation](Installation): requirements, jars, first start, the first token.
- [Configuration](Configuration): every section of `config.yml`, and how upgrades add new settings.
- [Security and Roles](Security-and-Roles): tokens, tiers, roles, command policy, lockout, pause, audit.
- [MCP Clients](MCP-Clients): connecting Claude Code, Claude Desktop and other clients.
- [Tools Reference](Tools-Reference): every tool with its tier.
- [In-Game Agent](In-Game-Agent): `/agent`, LLM providers, memory, the chat channel, building, Hermes.
- [Addon API](Addon-API): writing a plugin that adds tools, skills and docs.
- [Building from Source](Building-from-Source): Gradle tasks, tests, publishing.
- [Troubleshooting](Troubleshooting): error codes, common problems, FAQ.
- [Changelog and Releases](Changelog-and-Releases): what each release contains, and what is coming.

## Related repositories

- [angwdev/mmcp](https://github.com/angwdev/mmcp) is this plugin, with the addon API, the Gradle plugin for
  addon authors and an example addon.
- [angwdev/mmcp-modules](https://github.com/angwdev/mmcp-modules) holds the integrations, one `mmcp-<id>.jar`
  per plugin. They use the same public API as any third-party addon.
- [angwdev/hermes-mmcp](https://github.com/angwdev/hermes-mmcp) ([wiki](https://github.com/angwdev/hermes-mmcp/wiki))
  packages Hermes Agent as MMCP's LLM. See
  [Using Hermes Agent as the LLM](In-Game-Agent#using-hermes-agent-as-the-llm).

The API javadoc is at <https://angwdev.github.io/mmcp/>. MMCP is MIT-licensed.

Features marked (next release) are in the repository but not in the latest published release, v0.2.0.
