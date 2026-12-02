// Root project: only aggregates. Each subproject applies its own conventions from build-logic/.
// Inside this build, the published coordinates resolve to the projects themselves, so the published Gradle plugin
// (which asks for net.angw:mmcp-api and net.angw:mmcp-docs) works unchanged here.
subprojects {
    configurations.configureEach {
        resolutionStrategy.dependencySubstitution {
            substitute(module("net.angw:mmcp-api")).using(project(":mmcp-api"))
            substitute(module("net.angw:mmcp-docs")).using(project(":mmcp-docs"))
        }
    }
}

tasks.register("printVersion") {
    val v = version.toString()
    doLast { println(v) }
}
