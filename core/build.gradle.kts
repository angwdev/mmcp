import javax.inject.Inject
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

// The MMCP plugin: build/libs/MMCP.jar. Source sets keep the layers apart:
//  - main:  server, registry, LLM, storage; compiles against paper-api and the MCP/Jetty/LLM libraries only
//  - agent: the NPC agent body; also sees Citizens, and is loaded by class name only when Citizens is enabled
// The public API (:mmcp-api) and the docs index (:mmcp-docs) are packed unrelocated into the jar. Integrations with
// other plugins are addons with their own jars (MMCP's own: the mmcp-modules repository).
plugins {
    id("net.angw.mmcp.java")
}

description = "MMCP: an MCP server inside a Paper server"

val agent: SourceSet = sourceSets.create("agent") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}

// Runtime libraries that Paper downloads from plugin.yml `libraries:` (nothing shaded).
val pluginLibs: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

// Jars whose contents go into MMCP.jar as they are.
val packed: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

configurations {
    compileOnly { extendsFrom(pluginLibs, packed) }
    named(agent.compileOnlyConfigurationName) { extendsFrom(pluginLibs, packed) }
    testImplementation { extendsFrom(pluginLibs, packed) }
}

dependencies {
    pluginLibs(libs.mcp.sdk)
    pluginLibs(libs.jetty.servlet)
    pluginLibs(libs.anthropic) // Paper resolves via a Maven Central mirror that lags new releases
    pluginLibs(libs.openai)

    packed(project(":mmcp-api"))
    packed(project(":mmcp-docs"))

    compileOnly(libs.paper.api)
    agent.compileOnlyConfigurationName(libs.paper.api)
    agent.compileOnlyConfigurationName(rootProject.files("libs/Citizens-2.0.44-b4278.jar"))

    testImplementation(agent.output)
    testImplementation(libs.paper.api)
    testImplementation(libs.mockbukkit)
    // Paper ships this driver (MMCP uses the server's copy); the same version for the database tests.
    testImplementation(libs.sqlite.jdbc)
}

// Every artifact Gradle actually resolved for pluginLibs, pinned, as group:name:version.
// Paper's resolver treats these as direct dependencies, so nearest-wins keeps these versions.
// slf4j is provided by the server.
val libraryCoordinates: Provider<List<String>> =
    pluginLibs.incoming.artifacts.resolvedArtifacts.map { artifacts ->
        artifacts.mapNotNull { it.id.componentIdentifier as? ModuleComponentIdentifier }
            .map { "${it.group}:${it.module}:${it.version}" }
            .filterNot { it.startsWith("org.slf4j:") }
            .distinct()
            .sorted()
    }

val pluginYml = tasks.register("pluginYml") {
    description = "Writes plugin.yml with the version and the libraries Paper downloads."
    val template = layout.projectDirectory.file("src/main/plugin.yml.template")
    val paperTemplate = layout.projectDirectory.file("src/main/paper-plugin.yml.template")
    // MMCP is a Paper plugin (paper-plugin.yml + MmcpLoader); -PpaperPlugin=false builds the Bukkit plugin.yml variant.
    val paperPlugin = (project.findProperty("paperPlugin") ?: "true").toString().toBoolean()
    inputs.property("paperPlugin", paperPlugin)
    inputs.file(paperTemplate)
    val out = layout.buildDirectory.dir("generated/plugin-yml")
    val libsList = libraryCoordinates
    val ver = project.version.toString()
    inputs.file(template)
    inputs.property("libraries", libsList)
    inputs.property("version", ver)
    outputs.dir(out)
    doLast {
        val dir = out.get().asFile
        dir.deleteRecursively()
        dir.mkdirs()
        if (paperPlugin) {
            // Paper plugin: paper-plugin.yml, and MmcpLoader resolves the libraries listed in mmcp-libraries.txt.
            dir.resolve("paper-plugin.yml").writeText(paperTemplate.asFile.readText().replace("\${version}", ver))
            dir.resolve("mmcp-libraries.txt").writeText(libsList.get().joinToString("\n", postfix = "\n"))
        } else {
            dir.resolve("plugin.yml").writeText(
                template.asFile.readText()
                    .replace("\${version}", ver)
                    .replace("\${libraries}", libsList.get().joinToString("\n") { "  - \"$it\"" })
            )
        }
    }
}
sourceSets.main { resources.srcDir(pluginYml) }

interface Injected {
    @get:Inject val archives: ArchiveOperations
}

tasks.jar {
    archiveBaseName = "MMCP"
    archiveVersion = ""
    from(agent.output)
    val archives = objects.newInstance<Injected>().archives
    from(packed.elements.map { jars -> jars.map { archives.zipTree(it) } }) {
        exclude("META-INF/MANIFEST.MF")
    }
    duplicatesStrategy = DuplicatesStrategy.FAIL
}

tasks.register("printLibraries") {
    val libs = libraryCoordinates
    doLast { libs.get().forEach { println(it) } }
}
