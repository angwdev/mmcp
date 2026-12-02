// The public plugin for third-party MMCP addons (id net.angw.mmcp.addon). An addon is its own Paper plugin:
//  - compiles against net.angw:mmcp-api and paper-api (compileOnly: MMCP provides the API at runtime);
//  - expands ${version} in plugin.yml;
//  - src/main/skills/<skill>/SKILL.md (+ references) -> mmcp/skills/ with the index.txt MMCP reads;
//  - src/main/docs/**.md (+ docs.lock) -> a docs pack in mmcp/docs/ (BM25 index built here, nothing at runtime).
// The project declares the repositories: Maven Central, Paper's, and the one serving net.angw:mmcp-api.
plugins {
    java
}

interface MmcpAddonExtension {
    /** The markdown tree the docs pack is built from (default src/main/docs). */
    val docs: DirectoryProperty

    /** The mmcp-api version to compile against (default: the version of this plugin). */
    val apiVersion: Property<String>
}

val mmcpAddon = extensions.create<MmcpAddonExtension>("mmcpAddon")
mmcpAddon.docs.convention(layout.projectDirectory.dir("src/main/docs"))
mmcpAddon.apiVersion.convention(MmcpBuildInfo.VERSION)

val mmcpDocsTool: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

val apiCoordinates = mmcpAddon.apiVersion.map { "${MmcpBuildInfo.GROUP}:mmcp-api:$it" }
dependencies {
    "compileOnly"(MmcpBuildInfo.PAPER_API)
    addProvider("compileOnly", apiCoordinates)
    "testImplementation"(MmcpBuildInfo.PAPER_API)
    addProvider("testImplementation", apiCoordinates)
    addProvider(mmcpDocsTool.name, mmcpAddon.apiVersion.map { "${MmcpBuildInfo.GROUP}:mmcp-docs:$it" })
}

tasks.withType<JavaCompile>().configureEach {
    if (!options.release.isPresent) options.release = MmcpBuildInfo.JAVA.toInt()
    options.encoding = "UTF-8"
}

mmcpKnowledge(mmcpAddon.docs, project.name, "mmcp", mmcpDocsTool)

tasks.named<ProcessResources>("processResources") {
    val ver = project.version.toString()
    inputs.property("version", ver)
    filesMatching("plugin.yml") { expand("version" to ver) }
}
