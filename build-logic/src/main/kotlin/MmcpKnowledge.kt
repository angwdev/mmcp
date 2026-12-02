import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.file.Directory
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.PathSensitivity
import org.gradle.language.jvm.tasks.ProcessResources
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register

/**
 * Skills and docs of an addon or module: src/main/skills/<skill>/ (+ an index.txt MMCP reads at runtime) and a docs
 * pack built from [docs] by mmcp-docs' DocsPackBuilder (BM25 index made at build time). Both go into the jar under
 * [prefix]: the resource folder, `mmcp` for an addon (MMCP reads mmcp/skills and mmcp/docs from its jar).
 */
fun Project.mmcpKnowledge(docs: Provider<Directory>, title: String, prefix: String, docsTool: Configuration) {
    val skillsIndex = tasks.register<SkillsIndex>("skillsIndex") {
        // A missing folder must stay unset: Gradle refuses an input directory that does not exist.
        val skillsDir = layout.projectDirectory.dir("src/main/skills")
        if (skillsDir.asFile.isDirectory) skills.set(skillsDir)
        output.set(layout.buildDirectory.dir("generated/mmcp-skills"))
    }
    val docsLock = layout.projectDirectory.file("docs.lock")
    val packOut = layout.buildDirectory.dir("generated/mmcp-docs")
    val docsPack = tasks.register<JavaExec>("docsPack") {
        description = "Builds the docs pack (mmcp/docs/) from the markdown pages."
        inputs.dir(docs).withPathSensitivity(PathSensitivity.RELATIVE).optional()
        inputs.file(docsLock).optional()
        outputs.dir(packOut)
        classpath = docsTool
        mainClass.set("net.angw.mmcp.docsindex.DocsPackBuilder")
        val srcDir = docs.map { it.asFile }
        val lockFile = docsLock.asFile
        val outDir = packOut.get().asFile
        onlyIf { srcDir.get().isDirectory }
        argumentProviders.add(CommandLineArgumentProvider {
            buildList {
                addAll(listOf("--src", srcDir.get().path, "--out", outDir.path, "--title", title))
                if (lockFile.isFile) addAll(listOf("--lock", lockFile.path))
            }
        })
    }
    tasks.named<ProcessResources>("processResources") {
        duplicatesStrategy = DuplicatesStrategy.FAIL
        if (prefix == "mmcp") {
            from(skillsIndex)
            from(docsPack)
        } else {
            from(skillsIndex.map { it.output.dir("mmcp") }) { into(prefix) }
            from(docsPack.map { packOut.get().dir("mmcp") }) { into(prefix) }
        }
    }
}
