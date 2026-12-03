package io.konveyor.provider.buildtool;

import org.eclipse.aether.repository.RemoteRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MavenSettingsContextTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        System.clearProperty("maven.repo.local");
        System.clearProperty("maven.offline");
        System.clearProperty("javax.net.ssl.trustStore");
        System.clearProperty("javax.net.ssl.trustStorePassword");
    }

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
        Path settingsFile = tempDir.resolve("settings.xml");
        Files.writeString(settingsFile, """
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
        Path settingsFile = tempDir.resolve("settings.xml");
        Files.writeString(settingsFile, """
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
        assertThat(repos).hasSize(2); // Central + corp-repo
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
        Path settingsFile = tempDir.resolve("settings.xml");
        Files.writeString(settingsFile, """
                <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
                  <localRepository>%s</localRepository>
                  <offline>true</offline>
                </settings>
                """.formatted(customM2.toString()));

        MavenSettingsContext.initialize(settingsFile.toString(), null, false, null);

        assertThat(System.getProperty("maven.repo.local")).isEqualTo(customM2.toString());
        assertThat(System.getProperty("maven.offline")).isEqualTo("true");
    }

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
    void testCaCertTrustStoreGeneration() throws Exception {
        // A minimal valid self-signed X.509 certificate in PEM format for testing
        String testCert = """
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

        Path caFile = tempDir.resolve("ca.pem");
        Files.writeString(caFile, testCert);

        MavenSettingsContext ctx = MavenSettingsContext.initialize(null, caFile.toString(), false, null);

        assertThat(ctx.getTrustStorePath()).isNotNull();
        assertThat(Files.exists(ctx.getTrustStorePath())).isTrue();
        assertThat(System.getProperty("javax.net.ssl.trustStore")).isEqualTo(ctx.getTrustStorePath().toAbsolutePath().toString());

        Map<String, String> gradleEnv = ctx.getGradleEnvironment();
        assertThat(gradleEnv).containsKey("JAVA_TOOL_OPTIONS");
        assertThat(gradleEnv.get("JAVA_TOOL_OPTIONS")).contains("-Djavax.net.ssl.trustStore=");
        assertThat(gradleEnv.get("GRADLE_OPTS")).contains("-Djavax.net.ssl.trustStore=");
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
        MavenSettingsContext ctx = MavenSettingsContext.initialize(null, null, true, null);
        assertThat(ctx.isInsecure()).isTrue();

        Map<String, String> gradleEnv = ctx.getGradleEnvironment();
        assertThat(gradleEnv).containsKey("GRADLE_OPTS");
        assertThat(gradleEnv.get("GRADLE_OPTS")).contains("-Dorg.gradle.internal.http.ssl.insecure=true");
    }
}
