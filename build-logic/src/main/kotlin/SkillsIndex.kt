import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.CacheableTask

/**
 * Copies an addon's skills (src/main/skills/<name>/...) to mmcp/skills/ and writes mmcp/skills/index.txt, the list
 * MMCP reads at runtime (a class loader cannot list a directory). [skills] is left unset for an addon that has no
 * skills folder (an input directory that is set must exist); the index is then empty.
 */
@CacheableTask
abstract class SkillsIndex : DefaultTask() {
    @get:InputDirectory
    @get:Optional
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val skills: DirectoryProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun run() {
        val out = output.get().asFile
        out.deleteRecursively()
        val dest = out.resolve("mmcp/skills")
        dest.mkdirs()
        val src = skills.orNull?.asFile
        val paths = mutableListOf<String>()
        if (src != null && src.isDirectory) {
            src.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(src).invariantSeparatorsPath }.forEach { f ->
                val rel = f.relativeTo(src).invariantSeparatorsPath
                f.copyTo(dest.resolve(rel), overwrite = true)
                paths += rel
            }
            for (dir in src.listFiles().orEmpty().filter { it.isDirectory }) {
                require(dir.resolve("SKILL.md").isFile) { "skill folder ${dir.name} has no SKILL.md" }
            }
        }
        dest.resolve("index.txt").writeText(paths.joinToString("\n", postfix = if (paths.isEmpty()) "" else "\n"))
    }
}
