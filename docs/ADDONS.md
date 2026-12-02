# Writing an MMCP addon

An addon extends MMCP for one plugin without changing MMCP's core: its own plugin jar next to `MMCP.jar`,
with an implementation of `net.angw.mmcp.api.Addon` compiled only against the public API
(`net.angw:mmcp-api`). It ships up to three things:

- **Tools:** typed MCP tools with a safety tier, run through MMCP's registry like the core ones
  (tier caps, roles, pause, `disabled-tools`, audit).
- **Skills:** step-by-step recipes for a task ("set up a shopkeeper NPC"). Clients see them as MCP
  prompts and through `skill_get`. The in-game LLM gets them when an operator lists them in
  `llm.skills`.
- **Docs:** the plugin's reference as markdown pages. Clients read them as MCP resources
  (`mmcp://docs/<id>/<page>`) and through `docs_search` and `docs_get`.

MMCP's own integrations, the **modules**, are addons like any other, one plugin per integration, in
[angwdev/mmcp-modules](https://github.com/angwdev/mmcp-modules). That repository generates each module's
small `JavaPlugin` and `plugin.yml` from a `module.properties`; the code is the same as below. An operator
turns an addon or module off with `disabled-addons: [<id>]` (`disabled-modules` works too).

An addon may take over another's tool names: list that addon's id in `replaces()` and it unloads while
yours is active.

## Examples

`examples/addon-example` is a complete, minimal addon: one READ tool, one skill and two doc pages.
Copy it to start an addon in your own repository. The modules in mmcp-modules show the larger patterns:

| Module | Shows |
|---|---|
| `citizens` | deprecated tool-name aliases (`Legacy`), backups before every change, a pure unit-tested `Checks` class, ADMIN-only stored commands, waiting for `CitizensEnableEvent` (`readyEvent()`) |
| `denizen` | docs pages generated at build time from pinned upstream sources |
| `executableitems` | writing another plugin's files through a validated model, an allowlist for stored mini-commands |
| `mypet` | the owner rule for `/agent` tasks (`ctx.requireOwner`), an `EntityHook`, events on MMCP's bus, a two-step remove/restore of plugin data that is not a file |
| `worldguard`, `coreprotect` | a `Protection` check and a `BlockLogger` the agent body and MMCP's block tools use |
| `chatcontrol` | the agent's chat channel (`agentChannel()`) |
| `vault`, `tab` | the smallest: two tools each |

## An addon in your own repository

MMCP's artifacts are on GitHub Packages (`https://maven.pkg.github.com/angwdev/mmcp`). GitHub asks for
a login even to read public packages: use your GitHub user name and a personal access token with
`read:packages`, for example in `~/.gradle/gradle.properties` as `gpr.user` and `gpr.key`.

```kotlin
// settings.gradle.kts (pluginManagement cannot call helpers defined in this file, so the repository is repeated)
pluginManagement {
    repositories {
        maven("https://maven.pkg.github.com/angwdev/mmcp") {
            credentials {
                username = providers.gradleProperty("gpr.user").orNull ?: System.getenv("GITHUB_ACTOR")
                password = providers.gradleProperty("gpr.key").orNull ?: System.getenv("GITHUB_TOKEN")
            }
            content { includeGroupByRegex("net\\.angw.*") }   // only MMCP's artifacts come from here
        }
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        maven("https://maven.pkg.github.com/angwdev/mmcp") {
            credentials {
                username = providers.gradleProperty("gpr.user").orNull ?: System.getenv("GITHUB_ACTOR")
                password = providers.gradleProperty("gpr.key").orNull ?: System.getenv("GITHUB_TOKEN")
            }
            content { includeGroupByRegex("net\\.angw.*") }   // only MMCP's artifacts come from here
        }
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
    }
}

// build.gradle.kts
plugins {
    id("net.angw.mmcp.addon") version "<MMCP version>"
}
java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }
dependencies {
    compileOnly("<your target plugin's API>")
}
```

```
src/main/resources/plugin.yml        depend: [MMCP, <TargetPlugin>]; version: "${version}" is expanded
src/main/java/...                    the plugin class and the Addon
src/main/skills/<skill>/SKILL.md     (+ references/*.md)
src/main/docs/**.md                  the docs pages
docs.lock                            where the docs came from (see "Docs")
```

The plugin compiles against `net.angw:mmcp-api` and paper-api (`compileOnly`: MMCP provides the API
at runtime, so never shade it), indexes the skills into `mmcp/skills/`, and builds the docs pack
(with its search index) into `mmcp/docs/`. `mmcpAddon { apiVersion = "<release>" }` compiles
against another `mmcp-api` release than the plugin's own version (an older one runs on more servers); `mmcpAddon { docs = ... }` points the pack at generated pages.

Without a token, `./gradlew :mmcp-api:publishToMavenLocal :mmcp-docs:publishToMavenLocal && ./gradlew
-p build-logic publishToMavenLocal` in a clone of this repo and `mavenLocal()` in place of the GitHub repository work
the same way. The API's javadoc is at <https://angwdev.github.io/mmcp/>.

```java
public final class MyPlugin extends JavaPlugin {
    @Override
    public void onEnable() {
        MmcpApi.get().register(this, new MyAddon());
    }
}
```

`register` may be called at any time. MMCP queues it until its modules load (shortly after
startup) and forgets the addon when its plugin disables; `unregister` is only for dropping it
earlier.

## The Addon

```java
public final class MyAddon implements Addon {
    private AddonServices services;

    public String id() { return "shops"; }                  // lower case, digits, '-', '_'
    public String apiVersion() { return MmcpApi.VERSION; }  // inlined at compile time
    public List<String> targetPlugins() { return List.of("Citizens"); }  // must be enabled first
    public String readyEvent() { return "net.citizensnpcs.api.event.CitizensEnableEvent"; }  // optional: wait for it
    public List<String> replaces() { return List.of(); }    // optional: addon ids this takes over
    public void probe() { CitizensAPI.getNPCRegistry(); }   // throw if the plugin's API is unusable
    public void enable(AddonServices s) { this.services = s; }
    public List<ToolDef> tools() { return List.of(/* ... */); }
}
```

All of these run on the server thread. They are called in this order: `probe`, `enable`, then
`tools`; `probe` runs before `enable`, so it cannot use the services yet. With `readyEvent()` set, MMCP
also waits for that event of the first target plugin (Citizens loads its NPCs after it is enabled). `disable` runs on
`/mmcp reload`, when a target plugin or the addon's plugin disables, and when MMCP stops.

**Version handshake.** `apiVersion()` is `MAJOR.MINOR`. MMCP accepts an addon when the major
matches its own and the minor is not newer. A refused addon shows in `mmcp_catalog` as
`INCOMPATIBLE` with the reason. Minor versions only add to the API: 1.1 added roles
(`Commands.check(ctx, …)`), 1.2 `AddonServices.entityHook`, 1.3 what MMCP's own modules needed to
leave the core (below, and `Addon.readyEvent()`), 1.4 `AddonServices.config()`. An addon built against 1.4 does not
load on an MMCP that offers 1.3.

## Tools

A tool is a `ToolDef` built with a name, description, JSON schema, tier and handler; see
`ExampleAddon`. The rules are the same as for MMCP's own tools:

- **One tier per tool: the most it can do.** READ never changes anything. WRITE changes the world or
  a plugin's data. DESTRUCTIVE deletes or overwrites, and is two-step: wrap the handler with
  `services.twoStep(...)` and the schema with `services.withConfirm(...)`. ADMIN is for anything
  that runs commands or stores code.
- **Stored commands are code.** A command line saved to run later (NPC click commands, item
  activators, scripts) runs with console or player power long after the MCP call. Store one only
  from an ADMIN tool, and only after `services.commands().checkDeferred(ctx, line, asServer)` allows it.
  Pass the call's `ctx` (API 1.1): it applies the caller's roles (`roles:` in config.yml) on top of the
  `commands:` policy. With `commands.stored-lines: allowlist`, lines that run as the server need every
  command root on `commands.allowlist`.
- **Running commands now:** `services.commands().run(ctx, line)` works only inside an ADMIN tool;
  it is refused with FORBIDDEN otherwise. Prefer the plugin's Java API.
- **Threads:** handlers run on an HTTP worker. Do Bukkit and plugin calls inside
  `services.sync(() -> ...)` (`sync(task, timeoutMs)` for slow ones). Blocking calls into a plugin's
  database go through `services.async(task, timeoutMs)`, off the server thread. For Bukkit's
  scheduler, `services.plugin()` is the plugin to schedule under (the addon's own).
- **Players and worlds:** `services.onlinePlayer(nameOrUuid)`, `services.player(nameOrUuid)` (online
  or one the server has seen; never asks Mojang), `services.world(name)` (null for the main world).
  `Values.worldArg()` is the `world` argument MMCP's tools take; `Values.pos`, `blockPos`,
  `posWithRotation`, `round` and `services.describeItem` give results the same shape as MMCP's.
- **Files of your own:** `services.dataDir()`, the addon plugin's data folder.
- **Settings (API 1.4):** ship a commented `config.yml` at the root of the jar (`src/main/resources/config.yml`,
  with `config-version: 1`) and read it with `services.config()`. MMCP writes it to the plugin's data folder on the
  first start, adds keys a newer jar brings (the old file is kept as `config.yml.bak-<time>`; raise
  `config-version` when you add keys) and reads it again on `/mmcp reload`. Read a value where it is used, e.g.
  `services.config().getInt("limits.max-items", 64, 1, 1000)`: the getters take the default and the allowed range,
  so a mistyped value never turns a limit off. Don't keep values from `enable()`; `tools()` runs once, so a limit
  in a schema is only descriptive: check it in the handler.
- **Untrusted text:** anything a player or plugin wrote (names, chat, signs, lore, command output)
  goes back as `Untrusted.wrap(source, text)`.
- **Errors:** throw `ToolError` with a stable `ErrorCode` (`ToolError.invalid`,
  `ToolError.notFound`, ...). Any other exception becomes `INTERNAL`.
- **Undo:** before changing a plugin's files, `services.backups().save(label, files)` copies them
  under `plugins/MMCP/backups/<addon>/`. Offer a DESTRUCTIVE `*_restore` tool built on
  `backups().list()` and `backups().restore(...)`.
- **In-game tasks:** `ctx.actor()` is the player an `/agent` task runs for (null for MCP
  clients). A tool that acts on a player's own things calls `ctx.requireOwner(owner, "homes")` once
  the target is known and before changing anything: below ADMIN, an `/agent` task only touches the
  asking player's things.
- **Events:** `services.on(EventClass.class, handler)` listens to a Bukkit event at MONITOR
  (`on(type, priority, ignoreCancelled, handler)` for another priority), and the listener is removed
  when the addon unloads. `services.publish(type, data)` puts an event on MMCP's bus for
  `events_poll` and `events_wait`.
- **Entities your plugin owns (API 1.2):** `services.entityHook(new EntityHook() {...})` tells MMCP
  about them. `describe(entity)` returns facts the agent body sees in `agent_observe` and
  `agent_use` (e.g. `pet: {owner, name}`; MMCP's own keys are never overwritten). `refuse(entity,
  action, ctx)` returns why `ctx`'s caller may not `ATTACK` or `USE` it with the body, or `CHANGE`
  (`entity_modify`) or `REMOVE` (`entity_remove`) it, or null to allow. A refusal is FORBIDDEN (an
  `entity_remove` skips the entity with the reason); a hook that throws counts as a refusal. Both
  run on the server thread for every entity MMCP looks at: return null fast for entities you don't
  know. The hook is removed when the addon unloads. The MyPet module uses it.
- **Region protection and block logging (API 1.3):** `services.protection(check)` adds a
  `Protection` the agent body must pass before it breaks, places, uses or attacks (WorldGuard's
  module); `services.blockLogger(logger)` receives MMCP's changes that fire no Bukkit event (bulk
  block edits, the body's container use) so a logging plugin can record and roll them back
  (CoreProtect's module). Both are removed when the addon unloads.
- **The agent's chat channel (API 1.3):** `services.agentChannel()` tells a chat plugin's module
  whether `agent.chat` is on and which channel it is, and `submit(player, text)` hands a line to the
  agent as if typed after `/agent` (ChatControl's module).
- **Limits:** `services.blockFillMax()` is `limits.block-fill-max`, for tools that change many blocks.

## Skills

A skill is a folder `src/main/skills/<name>/` with a `SKILL.md` (the
[Agent Skills](https://agentskills.io) layout) and optional reference files:

```markdown
---
name: example-greet                # must match the folder; lower case, digits, '-'
description: Use when asked to greet a player or say where someone is.
arguments:                         # optional: the MCP prompt's arguments
  - name: player
    description: The player to greet
    required: false
---

# Greet a player

1. Call `example_hello` ...
```

Write the description as "Use when ...". Clients pick skills by their descriptions, and the in-game
LLM sees only the description until it reads the skill. Keep `SKILL.md` to the steps, and put long
material in `references/` (`mmcp://skills/<name>/references/<file>`). Skill names are global; a name
another addon already uses is skipped with a warning in the catalog.

## Docs

Every `*.md` under `src/main/docs/` is a page; its path without `.md` is the page path
(`commands/hello.md` is `mmcp://docs/<id>/commands/hello`). The first `# heading` is the title.
At build time the pages are split on headings into chunks of about 400–800 tokens, and a BM25 index
goes into the jar. Nothing is fetched at server runtime.

Top-level pages appear in `resources/list`. Every page can be read through the resource template
`mmcp://docs/{addon}/{+page}` (the addon's id), and `docs_get` with `section` returns one heading's part.

`docs.lock` records where the text came from, one block per source:

```properties
denizen.url=https://github.com/DenizenScript/Denizen
denizen.commit=0d2ed00c85aa08133582799b44431a8c4a6a1d8f
denizen.license=MIT
```

It is copied into the pack and shown in a comment at the top of every page. **Only bundle upstream
text whose license allows it.** Otherwise write the pages in your own words and link the official
ones, and say so in `docs.lock` (the Citizens, ExecutableItems and MyPet modules do).

**Generated pages.** An addon that builds its pages from upstream sources points the pack at another
folder and makes the pack wait for the generator; `modules/denizen/build.gradle.kts` in mmcp-modules is
the example:

```kotlin
mmcpAddon { docs = generatorTask.map { layout.buildDirectory.dir("my-docs").get() } }
tasks.named("docsPack") { dependsOn(generatorTask) }
```

Fetch pinned sources with the `FetchArchive` task from `build-logic` (URL and sha256 from `docs.lock`,
cached once in the git-ignored `.cache/`), never at server runtime.

## Trying it

```sh
./gradlew jar                       # core/build/libs/MMCP.jar and examples/*/build/libs/*.jar
scripts/dev-deploy.sh full          # copies MMCP.jar, the module jars (mmcp-modules clone) and the example addon to dev
export MMCP_URL=http://<dev-ip>:8765/mcp
MMCP_TOKEN=$(cat dev/token-full) node scripts/mcp.mjs mmcp_catalog '{}'   # "modules" (the agent), "addons": state, tools, skills, docs
MMCP_TOKEN=$(cat dev/token-full) node scripts/mcp.mjs --prompts
MMCP_TOKEN=$(cat dev/token-full) node scripts/mcp.mjs --read mmcp://docs/example/index
```

An operator turns an addon or module off with `disabled-addons: [<id>]` (or `disabled-modules`) in
MMCP's config.yml, then `/mmcp reload`.

## Enabling tools and skills for `/agent`

The in-game LLM gets only the agent's own tools by default, no module or addon tools or skills. To give it some, add them in MMCP's
config.yml, then run `/mmcp reload`:

```yaml
llm:
  tools: [agent_*, "!agent_spawn", "!agent_despawn", job_status, job_cancel, example_hello]
  skills: [example-greet]     # descriptions join the cached system prompt; skill_get is added
```

Every tool and skill added makes each task's prompt larger. Run `/mmcp bench` before and after.

## Trust

An addon is a plugin: it runs with full server power, and MMCP cannot sandbox it. It could reach
MMCP's internal classes and libraries, but `mmcp-api` is the only part that stays stable between
versions, and MMCP's own modules use nothing else (their repository has no access to the core). The safety
model holds because addon tools go through MMCP's registry. Install addons the way you install any
plugin: from a source you trust.
