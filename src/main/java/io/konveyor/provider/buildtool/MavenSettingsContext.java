package io.konveyor.provider.buildtool;

import org.apache.maven.settings.Mirror;
import org.apache.maven.settings.Profile;
import org.apache.maven.settings.Proxy;
import org.apache.maven.settings.Repository;
import org.apache.maven.settings.Server;
import org.apache.maven.settings.Settings;
import org.apache.maven.settings.io.xpp3.SettingsXpp3Reader;
import org.codehaus.plexus.util.xml.pull.XmlPullParserException;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.repository.Authentication;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.util.repository.AuthenticationBuilder;
import org.eclipse.aether.util.repository.DefaultAuthenticationSelector;
import org.eclipse.aether.util.repository.DefaultMirrorSelector;
import org.eclipse.aether.util.repository.DefaultProxySelector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Manages Maven settings.xml, custom CA certificate truststores, and insecure TLS configuration
 * for in-process Aether dependency resolution and spawned build tools (Gradle).
 */
public class MavenSettingsContext {

    private static final Logger LOG = LoggerFactory.getLogger(MavenSettingsContext.class);

    private static final RemoteRepository MAVEN_CENTRAL = new RemoteRepository.Builder(
            "central", "default", "https://repo.maven.apache.org/maven2/").build();

    private static volatile MavenSettingsContext INSTANCE = new MavenSettingsContext();

    private final Settings settings;
    private final DefaultMirrorSelector mirrorSelector;
    private final DefaultAuthenticationSelector authSelector;
    private final DefaultProxySelector proxySelector;
    private final List<RemoteRepository> profileRepositories;
    private final Path trustStorePath;
    private final boolean insecure;

    public MavenSettingsContext() {
        this.settings = null;
        this.mirrorSelector = new DefaultMirrorSelector();
        this.authSelector = new DefaultAuthenticationSelector();
        this.proxySelector = new DefaultProxySelector();
        this.profileRepositories = Collections.emptyList();
        this.trustStorePath = null;
        this.insecure = false;
    }

    private MavenSettingsContext(Settings settings,
                                 DefaultMirrorSelector mirrorSelector,
                                 DefaultAuthenticationSelector authSelector,
                                 DefaultProxySelector proxySelector,
                                 List<RemoteRepository> profileRepositories,
                                 Path trustStorePath,
                                 boolean insecure) {
        this.settings = settings;
        this.mirrorSelector = mirrorSelector;
        this.authSelector = authSelector;
        this.proxySelector = proxySelector;
        this.profileRepositories = profileRepositories;
        this.trustStorePath = trustStorePath;
        this.insecure = insecure;
    }

    public static MavenSettingsContext getInstance() {
        return INSTANCE;
    }

    /**
     * Initializes the context from provider-specific configuration.
     * Throws an {@link IOException} if a configured settings file or CA certificate is missing/malformed.
     */
    public static synchronized MavenSettingsContext initialize(String settingsFilePath,
                                                               String caCertFilePath,
                                                               boolean insecure,
                                                               String cacheDir) throws IOException {
        Path trustStore = null;
        if (caCertFilePath != null && !caCertFilePath.trim().isEmpty()) {
            Path caPath = Path.of(caCertFilePath.trim());
            if (!Files.exists(caPath) || !Files.isRegularFile(caPath)) {
                throw new IOException("Maven CA certificate file not found: " + caCertFilePath);
            }
            trustStore = buildTrustStore(caPath);
            System.setProperty("javax.net.ssl.trustStore", trustStore.toAbsolutePath().toString());
            System.setProperty("javax.net.ssl.trustStorePassword", "changeit");
            LOG.info("Configured custom Maven CA truststore at {}", trustStore);
        }

        if (insecure) {
            configureInsecureTls();
            LOG.info("Configured insecure Maven TLS mode");
        }

        Settings settings = null;
        DefaultMirrorSelector mirrorSelector = new DefaultMirrorSelector();
        DefaultAuthenticationSelector authSelector = new DefaultAuthenticationSelector();
        DefaultProxySelector proxySelector = new DefaultProxySelector();
        List<RemoteRepository> profileRepositories = new ArrayList<>();

        if (settingsFilePath != null && !settingsFilePath.trim().isEmpty()) {
            Path settingsPath = Path.of(settingsFilePath.trim());
            if (!Files.exists(settingsPath) || !Files.isRegularFile(settingsPath)) {
                throw new IOException("Maven settings file not found: " + settingsFilePath);
            }
            settings = parseSettings(settingsPath);
            LOG.info("Loaded Maven settings from {}", settingsPath);

            // Configure localRepository if not already overridden by cacheDir
            if ((cacheDir == null || cacheDir.isEmpty()) && settings.getLocalRepository() != null
                    && !settings.getLocalRepository().trim().isEmpty()) {
                System.setProperty("maven.repo.local", settings.getLocalRepository().trim());
                LOG.info("Using localRepository from settings.xml: {}", settings.getLocalRepository());
            }

            // Configure offline mode
            if (settings.isOffline()) {
                System.setProperty("maven.offline", "true");
                LOG.info("Enabled offline mode from settings.xml");
            }

            // Configure mirrors
            if (settings.getMirrors() != null) {
                for (Mirror mirror : settings.getMirrors()) {
                    if (mirror.getUrl() != null && mirror.getMirrorOf() != null) {
                        mirrorSelector.add(
                                mirror.getId(),
                                mirror.getUrl(),
                                mirror.getLayout() != null ? mirror.getLayout() : "default",
                                false,
                                false,
                                mirror.getMirrorOf(),
                                mirror.getMirrorOfLayouts() != null ? mirror.getMirrorOfLayouts() : "*");
                        LOG.debug("Configured Maven mirror id={} url={} mirrorOf={}",
                                mirror.getId(), mirror.getUrl(), mirror.getMirrorOf());
                    }
                }
            }

            // Configure servers (authentication)
            if (settings.getServers() != null) {
                for (Server server : settings.getServers()) {
                    if (server.getId() != null) {
                        AuthenticationBuilder authBuilder = new AuthenticationBuilder();
                        if (server.getUsername() != null) {
                            authBuilder.addUsername(server.getUsername());
                        }
                        if (server.getPassword() != null) {
                            authBuilder.addPassword(server.getPassword());
                        }
                        if (server.getPrivateKey() != null) {
                            authBuilder.addPrivateKey(server.getPrivateKey(), server.getPassphrase());
                        }
                        Authentication auth = authBuilder.build();
                        authSelector.add(server.getId(), auth);
                        LOG.debug("Configured authentication for server id={}", server.getId());
                    }
                }
            }

            // Configure proxies
            if (settings.getProxies() != null) {
                for (Proxy proxy : settings.getProxies()) {
                    if (proxy.isActive() && proxy.getHost() != null) {
                        Authentication auth = null;
                        if (proxy.getUsername() != null && proxy.getPassword() != null) {
                            auth = new AuthenticationBuilder()
                                    .addUsername(proxy.getUsername())
                                    .addPassword(proxy.getPassword())
                                    .build();
                        }
                        org.eclipse.aether.repository.Proxy aetherProxy = new org.eclipse.aether.repository.Proxy(
                                proxy.getProtocol() != null ? proxy.getProtocol() : "http",
                                proxy.getHost(),
                                proxy.getPort(),
                                auth);
                        proxySelector.add(aetherProxy, proxy.getNonProxyHosts());
                        LOG.debug("Configured Maven proxy host={}:{}", proxy.getHost(), proxy.getPort());
                    }
                }
            }

            // Configure repositories from active profiles
            Set<String> activeProfileIds = new HashSet<>();
            if (settings.getActiveProfiles() != null) {
                activeProfileIds.addAll(settings.getActiveProfiles());
            }
            if (settings.getProfiles() != null) {
                for (Profile profile : settings.getProfiles()) {
                    if (profile.getActivation() != null && profile.getActivation().isActiveByDefault()) {
                        activeProfileIds.add(profile.getId());
                    }
                    if (activeProfileIds.contains(profile.getId()) && profile.getRepositories() != null) {
                        for (Repository repo : profile.getRepositories()) {
                            if (repo.getId() != null && repo.getUrl() != null) {
                                RemoteRepository.Builder b = new RemoteRepository.Builder(
                                        repo.getId(), "default", repo.getUrl());
                                profileRepositories.add(b.build());
                                LOG.debug("Added repository from active profile {}: id={} url={}",
                                        profile.getId(), repo.getId(), repo.getUrl());
                            }
                        }
                    }
                }
            }
        }

        INSTANCE = new MavenSettingsContext(settings, mirrorSelector, authSelector, proxySelector,
                Collections.unmodifiableList(profileRepositories), trustStore, insecure);
        return INSTANCE;
    }

    private static Settings parseSettings(Path settingsPath) throws IOException {
        try (Reader reader = Files.newBufferedReader(settingsPath)) {
            SettingsXpp3Reader settingsReader = new SettingsXpp3Reader();
            return settingsReader.read(reader);
        } catch (XmlPullParserException e) {
            throw new IOException("Failed to parse Maven settings XML: " + settingsPath + ": " + e.getMessage(), e);
        }
    }

    /**
     * Builds a JKS truststore from the given PEM certificate bundle and JDK system cacerts.
     */
    private static Path buildTrustStore(Path caCertPath) throws IOException {
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certs;
            try (InputStream is = Files.newInputStream(caCertPath)) {
                certs = cf.generateCertificates(is);
            }
            if (certs.isEmpty()) {
                throw new IOException("No X.509 certificates found in CA bundle: " + caCertPath);
            }

            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            char[] password = "changeit".toCharArray();

            Path defaultCacerts = Path.of(System.getProperty("java.home"), "lib", "security", "cacerts");
            if (!Files.exists(defaultCacerts)) {
                defaultCacerts = Path.of(System.getProperty("java.home"), "jre", "lib", "security", "cacerts");
            }
            if (Files.exists(defaultCacerts)) {
                try (InputStream is = Files.newInputStream(defaultCacerts)) {
                    ks.load(is, password);
                }
            } else {
                ks.load(null, password);
            }

            int idx = 1;
            for (Certificate cert : certs) {
                ks.setCertificateEntry("custom-ca-" + (idx++), cert);
            }

            Path ts = Files.createTempFile("konveyor-truststore-", ".jks");
            ts.toFile().deleteOnExit();
            try (OutputStream os = Files.newOutputStream(ts)) {
                ks.store(os, password);
            }
            return ts;
        } catch (Exception e) {
            throw new IOException("Failed to create truststore from CA bundle " + caCertPath + ": " + e.getMessage(), e);
        }
    }

    private static void configureInsecureTls() {
        try {
            TrustManager[] trustAllCerts = new TrustManager[]{
                    new X509TrustManager() {
                        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                        public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                        public void checkServerTrusted(X509Certificate[] certs, String authType) {}
                    }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAllCerts, new SecureRandom());
            HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory());
            HttpsURLConnection.setDefaultHostnameVerifier((hostname, session) -> true);

            System.setProperty("maven.wagon.http.ssl.insecure", "true");
            System.setProperty("maven.wagon.http.ssl.allowall", "true");
            System.setProperty("maven.wagon.http.ssl.ignore.validity.dates", "true");
        } catch (Exception e) {
            LOG.warn("Failed to configure insecure TLS: {}", e.getMessage());
        }
    }

    /**
     * Applies mirrors, authentication, and proxies to an Aether session.
     */
    public void applyToSession(DefaultRepositorySystemSession session) {
        if (mirrorSelector != null) {
            session.setMirrorSelector(mirrorSelector);
        }
        if (authSelector != null) {
            session.setAuthenticationSelector(authSelector);
        }
        if (proxySelector != null) {
            session.setProxySelector(proxySelector);
        }
        if (insecure) {
            session.setConfigProperty("aether.connector.https.securityMode", "insecure");
        }
    }

    /**
     * Given a list of base repositories (e.g. from POM or Central), returns the effective list
     * with active profile repositories added, mirrors applied, and credentials/proxies attached.
     */
    public List<RemoteRepository> getEffectiveRepositories(List<RemoteRepository> baseRepos) {
        List<RemoteRepository> combined = new ArrayList<>();
        if (baseRepos != null && !baseRepos.isEmpty()) {
            combined.addAll(baseRepos);
        } else {
            combined.add(MAVEN_CENTRAL);
        }
        for (RemoteRepository pr : profileRepositories) {
            boolean exists = combined.stream().anyMatch(r -> r.getId().equals(pr.getId()));
            if (!exists) {
                combined.add(pr);
            }
        }

        List<RemoteRepository> effective = new ArrayList<>();
        for (RemoteRepository repo : combined) {
            RemoteRepository target = repo;
            if (mirrorSelector != null) {
                RemoteRepository mirror = mirrorSelector.getMirror(repo);
                if (mirror != null) {
                    target = mirror;
                }
            }

            RemoteRepository.Builder builder = new RemoteRepository.Builder(target);
            if (target.getAuthentication() == null && authSelector != null) {
                Authentication auth = authSelector.getAuthentication(target);
                if (auth != null) {
                    builder.setAuthentication(auth);
                }
            }
            if (target.getProxy() == null && proxySelector != null) {
                org.eclipse.aether.repository.Proxy proxy = proxySelector.getProxy(target);
                if (proxy != null) {
                    builder.setProxy(proxy);
                }
            }
            effective.add(builder.build());
        }
        return Collections.unmodifiableList(effective);
    }

    /**
     * Environment variables and options for spawned Gradle processes to inherit CA trust and insecure settings.
     */
    public Map<String, String> getGradleEnvironment() {
        Map<String, String> env = new HashMap<>();
        List<String> opts = new ArrayList<>();
        if (trustStorePath != null) {
            opts.add("-Djavax.net.ssl.trustStore=" + trustStorePath.toAbsolutePath());
            opts.add("-Djavax.net.ssl.trustStorePassword=changeit");
        }
        if (insecure) {
            opts.add("-Dorg.gradle.internal.http.ssl.insecure=true");
            opts.add("-Dmaven.wagon.http.ssl.insecure=true");
        }
        if (!opts.isEmpty()) {
            String joined = String.join(" ", opts);
            env.put("JAVA_TOOL_OPTIONS", joined);
            env.put("GRADLE_OPTS", joined);
        }
        return env;
    }

    public boolean isInsecure() {
        return insecure;
    }

    public Path getTrustStorePath() {
        return trustStorePath;
    }

    public Settings getSettings() {
        return settings;
    }
}
