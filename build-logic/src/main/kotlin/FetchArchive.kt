import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Downloads a pinned source archive (such as a GitHub tarball at a commit) once into a cache outside build/, and
 * checks it against the sha256 recorded in the addon's docs.lock. A cached file with the right hash is reused, so
 * builds after the first need no network. A hash mismatch fails the build: the pin, not the network, decides content.
 */
@DisableCachingByDefault(because = "Downloads into a cache of its own; the output is a local copy")
abstract class FetchArchive : DefaultTask() {
    @get:Input
    abstract val url: Property<String>

    @get:Input
    abstract val sha256: Property<String>

    @get:OutputFile
    abstract val archive: RegularFileProperty

    @TaskAction
    fun fetch() {
        val file = archive.get().asFile
        val want = sha256.get().lowercase()
        if (file.isFile && sha256(file.readBytes()) == want) return
        file.parentFile.mkdirs()
        logger.lifecycle("Fetching ${url.get()}")
        val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(30)).build()
        val req = HttpRequest.newBuilder(URI.create(url.get())).timeout(Duration.ofMinutes(5)).header("User-Agent", "mmcp-build").build()
        val tmp = Files.createTempFile(file.parentFile.toPath(), file.name, ".part")
        try {
            val resp = client.send(req, HttpResponse.BodyHandlers.ofFile(tmp))
            if (resp.statusCode() != 200) throw GradleException("${url.get()} answered HTTP ${resp.statusCode()}")
            val got = sha256(Files.readAllBytes(tmp))
            if (got != want) {
                throw GradleException("${url.get()} has sha256 $got, but docs.lock pins $want. Check the commit and update docs.lock on purpose.")
            }
            Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
