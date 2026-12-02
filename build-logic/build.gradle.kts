import java.util.Properties

plugins {
    `kotlin-dsl`
    `maven-publish`
}

// Same coordinates as the main build (../gradle.properties), so the addon plugin asks for the matching mmcp-api.
val mainProps = Properties().apply { file("../gradle.properties").reader().use { load(it) } }
group = mainProps.getProperty("group") + ".mmcp"
version = mainProps.getProperty("version")

// Versions the plugins need at apply time, where a consumer's version catalog is not available.
val buildInfo = tasks.register("mmcpBuildInfo") {
    val out = layout.buildDirectory.dir("generated/build-info")
    val values = mapOf(
        "VERSION" to version.toString(),
        "GROUP" to mainProps.getProperty("group"),
        "JAVA" to libs.versions.java.get(),
        "PAPER_API" to libs.paper.api.get().toString(),
        "JUNIT_BOM" to libs.junit.bom.get().toString(),
    )
    inputs.property("values", values)
    outputs.dir(out)
    doLast {
        val f = out.get().file("MmcpBuildInfo.kt").asFile
        f.parentFile.mkdirs()
        f.writeText(buildString {
            append("/** Generated from gradle.properties and gradle/libs.versions.toml. */\n")
            append("object MmcpBuildInfo {\n")
            for ((k, v) in values) append("    const val $k = \"$v\"\n")
            append("}\n")
        })
    }
}
sourceSets.main { kotlin.srcDir(buildInfo) }

publishing {
    repositories {
        // The main build's mmcpPublishUrl (GitHub Packages) unless -PmmcpPublishUrl is given; credentials from
        // MMCP_PUBLISH_USER / MMCP_PUBLISH_PASSWORD. publishToMavenLocal always works.
        (providers.gradleProperty("mmcpPublishUrl").orNull ?: mainProps.getProperty("mmcpPublishUrl"))?.let { u ->
            maven(u) {
                name = "mmcp"
                credentials {
                    username = System.getenv("MMCP_PUBLISH_USER")
                    password = System.getenv("MMCP_PUBLISH_PASSWORD")
                }
            }
        }
    }
}
