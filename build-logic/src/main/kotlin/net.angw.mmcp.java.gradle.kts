// In-repo Java conventions: Java toolchain, warnings as errors, JUnit 6.
plugins {
    java
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(MmcpBuildInfo.JAVA.toInt()) }
}

dependencies {
    "testImplementation"(platform(MmcpBuildInfo.JUNIT_BOM))
    "testImplementation"("org.junit.jupiter:junit-jupiter")
    "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.release = MmcpBuildInfo.JAVA.toInt()
    options.encoding = "UTF-8"
    // Warnings fail the build: a deprecation in Paper or a plugin API is dealt with when it appears.
    options.compilerArgs.addAll(listOf("-Xlint:all,-processing,-serial", "-Werror", "-parameters"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
