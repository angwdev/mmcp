# Addon API

For plugin developers who want to add tools, skills (MCP prompts) and docs (MCP resources) to MMCP. Server
admins only need the last two sections.

An addon is a separate plugin jar next to `MMCP.jar`, compiled against `net.angw:mmcp-api`. MMCP's own
integrations in [mmcp-modules](https://github.com/angwdev/mmcp-modules) are built the same way. The full guide is
[`docs/ADDONS.md`](https://github.com/angwdev/mmcp/blob/main/docs/ADDONS.md); the javadoc is at
<https://angwdev.github.io/mmcp/>.

## Artifacts

Each release tag publishes these to GitHub Packages at `https://maven.pkg.github.com/angwdev/mmcp`:

| Artifact | What |
|---|---|
| `net.angw:mmcp-api` | The API, with sources and javadoc. `compileOnly`: MMCP provides it at runtime; never shade it. |
| `net.angw:mmcp-docs` | The docs chunker and search index builder used for docs packs. |
| Gradle plugin `net.angw.mmcp.addon` | Sets up an addon project: compiles against the API and paper-api, indexes skills, builds the docs pack. |

API versions: v0.1.0 ships 1.3, v0.2.0 ships 1.4. GitHub Packages needs a login even for public packages: a GitHub user name and a personal access token with
`read:packages`, for example as `gpr.user` and `gpr.key` in `~/.gradle/gradle.properties`.

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
        maven("https://maven.pkg.github.com/angwdev/mmcp") {
            credentials {
                username = providers.gradleProperty("gpr.user").orNull ?: System.getenv("GITHUB_ACTOR")
                password = providers.gradleProperty("gpr.key").orNull ?: System.getenv("GITHUB_TOKEN")
            }
            content { includeGroupByRegex("net\\.angw.*") }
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
            content { includeGroupByRegex("net\\.angw.*") }
        }
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
    }
}
```

```kotlin
// build.gradle.kts
plugins {
    id("net.angw.mmcp.addon") version "0.2.0"
}
java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }
dependencies {
    compileOnly("<your target plugin's API>")
}
```

`mmcpAddon { apiVersion = "<release>" }` compiles against an older `mmcp-api`, so the addon runs on more
servers. Without a token, publish the artifacts to Maven Local from a clone and use `mavenLocal()`:

```sh
./gradlew :mmcp-api:publishToMavenLocal :mmcp-docs:publishToMavenLocal && ./gradlew -p build-logic publishToMavenLocal
```

## Project layout

```
src/main/resources/plugin.yml        depend: [MMCP, <TargetPlugin>]
src/main/resources/config.yml        optional addon settings (API 1.4)
src/main/java/...                    the plugin class and the Addon
src/main/skills/<skill>/SKILL.md     skills (+ references/*.md)
src/main/docs/**.md                  docs pages
docs.lock                            where the docs text came from
```

## Minimal example

From `examples/addon-example`. The plugin registers the addon:

```java
public final class ExamplePlugin extends JavaPlugin {
    @Override
    public void onEnable() {
        MmcpApi.get().register(this, new ExampleAddon());
    }
}
```

The addon declares one READ tool:

```java
public final class ExampleAddon implements Addon {
    private AddonServices services;

    @Override public String id() { return "example"; }
    @Override public String apiVersion() { return MmcpApi.VERSION; }
    @Override public void enable(AddonServices services) { this.services = services; }

    @Override
    public List<ToolDef> tools() {
        return List.of(ToolDef.builder("example_hello")
                .title("Say hello (example addon)")
                .description("Returns a greeting for an online player, with their world and position.")
                .schema(Schema.object()
                        .prop("player", Schema.string("Online player name or UUID").maxLength(36)))
                .effect(Effect.READ)
                .handler((args, ctx) -> {
                    String name = args.optString("player", null);
                    if (name == null) {
                        int online = services.sync(() -> Bukkit.getOnlinePlayers().size());
                        return ToolResult.of(Map.of("online", online), online + " player(s) online.");
                    }
                    Map<String, Object> out = services.sync(() -> {
                        Player p = services.onlinePlayer(name);
                        String greeting = services.config().getString("greeting", "Hello, {player}!");
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("greeting", greeting.replace("{player}", p.getName()));
                        m.put("display_name", Untrusted.wrap("player_display_name",
                                PlainTextComponentSerializer.plainText().serialize(p.displayName())));
                        m.put("world", p.getWorld().getName());
                        return m;
                    });
                    if (out.isEmpty()) throw ToolError.notFound("Nobody to greet.");
                    return ToolResult.of(out);
                }));
    }
}
```

And its `plugin.yml`:

```yaml
name: MmcpAddonExample
version: "${version}"
main: net.angw.mmcp.addon.example.ExamplePlugin
api-version: '26.3'
depend: [MMCP]
```

`register` works at any time: MMCP queues the addon until its modules load and drops it when its plugin
disables.

## The Addon interface

| Method | Required | Purpose |
|---|---|---|
| `id()` | yes | Lower case, digits, `-`, `_`. Used in `disabled-addons` and resource URIs. |
| `apiVersion()` | yes | Return `MmcpApi.VERSION` (inlined at compile time). |
| `tools()` | yes | The addon's `ToolDef`s. Called once, after `enable`. |
| `targetPlugins()` | no | Plugins that must be enabled first. |
| `readyEvent()` | no | Event class name to wait for before enabling, for plugins that finish loading later. |
| `replaces()` | no | Addon ids this one takes over; they unload while this one is active. |
| `probe()` | no | Throw if the target plugin's API is unusable. The addon then shows as `INCOMPATIBLE`. |
| `enable(AddonServices)` / `disable()` | no | Start and stop. `disable` runs on reload, when a target plugin disables, and when MMCP stops. |
| `status()` | no | Extra information shown in `mmcp_catalog`. |

MMCP calls `probe`, `enable` and `tools` in that order, on the server thread.

`apiVersion()` is `MAJOR.MINOR`. MMCP accepts an addon when the major matches and the minor is not newer than its
own. Minor versions only add: 1.1 roles in command checks, 1.2 entity hooks, 1.3 threads,
protection and block-logging providers, offline players, `Values`, `requireOwner`, the agent chat channel and
`readyEvent`, and 1.4 addon settings (`config()`).

## Rules for tools

Give each tool one tier, the most it can do: READ, WRITE, DESTRUCTIVE or ADMIN (runs commands or stores code).
For DESTRUCTIVE, wrap the handler with `services.twoStep(...)` and the schema with `services.withConfirm(...)`.

Stored commands are code. Store a command line only from an ADMIN tool, after
`services.commands().checkDeferred(ctx, line, asServer)` allows it. `services.commands().run(ctx, line)` works
only inside an ADMIN tool.

Handlers run on a worker thread. Bukkit and plugin calls go inside `services.sync(...)`, blocking database calls
inside `services.async(task, timeoutMs)`.

Return player- or plugin-written text as `Untrusted.wrap(source, text)`. Throw `ToolError` with a stable
`ErrorCode` (`ToolError.invalid`, `ToolError.notFound`, ...); any other exception becomes `INTERNAL`.

Before changing another plugin's files, call `services.backups().save(label, files)`, and offer a DESTRUCTIVE
`*_restore` tool on top of `backups().list()` / `restore(...)`.

`ctx.actor()` is the player an `/agent` task runs for (null for MCP clients). Call
`ctx.requireOwner(owner, "<what>")` before changing a player's own things.

## AddonServices

| Method | Purpose |
|---|---|
| `logger()`, `plugin()`, `dataDir()` | Logging, the addon's own plugin, its data folder. |
| `sync(task)`, `sync(task, timeoutMs)`, `async(task, timeoutMs)` | Run on the server thread, or off it. |
| `publish(type, data)` | Put an event on MMCP's bus (`events_poll` / `events_wait`). |
| `on(EventClass, handler)` | Listen to a Bukkit event; removed when the addon unloads. |
| `twoStep(...)`, `withConfirm(schema)` | DESTRUCTIVE two-step handling. |
| `backups()` | Snapshots under `plugins/MMCP/backups/<addon>/`. |
| `commands()` | Command checks and execution under MMCP's policy. |
| `onlinePlayer(nameOrUuid)`, `player(nameOrUuid)`, `world(name)` | Lookups. |
| `parseItem(spec, amount)`, `describeItem(item)` | MMCP's item format. |
| `entityHook(hook)` | Describe or protect entities your plugin owns (API 1.2). |
| `protection(check)`, `blockLogger(logger)` | Region checks for the agent body, and logging for changes that fire no Bukkit events (API 1.3). |
| `agentChannel()` | The agent chat channel, for a chat plugin's addon (API 1.3). |
| `blockFillMax()` | `limits.block-fill-max`. |
| `config()` | The addon's own `config.yml` (API 1.4). Getters take a default and a range. Upgraded with new keys like MMCP's own, and re-read on `/mmcp reload`. |

## Skills and docs

A skill is `src/main/skills/<name>/SKILL.md` with front matter (`name`, a `description` starting "Use when ...",
optional `arguments`) and optional `references/*.md`. Clients see skills as MCP prompts and through `skill_get`;
the in-game LLM only gets those listed in `llm.skills`.

Every `*.md` under `src/main/docs/` becomes `mmcp://docs/<id>/<path>`. The build chunks and indexes the pages
(BM25); nothing is fetched at runtime. Record the source and license of bundled text in `docs.lock`, and only
bundle upstream text whose license allows it.

## Enabling addon tools for `/agent`

The in-game LLM does not get addon tools and skills by default. Add them in MMCP's `config.yml`, then
`/mmcp reload`:

```yaml
llm:
  tools: [agent_*, "!agent_spawn", "!agent_despawn", job_status, job_cancel, example_hello]
  skills: [example-greet]
```

## Trust

An addon is a plugin with full access to the server; MMCP cannot sandbox it. The safety model covers its tools
because they go through MMCP's registry. Only `mmcp-api` is stable between versions.
