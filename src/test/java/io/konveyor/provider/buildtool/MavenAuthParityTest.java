package io.konveyor.provider.buildtool;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sonatype.plexus.components.sec.dispatcher.DefaultSecDispatcher;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end checks of the settings.xml path that matters for private repositories: a mirror that
 * replaces Central, HTTP Basic credentials taken from {@code <servers>}, and an encrypted password
 * ({@code settings-security.xml}). The repository is an in-process HTTP server, so the test is
 * hermetic and cannot silently fall back to Central.
 */
class MavenAuthParityTest {

    private static final String GROUP_ID = "test.consumer";
    private static final String ARTIFACT_ID = "fixture";
    private static final String VERSION = "1.0";
    private static final String USERNAME = "build-user";
    private static final String PASSWORD = "server-pw";
    private static final String ENCRYPTED_PASSWORD = "{IudTBjfSiUsHRVivWsTaWZxk3uq06e67ZE7vQMn1qXw=}";
    private static final String MASTER_CIPHER = "{G830jbtPAzkH6zMmXjiV4aTbKiH1UluLGupI/mkVcJk=}";

    @TempDir
    Path tempDir;

    private HttpServer server;
    private Path repositoryRoot;
    private byte[] jarBytes;
    private final AtomicInteger authorizedRequests = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        repositoryRoot = tempDir.resolve("repo");
        jarBytes = emptyJar();
        writeArtifactFiles(repositoryRoot, jarBytes);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/repo/", this::handle);
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        System.clearProperty(DefaultSecDispatcher.SYSTEM_PROPERTY_SEC_LOCATION);
        System.clearProperty("maven.repo.local");
        System.clearProperty("maven.offline");
    }

    @Test
    void artifactDownloadUsesMirrorAndEncryptedCredentials() throws Exception {
        MavenSettingsContext context = MavenSettingsContext.initialize(
                settingsWithEncryptedPassword().toString(), null, false,
                tempDir.resolve("m2").toString());

        Path downloaded = new MavenArtifactDownloader(context)
                .download("mvn://" + GROUP_ID + ":" + ARTIFACT_ID + ":" + VERSION,
                        tempDir.resolve("download"));

        assertThat(downloaded).exists();
        assertThat(Files.readAllBytes(downloaded)).isEqualTo(jarBytes);
        assertThat(authorizedRequests.get()).isPositive();
    }

    @Test
    void buildToolResolvesDependencyThroughMirrorWithEncryptedCredentials() throws Exception {
        MavenSettingsContext context = MavenSettingsContext.initialize(
                settingsWithEncryptedPassword().toString(), null, false,
                tempDir.resolve("m2").toString());

        Path project = tempDir.resolve("project");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>test.consumer</groupId>
                  <artifactId>app</artifactId>
                  <version>1.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>%s</groupId>
                      <artifactId>%s</artifactId>
                      <version>%s</version>
                    </dependency>
                  </dependencies>
                </project>
                """.formatted(GROUP_ID, ARTIFACT_ID, VERSION));

        List<BuildTool.ResolvedDependency> dependencies =
                new MavenBuildTool(context).getDependencies(project);

        assertThat(dependencies)
                .anyMatch(dep -> GROUP_ID.equals(dep.groupId())
                        && ARTIFACT_ID.equals(dep.artifactId())
                        && VERSION.equals(dep.version()));
        assertThat(authorizedRequests.get()).isPositive();
    }

    @Test
    void wrongPasswordFailsWithClearError() throws Exception {
        Path settings = tempDir.resolve("settings-wrong.xml");
        Files.writeString(settings, """
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <mirrors>
                    <mirror>
                      <id>secure-mirror</id>
                      <url>%s</url>
                      <mirrorOf>*</mirrorOf>
                    </mirror>
                  </mirrors>
                  <servers>
                    <server>
                      <id>secure-mirror</id>
                      <username>%s</username>
                      <password>not-the-password</password>
                    </server>
                  </servers>
                </settings>
                """.formatted(repositoryUrl(), USERNAME));
        MavenSettingsContext.initialize(settings.toString(), null, false,
                tempDir.resolve("m2").toString());

        assertThatThrownBy(() -> new MavenArtifactDownloader()
                .download("mvn://" + GROUP_ID + ":" + ARTIFACT_ID + ":" + VERSION,
                        tempDir.resolve("download")))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Failed to download Maven artifact");
    }

    // ---------------------------------------------------------------- helpers

    private Path settingsWithEncryptedPassword() throws IOException {
        Path security = tempDir.resolve("settings-security.xml");
        Files.writeString(security,
                "<settingsSecurity><master>" + MASTER_CIPHER + "</master></settingsSecurity>");
        System.setProperty(DefaultSecDispatcher.SYSTEM_PROPERTY_SEC_LOCATION, security.toString());

        Path settings = tempDir.resolve("settings.xml");
        Files.writeString(settings, """
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <mirrors>
                    <mirror>
                      <id>secure-mirror</id>
                      <url>%s</url>
                      <mirrorOf>*</mirrorOf>
                    </mirror>
                  </mirrors>
                  <servers>
                    <server>
                      <id>secure-mirror</id>
                      <username>%s</username>
                      <password>%s</password>
                    </server>
                  </servers>
                </settings>
                """.formatted(repositoryUrl(), USERNAME, ENCRYPTED_PASSWORD));
        return settings;
    }

    private String repositoryUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/repo";
    }

    private void handle(HttpExchange exchange) throws IOException {
        String expected = "Basic " + Base64.getEncoder().encodeToString(
                (USERNAME + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
        String actual = exchange.getRequestHeaders().getFirst("Authorization");
        if (!expected.equals(actual)) {
            exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"test-repo\"");
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
            return;
        }
        authorizedRequests.incrementAndGet();

        String path = exchange.getRequestURI().getPath();
        Path file = repositoryRoot.resolve(path.substring("/repo/".length())).normalize();
        if (!file.startsWith(repositoryRoot) || !Files.isRegularFile(file)) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
        }
        byte[] body = Files.readAllBytes(file);
        exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private void writeArtifactFiles(Path root, byte[] jar) throws IOException {
        Path base = root.resolve(GROUP_ID.replace('.', '/'))
                .resolve(ARTIFACT_ID)
                .resolve(VERSION);
        Files.createDirectories(base);
        String pom = """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>%s</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                </project>
                """.formatted(GROUP_ID, ARTIFACT_ID, VERSION);
        Files.writeString(base.resolve(ARTIFACT_ID + "-" + VERSION + ".pom"), pom);
        Files.write(base.resolve(ARTIFACT_ID + "-" + VERSION + ".jar"), jar);
        Files.writeString(base.resolve(ARTIFACT_ID + "-" + VERSION + ".pom.sha1"),
                sha1(pom.getBytes(StandardCharsets.UTF_8)));
        Files.writeString(base.resolve(ARTIFACT_ID + "-" + VERSION + ".jar.sha1"), sha1(jar));
    }

    private static String sha1(byte[] content) {
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-1").digest(content));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] emptyJar() throws IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
            zip.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            zip.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return buffer.toByteArray();
    }
}
