// net.angw:mmcp-docs: pure-JDK markdown chunker, BM25 index and docs-pack builder. Packed into MMCP.jar (runtime
// search) and run at build time by the addon and module Gradle plugins (docsPack task). Published for third-party
// addon builds.
plugins {
    id("net.angw.mmcp.java")
    id("net.angw.mmcp.publish")
}

description = "MMCP docs packs: markdown chunker, BM25 index and pack builder"
