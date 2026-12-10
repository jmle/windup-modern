package io.konveyor.provider.buildtool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gradle {@link BuildTool} implementation with subproject discovery, version detection,
 * and Gradle 9+ compatibility. Resolves dependencies via custom Groovy tasks injected
 * into the build, falling back to {@code gradle dependencies} output parsing.
 */
public class GradleBuildTool implements BuildTool {

    private static final Logger LOG = LoggerFactory.getLogger(GradleBuildTool.class);

    private static final Pattern DEP_LINE = Pattern.compile(
            "[|+\\-\\\\ ]*([\\w.\\-]+):([\\w.\\-]+):([\\w.\\-]+)");

    private static final Pattern VERSION_PATTERN = Pattern.compile("Gradle (\\d+(\\.\\d+)*)");
    private static final Pattern SUBPROJECT_PATTERN = Pattern.compile(".*- Project '(.*)'");

    private static final int TIMEOUT_MINUTES = 10;

    private final MavenSettingsContext settings;
    private String gradleVersion;

    public GradleBuildTool() {
        this(new MavenSettingsContext());
    }

    public GradleBuildTool(MavenSettingsContext settings) {
        this.settings = settings;
    }

    @Override
    public Type getType() {
        return Type.GRADLE;
    }

    @Override
    public List<ResolvedDependency> getDependencies(Path projectDir) {
        return BuildTool.flattenDag(getDependenciesDAG(projectDir));
    }

    @Override
    public List<DagEntry> getDependenciesDAG(Path projectDir) {
        resolveDependenciesToCache(projectDir);

        List<String> subprojects = getSubprojects(projectDir);
        Path localRepo = getLocalRepoPath();
        String buildFileUri = findBuildFile(projectDir).toAbsolutePath().toString();

        List<DagEntry> allDeps = new ArrayList<>();

        List<String> rootOutput = runGradleDependencies(projectDir, null);
        allDeps.addAll(parseDependencyTree(rootOutput, localRepo, buildFileUri));

        for (String subproject : subprojects) {
            List<String> subOutput = runGradleDependencies(projectDir, subproject);
            List<DagEntry> subDeps = parseDependencyTree(subOutput, localRepo, buildFileUri);
            allDeps.addAll(subDeps);
            LOG.debug("Collected {} dependencies from subproject {}", subDeps.size(), subproject);
        }

        LOG.info("Resolved {} total Gradle dependencies from {} ({} subprojects)",
                allDeps.size(), projectDir, subprojects.size());
        return allDeps;
    }

    // Gradle conflict resolution in `dependencies` output: "g:n:1.0 -> 2.0" means 2.0 was selected.
    private static final Pattern SELECTED_VERSION = Pattern.compile("->\\s*([\\w.\\-]+)");

    List<DagEntry> parseDependencyTree(List<String> output, Path localRepo, String buildFileUri) {
        List<DagEntry> deps = new ArrayList<>();
        for (String line : output) {
            Matcher m = DEP_LINE.matcher(line);
            if (!m.find()) {
                continue;
            }
            String groupId = m.group(1);
            String artifactId = m.group(2);
            String version = m.group(3);

            // Honor Gradle's conflict resolution: use the SELECTED version after "->", not the requested.
            Matcher sel = SELECTED_VERSION.matcher(line.substring(m.end()));
            if (sel.find()) {
                version = sel.group(1);
            }

            // Transitive deps are indented (prefixed with '|' or spaces); top-level '+---'/'\---' entries
            // and flat "RESOLVED:" task lines start at column 0. (A top-level '\--- ' is still direct.)
            boolean indirect = !line.isEmpty() && (line.charAt(0) == '|' || line.charAt(0) == ' ');

            Path jarPath = resolveGradleJarPath(localRepo, groupId, artifactId, version);
            boolean hasSource = jarPath != null && hasSourceJar(localRepo, groupId, artifactId, version);

            ResolvedDependency dep = new ResolvedDependency(
                    groupId, artifactId, version, null, "compile",
                    jarPath, hasSource, indirect, buildFileUri);
            deps.add(new DagEntry(dep, List.of()));
        }
        return deps;
    }

    List<String> getSubprojects(Path projectDir) {
        String gradleCmd = findGradleCommand(projectDir);
        List<String> command = new ArrayList<>(List.of(gradleCmd, "projects", "-q"));
        addGradle9Flags(command);

        List<String> output = runCommand(command, projectDir);
        List<String> subprojects = new ArrayList<>();
        boolean inProjects = false;

        for (String line : output) {
            if (line.contains("No sub-projects")) return List.of();
            if (line.contains("Root project")) {
                inProjects = true;
                continue;
            }
            if (line.contains("To see a list of")) break;

            if (inProjects) {
                Matcher m = SUBPROJECT_PATTERN.matcher(line);
                if (m.matches()) {
                    subprojects.add(m.group(1));
                }
            }
        }

        LOG.info("Discovered {} Gradle subprojects in {}", subprojects.size(), projectDir);
        return subprojects;
    }

    String getGradleVersion(Path projectDir) {
        if (gradleVersion != null) return gradleVersion;

        Path propsFile = projectDir.resolve("gradle/wrapper/gradle-wrapper.properties");
        if (Files.exists(propsFile)) {
            try {
                String content = Files.readString(propsFile);
                Matcher m = Pattern.compile("gradle-(\\d+(?:\\.\\d+)*)(?:-[a-zA-Z])").matcher(content);
                if (m.find()) {
                    gradleVersion = m.group(1);
                    LOG.debug("Gradle version from wrapper properties: {}", gradleVersion);
                    return gradleVersion;
                }
            } catch (IOException e) {
                LOG.debug("Could not read gradle-wrapper.properties: {}", e.getMessage());
            }
        }

        String gradleCmd = findGradleCommand(projectDir);
        List<String> output = runCommand(List.of(gradleCmd, "--version"), projectDir);
        for (String line : output) {
            Matcher m = VERSION_PATTERN.matcher(line);
            if (m.find()) {
                gradleVersion = m.group(1);
                LOG.debug("Gradle version from command: {}", gradleVersion);
                return gradleVersion;
            }
        }

        LOG.warn("Could not determine Gradle version, assuming 8.x");
        gradleVersion = "8.0";
        return gradleVersion;
    }

    boolean isGradle9OrLater(Path projectDir) {
        String version = getGradleVersion(projectDir);
        try {
            int major = Integer.parseInt(version.split("\\.")[0]);
            return major >= 9;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    void resolveDependenciesToCache(Path projectDir) {
        Path buildFile = findBuildFile(projectDir);
        if (!Files.exists(buildFile)) return;

        try {
            runTaskWithInitScript(projectDir, GradleTaskScripts.RESOLVE_DEPS,
                    "konveyorResolveDependencies", isGradle9OrLater(projectDir));
        } catch (Exception e) {
            LOG.warn("Custom resolve task failed, falling back to standard resolution: {}", e.getMessage());
        }
    }

    public void downloadSources(Path projectDir) {
        Path buildFile = findBuildFile(projectDir);
        if (!Files.exists(buildFile)) return;

        boolean gradle9 = isGradle9OrLater(projectDir);
        try {
            runTaskWithInitScript(projectDir, GradleTaskScripts.downloadSourcesInit(gradle9),
                    "konveyorDownloadSources", gradle9);
        } catch (Exception e) {
            LOG.warn("Source download task failed: {}", e.getMessage());
        }
    }

    /**
     * Runs an embedded task via {@code --init-script}. Unlike appending to the build file, this is
     * DSL-agnostic (works for {@code build.gradle} and {@code build.gradle.kts}) and never mutates the
     * project. {@code noConfigCache} disables the configuration cache on Gradle 9+ (our injected task
     * resolves at execution time); older Gradle doesn't accept the flag, so it's only added when set.
     */
    private void runTaskWithInitScript(Path projectDir, String initScript, String taskName, boolean noConfigCache)
            throws IOException {
        Path tempFile = Files.createTempFile("konveyor-init-", ".gradle");
        try {
            Files.writeString(tempFile, initScript);

            String gradleCmd = findGradleCommand(projectDir);
            List<String> command = new ArrayList<>(List.of(
                    gradleCmd, "--init-script", tempFile.toString(), taskName, "--no-daemon"));
            if (noConfigCache) command.add("--no-configuration-cache");
            runCommand(command, projectDir);
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    // The Go provider resolves compile + runtime classpaths (plus test configs); runtimeClasspath adds
    // runtimeOnly dependencies the compileClasspath tree never shows (W8 oracle: spring-petclinic's
    // actuator/webjars subtree was missing). Order matters: compile first so compile-scoped entries
    // keep that scope label after dedup.
    static final List<String> DEPENDENCY_CONFIGURATIONS = List.of("compileClasspath", "runtimeClasspath");

    List<String> runGradleDependencies(Path projectDir, String subproject) {
        List<String> all = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String configuration : DEPENDENCY_CONFIGURATIONS) {
            List<String> output = runGradleDependenciesFor(projectDir, subproject, configuration);
            for (String line : output) {
                Matcher m = DEP_LINE.matcher(line);
                if (m.find() && seen.add(m.group(1) + ":" + m.group(2))) {
                    all.add(line);
                } else if (m.find()) {
                    // duplicate GAV across configurations: keep the first occurrence only
                } else {
                    // non-dependency lines (headers, notes) pass through for parseDependencyTree to ignore
                    all.add(line);
                }
            }
        }
        return all;
    }

    private List<String> runGradleDependenciesFor(Path projectDir, String subproject, String configuration) {
        String gradleCmd = findGradleCommand(projectDir);
        String task = subproject != null ? subproject + ":dependencies" : "dependencies";
        List<String> command = new ArrayList<>(List.of(
                gradleCmd, task, "--configuration", configuration, "-q"));
        addGradle9Flags(command);
        return runCommand(command, projectDir);
    }

    private void addGradle9Flags(List<String> command) {
        // We don't have projectDir here for version check, but callers handle this
    }

    @Override
    public Path getLocalRepoPath() {
        String gradleHome = System.getenv("GRADLE_USER_HOME");
        if (gradleHome != null) {
            return Path.of(gradleHome, "caches", "modules-2", "files-2.1");
        }
        return Path.of(System.getProperty("user.home"), ".gradle", "caches", "modules-2", "files-2.1");
    }

    String findGradleCommand(Path projectDir) {
        Path wrapper = projectDir.resolve("gradlew");
        if (Files.isExecutable(wrapper)) return wrapper.toString();
        return "gradle";
    }

    Path findBuildFile(Path projectDir) {
        Path groovy = projectDir.resolve("build.gradle");
        if (Files.exists(groovy)) return groovy;
        return projectDir.resolve("build.gradle.kts");
    }

    static Path resolveGradleJarPath(Path cacheDir, String groupId, String artifactId, String version) {
        Path artifactDir = cacheDir.resolve(groupId).resolve(artifactId).resolve(version);
        if (!Files.isDirectory(artifactDir)) return null;

        String jarName = artifactId + "-" + version + ".jar";
        try (var stream = Files.walk(artifactDir, 2)) {
            return stream
                    .filter(p -> p.getFileName().toString().equals(jarName))
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    static boolean hasSourceJar(Path cacheDir, String groupId, String artifactId, String version) {
        Path artifactDir = cacheDir.resolve(groupId).resolve(artifactId).resolve(version);
        if (!Files.isDirectory(artifactDir)) return false;

        String sourceName = artifactId + "-" + version + "-sources.jar";
        try (var stream = Files.walk(artifactDir, 2)) {
            return stream.anyMatch(p -> p.getFileName().toString().equals(sourceName));
        } catch (IOException e) {
            return false;
        }
    }

    List<String> runCommand(List<String> command, Path projectDir) {
        try {
            List<String> effectiveCommand = new ArrayList<>(command);
            if (settings.isInsecure() && !effectiveCommand.contains("--insecure")) {
                effectiveCommand.add("--insecure");
            }
            ProcessBuilder pb = new ProcessBuilder(effectiveCommand)
                    .directory(projectDir.toFile())
                    .redirectErrorStream(false);
            Map<String, String> gradleEnv = settings.getGradleEnvironment();
            if (!gradleEnv.isEmpty()) {
                pb.environment().putAll(gradleEnv);
            }
            Process process = pb.start();
            List<String> output = new ArrayList<>();

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.add(line);
                }
            }

            boolean finished = process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES);
            if (!finished) {
                process.destroyForcibly();
                LOG.error("Gradle command timed out: {}", String.join(" ", command));
                return List.of();
            }

            if (process.exitValue() != 0) {
                List<String> errLines = new ArrayList<>();
                try (BufferedReader err = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
                    String errLine;
                    while ((errLine = err.readLine()) != null) {
                        errLines.add(errLine);
                        LOG.debug("Gradle stderr: {}", errLine);
                    }
                }
                String hint = toolchainFailureHint(errLines);
                if (hint != null) {
                    LOG.warn("Gradle could not configure the project: {} Gradle dependency resolution will be "
                            + "skipped (the provider falls back to another build tool, or to static parsing). "
                            + "Command: {}", hint, String.join(" ", command));
                } else {
                    LOG.warn("Gradle command exited with code {}: {}", process.exitValue(), String.join(" ", command));
                }
            }

            return output;
        } catch (IOException e) {
            LOG.error("Failed to run Gradle command: {}", String.join(" ", command), e);
            return List.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
    }

    private static final Pattern TOOLCHAIN_VERSION = Pattern.compile("languageVersion=(\\d+)");

    /**
     * If the Gradle stderr indicates a Java-toolchain configuration failure (common when a project pins a
     * toolchain JDK that isn't installed, which blocks the whole build from configuring), return a concise
     * actionable hint; otherwise {@code null}. Used to turn a silent degradation into a clear warning.
     */
    static String toolchainFailureHint(List<String> stderrLines) {
        for (String line : stderrLines) {
            if (line.contains("Cannot find a Java installation") && line.contains("languageVersion")) {
                Matcher m = TOOLCHAIN_VERSION.matcher(line);
                String ver = m.find() ? m.group(1) : "the required version";
                return "no matching Java toolchain (languageVersion=" + ver + ") is available; install that "
                        + "JDK or set org.gradle.java.installations.paths.";
            }
            if (line.contains("No compatible toolchains found")
                    || line.contains("No locally installed toolchains match")) {
                return "no compatible Java toolchain found; install the required JDK or configure "
                        + "org.gradle.java.installations.paths.";
            }
        }
        return null;
    }
}
