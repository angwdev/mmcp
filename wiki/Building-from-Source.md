# Building from Source

For building MMCP yourself or testing an addon against a local build. To just run it, download the jars from
[GitHub Releases](https://github.com/angwdev/mmcp/releases).

## Requirements

JDK 25 (the Gradle toolchain is set to Java 25) and Git; the Gradle wrapper is in the repository. `core` also
needs the Citizens jar at compile time (see below), and the scripts in `scripts/` need Node.js.

```sh
git clone https://github.com/angwdev/mmcp.git
cd mmcp
```

## Repository layout

| Path | What | Artifact |
|---|---|---|
| `api/` | Public addon API (`net.angw.mmcp.api`) | `net.angw:mmcp-api` |
| `docs-index/` | Markdown chunker, BM25 index, docs-pack builder | `net.angw:mmcp-docs` |
| `build-logic/` | Gradle plugins: `net.angw.mmcp.addon` for addon authors, and the conventions `net.angw.mmcp.java` and `.publish` | plugin markers under `net.angw.mmcp` |
| `core/` | The plugin. `src/main` compiles against paper-api only; `src/agent` (the body) also sees Citizens | `core/build/libs/MMCP.jar` |
| `examples/addon-example/` | A third-party addon | `mmcp-addon-example.jar` |
| `docs/` | `ADDONS.md`, `AGENT.md` | |
| `scripts/` | MCP client, smoke suite, dev scripts | |
| `gradle/libs.versions.toml` | Every external version | |

The version is in `gradle.properties`; release builds take it from the tag.

## The Citizens jar

`core/src/agent` compiles against Citizens, which has no usable Maven artifact. The build expects the jar at:

```
libs/Citizens-2.0.44-b4278.jar
```

MMCP does not distribute third-party jars, and `libs/` is git-ignored. Get the jar from a server that runs
Citizens or from Citizens' download page. `scripts/fetch-libs.sh` copies it into `libs/` from a plugins folder, a
`host:path` (rsync over SSH), or the jar itself:

```sh
scripts/fetch-libs.sh <server>/plugins                  # a plugins folder on this machine
scripts/fetch-libs.sh <your-server>:<server>/plugins    # over SSH
scripts/fetch-libs.sh <download-folder>/Citizens-2.0.44-b4278.jar
```

Copying it by hand works too. The jar is only used to compile and never goes into `MMCP.jar`. The API, the docs
index and the Gradle plugins build without it.

## Common tasks

```sh
./gradlew jar                              # core/build/libs/MMCP.jar and examples/*/build/libs/*.jar
./gradlew test                             # unit tests (core, API, docs index)
./gradlew :mmcp-api:javadoc                # api/build/docs/javadoc
./gradlew :mmcp-api:build :mmcp-docs:build # what CI builds (no third-party jars needed)
./gradlew -p build-logic build             # the Gradle plugins
```

### Paper plugin or Bukkit plugin (next release)

```sh
./gradlew jar                       # Paper plugin: paper-plugin.yml + mmcp-libraries.txt (default)
./gradlew jar -PpaperPlugin=false   # Bukkit variant: plugin.yml with libraries:
```

Neither shades the runtime libraries. The build writes the resolved runtime classpath, every artifact pinned,
into the descriptor or `mmcp-libraries.txt`, and the server downloads them. The API and docs-index classes go
into `MMCP.jar` unrelocated. v0.2.0 and earlier always build the Bukkit variant.

## Publishing to Maven Local

To build addons or the modules against a local MMCP:

```sh
./gradlew :mmcp-api:publishToMavenLocal :mmcp-docs:publishToMavenLocal
./gradlew -p build-logic publishToMavenLocal
```

## Releases

Pushing a `v*` tag runs `.github/workflows/publish.yml`, which sets the version from the tag and publishes
`mmcp-api`, `mmcp-docs` and the Gradle plugins to GitHub Packages and the javadoc to GitHub Pages. By hand:
`./gradlew publish` with `MMCP_PUBLISH_USER` / `MMCP_PUBLISH_PASSWORD` (a token with `write:packages`).
`ci.yml` builds and tests the API, the docs index and the Gradle plugins on every push and pull request; `core`
needs the Citizens jar, so it is built and tested locally.

## Testing

`./gradlew test` uses MockBukkit, a mock LLM server for the backends, and SQLite for memory and audit. End to
end, run `node scripts/smoke.mjs` against a test server (see
[MCP Clients](MCP-Clients#scripts-in-the-repository)); `--read-only` is safe on a live server.

## Building the modules

The integrations are in [angwdev/mmcp-modules](https://github.com/angwdev/mmcp-modules), with their own build
and their own compile-time plugin jars (also not distributed).
