// net.angw:mmcp-api: the public API addons and modules compile against (net.angw.mmcp.api). Packed unrelocated into
// MMCP.jar and published with sources and javadoc. Keep it small: every public type is a promise (see MmcpApi).
plugins {
    id("net.angw.mmcp.java")
    id("net.angw.mmcp.publish")
}

description = "MMCP addon API: tools, skills and docs for the MCP server inside a Paper server"

dependencies {
    compileOnly(libs.paper.api)
    testImplementation(libs.paper.api)
}

tasks.jar {
    archiveBaseName = "mmcp-api"
}
