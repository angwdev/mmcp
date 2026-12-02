// A third-party MMCP addon: its own plugin jar (build/libs/mmcp-addon-example.jar), built with the published
// net.angw.mmcp.addon Gradle plugin against the published net.angw:mmcp-api. The template in docs/ADDONS.md: copy
// this folder to start an addon in your own repository.
plugins {
    id("net.angw.mmcp.addon")
}

tasks.jar {
    archiveBaseName = "mmcp-addon-example"
    archiveVersion = ""
}
