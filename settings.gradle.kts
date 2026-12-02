// MMCP: an MCP server inside a Paper server.
//
//   api/                    net.angw:mmcp-api      the public addon API (published, with javadoc)
//   docs-index/             net.angw:mmcp-docs     docs chunker, BM25 index and pack builder (published)
//   build-logic/            Gradle plugins (published): net.angw.mmcp.addon for addons, and the conventions
//                           net.angw.mmcp.java and .publish
//   core/                   the MMCP plugin (build/libs/MMCP.jar): server, registry, LLM, agent body
//   examples/addon-example/ a third-party addon: its own plugin jar, the template in docs/ADDONS.md
//
// MMCP's integrations with other plugins (LuckPerms, Citizens, Denizen, ...) are addons in their own repository,
// https://github.com/angwdev/mmcp-modules, one plugin each.
pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
    }
}

rootProject.name = "mmcp"

include(":mmcp-api")
project(":mmcp-api").projectDir = file("api")

include(":mmcp-docs")
project(":mmcp-docs").projectDir = file("docs-index")

include(":core")

// Every folder under examples/ with a build file is a subproject.
file("examples").listFiles { f -> f.isDirectory && f.resolve("build.gradle.kts").isFile }
    ?.sortedBy { it.name }
    ?.forEach { include(":examples:${it.name}") }
