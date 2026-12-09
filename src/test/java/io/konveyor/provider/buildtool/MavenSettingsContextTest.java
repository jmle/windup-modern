package io.konveyor.provider.buildtool;

import org.eclipse.aether.repository.RemoteRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sonatype.plexus.components.sec.dispatcher.DefaultSecDispatcher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MavenSettingsContextTest {

    /**
     * Ciphertexts generated with Maven 3.9.9:
     * {@code mvn --encrypt-master-password master-pw}, then
     * {@code mvn --encrypt-password server-pw} / {@code proxy-pw} against that master.
     * Plaintexts: master-pw, server-pw, proxy-pw.
     */
    private static final String MASTER_CIPHER = "{G830jbtPAzkH6zMmXjiV4aTbKiH1UluLGupI/mkVcJk=}";
    private static final String SERVER_CIPHER = "{IudTBjfSiUsHRVivWsTaWZxk3uq06e67ZE7vQMn1qXw=}";
    private static final String PROXY_CIPHER = "{pdrDlKZAiAwHzitwfJqWbPiV++XsNTP7K5ZR3yphXcc=}";

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        System.clearProperty("maven.repo.local");
        System.clearProperty("maven.offline");
        System.clearProperty(DefaultSecDispatcher.SYSTEM_PROPERTY_SEC_LOCATION);
        resetProcessTlsState();
    }

    /**
     * The TLS truststore/insecure flag are process-wide by design (they drive the JVM default SSL
     * context); a second workspace requesting a different combination must fail Init. Tests that
     * exercise TLS therefore funnel through a fresh JVM-visible state by running after this reset.
     */
    static void resetProcessTlsState() {
        System.clearProperty("javax.net.ssl.trustStore");
        System.clearProperty("javax.net.ssl.trustStorePassword");
        try {
            java.lang.reflect.Field f = MavenSettingsContext.class.getDeclaredField("activeTrustStore");
            f.setAccessible(true); f.set(null, null);
            java.lang.reflect.Field g = MavenSettingsContext.class.getDeclaredField("activeInsecure");
            g.setAccessible(true); g.setBoolean(null, false);
            java.lang.reflect.Field h = MavenSettingsContext.class.getDeclaredField("insecureInitialized");
            h.setAccessible(true); h.setBoolean(null, false);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- defaults

    @Test
    void testDefaultContextReturnsCentral() {
        MavenSettingsContext ctx = new MavenSettingsContext();
        List<RemoteRepository> repos = ctx.getEffectiveRepositories(List.of());
        assertThat(repos).hasSize(1);
        assertThat(repos.get(0).getId()).isEqualTo("central");
        assertThat(repos.get(0).getUrl()).isEqualTo("https://repo.maven.apache.org/maven2/");
        assertThat(ctx.isInsecure()).isFalse();
        assertThat(ctx.getTrustStorePath()).isNull();
    }

    @Test
    void testSettingsWithMirrorReplacesCentral() throws Exception {
        Path settingsFile = writeSettings("""
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <mirrors>
                    <mirror>
                      <id>internal-mirror</id>
                      <name>Internal Mirror</name>
                      <url>https://maven.corp.internal/repository/all</url>
                      <mirrorOf>*</mirrorOf>
                    </mirror>
                  </mirrors>
                </settings>
                """);

        MavenSettingsContext ctx = MavenSettingsContext.initialize(
                settingsFile.toString(), null, false, null);

        List<RemoteRepository> repos = ctx.getEffectiveRepositories(List.of());
        assertThat(repos).hasSize(1);
        assertThat(repos.get(0).getId()).isEqualTo("internal-mirror");
        assertThat(repos.get(0).getUrl()).isEqualTo("https://maven.corp.internal/repository/all");
    }

    @Test
    void testSettingsWithServerCredentialsAndActiveProfile() throws Exception {
        Path settingsFile = writeSettings("""
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <servers>
                    <server>
                      <id>corp-repo</id>
                      <username>builduser</username>
                      <password>secret123</password>
                    </server>
                  </servers>
                  <profiles>
                    <profile>
                      <id>corp</id>
                      <activation>
                        <activeByDefault>true</activeByDefault>
                      </activation>
                      <repositories>
                        <repository>
                          <id>corp-repo</id>
                          <url>https://repo.corp.internal/maven2</url>
                        </repository>
                      </repositories>
                    </profile>
                  </profiles>
                </settings>
                """);

        MavenSettingsContext ctx = MavenSettingsContext.initialize(
                settingsFile.toString(), null, false, null);

        List<RemoteRepository> repos = ctx.getEffectiveRepositories(List.of());
        assertThat(repos).extracting(RemoteRepository::getId)
                .containsExactlyInAnyOrder("central", "corp-repo");
        RemoteRepository corpRepo = repos.stream()
                .filter(r -> r.getId().equals("corp-repo"))
                .findFirst()
                .orElseThrow();
        assertThat(corpRepo.getUrl()).isEqualTo("https://repo.corp.internal/maven2");
        assertThat(corpRepo.getAuthentication()).isNotNull();
    }

    @Test
    void testSettingsConfiguresLocalRepoAndOffline() throws Exception {
        Path customM2 = tempDir.resolve("custom-m2");
        Path settingsFile = writeSettings("""
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <localRepository>%s</localRepository>
                  <offline>true</offline>
                </settings>
                """.formatted(customM2));

        MavenSettingsContext ctx = MavenSettingsContext.initialize(settingsFile.toString(), null, false, null);

        assertThat(ctx.getLocalRepoPath()).isEqualTo(customM2);
        assertThat(ctx.isOffline()).isTrue();
        assertThat(System.getProperty("maven.repo.local")).isNull();
        assertThat(System.getProperty("maven.offline")).isNull();
    }

    // ---------------------------------------------------------------- failures

    @Test
    void testMissingSettingsFileFailsWithClearMessage() {
        Path nonexistent = tempDir.resolve("nonexistent-settings.xml");
        assertThatThrownBy(() -> MavenSettingsContext.initialize(nonexistent.toString(), null, false, null))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Maven settings file not found");
    }

    @Test
    void testMalformedSettingsFileFailsWithClearMessage() throws Exception {
        Path malformed = tempDir.resolve("malformed.xml");
        Files.writeString(malformed, "<settings><unclosed>");
        assertThatThrownBy(() -> MavenSettingsContext.initialize(malformed.toString(), null, false, null))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Failed to parse Maven settings XML");
    }

    @Test
    void testEncryptedPasswordWithoutMasterPasswordWarnsAndDropsCredential() throws Exception {
        // Maven reports a decryption problem and proceeds; the auth then fails. We must not send the
        // ciphertext as a password, and must not fail Init (GitHub runners ship such an ambient
        // ~/.m2/settings.xml with an encrypted `github` server and no settings-security.xml).
        Path settingsFile = writeSettings("""
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <servers>
                    <server>
                      <id>secure</id>
                      <username>u</username>
                      <password>%s</password>
                    </server>
                  </servers>
                </settings>
                """.formatted(SERVER_CIPHER));
        System.setProperty(DefaultSecDispatcher.SYSTEM_PROPERTY_SEC_LOCATION,
                tempDir.resolve("no-such-settings-security.xml").toString());

        MavenSettingsContext ctx = MavenSettingsContext.initialize(
                settingsFile.toString(), null, false, null);

        assertThat(ctx.getSettings().getServers()).hasSize(1);
        assertThat(ctx.getSettings().getServers().get(0).getPassword()).isNull();
        List<RemoteRepository> repos = ctx.getEffectiveRepositories(List.of(
                new RemoteRepository.Builder("secure", "default", "https://repo.secure/maven2").build()));
        assertThat(repos.get(0).getAuthentication()).isNotNull();
    }

    // ---------------------------------------------------------------- decryption

    @Test
    void testEncryptedServerPasswordIsDecrypted() throws Exception {
        useMasterPassword(MASTER_CIPHER);
        Path settingsFile = writeSettings("""
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <servers>
                    <server>
                      <id>secure</id>
                      <username>u</username>
                      <password>%s</password>
                    </server>
                  </servers>
                </settings>
                """.formatted(SERVER_CIPHER));

        MavenSettingsContext ctx = MavenSettingsContext.initialize(settingsFile.toString(), null, false, null);

        assertThat(ctx.getSettings().getServers()).hasSize(1);
        assertThat(ctx.getSettings().getServers().get(0).getPassword()).isEqualTo("server-pw");
    }

    @Test
    void testEncryptedProxyPasswordIsDecrypted() throws Exception {
        useMasterPassword(MASTER_CIPHER);
        Path settingsFile = writeSettings("""
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <proxies>
                    <proxy>
                      <id>corp-proxy</id>
                      <active>true</active>
                      <protocol>https</protocol>
                      <host>proxy.corp.internal</host>
                      <port>3128</port>
                      <username>pu</username>
                      <password>%s</password>
                    </proxy>
                  </proxies>
                </settings>
                """.formatted(PROXY_CIPHER));

        MavenSettingsContext ctx = MavenSettingsContext.initialize(settingsFile.toString(), null, false, null);

        assertThat(ctx.getSettings().getProxies()).hasSize(1);
        assertThat(ctx.getSettings().getProxies().get(0).getPassword()).isEqualTo("proxy-pw");
        List<RemoteRepository> repos = ctx.getEffectiveRepositories(List.of(
                new RemoteRepository.Builder("central", "default", "https://repo.maven.apache.org/maven2/").build()));
        assertThat(repos.get(0).getProxy()).isNotNull();
        assertThat(repos.get(0).getProxy().getHost()).isEqualTo("proxy.corp.internal");
    }

    // ---------------------------------------------------------------- activation

    @Test
    void testPropertyActivatedProfileContributesRepositories() throws Exception {
        Path settingsFile = writeSettings("""
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <profiles>
                    <profile>
                      <id>corp</id>
                      <activation>
                        <property>
                          <name>corp.enabled</name>
                          <value>true</value>
                        </property>
                      </activation>
                      <repositories>
                        <repository>
                          <id>corp-repo</id>
                          <url>https://repo.corp.internal/maven2</url>
                        </repository>
                      </repositories>
                    </profile>
                  </profiles>
                </settings>
                """);

        Properties on = new Properties();
        on.setProperty("corp.enabled", "true");
        MavenSettingsContext enabled = MavenSettingsContext.initialize(
                settingsFile.toString(), null, false, null, Map.of(), on);
        assertThat(enabled.getEffectiveRepositories(List.of()))
                .extracting(RemoteRepository::getId)
                .contains("corp-repo");

        Properties off = new Properties();
        off.setProperty("corp.enabled", "false");
        MavenSettingsContext disabled = MavenSettingsContext.initialize(
                settingsFile.toString(), null, false, null, Map.of(), off);
        assertThat(disabled.getEffectiveRepositories(List.of()))
                .extracting(RemoteRepository::getId)
                .doesNotContain("corp-repo");
    }

    @Test
    void testEnvActivatedProfileContributesRepositories() throws Exception {
        Path settingsFile = writeSettings("""
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <profiles>
                    <profile>
                      <id>ci</id>
                      <activation>
                        <property>
                          <name>env.CI</name>
                          <value>true</value>
                        </property>
                      </activation>
                      <repositories>
                        <repository>
                          <id>ci-repo</id>
                          <url>https://repo.ci.internal/maven2</url>
                        </repository>
                      </repositories>
                    </profile>
                  </profiles>
                </settings>
                """);

        MavenSettingsContext ctx = MavenSettingsContext.initialize(
                settingsFile.toString(), null, false, null, Map.of("CI", "true"), new Properties());

        assertThat(ctx.getEffectiveRepositories(List.of()))
                .extracting(RemoteRepository::getId)
                .contains("ci-repo");
    }

    @Test
    void testActiveByDefaultIsSuppressedWhenAnotherProfileActivates() throws Exception {
        Path settingsFile = writeSettings("""
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <profiles>
                    <profile>
                      <id>default-repo</id>
                      <activation><activeByDefault>true</activeByDefault></activation>
                      <repositories>
                        <repository>
                          <id>default-only</id>
                          <url>https://repo.default.internal/maven2</url>
                        </repository>
                      </repositories>
                    </profile>
                    <profile>
                      <id>corp</id>
                      <activation>
                        <property><name>corp.enabled</name><value>true</value></property>
                      </activation>
                      <repositories>
                        <repository>
                          <id>corp-repo</id>
                          <url>https://repo.corp.internal/maven2</url>
                        </repository>
                      </repositories>
                    </profile>
                  </profiles>
                </settings>
                """);

        Properties on = new Properties();
        on.setProperty("corp.enabled", "true");
        MavenSettingsContext active = MavenSettingsContext.initialize(
                settingsFile.toString(), null, false, null, Map.of(), on);
        assertThat(active.getEffectiveRepositories(List.of()))
                .extracting(RemoteRepository::getId)
                .contains("corp-repo")
                .doesNotContain("default-only");

        MavenSettingsContext fallback = MavenSettingsContext.initialize(
                settingsFile.toString(), null, false, null, Map.of(), new Properties());
        assertThat(fallback.getEffectiveRepositories(List.of()))
                .extracting(RemoteRepository::getId)
                .contains("default-only")
                .doesNotContain("corp-repo");
    }

    // ---------------------------------------------------------------- mirrorOf

    @Test
    void testMirrorOfStarMirrorsEveryRepository() throws Exception {
        Path settingsFile = writeSettings(mirrorSettings("*", "https://mirror.internal/all"));
        MavenSettingsContext ctx = MavenSettingsContext.initialize(settingsFile.toString(), null, false, null);

        assertThat(ctx.getEffectiveRepositories(List.of(central(), internalRepo())))
                .extracting(RemoteRepository::getId)
                .containsOnly("mirror");
    }

    @Test
    void testMirrorOfExternalStarSkipsLocalhostRepositories() throws Exception {
        Path settingsFile = writeSettings(mirrorSettings("external:*", "https://mirror.internal/all"));
        MavenSettingsContext ctx = MavenSettingsContext.initialize(settingsFile.toString(), null, false, null);

        List<RemoteRepository> repos = ctx.getEffectiveRepositories(List.of(
                central(),
                new RemoteRepository.Builder("local", "default", "http://localhost:8080/repo").build()));

        assertThat(repos.stream().filter(r -> r.getId().equals("mirror")).count()).isEqualTo(1);
        assertThat(repos.stream().filter(r -> r.getId().equals("local")).count()).isEqualTo(1);
    }

    @Test
    void testMirrorOfWithExclusionLeavesThatRepositoryAlone() throws Exception {
        Path settingsFile = writeSettings(mirrorSettings("*,!internal", "https://mirror.internal/all"));
        MavenSettingsContext ctx = MavenSettingsContext.initialize(settingsFile.toString(), null, false, null);

        List<RemoteRepository> repos = ctx.getEffectiveRepositories(List.of(central(), internalRepo()));

        assertThat(repos.stream().filter(r -> r.getId().equals("internal")).count()).isEqualTo(1);
        assertThat(repos.stream().filter(r -> r.getId().equals("mirror")).count()).isEqualTo(1);
    }

    // ---------------------------------------------------------------- interpolation

    @Test
    void testEnvInterpolationInServerPassword() throws Exception {
        Path settingsFile = writeSettings("""
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <servers>
                    <server>
                      <id>secure</id>
                      <username>u</username>
                      <password>${env.MVN_TEST_PW}</password>
                    </server>
                  </servers>
                </settings>
                """);

        MavenSettingsContext ctx = MavenSettingsContext.initialize(
                settingsFile.toString(), null, false, null,
                Map.of("MVN_TEST_PW", "from-env"), new Properties());

        assertThat(ctx.getSettings().getServers().get(0).getPassword()).isEqualTo("from-env");
    }

    // ---------------------------------------------------------------- TLS

    @Test
    void testCaCertTrustStoreGeneration() throws Exception {
        resetProcessTlsState();
        Path caFile = tempDir.resolve("ca.pem");
        Files.writeString(caFile, TEST_CERT);
        Path settingsFile = writeSettings("<settings/>");

        MavenSettingsContext ctx = MavenSettingsContext.initialize(
                settingsFile.toString(), caFile.toString(), false, null);

        assertThat(ctx.getTrustStorePath()).isNotNull();
        assertThat(Files.exists(ctx.getTrustStorePath())).isTrue();
        assertThat(System.getProperty("javax.net.ssl.trustStore"))
                .isEqualTo(ctx.getTrustStorePath().toAbsolutePath().toString());

        Map<String, String> gradleEnv = ctx.getGradleEnvironment();
        assertThat(gradleEnv).containsKey("JAVA_TOOL_OPTIONS");
        assertThat(gradleEnv.get("JAVA_TOOL_OPTIONS")).contains("-Djavax.net.ssl.trustStore=");
        assertThat(gradleEnv.get("GRADLE_OPTS")).contains("-Djavax.net.ssl.trustStore=");
    }

    @Test
    void testEmptyCaCertFileIsTreatedAsNotConfigured() throws Exception {
        resetProcessTlsState();
        // The addon always writes the creds path, leaving a zero-byte file when the identity has no
        // CA certificate. The Go provider skips it (size check); parity requires the same.
        Path empty = tempDir.resolve("empty-ca.pem");
        Files.createFile(empty);

        MavenSettingsContext ctx = MavenSettingsContext.initialize(
                writeSettings("<settings/>").toString(), empty.toString(), false, null);

        assertThat(ctx.getTrustStorePath()).isNull();
        assertThat(System.getProperty("javax.net.ssl.trustStore")).isNull();
    }

    @Test
    void testSecondWorkspaceWithDifferentCaFails() throws Exception {
        resetProcessTlsState();
        Path first = tempDir.resolve("ca-first.pem");
        Files.writeString(first, TEST_CERT);
        MavenSettingsContext firstCtx = MavenSettingsContext.initialize(
                writeSettings("<settings/>").toString(), first.toString(), false, null);
        assertThat(firstCtx.getTrustStorePath()).isNotNull();

        // A different (non-empty) CA file must not silently replace the first workspace's truststore.
        // Reuse the same file content but write it to a distinct path: the truststore the context
        // builds is a fresh temp file per initialize, so path (not content) is what must conflict.
        Path second = tempDir.resolve("ca-second.pem");
        Files.copy(first, second, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        assertThatThrownBy(() -> MavenSettingsContext.initialize(
                writeSettings("<settings/>").toString(), second.toString(), false, null))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("different Maven TLS configuration");

        // Insecure after a CA is likewise refused.
        assertThatThrownBy(() -> MavenSettingsContext.initialize(
                writeSettings("<settings/>").toString(), null, true, null))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("different Maven TLS configuration");
    }

    @Test
    void testMissingCaCertFileFailsWithClearMessage() {
        Path nonexistent = tempDir.resolve("nonexistent-ca.pem");
        assertThatThrownBy(() -> MavenSettingsContext.initialize(null, nonexistent.toString(), false, null))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Maven CA certificate file not found");
    }

    @Test
    void testInsecureTlsGradleEnv() throws Exception {
        resetProcessTlsState();
        MavenSettingsContext ctx = MavenSettingsContext.initialize(
                writeSettings("<settings/>").toString(), null, true, null);
        assertThat(ctx.isInsecure()).isTrue();

        Map<String, String> gradleEnv = ctx.getGradleEnvironment();
        assertThat(gradleEnv).containsKey("GRADLE_OPTS");
        assertThat(gradleEnv.get("GRADLE_OPTS")).contains("-Dorg.gradle.internal.http.ssl.insecure=true");
    }

    // ---------------------------------------------------------------- helpers

    /** Settings with a local repository and offline=true, for tests that must not touch the network. */
    MavenSettingsContext offlineContext(Path repo) throws IOException {
        Path settings = Files.createTempFile("offline-settings-", ".xml");
        Files.writeString(settings, """
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <localRepository>%s</localRepository>
                  <offline>true</offline>
                </settings>
                """.formatted(repo));
        settings.toFile().deleteOnExit();
        return MavenSettingsContext.initialize(settings.toString(), null, false, null);
    }

    private Path writeSettings(String xml) throws IOException {
        Path file = tempDir.resolve("settings-" + System.nanoTime() + ".xml");
        Files.writeString(file, xml);
        return file;
    }

    private void useMasterPassword(String masterCipher) throws IOException {
        Path security = tempDir.resolve("settings-security-" + System.nanoTime() + ".xml");
        Files.writeString(security,
                "<settingsSecurity><master>" + masterCipher + "</master></settingsSecurity>");
        System.setProperty(DefaultSecDispatcher.SYSTEM_PROPERTY_SEC_LOCATION, security.toString());
    }

    private static String mirrorSettings(String mirrorOf, String url) {
        return """
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <mirrors>
                    <mirror>
                      <id>mirror</id>
                      <url>%s</url>
                      <mirrorOf>%s</mirrorOf>
                    </mirror>
                  </mirrors>
                </settings>
                """.formatted(url, mirrorOf);
    }

    private static RemoteRepository central() {
        return new RemoteRepository.Builder(
                "central", "default", "https://repo.maven.apache.org/maven2/").build();
    }

    private static RemoteRepository internalRepo() {
        return new RemoteRepository.Builder(
                "internal", "default", "https://repo.internal/maven2").build();
    }

    static String certTextForTest() { return TEST_CERT; }

    private static final String TEST_CERT = """
            -----BEGIN CERTIFICATE-----
            MIICxzCCAa+gAwIBAgIITzVfnN9DWyIwDQYJKoZIhvcNAQELBQAwEjEQMA4GA1UE
            AxMHVGVzdCBDQTAeFw0yNjEyMDMxMTUwNTZaFw0yNzEyMDMxMTUwNTZaMBIxEDAO
            BgNVBAMTB1Rlc3QgQ0EwggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIBAQCq
            cq/qyQlwdj53dn098bLCdxdM9WaY5Tl3zETZcCaXc5EEiKtbk+m0J61x4hwerhlH
            wS44RQbYCJKUwYfzMuYE19kMmp764qK7CeWpLusdtXEE0RqccZPxCr3+dIS2JyVx
            60n4XZMUwMCbJNEXvJpTto6WRenWzDRDHgB1wYhuYIEOrhWu+/+SSe3jNkQ9OgCh
            /DGHtRxas+mr4H+125nEnKJorJyF0PjlrIXkzLB4ynBMUYVGMTn52xe+VJfQCq1P
            poKsDu3OxYeTJPKzML++2xkMBoGgkJPOh66XZan5ckb6aAp7G4lbGuWesIKligQY
            /QqXpvT0RBY0j9G9PTwDAgMBAAGjITAfMB0GA1UdDgQWBBQ/aE/9mpyY4gqHlFv8
            I0qJ4OeeajANBgkqhkiG9w0BAQsFAAOCAQEAGZlTUS4ucd60b7Zf5+xFvU8S7b5n
            lA01MKUCqmDjAoyjRoiHvfEUoGs00s+Cu2EwMz8e7sQE2hZKSbmdYb5G2hpf63ZS
            C+Jw1YLcGEL0A/61jv+/sqpop3huyiIndtVvyXwTJL7Cpg8SLEalrtiEOf4MHQGf
            TppI4+H3ydIBDJX4W2sqzr2YtiQp0JHHFb1eIfCRHaRjekBegk0MiW7Mj7V5nr4h
            MbLe26H7GfFRqMo9nVbUMvtQbElHCgCp2oE5yTB1WkqBB6M4PB8DAhQFFixvoIjF
            igPn2JPG5OtnG/DKY5coTPP/ZSQPdEIh9UDLyw/j0mBcvLkE72HQtW6lBA==
            -----END CERTIFICATE-----
            """;
}
