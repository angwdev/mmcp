// Publishing for the libraries other projects build against (mmcp-api, mmcp-docs): sources and javadoc jars and a
// complete POM (MIT). `./gradlew publishToMavenLocal` always works; `publish` sends them to mmcpPublishUrl
// (gradle.properties: GitHub Packages), credentials from MMCP_PUBLISH_USER / MMCP_PUBLISH_PASSWORD.
plugins {
    `java-library`
    `maven-publish`
}

java {
    withSourcesJar()
    withJavadocJar()
}

tasks.withType<Javadoc>().configureEach {
    val o = options as StandardJavadocDocletOptions
    o.encoding = "UTF-8"
    o.docTitle = "MMCP ${project.name} ${project.version}"
    o.windowTitle = "MMCP ${project.name}"
    o.addBooleanOption("Xdoclint:all,-missing", true)
    o.addStringOption("Xmaxwarns", "1000")
    val paperLine = MmcpBuildInfo.PAPER_API.substringAfterLast(":").split(".").take(2).joinToString(".")
    o.links("https://docs.oracle.com/en/java/javase/${MmcpBuildInfo.JAVA}/docs/api/", "https://jd.papermc.io/paper/$paperLine/")
}

val scmUrl = providers.gradleProperty("mmcpScmUrl")

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = project.name
            from(components["java"])
            pom {
                name = project.name
                description = provider { project.description ?: project.name }
                licenses {
                    license {
                        name = "MIT License"
                        url = "https://opensource.org/licenses/MIT"
                    }
                }
                developers {
                    developer {
                        id = "angwdev"
                        url = "https://github.com/angwdev"
                    }
                }
                scmUrl.orNull?.let { u ->
                    url = u
                    scm {
                        url = u
                        connection = "scm:git:$u.git"
                    }
                }
            }
        }
    }
    repositories {
        providers.gradleProperty("mmcpPublishUrl").orNull?.let { u ->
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
