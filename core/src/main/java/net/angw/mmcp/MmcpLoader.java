package net.angw.mmcp;

import io.papermc.paper.plugin.loader.PluginClasspathBuilder;
import io.papermc.paper.plugin.loader.PluginLoader;
import io.papermc.paper.plugin.loader.library.impl.MavenLibraryResolver;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.repository.RemoteRepository;

/**
 * Paper-plugin loader: puts MMCP's runtime libraries (MCP SDK, Jetty, the LLM SDKs) on its classpath, the job
 * plugin.yml's {@code libraries:} does for a Bukkit plugin. The list is written at build time to
 * {@code mmcp-libraries.txt}, one {@code group:artifact:version} per line, and resolved through Paper's Maven
 * Central mirror (Paper asks plugins not to hit Maven Central itself).
 */
public final class MmcpLoader implements PluginLoader {
    @Override
    public void classloader(PluginClasspathBuilder classpath) {
        MavenLibraryResolver resolver = new MavenLibraryResolver();
        resolver.addRepository(new RemoteRepository.Builder("central", "default", MavenLibraryResolver.MAVEN_CENTRAL_DEFAULT_MIRROR).build());
        try (InputStream in = MmcpLoader.class.getClassLoader().getResourceAsStream("mmcp-libraries.txt")) {
            if (in == null) throw new IllegalStateException("mmcp-libraries.txt is missing from the MMCP jar");
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            for (String line; (line = r.readLine()) != null; ) {
                line = line.strip();
                if (!line.isEmpty() && !line.startsWith("#")) resolver.addDependency(new Dependency(new DefaultArtifact(line), null));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        classpath.addLibrary(resolver);
    }
}
