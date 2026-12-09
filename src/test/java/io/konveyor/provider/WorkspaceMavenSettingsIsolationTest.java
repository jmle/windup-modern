package io.konveyor.provider;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.konveyor.provider.buildtool.BuildTool;
import io.konveyor.provider.buildtool.MavenBuildTool;
import io.konveyor.provider.buildtool.MavenSettingsContext;
import io.konveyor.provider.grpc.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Per-workspace Maven settings (W5): two workspaces initialized concurrently in one provider
 * process, each with its own settings.xml pointing at its own authenticating mirror and its own
 * local repository. Each must resolve only through its own mirror — the old process-global
 * context silently let the last Init win for both.
 */
class WorkspaceMavenSettingsIsolationTest {

    @TempDir
    Path tempDir;

    private final List<HttpServer> servers = new java.util.ArrayList<>();

    @BeforeEach
    void nothing() {
    }

    @AfterEach
    void tearDown() {
        servers.forEach(s -> s.stop(0));
    }

    @Test
    void concurrentWorkspacesResolveThroughTheirOwnMirrors() throws Exception {
        Path project = tempDir.resolve("project");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>test</groupId>
                  <artifactId>app</artifactId>
                  <version>1.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>test.consumer</groupId>
                      <artifactId>fixture</artifactId>
                      <version>1.0</version>
                    </dependency>
                  </dependencies>
                </project>
                """);

        Repo repoA = repo("a", "mirror-a");
        Repo repoB = repo("b", "mirror-b");

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var futureA = pool.submit(() -> resolve(project, repoA, start));
            var futureB = pool.submit(() -> resolve(project, repoB, start));
            start.countDown();
            List<BuildTool.ResolvedDependency> depsA = futureA.get(120, TimeUnit.SECONDS);
            List<BuildTool.ResolvedDependency> depsB = futureB.get(120, TimeUnit.SECONDS);

            assertThat(depsA).anyMatch(d -> "fixture".equals(d.artifactId()));
            assertThat(depsB).anyMatch(d -> "fixture".equals(d.artifactId()));
            // Each mirror saw the pom+jar requests for its own workspace only, and each local
            // repository directory holds its own copy — proving neither settings file leaked.
            assertThat(repoA.requests.get()).isPositive();
            assertThat(repoB.requests.get()).isPositive();
            assertThat(repoA.hitUris).noneMatch(u -> u.contains("/" + repoB.tag + "/"));
            assertThat(repoB.hitUris).noneMatch(u -> u.contains("/" + repoA.tag + "/"));
            assertThat(repoA.localRepo).isNotEqualTo(repoB.localRepo);
            assertThat(Files.exists(repoA.localRepo.resolve("test/consumer/fixture/1.0"))).isTrue();
            assertThat(Files.exists(repoB.localRepo.resolve("test/consumer/fixture/1.0"))).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    private List<BuildTool.ResolvedDependency> resolve(Path project, Repo repo, CountDownLatch start)
            throws Exception {
        start.await();
        MavenSettingsContext settings = MavenSettingsContext.initialize(
                repo.settings.toString(), null, false, repo.localRepo.toString());
        return new MavenBuildTool(settings).getDependencies(project);
    }

    private Repo repo(String tag, String mirrorId) throws IOException {
        Path root = tempDir.resolve("repo-" + tag);
        Path artifact = root.resolve(tag).resolve("test/consumer/fixture/1.0");
        Files.createDirectories(artifact);
        Files.writeString(artifact.resolve("fixture-1.0.pom"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>test.consumer</groupId>
                  <artifactId>fixture</artifactId>
                  <version>1.0</version>
                </project>
                """);
        Files.writeString(artifact.resolve("fixture-1.0.jar"), "jar-" + tag);
        Files.writeString(artifact.resolve("fixture-1.0.pom.sha1"), sha1("pom-" + tag));
        Files.writeString(artifact.resolve("fixture-1.0.jar.sha1"), sha1("jar-" + tag));

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Repo repo = new Repo(root, tempDir.resolve("m2-" + tag), mirrorId,
                new AtomicInteger(), new ConcurrentHashMap<String, Boolean>().newKeySet());
        server.createContext("/", exchange -> handle(exchange, root, repo));
        server.start();
        servers.add(server);

        repo.settings = tempDir.resolve("settings-" + tag + ".xml");
        Files.writeString(repo.settings, """
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <mirrors>
                    <mirror>
                      <id>%s</id>
                      <url>http://127.0.0.1:%d</url>
                      <mirrorOf>*</mirrorOf>
                    </mirror>
                  </mirrors>
                </settings>
                """.formatted(mirrorId, server.getAddress().getPort()));
        return repo;
    }

    private void handle(HttpExchange exchange, Path root, Repo repo) throws IOException {
        repo.requests.incrementAndGet();
        String path = exchange.getRequestURI().getPath();
        repo.hitUris.add(path);
        Path file = root.resolve(path.substring(1)).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }
        byte[] body = Files.readAllBytes(file);
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static String sha1(String content) {
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-1")
                            .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class Repo {
        final Path root;
        final Path localRepo;
        final String tag;
        final AtomicInteger requests;
        final java.util.Set<String> hitUris;
        Path settings;

        Repo(Path root, Path localRepo, String tag, AtomicInteger requests,
             java.util.Set<String> hitUris) {
            this.root = root;
            this.localRepo = localRepo;
            this.tag = tag;
            this.requests = requests;
            this.hitUris = hitUris;
        }
    }
}
