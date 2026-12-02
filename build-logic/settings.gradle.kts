// MMCP's Gradle plugins. Included by the main build (pluginManagement.includeBuild) and publishable on their own:
// only net.angw.mmcp.addon is meant for other projects; the rest are this repo's conventions.
rootProject.name = "build-logic"

dependencyResolutionManagement {
    repositories {
        gradlePluginPortal()
    }
    versionCatalogs {
        create("libs") { from(files("../gradle/libs.versions.toml")) }
    }
}
