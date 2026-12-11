package io.konveyor.provider.buildtool;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;

import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * W10: in-process HTTPS Maven repository behind a self-signed certificate, shared by the three
 * E2E cases. TLS state is process-wide by design (W5), so each case is its own class and surefire
 * forks a fresh JVM per class ({@code reuseForks=false} for the {@code InsecureTlsE2E*Test}
 * execution in pom.xml).
 */
abstract class InsecureTlsE2EBase {

    static HttpsServer server;
    static int port;
    static Path certPem;
    static Path localM2;
    static final AtomicInteger requestsServed = new AtomicInteger();

    @BeforeAll
    static void startServer() throws Exception {
        Path work = Files.createTempDirectory("tls-e2e-");
        Path keystore = work.resolve("server.p12");
        run(new String[]{
                "keytool", "-genkeypair",
                "-alias", "tls-e2e",
                "-keyalg", "RSA", "-keysize", "2048",
                "-storetype", "PKCS12",
                "-keystore", keystore.toString(),
                "-storepass", "changeit",
                "-dname", "CN=localhost",
                "-validity", "1",
                // modern JDK hostname verification rejects certs without a SAN
                "-ext", "SAN=dns:localhost,ip:127.0.0.1"}, "keytool genkeypair");

        certPem = work.resolve("server.pem");
        run(new String[]{
                "keytool", "-exportcert",
                "-alias", "tls-e2e",
                "-keystore", keystore.toString(),
                "-storepass", "changeit",
                "-rfc", "-file", certPem.toString()}, "keytool exportcert");

        Path repoDir = work.resolve("repo");
        Path artDir = repoDir.resolve("com/example/tls-probe/1.0");
        Files.createDirectories(artDir);
        Files.writeString(artDir.resolve("tls-probe-1.0.jar"), "tls-probe-jar");
        Files.writeString(artDir.resolve("tls-probe-1.0.pom"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>com.example</groupId>"
                        + "<artifactId>tls-probe</artifactId><version>1.0</version></project>");

        localM2 = work.resolve("m2");
        Files.createDirectories(localM2);

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(keystore.toFile())) {
            ks.load(in, "changeit".toCharArray());
        }
        javax.net.ssl.KeyManagerFactory kmf = javax.net.ssl.KeyManagerFactory.getInstance(
                javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);

        server = HttpsServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(ctx));
        server.createContext("/repo/", exchange -> {
            // request path is /repo/com/example/... → file repoDir/com/example/...
            String rel = exchange.getRequestURI().getPath().substring("/repo/".length());
            Path f = repoDir.resolve(rel).normalize();
            if (Files.isRegularFile(f) && f.startsWith(repoDir)) {
                byte[] body = Files.readAllBytes(f);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
                requestsServed.incrementAndGet();
            } else {
                exchange.sendResponseHeaders(404, -1);
            }
            exchange.close();
        });
        server.start();
        port = server.getAddress().getPort();
    }

    private static void run(String[] cmd, String what) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        if (p.waitFor() != 0) {
            Assumptions.assumeTrue(false,
                    what + " failed: " + new String(p.getInputStream().readAllBytes()));
        }
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    static void requireCleanTls(String name) {
        Assumptions.assumeTrue(!MavenSettingsContext.isTlsInitialized(),
                "process TLS already initialized by an earlier test in this fork; case '" + name
                        + "' needs a clean TLS state (forked execution required)");
    }

    static MavenSettingsContext context(boolean insecure, String caFile) throws java.io.IOException {
        Path settings = Files.createTempFile("tls-settings-", ".xml");
        Files.writeString(settings, """
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <localRepository>%s</localRepository>
                  <profiles>
                    <profile>
                      <id>tls-repo</id>
                      <activation><activeByDefault>true</activeByDefault></activation>
                      <repositories>
                        <repository>
                          <id>tls-probe-repo</id>
                          <url>https://localhost:%d/repo/</url>
                        </repository>
                      </repositories>
                    </profile>
                  </profiles>
                </settings>
                """.formatted(localM2, port));
        settings.toFile().deleteOnExit();
        return MavenSettingsContext.initialize(settings.toString(), caFile, insecure, null);
    }

    static Path downloadWith(MavenSettingsContext ctx) throws Exception {
        return new MavenArtifactDownloader(ctx)
                .download("mvn://com.example:tls-probe:1.0", Files.createTempDirectory("w"));
    }
}
