package io.konveyor.provider.buildtool;

import org.apache.maven.model.building.ModelProblemCollector;
import org.apache.maven.model.building.ModelProblemCollectorRequest;
import org.apache.maven.model.profile.DefaultProfileActivationContext;
import org.apache.maven.model.profile.activation.JdkVersionProfileActivator;
import org.apache.maven.model.profile.activation.PropertyProfileActivator;
import org.apache.maven.settings.Mirror;
import org.apache.maven.settings.Profile;
import org.apache.maven.settings.Proxy;
import org.apache.maven.settings.Repository;
import org.apache.maven.settings.Server;
import org.apache.maven.settings.Settings;
import org.apache.maven.settings.building.DefaultSettingsBuilder;
import org.apache.maven.settings.building.DefaultSettingsBuildingRequest;
import org.apache.maven.settings.building.SettingsBuildingException;
import org.apache.maven.settings.building.SettingsBuildingResult;
import org.apache.maven.settings.building.SettingsProblem;
import org.apache.maven.settings.crypto.DefaultSettingsDecryptionRequest;
import org.apache.maven.settings.crypto.DefaultSettingsDecrypter;
import org.apache.maven.settings.crypto.SettingsDecryptionResult;
import org.apache.maven.settings.io.DefaultSettingsReader;
import org.apache.maven.settings.io.DefaultSettingsWriter;
import org.apache.maven.settings.validation.DefaultSettingsValidator;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.repository.Authentication;
import org.eclipse.aether.repository.AuthenticationContext;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.util.repository.AuthenticationBuilder;
import org.eclipse.aether.util.repository.DefaultAuthenticationSelector;
import org.eclipse.aether.util.repository.DefaultMirrorSelector;
import org.eclipse.aether.util.repository.DefaultProxySelector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sonatype.plexus.components.cipher.DefaultPlexusCipher;
import org.sonatype.plexus.components.sec.dispatcher.DefaultSecDispatcher;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

/**
 * Manages Maven settings.xml, custom CA certificate truststores, and insecure TLS configuration
 * for in-process Aether dependency resolution and spawned build tools (Gradle).
 *
 * <p>Settings are read with Maven's own {@link DefaultSettingsBuilder} (so global/user merging and
 * {@code ${...}} interpolation behave like the {@code mvn} CLI), decrypted with
 * {@link DefaultSettingsDecrypter} (so {@code {encrypted}} passwords plus {@code settings-security.xml}
 * work), and profile activation uses Maven's {@link PropertyProfileActivator} and
 * {@link JdkVersionProfileActivator} in addition to {@code <activeProfiles>}.
 *
 * <p>One instance belongs to one workspace; nothing here mutates JVM-global state except the TLS
 * truststore, which is deliberately process-wide: {@code javax.net.ssl.trustStore} and insecure-TLS
 * mode affect the JVM default SSL context, so all workspaces in one provider process share them. A
 * second workspace that requests a *different* CA, or a different insecure flag, fails {@code Init}
 * instead of silently flipping TLS for the first workspace.
 */
public class MavenSettingsContext {

    private static final Logger LOG = LoggerFactory.getLogger(MavenSettingsContext.class);

    private static final RemoteRepository MAVEN_CENTRAL = new RemoteRepository.Builder(
            "central", "default", "https://repo.maven.apache.org/maven2/").build();

    private static final String DEFAULT_SETTINGS_SECURITY = "settings-security.xml";

    // Process-wide TLS state: see the class javadoc. Guarded by initializeTls(); a second workspace
    // that asks for different values fails Init rather than mutating TLS under the first one.
    private static final Object TLS_LOCK = new Object();
    private static volatile Path activeTrustStore;
    private static volatile boolean insecureInitialized;
    private static volatile boolean activeInsecure;

    private final Settings settings;
    private final Path localRepoPath;
    private final boolean offline;
    private final DefaultMirrorSelector mirrorSelector;
    private final DefaultAuthenticationSelector authSelector;
    private final DefaultProxySelector proxySelector;
    private final List<RemoteRepository> profileRepositories;
    private final Path trustStorePath;
    private final boolean insecure;

    private final SSLContext sslContext;

    /** No settings configured: Maven Central, no credentials, default local repository. */
    public MavenSettingsContext() {
        this(null, new DefaultMirrorSelector(), new DefaultAuthenticationSelector(),
                new DefaultProxySelector(), Collections.emptyList(), null, false, null, false, null);
    }

    private MavenSettingsContext(Settings settings,
                                 DefaultMirrorSelector mirrorSelector,
                                 DefaultAuthenticationSelector authSelector,
                                 DefaultProxySelector proxySelector,
                                 List<RemoteRepository> profileRepositories,
                                 Path trustStorePath,
                                 boolean insecure,
                                 Path localRepoPath,
                                 boolean offline,
                                 SSLContext sslContext) {
        this.settings = settings;
        this.mirrorSelector = mirrorSelector;
        this.authSelector = authSelector;
        this.proxySelector = proxySelector;
        this.profileRepositories = profileRepositories;
        this.trustStorePath = trustStorePath;
        this.insecure = insecure;
        this.localRepoPath = localRepoPath;
        this.offline = offline;
        this.sslContext = sslContext;
    }

    /**
     * Initializes the context from provider-specific configuration.
     * Throws an {@link IOException} if a configured settings file or CA certificate is missing/malformed,
     * or if an encrypted credential cannot be decrypted.
     */
    public static MavenSettingsContext initialize(String settingsFilePath,
                                                  String caCertFilePath,
                                                  boolean insecure,
                                                  String cacheDir) throws IOException {
        return initialize(settingsFilePath, caCertFilePath, insecure, cacheDir,
                System.getenv(), System.getProperties());
    }

    /** Same, with the gRPC {@code Config.proxy} merged into the Aether proxy selector. */
    public static MavenSettingsContext initialize(String settingsFilePath,
                                                  String caCertFilePath,
                                                  boolean insecure,
                                                  String cacheDir,
                                                  org.eclipse.aether.repository.Proxy configProxy) throws IOException {
        MavenSettingsContext context = initialize(settingsFilePath, caCertFilePath, insecure, cacheDir);
        if (configProxy != null) {
            context.proxySelector.add(configProxy, null);
        }
        return context;
    }

    /**
     * Test seam: same as {@link #initialize(String, String, boolean, String)} but with explicit
     * environment and system properties, so env/property interpolation and profile activation are
     * deterministic under test.
     */
    static MavenSettingsContext initialize(String settingsFilePath,
                                           String caCertFilePath,
                                           boolean insecure,
                                           String cacheDir,
                                           Map<String, String> env,
                                           Properties systemProperties) throws IOException {
        Path trustStore = null;
        if (caCertFilePath != null && !caCertFilePath.trim().isEmpty()) {
            Path caPath = Path.of(caCertFilePath.trim());
            if (!Files.exists(caPath) || !Files.isRegularFile(caPath)) {
                throw new IOException("Maven CA certificate file not found: " + caCertFilePath);
            }
            // The addon always writes the creds file, even when the identity has no CA certificate,
            // leaving a zero-byte file. The Go provider treats that as "no custom CA" (size check), so
            // do the same instead of failing the analysis.
            if (Files.size(caPath) == 0) {
                LOG.info("Maven CA certificate file {} is empty; no custom truststore configured", caPath);
            } else {
                trustStore = buildTrustStore(caPath);
                LOG.info("Configured custom Maven CA truststore at {}", trustStore);
            }
        }
        initializeTls(trustStore, insecure);

        Settings settings = loadSettings(settingsFilePath, env, systemProperties);

        DefaultMirrorSelector mirrorSelector = new DefaultMirrorSelector();
        DefaultAuthenticationSelector authSelector = new DefaultAuthenticationSelector();
        DefaultProxySelector proxySelector = new DefaultProxySelector();
        List<RemoteRepository> profileRepositories = new ArrayList<>();

        Path localRepoPath = (cacheDir != null && !cacheDir.trim().isEmpty())
                ? Path.of(cacheDir.trim()) : null;
        boolean offline = false;

        if (settings != null) {
            Settings decrypted = decrypt(settings);

            if (localRepoPath == null && decrypted.getLocalRepository() != null
                    && !decrypted.getLocalRepository().trim().isEmpty()) {
                localRepoPath = Path.of(decrypted.getLocalRepository().trim());
                LOG.info("Using localRepository from settings.xml: {}", decrypted.getLocalRepository());
            }

            if (decrypted.isOffline()) {
                offline = true;
                LOG.info("Enabled offline mode from settings.xml");
            }

            configureMirrors(decrypted.getMirrors(), mirrorSelector);
            configureServers(decrypted.getServers(), authSelector);
            configureProxies(decrypted.getProxies(), proxySelector);
            collectProfileRepositories(decrypted, env, systemProperties, profileRepositories);
        }

        return new MavenSettingsContext(settings, mirrorSelector, authSelector, proxySelector,
                Collections.unmodifiableList(profileRepositories), trustStore, insecure,
                localRepoPath, offline, customSslContext(trustStore));
    }

    /** Authentication carrying the explicit SSLContext under the resolver's ssl.context key. */
    private record SslContextAuthentication(SSLContext ctx) implements Authentication {
        @Override
        public void fill(AuthenticationContext context, String key, Map<String, String> data) {
            fillContext(context, ctx);
        }

        @Override
        public void digest(org.eclipse.aether.repository.AuthenticationDigest digest) {
            // An empty digest makes resolver treat the repo as having no authentication at all
            // and skips building the repo AuthenticationContext — which is where ssl.context is
            // read from. Feed a marker so the context is created.
            fillDigest(digest);
        }

        static void fillDigest(org.eclipse.aether.repository.AuthenticationDigest digest) {
            digest.update("konveyor-ssl-context");
        }

        static void fillContext(AuthenticationContext context, SSLContext ctx) {
            context.put(AuthenticationContext.SSL_CONTEXT, ctx);
        }
    }

    /**
     * Builds the SSLContext the resolver transport is told to use explicitly (via the
     * {@code ssl.context} authentication key), so trust does not depend on when — or whether —
     * the JVM initialized its default SSL machinery. The transport otherwise snapshots
     * {@code SSLConnectionSocketFactory.getSystemSocketFactory()} at class-init and
     * {@code SSLSocketFactory.getDefault()} at default-SSLContext init, both of which ignore
     * the {@code javax.net.ssl.trustStore} property if they ran first (found by the W10 E2E).
     */
    private static SSLContext customSslContext(Path trustStore) {
        if (trustStore == null) {
            return null;
        }
        try {
            KeyStore ts = KeyStore.getInstance("JKS");
            char[] pw = "changeit".toCharArray();
            try (InputStream is = Files.newInputStream(trustStore)) {
                ts.load(is, pw);
            }
            javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory.getInstance(
                    javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ts);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), new SecureRandom());
            return ctx;
        } catch (Exception e) {
            LOG.warn("Failed to build custom SSLContext from truststore; falling back to JVM defaults: {}",
                    e.getMessage());
            return null;
        }
    }

    /**
     * Installs the process-wide TLS state exactly once. A workspace that requests a different CA
     * bundle or insecure flag than the one already active fails instead of mutating TLS for the
     * workspaces that initialized first. Null trustStore with insecure=false is compatible with
     * anything (it is the JVM default).
     */
    private static void initializeTls(Path trustStore, boolean insecure) throws IOException {
        synchronized (TLS_LOCK) {
            Path activeStore = activeTrustStore;
            boolean activeFlag = activeInsecure;
            // CA: a second, different CA bundle under an active one is a conflict. Insecure: turning
            // it on after the process was already initialized the other way is a conflict; enabling
            // it when TLS was never configured (no CA, not insecure) is fine, matching how the hub
            // serves one identity kind per provider process.
            boolean conflicts = (trustStore != null && activeStore != null
                    && !trustStore.equals(activeStore))
                    || (insecureInitialized && trustStore != null)
                    || (activeStore != null && insecure);
            if (conflicts) {
                throw new IOException("This provider process is already serving a workspace with a "
                        + "different Maven TLS configuration (CA bundle or insecure mode); refusing to "
                        + "change TLS underneath it. Restart the provider or use identical Maven "
                        + "credentials/CA for all workspaces.");
            }
            if (trustStore != null && activeStore == null) {
                System.setProperty("javax.net.ssl.trustStore", trustStore.toAbsolutePath().toString());
                System.setProperty("javax.net.ssl.trustStorePassword", "changeit");
                // The truststore file is JKS (KeyStore.getDefaultType() changed the DEFAULT to
                // pkcs12 on modern JDKs, and javax.net.ssl.trustStoreType), which defaults to
                // keystore.type, would otherwise try to parse this JKS file as PKCS12, fail, and
                // silently fall back to the system cacerts — the custom CA never being trusted.
                // Found by the W10 E2E (InsecureTlsE2ECaFileTest).
                System.setProperty("javax.net.ssl.trustStoreType", "JKS");
                activeTrustStore = trustStore;
            }
            if (insecure && !insecureInitialized) {
                configureInsecureTls();
                LOG.info("Configured insecure Maven TLS mode");
                activeInsecure = true;
                insecureInitialized = true;
            }
        }
    }

    /**
     * Whether {@link #initializeTls} has installed any non-default TLS state (custom truststore
     * or insecure mode). Tests use this to require a clean state before exercising TLS behavior.
     */
    static boolean isTlsInitialized() {
        synchronized (TLS_LOCK) {
            return activeTrustStore != null || insecureInitialized;
        }
    }

    // ------------------------------------------------------------------ settings

    /**
     * Builds the effective settings the way Maven does: global settings (optional) merged over by user
     * settings. An explicitly configured file must exist; with none configured the default
     * {@code ~/.m2/settings.xml} is used when present, matching the {@code mvn} CLI.
     */
    private static Settings loadSettings(String settingsFilePath,
                                         Map<String, String> env,
                                         Properties systemProperties) throws IOException {
        Path userSettings = null;
        if (settingsFilePath != null && !settingsFilePath.trim().isEmpty()) {
            userSettings = Path.of(settingsFilePath.trim());
            if (!Files.exists(userSettings) || !Files.isRegularFile(userSettings)) {
                throw new IOException("Maven settings file not found: " + settingsFilePath);
            }
        } else {
            Path defaultUserSettings = Path.of(System.getProperty("user.home"), ".m2", DEFAULT_SETTINGS_SECURITY)
                    .resolveSibling("settings.xml");
            if (Files.exists(defaultUserSettings)) {
                userSettings = defaultUserSettings;
                LOG.info("Using default user Maven settings {}", defaultUserSettings);
            }
        }

        Path globalSettings = firstExisting(
                System.getProperty("maven.global.settings"),
                env.get("MAVEN_GLOBAL_SETTINGS"));
        if (globalSettings != null) {
            LOG.info("Using global Maven settings {}", globalSettings);
        }

        if (userSettings == null && globalSettings == null) {
            return null;
        }

        DefaultSettingsBuildingRequest request = new DefaultSettingsBuildingRequest();
        request.setSystemProperties(interpolationProperties(env, systemProperties));
        request.setUserProperties(new Properties());
        if (globalSettings != null) {
            request.setGlobalSettingsFile(globalSettings.toFile());
        }
        if (userSettings != null) {
            request.setUserSettingsFile(userSettings.toFile());
        }

        SettingsBuildingResult result;
        try {
            result = new DefaultSettingsBuilder(
                    new DefaultSettingsReader(),
                    new DefaultSettingsWriter(),
                    new DefaultSettingsValidator()).build(request);
        } catch (SettingsBuildingException e) {
            throw new IOException("Failed to parse Maven settings XML: " + describe(e.getProblems()), e);
        }

        for (SettingsProblem problem : result.getProblems()) {
            if (isWarningOrAbove(problem)) {
                LOG.warn("Maven settings: {}", problem.getMessage());
            }
        }
        if (userSettings != null) {
            LOG.info("Loaded Maven settings from {}", userSettings);
        }
        return result.getEffectiveSettings();
    }

    /**
     * Properties used for settings interpolation and profile activation. Maven exposes the environment
     * to interpolation as {@code ${env.NAME}}; it is added here (as {@code env.NAME}) so property
     * activation behaves the same way, while real system properties win on conflict.
     */
    private static Properties interpolationProperties(Map<String, String> env, Properties systemProperties) {
        Properties properties = new Properties();
        if (env != null) {
            for (Map.Entry<String, String> entry : env.entrySet()) {
                properties.setProperty("env." + entry.getKey(), entry.getValue());
            }
        }
        if (systemProperties != null) {
            properties.putAll(systemProperties);
        }
        return properties;
    }

    private static Path firstExisting(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.trim().isEmpty()) {
                Path path = Path.of(candidate.trim());
                if (Files.isRegularFile(path)) {
                    return path;
                }
            }
        }
        return null;
    }

    /**
     * Decrypts {@code {encrypted}} passwords using the Maven master password from
     * {@code -Dsettings.security}, else {@code ~/.m2/settings-security.xml}.
     *
     * <p>Matches Maven: a missing or wrong master password is a warning, not a failure. Maven's
     * {@code DefaultSettingsDecrypter} reports the problem and hands back the server without a usable
     * password; the build then fails on authentication. We log the same warning, and additionally drop
     * any password that is still decorated so ciphertext is never sent as a credential.
     */
    private static Settings decrypt(Settings settings) {
        String configured = System.getProperty(DefaultSecDispatcher.SYSTEM_PROPERTY_SEC_LOCATION);
        Path securityFile = configured != null && !configured.trim().isEmpty()
                ? Path.of(configured.trim())
                : Path.of(System.getProperty("user.home"), ".m2", DEFAULT_SETTINGS_SECURITY);

        DefaultSecDispatcher dispatcher = new DefaultSecDispatcher(new DefaultPlexusCipher());
        if (Files.isRegularFile(securityFile)) {
            dispatcher.setConfigurationFile(securityFile.toAbsolutePath().toString());
        }

        SettingsDecryptionResult result = new DefaultSettingsDecrypter(dispatcher)
                .decrypt(new DefaultSettingsDecryptionRequest(settings));

        for (SettingsProblem problem : result.getProblems()) {
            if (isWarningOrAbove(problem)) {
                LOG.warn("Maven settings decryption: {}", problem.getMessage());
            }
        }

        // Servers/proxies carry the decrypted credentials; mirrors are unaffected.
        List<Server> servers = new ArrayList<>(result.getServers());
        for (Server server : servers) {
            if (isDecorated(server.getPassword())) {
                LOG.warn("Server {} password is still encrypted (no usable settings-security.xml); "
                        + "credentials will not be sent", server.getId());
                server.setPassword(null);
            }
        }
        List<Proxy> proxies = new ArrayList<>(result.getProxies());
        for (Proxy proxy : proxies) {
            if (isDecorated(proxy.getPassword())) {
                LOG.warn("Proxy {} password is still encrypted; credentials will not be sent", proxy.getId());
                proxy.setPassword(null);
            }
        }
        settings.setServers(servers);
        settings.setProxies(proxies);
        return settings;
    }

    private static boolean isDecorated(String value) {
        return value != null && value.startsWith("{") && value.endsWith("}");
    }

    private static boolean isError(SettingsProblem problem) {
        SettingsProblem.Severity severity = problem.getSeverity();
        return severity == SettingsProblem.Severity.ERROR || severity == SettingsProblem.Severity.FATAL;
    }

    private static boolean isWarningOrAbove(SettingsProblem problem) {
        return isError(problem) || problem.getSeverity() == SettingsProblem.Severity.WARNING;
    }

    private static String describe(List<SettingsProblem> problems) {
        if (problems == null || problems.isEmpty()) {
            return "unknown parse error";
        }
        Set<String> messages = new TreeSet<>();
        for (SettingsProblem problem : problems) {
            messages.add(problem.getMessage());
        }
        return String.join("; ", messages);
    }

    // ------------------------------------------------------------------ selectors

    private static void configureMirrors(List<Mirror> mirrors, DefaultMirrorSelector selector) {
        if (mirrors == null) {
            return;
        }
        for (Mirror mirror : mirrors) {
            if (mirror.getUrl() == null || mirror.getMirrorOf() == null) {
                continue;
            }
            boolean blocked = mirror.isBlocked();
            selector.add(
                    mirror.getId(),
                    mirror.getUrl(),
                    mirror.getLayout() != null ? mirror.getLayout() : "default",
                    blocked,
                    blocked,
                    mirror.getMirrorOf(),
                    mirror.getMirrorOfLayouts() != null ? mirror.getMirrorOfLayouts() : "*");
            LOG.debug("Configured Maven mirror id={} url={} mirrorOf={}",
                    mirror.getId(), mirror.getUrl(), mirror.getMirrorOf());
        }
    }

    private static void configureServers(List<Server> servers, DefaultAuthenticationSelector selector) {
        if (servers == null) {
            return;
        }
        for (Server server : servers) {
            if (server.getId() == null) {
                continue;
            }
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
            selector.add(server.getId(), authBuilder.build());
            LOG.debug("Configured authentication for server id={}", server.getId());
        }
    }

    private static void configureProxies(List<Proxy> proxies, DefaultProxySelector selector) {
        if (proxies == null) {
            return;
        }
        for (Proxy proxy : proxies) {
            if (!proxy.isActive() || proxy.getHost() == null) {
                continue;
            }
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
            selector.add(aetherProxy, proxy.getNonProxyHosts());
            LOG.debug("Configured Maven proxy host={}:{}", proxy.getHost(), proxy.getPort());
        }
    }

    /**
     * Collects repositories from active profiles. Explicit {@code <activeProfiles>} win; otherwise a
     * profile is active when its property or JDK activation matches; {@code activeByDefault} profiles
     * apply only when nothing else activated, matching Maven's {@code DefaultProfileSelector}.
     */
    private static void collectProfileRepositories(Settings settings,
                                                   Map<String, String> env,
                                                   Properties systemProperties,
                                                   List<RemoteRepository> target) {
        if (settings.getProfiles() == null || settings.getProfiles().isEmpty()) {
            return;
        }
        Set<String> explicit = new TreeSet<>(settings.getActiveProfiles() == null
                ? Collections.emptyList() : settings.getActiveProfiles());

        DefaultProfileActivationContext context = new DefaultProfileActivationContext()
                .setSystemProperties(interpolationProperties(env, systemProperties))
                .setUserProperties(Collections.emptyMap());
        PropertyProfileActivator propertyActivator = new PropertyProfileActivator();
        JdkVersionProfileActivator jdkActivator = new JdkVersionProfileActivator();
        ModelProblemCollector problems = new CollectingProblems();

        List<Profile> active = new ArrayList<>();
        for (Profile profile : settings.getProfiles()) {
            if (explicit.contains(profile.getId())) {
                active.add(profile);
                continue;
            }
            if (profile.getActivation() == null) {
                continue;
            }
            org.apache.maven.model.Profile modelProfile = activationView(profile);
            if (propertyActivator.presentInConfig(modelProfile, context, problems)
                    && propertyActivator.isActive(modelProfile, context, problems)) {
                active.add(profile);
            } else if (jdkActivator.presentInConfig(modelProfile, context, problems)
                    && jdkActivator.isActive(modelProfile, context, problems)) {
                active.add(profile);
            }
        }
        if (active.isEmpty()) {
            for (Profile profile : settings.getProfiles()) {
                if (profile.getActivation() != null && profile.getActivation().isActiveByDefault()) {
                    active.add(profile);
                }
            }
        }

        for (Profile profile : active) {
            if (profile.getRepositories() == null) {
                continue;
            }
            for (Repository repo : profile.getRepositories()) {
                if (repo.getId() == null || repo.getUrl() == null) {
                    continue;
                }
                target.add(new RemoteRepository.Builder(repo.getId(), "default", repo.getUrl()).build());
                LOG.debug("Added repository from active profile {}: id={} url={}",
                        profile.getId(), repo.getId(), repo.getUrl());
            }
        }
        // Plugin repositories are intentionally ignored: only dependency resolution happens in this
        // provider, so <pluginRepositories> has no effect on analysis results.
    }

    /**
     * Maven's profile activators take a model profile; settings profiles carry the same activation
     * fields but a different type, so expose just the activation view they read.
     */
    private static org.apache.maven.model.Profile activationView(Profile profile) {
        org.apache.maven.model.Activation activation = new org.apache.maven.model.Activation();
        activation.setActiveByDefault(profile.getActivation().isActiveByDefault());
        activation.setJdk(profile.getActivation().getJdk());
        if (profile.getActivation().getProperty() != null) {
            org.apache.maven.model.ActivationProperty property = new org.apache.maven.model.ActivationProperty();
            property.setName(profile.getActivation().getProperty().getName());
            property.setValue(profile.getActivation().getProperty().getValue());
            activation.setProperty(property);
        }
        org.apache.maven.model.Profile view = new org.apache.maven.model.Profile();
        view.setId(profile.getId());
        view.setActivation(activation);
        return view;
    }

    private static final class CollectingProblems implements ModelProblemCollector {
        private final List<ModelProblemCollectorRequest> problems = new ArrayList<>();

        @Override
        public void add(ModelProblemCollectorRequest request) {
            problems.add(request);
            if (request.getSeverity() == org.apache.maven.model.building.ModelProblem.Severity.FATAL) {
                LOG.warn("Profile activation: {}", request.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ TLS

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
            Authentication auth = target.getAuthentication();
            if (auth == null && authSelector != null) {
                auth = authSelector.getAuthentication(target);
            }
            Authentication sslCtxAuth = sslContext != null ? new SslContextAuthentication(sslContext) : null;
            if (auth == null && sslCtxAuth != null) {
                // Feed the transport our explicit SSLContext: the HTTP connector consumes the
                // ssl.context authentication key directly (ConnMgrConfig), bypassing the
                // cached JVM-default SSLSocketFactory that ignores late truststore properties.
                builder.setAuthentication(sslCtxAuth);
            } else if (auth != null && sslCtxAuth != null) {
                // merge: existing credentials + the SSL context
                Authentication merged = auth;
                builder.setAuthentication(new Authentication() {
                    @Override
                    public void fill(AuthenticationContext context, String key, Map<String, String> data) {
                        merged.fill(context, key, data);
                        SslContextAuthentication.fillContext(context, sslContext);
                    }

                    @Override
                    public void digest(org.eclipse.aether.repository.AuthenticationDigest digest) {
                        merged.digest(digest);
                        SslContextAuthentication.fillDigest(digest);
                    }
                });
            } else if (auth != null) {
                builder.setAuthentication(auth);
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

    /** Local repository for this workspace: cacheDir, then settings localRepository, then ~/.m2. */
    public Path getLocalRepoPath() {
        return localRepoPath != null ? localRepoPath
                : Path.of(System.getProperty("user.home"), ".m2", "repository");
    }

    public boolean isOffline() {
        return offline;
    }
}
