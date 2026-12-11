# Risk mitigation plan: native Java provider as Konveyor default

Status: open, written 2026-12-04 as a handoff. Pick up any work item independently unless it lists a dependency.

## Context

This repo (`konveyor-ecosystem/java-analyzer-provider`, local clone `~/Dev/redhat/windup-modern`, fork `jmle/windup-modern`) is a Java gRPC implementation of analyzer-lsp's `ProviderService`. It replaces the Go `java-external-provider` + JDTLS. Code lives in `src/main/java/io/konveyor/provider/**`; entry point `JavaProviderMain`, per-workspace logic in `WorkspaceContext`, dependency resolution in `buildtool/`.

It already ships as a **flagged developer preview** (see `~/Dev/redhat/java-native-provider-dev-preview-plan.md`). Branches carrying the preview integration:

| Repo (`~/Dev/redhat/<repo>`) | Branch |
|---|---|
| windup-modern | `main` (commits `c4e245a`, `b870952`, `0471712`) |
| tackle2-hub | `fix-taskgroup-extensions` |
| operator | `feature-java-native-provider` |
| tackle2-addon-analyzer | `feature-javanative-addon` |
| tackle2-ui | `feature-java-native-provider` |
| kantra | `feature-java-native-provider` |
| koncur | `feature-java-provider-selection` |

This plan covers what must be true before the native provider can become the **default**. Each risk below was checked against code; provenance is given so you don't need to re-derive it.

### Fixed constraints (do not change)

- The provider must register as name `java`. Rules bind by the prefix of `java.referenced` (`analyzer-lsp/parser/rule_parser.go`); the addon keeps only the first config per name (`tackle2-addon-analyzer/cmd/settings.go` `hasProvider`); analyzer-lsp rejects duplicate names (`provider/provider.go` `validateProviderName`).
- Only one Java provider per analysis. Selection happens via hub `TaskGroup.extensions` / kantra `--java-provider`.
- The builtin provider runs in the addon/engine, not as an extension. It reads files the Java provider returns via `builtinConfig` (`JavaProviderService.init`), so decompiled output must land on a path the engine can read.

### Conventions

- Every commit: DCO sign-off (`git commit -s`), author `Juan Manuel Leflet Estrada <jleflete@redhat.com>`. No AI co-author trailers.
- konveyor PR titles start with an emoji shortcode: `:sparkles:` feature, `:bug:` fix, `:seedling:` infra, `:test_tube:` tests, `:book:` docs.
- No stubs, TODOs or "follow-up" placeholders. A work item is done only when its acceptance check has been run.

### Environment notes (macOS arm64 workstation)

- No `mvn`, `go`, `node` or local JDK on the host. Build and test inside containers with Podman at `/opt/podman/bin/podman`:
  - Java: `podman run --rm -v ~/Dev/redhat/windup-modern:/build:z -w /build registry.access.redhat.com/ubi9/openjdk-17:latest mvn test -q`
  - Single test: append `-Dtest=ClassName`.
  - Go (kantra, koncur, hub): `podman run --rm -v <repo>:/build:z -w /build golang:1.26 go test ./...`
- Python triage tests: `cd testing && python3 -m unittest -v` (PyYAML is installed for `/usr/bin/python3`).
- Live cluster for E2E: minikube profile `test` (driver `vfkit`), namespace `konveyor-tackle`, operator from the `feature-java-native-provider` branch, `feature_java_native_provider: true` on the Tackle CR. UI at `http://localhost:8080/` via `kubectl port-forward -n konveyor-tackle svc/tackle-ui 8080:8080`.
  - Rebuild and reload the provider image: `mvn package -DskipTests` (in the container above), then build an image and load it with `podman save localhost/java-native-provider:latest | minikube image load - -p test`. The Extension CR uses `localhost/java-native-provider:latest` with `imagePullPolicy: IfNotPresent`. Delete the old task pods or start a new analysis to pick it up.
  - `Dockerfile.kantra` downloads a ~1 GB Maven index from GitHub and is slow on this network. For local iteration, copy `target/java-analyzer-provider-1.0.0-SNAPSHOT.jar` into a ubi9-minimal + java-21 image, as `Dockerfile.kantra`'s runtime stage does, but without the index stage.
  - If `minikube image load` produces `failed to check if this is a checkpoint image`, build directly in the node instead: `minikube image build -t <tag> <dir> -p test`.
  - Hub API from inside the cluster: `kubectl exec -n konveyor-tackle <hub-pod> -c tackle-hub -- curl -s http://localhost:8080/<path>`. Per-task artifacts (`settings.yaml`, `<extension>.log`, `pod.yaml`) are in `GET /tasks/<id>` → `attached[]` → `GET /files/<id>`.
- Reference comparison already on the cluster: apps 6 (`Seam booking (default)`, analysis 5) and 7 (`Seam booking (native)`, analysis 4). Native 436 incidents / 58 rules vs Go 158 / 39, no rule lost.

## Priority order

| Order | Item | Why first |
|---|---|---|
| 1 | W1 Maven settings parity (R1) | Silently wrong dependency resolution for private-repo users; code-verified gap |
| 2 | W2 Green safety net (R11) | Every other item is validated through it |
| 3 | W3 Init timeout + async indexing (R3) | Likely failure mode on large repos |
| 4 | W4 JVM sizing (R4) | Same, memory side |
| 5 | W5 Process-global state (R9) | Correctness under concurrency already exercised by tests |
| 6 | W6 Loud asset failures (R6) | Small, prevents silent result changes |
| 7 | W7 Binary input paths (R10) | Regression check for a change already made |
| 8 | W8 Build-tool edge cases (R5) | Long tail; needs corpus |
| 9 | W9 Observability + rollback (R7, R8) | Needed for supportability, not correctness |
| 10 | W10 Insecure TLS E2E (R2) | Implementation believed correct; needs proof only |
| 11 | W11 Downstream build/ownership (R12) | Organizational; not code in this repo |

---

## W1 — Maven settings parity (R1, High)

Status: **done 2026-12-04**, including the koncur `tackle-testapp-*` gate (hub run 47375005864).

**Provenance.** `src/main/java/io/konveyor/provider/buildtool/MavenSettingsContext.java` parses `settings.xml` with `SettingsXpp3Reader` and builds Aether selectors by hand. `grep -rn "SettingsDecrypter\|settings-security" src/main/java` → no matches. `server.getPassword()` is passed raw to `AuthenticationBuilder.addPassword`. Profiles are activated only via `<activeProfiles>` and `activeByDefault`. No `${...}` interpolation. Only unit tests exist (`MavenSettingsContextTest`), no E2E against a real authenticated repo.

**Change.**
1. Replace the hand-rolled parse with Maven's `DefaultSettingsBuilder` (`maven-settings-builder` is already a dependency in `pom.xml`). This gives interpolation and global/user merging. Keep the "missing file / malformed XML → `IOException` with clear message" behavior.
2. Decrypt server and proxy passwords with `org.apache.maven.settings.crypto.DefaultSettingsDecrypter` backed by `plexus-sec-dispatcher`. Read `settings-security.xml` from `-Dsettings.security`, else `~/.m2/settings-security.xml`. Add the dependency to `pom.xml`. A decryption failure must not send ciphertext; match Maven by warning and dropping the credential (see implementation note below).
3. Profile activation: support `<activation><property>` (system props and env) and `<activation><jdk>` in addition to `activeByDefault`/`activeProfiles`. Use Maven's `DefaultProfileSelector` if practical; otherwise implement the two activators with tests.
4. Apply `mirrorOf` semantics exactly as Maven does (`*`, `external:*`, `!repoId`, comma lists). `DefaultMirrorSelector` already handles them; add tests that prove each form.
5. Apply profile `<pluginRepositories>`? Not needed for dependency resolution; leave out and say so in a code comment.

**Acceptance.**
- New unit tests in `MavenSettingsContextTest` cover: encrypted server password (with `settings-security.xml`), encrypted proxy password, property-activated profile, env-activated profile, `mirrorOf` = `*`, `external:*`, `*,!repoX`, and `${env.X}` interpolation in a server password.
- New integration test: start an in-process HTTP Maven repo requiring Basic auth (e.g. a small `com.sun.net.httpserver.HttpServer` serving a fixture artifact), configure it as a mirror with an **encrypted** password, and resolve the artifact through `MavenBuildTool` and `MavenArtifactDownloader`. It must succeed with the right password and fail with a clear error with the wrong one.
- koncur `tackle-testapp-with-deps`, `tackle-testapp-package-filter`, `tackle-testapp-binary` produce output through the hub path (`koncur-hub-e2e.yaml`) with the mirror `settings.xml`, and triage shows no `UNEXPLAINED`.

**What was done.**
- `MavenSettingsContext` now: builds settings via `DefaultSettingsBuilder` (global `maven.global.settings`/`MAVEN_GLOBAL_SETTINGS` + user file, or the default `~/.m2/settings.xml` when none is configured, matching `mvn`); decrypts via `DefaultSettingsDecrypter` with `settings-security.xml` from `-Dsettings.security` or `~/.m2`; decrypt errors fail `Init`; activates profiles with Maven's `PropertyProfileActivator` and `JdkVersionProfileActivator` plus explicit/`activeByDefault` (with Maven's "activeByDefault is suppressed when something else activates" rule); honours `mirror.blocked`; ignores `<pluginRepositories>` (comment says why); exposes `env.NAME` for both `${env.X}` interpolation and property activation.
- Decryption semantics follow Maven, not fail-fast: a missing/wrong master password is a WARN, and any password still decorated with `{...}` is dropped before it can be sent (GitHub runners ship an ambient `~/.m2/settings.xml` with an encrypted `github` server and no `settings-security.xml`; failing Init there broke every unit test on the ecosystem repo).
- Parity bug found by the cluster E2E: the addon always writes `/shared/creds/maven/ca.pem`, zero bytes when the identity has no CA. The Go provider skips empty files; we rejected them and failed the analysis. Now an empty CA file logs at INFO and is ignored; non-empty unparsable still fails.
- Tests: `MavenSettingsContextTest` 19 → 20 tests (encrypted server/proxy password, decryption failure, property/env activation, activeByDefault suppression, three `mirrorOf` forms, `${env.X}`, empty CA). `MavenAuthParityTest` (new, 3 tests) drives a Basic-auth in-process mirror through both `MavenArtifactDownloader` and `MavenBuildTool`, including a wrong-password failure. `MavenSettingsContext.reset()` added as a test seam; it disappears with W5.
- Suite: 299 tests, 0 failures, 58 pre-existing skips.
- Cluster E2E (minikube `test`, provider image with the change, identity `role: maven`): book-server analysis in `full` mode loaded `/shared/creds/maven/settings.xml`, resolved 37 dependencies through an authenticating mirror (166 authorized requests during the task), task `Succeeded`. Verified in `javanative.log`: `Loaded Maven settings from /shared/creds/maven/settings.xml`, `Maven CA certificate file … is empty; no custom truststore configured`, `Resolved 37 dependencies`.

**Remaining.** None. `tackle-testapp-with-deps` (2 EXPLAINED), `-package-filter` (1) and `-binary` (1) pass
through the hub in run 47375005864.

---

## W2 — Green safety net (R11, High)

**Provenance.** `gh run view 47024919392 -R jmle/windup-modern`: the CLI differential failed with `manifest unknown` for the old pinned kantra digest (fixed in `c4e245a` by pinning `quay.io/konveyor/kantra:v0.11.1`, never run since). `gh run view 47030527216`: hub differential reports `UNEXPLAINED` on `tackle-testapp-*` and `unable to init: Failed to download Maven artifact: …/shared/bin`. `konveyor-ecosystem/java-analyzer-provider` has no workflow runs. `testing/koncur_triage.py` now compares builtin rules by default (opt-out `--skip-builtin`), so new builtin divergences may appear.

**Change.**
1. Push `main` to `jmle/windup-modern` and dispatch `koncur-differential.yaml` and `koncur-hub-e2e.yaml`. Fix what breaks.
   - Both workflows now use real selection (`javaProvider: native` / `extensions: [javanative]` + `feature_java_native_provider`). They depend on the kantra and koncur branches above being built from source, **not** released images. Edit the workflows to build kantra from `jmle/kantra@feature-java-native-provider` and koncur from `jmle/koncur@feature-java-provider-selection`, and to install the operator from `jmle/operator@feature-java-native-provider` (koncur `make hub-install` takes `OPERATOR_REF`; check its Makefile).
2. Triage new builtin-rule divergences into `testing/koncur-parity-ledger.yaml` with `classification` and evidence. Do not blanket-accept: a builtin difference means the provider returned a different `builtinConfig` location or path layout.
3. Add `acmeair-webapp` (binary WAR) to the kantra run with `forceLocal: false` (container mode), so binary + builtin is covered on both paths.
4. Enable the same workflows on `konveyor-ecosystem/java-analyzer-provider` once green on the fork.

**What was done.**
- Both workflows now build the artifacts under test from the branches: kantra binary from `jmle/kantra@feature-java-native-provider` (`RUNNER_IMG` pinned to `kantra:v0.11.1` so container mode still extracts the pinned rulesets), koncur from `jmle/koncur@feature-java-provider-selection`.
- The branch operator cannot be published as an OLM index (`make hub-install` fetches `konveyor/tackle2-operator/<ref>` and an index tag). The hub job keeps the released OLM install and applies `.github/ci/javanative-extension.yaml` directly: the operator template's CR with the local provider image, provider name `java`, and a never-matching selector. Operator-side flag → CR creation remains covered by the local cluster run; when the operator lands in an index, switch this back to `feature_java_native_provider: true`.
- CLI container mode covers binary input already: koncur passes `--run-local=false`, and kantra mounts the input directory read-write (`%s:%s:z`), so `java-project` beside the WAR is writable. `acmeair-webapp` runs on both paths.
- koncur gap fixed on the branch: `koncur generate` did not apply the "Maven coordinates are not supported for kantra" skip that `koncur run` has, so the CLI run reported a bogus failure for `tackle-testapp-binary` and left a stale golden for triage. Commit `8c038ed` applies the same skip in generate; the hub path still runs that test.
- First rerun found a **regression from W1**: `MavenBuildTool.buildRemoteRepos` lost its unconditional Central entry, so a pom that declares its own `<repository>` (tackle-testapp-public) resolved only against it. BOM imports (jackson-bom, spring-data-bom) failed, version-less dependencies were skipped, and `tackle-testapp-*` diverged. Fixed, with a regression test (`declaredRepositoryDoesNotReplaceCentral`).
- Ledger: `tackle-testapp-configuration-utils-module` accepted as benign baseline drift. `tackle-testapp-public@ci-2024` ships a `configuration-utils` module that the committed goldens predate (they contain no incident for any `configuration-utils` path, including its pom.xml). Regenerating the goldens at the pinned tag removes it.
- Gates pass `--allow-known`, so ledger-tracked `java-wrong` entries (tomcat-legacy, awaiting W8) do not fail the run; untracked divergences still fail.
- Hub run 47358833088 exposed a second parity bug: binary input (acmeair-webapp WAR) decompiled and indexed every dependency jar from WEB-INF/lib, so 1362 third-party classes became `java.referenced` incidents. The Go provider matches only the decompiled archive; dependency jars are now identified and reported through `GetDependencies` but not indexed. See `WorkspaceContext.indexArchive`.

**Acceptance.** Both differential workflows green for 10 consecutive nightly runs, including `tackle-testapp-*` and `acmeair-webapp`, with builtin rules compared.

**Status 2026-12-04.** Both differentials green.
- CLI run 47367794989 (commit cfc573c): triage exit 0; every divergence EXPLAINED (daytrader 13,
  seam-booking 278, tackle-testapp-package-filter 1, tackle-testapp-with-deps 2); `tackle-testapp-binary`
  skipped for kantra; `acmeair-webapp` clean.
- Hub run 47375005864 (commit b71d758): 14 tests, 0 UNEXPLAINED / 0 PENDING / 0 KNOWN_BUG; EXPLAINED
  daytrader 13, seam-booking 278, petclinic 6 (benign/excluded), tackle-testapp-binary 1,
  -package-filter 1, -with-deps 2.
- Ecosystem repo `konveyor-ecosystem/java-analyzer-provider` synced to `a841aea`, now `1c608ee`
  (2026-12-04). **Unit Tests green** twice, **Gradle Tests green** (7.6.4 and 9.0.0), **CLI differential
  green** on the ecosystem repo (run 47386094501, triage exit 0, same EXPLAINED set) and the **hub
  differential green** there too (run 47386761511: 14 tests, 0 UNEXPLAINED / 0 PENDING / 0 KNOWN_BUG).
  Schedules are active on that main, so the nightly streak starts from here. The push also exposed that Maven's decryption
  semantics matter on hosted runners: their ambient `~/.m2/settings.xml` carries an encrypted `github`
  server with no `settings-security.xml`; failing Init broke all 14 Init tests until the warn-and-drop
  fix (`a841aea`).
- **Image build fails at `Push To Quay`**: the reusable release-tools workflow needs
  `QUAY_PUBLISH_ROBOT`/`QUAY_PUBLISH_TOKEN`, and the ecosystem repo has no repository secrets. Owner
  action: configure the Quay robot (or org-level secrets) for `quay.io/konveyor/java-native-provider`.
- Maven Central flaked twice on `os-maven-plugin` descriptor resolution (hub differential, Gradle 9
  job). The differentials and the Gradle gate now retry `mvn` three times (`1c608ee`).
- Still open by definition: **10 consecutive nightly runs** (schedules are active on the synced main).

**Depends on** W1 for the `tackle-testapp-*` part.

---

## W3 — Init timeout and async indexing (R3, High)

**Provenance.** `JavaProviderService.init` calls `ctx.index()` (line ~94) synchronously before replying. analyzer-lsp `core/analyzer.go:194` applies `timeout := 8 * time.Minute` to provider init (overridable via `providerInitTimeout`). The largest app proven in-cluster is seam-booking (18 files); no measurement exists for large repos.

**Change.**
1. Measure first. Add a JMH-free timing harness (or reuse `nightly-benchmarks.yaml` / `testing/PERFORMANCE.md` procedures) and record `Init` wall time and peak heap for: `openmrs` (koncur `tests/openmrs`, `migtools/openmrs-core#koncur-ci-2026`), `daytrader`, `coolstore`. Write the numbers into `testing/PERFORMANCE.md`.
2. If any app exceeds ~50% of the 8-minute budget, return from `Init` after source-file discovery and do symbol indexing in the background. Make `evaluate`/`getDependencies` block on a per-workspace future (`WorkspaceContext` already uses `depResolutionFuture` for dependencies; follow the same pattern). Report progress through `streamPrepareProgress` (currently a stub at `JavaProviderService` ~line 232) if the engine consumes it; check `analyzer-lsp/provider/grpc` for the client side before implementing.
3. Never return partial results: evaluation must wait for indexing to finish, with its own timeout and a clear error.

**Measured 2026-12-04.** `openmrs-core@koncur-ci-2026` (1257 Java files): source-only, container mode,
`Init` → `Workspace 1 indexed: 230205 symbols` = **2.5 s** (15:53:05.028 → 15:53:07.526), whole
kantra analysis 90 s wall. `coolstore@ci-2024` (30 Java files): **1.5 s** (16:00:19.917 → 16:00:21.445,
1615 symbols). `sample.daytrader7@ci-oct2025` (108 Java files): **0.65 s** (16:08:33.766 →
16:08:34.416, 13390 symbols), whole analysis 15 s. All three are ≤0.5 % of the 8-minute init budget, so
synchronous indexing is not the expected failure mode. Heap bound: with `-Xmx384m` the same openmrs
run still indexes 230205 symbols and completes (94 s wall), so source-only peak live heap fits 384 MB;
full mode with dependency decompilation is a separate, unmeasured case.

**Acceptance.** Recorded Init times for the three apps (done above). Async indexing is not implemented
because every measured app is far inside the budget; if that changes, follow step 2 and gate it with the
unit test plus the koncur openmrs hub run described there.

---

## W4 — JVM sizing (R4, High)

Status: **done 2026-12-04** for the image/operator/kantra plumbing. Open: choose the final
request/limit pair once full-mode heap is measured (W8 corpus).

**Provenance.** `Dockerfile.kantra:47`: `exec java -XX:+UseZGC -XX:+ZGenerational -jar …`, no heap flags. Operator template `operator/roles/tackle/templates/customresource-extension-java-native.yml.j2` sets a 2.5Gi limit / 1.5Gi request and passes no JVM options. With no `-Xmx`, the JVM defaults to 25% of the container limit (JDK `MaxRAMPercentage` default; not measured here). Hub-captured `settings.yaml` contains no `jvmMaxMem`.

**Change.**
1. Add `-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError` to the wrapper in `Dockerfile.kantra`, and to `Dockerfile`.
2. Let operators override: in the operator template add an env var `JAVA_TOOL_OPTIONS` defaulting to empty, wired from a new default `provider_java_native_jvm_options`. Document it.
3. kantra containerless already passes `-Xmx` from `JVM_MAX_MEM` (`kantra/pkg/provider/env_local.go` `startNativeProvider`). Verify it, and add `-XX:+ExitOnOutOfMemoryError` there too.
4. Use the W3 peak-heap numbers to set the default request/limit in `operator/roles/tackle/defaults/main.yml` (`provider_java_native_container_*`).

**What was done.**
- `Dockerfile.kantra` and `Dockerfile` set `ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75
  -XX:+ExitOnOutOfMemoryError"`. The wrapper keeps only the ZGC flags, so Kubernetes env replaces the
  heap defaults cleanly.
- Operator: `provider_java_native_jvm_options` (same default) and a `JAVA_TOOL_OPTIONS` env on the
  javanative Extension CR, so a Tackle CR can override it.
- kantra containerless adds `-XX:+ExitOnOutOfMemoryError` next to the `JVM_MAX_MEM` `-Xmx`.
- Evidence: `podman run --memory=2g … java -XX:+PrintFlagsFinal -version` reports
  `MaxHeapSize = 1610612736` (75 %), `MaxRAMPercentage = 75`, `ExitOnOutOfMemoryError = true`, all
  sourced from the environment. openmrs (230k symbols) completes under `-Xmx384m`.

**Acceptance.** In a running provider pod, `jcmd 1 VM.flags` (or the startup log) shows the expected max heap. `openmrs` analysis completes without OOM under the default limits. (Flag verification done outside the pod; pod-level check lands with the next cluster run.)

---

## W5 — Process-global mutable state (R9, Medium)

Status: **done 2026-12-09** (commit 094c20e).

**Provenance.** `MavenSettingsContext.java:56` `private static volatile MavenSettingsContext INSTANCE`, replaced on every `Init` (`:234`). `JavaProviderService.configureProxy` and `configureMavenSettings` call `System.setProperty` for `http(s).proxy*`, `maven.repo.local`, `maven.offline`, `javax.net.ssl.trustStore`. `MavenSettingsContext.configureInsecureTls` sets the JVM-wide default `SSLSocketFactory` and `HostnameVerifier`. `src/test/java/io/konveyor/provider/WorkspaceConcurrencyTest.java` already runs multiple workspaces concurrently in one process, so cross-workspace leakage is reachable.

**Change.**
1. Make settings per-workspace: build a `MavenSettingsContext` in `init`, store it on `WorkspaceContext`, and pass it to `MavenBuildTool`, `DependencyResolver`, `MavenArtifactDownloader` and `GradleBuildTool` (constructor or method parameter). Delete the static `INSTANCE` and `getInstance()`.
2. Stop mutating JVM-global properties for per-workspace values. `maven.repo.local` and `maven.offline` become fields on the per-workspace context; the `System.getProperty("maven.repo.local")` reads in `MavenBuildTool.getLocalRepoPath`, `DependencyResolver` and `MavenArtifactDownloader` read from it instead. CA trust: give Aether a per-session SSL context (`aether.connector.https.cipherSuites` is not enough; use the transporter's `SSLContext` hook, or the `aether.transport.http.*` config keys of resolver 1.9.x) instead of `javax.net.ssl.trustStore`. Insecure mode must not touch `HttpsURLConnection` defaults.
3. Proxy: pass the gRPC `Config.proxy` into the per-workspace Aether `ProxySelector`; keep `System.setProperty` only for Gradle subprocesses, via their environment (`GRADLE_OPTS`), not the provider JVM.

**Refactor sketch** (written after W1 landed, so the shape matches the current code):
1. `MavenSettingsContext`: drop `INSTANCE`, `getInstance()` and `reset()`; keep `initialize(...)` as a factory
   returning a fresh instance. Add instance accessors `getLocalRepoPath()` and `isOffline()` reading the
   parsed settings (cacheDir wins, then `localRepository`), so callers stop reading system properties.
2. `WorkspaceContext` owns the instance (`settings` field, built in the constructor after `configureProxy`
   data is available) and passes it explicitly: `MavenBuildTool(settings)`, `DependencyResolver(settings)`,
   `MavenArtifactDownloader(settings)`, `GradleBuildTool(settings, gradleEnv)`.
3. remove per-workspace `System.setProperty` calls: `maven.repo.local`, `maven.offline`, `http(s).proxy*`,
   `http.nonProxyHosts`. Proxy for Aether comes from the gRPC `Config.proxy` merged into the context's
   `DefaultProxySelector`; Gradle gets it through `getGradleEnvironment()`.
4. TLS: keep the CA truststore process-wide but *refuse* a second workspace that asks for a different CA
   (log and fail `Init` with "provider already initialized with a different Maven CA"); this keeps the
   global `javax.net.ssl.trustStore` but makes the assumption explicit. Insecure mode likewise applies
   process-wide and must be identical across workspaces. Document that in the class javadoc.
5. Tests: seed `WorkspaceConcurrencyTest` with two workspaces whose settings point at two in-process
   mirrors; each must resolve only its own artifact and record its own cache dir. Assert no
   `System.setProperty` remains in `buildtool/` or `JavaProviderService`.

**What was done (2026-12-09, commit 094c20e; CI on the ecosystem repo: Gradle Tests green,
Unit Tests green on retry — the first run hit Maven Central 429 rate limiting, same flake class as
the earlier os-maven-plugin one).**
- `MavenSettingsContext` is per-workspace: `initialize(...)` is a plain factory (no `INSTANCE`, no
  `getInstance()`, no `reset()`), and every consumer takes it by constructor — `MavenBuildTool`,
  `DependencyResolver`, `MavenArtifactDownloader`, `GradleBuildTool`, `BuildToolDetector.detect(...)`.
  `WorkspaceContext` owns the instance; `JavaProviderService.init` builds it from the gRPC config and
  passes it to the `mvn://` downloader before constructing the workspace.
- No per-workspace `System.setProperty` remains in `buildtool/` or `JavaProviderService` (verified by
  grep): `maven.repo.local`/`maven.offline` became `getLocalRepoPath()`/`isOffline()` on the context;
  the `http(s).proxy*` JVM properties are gone — the gRPC proxy feeds the per-workspace Aether
  `DefaultProxySelector`, and Gradle subprocesses get proxy/CA through `getGradleEnvironment()` and the
  generated global settings (subprocess-only, unchanged).
- TLS stays process-wide by design, now explicit: `initializeTls` installs the truststore/insecure mode
  once and fails a later workspace asking for a *different* CA bundle or the opposite insecure flag
  ("refusing to change TLS underneath it"). Enabling insecure when nothing was configured is allowed,
  matching one-identity-per-process reality. Documented in the class javadoc.
- Tests: new `WorkspaceMavenSettingsIsolationTest` (two concurrent workspaces, own mirrors and local
  repos, each resolves only through its own) and `testSecondWorkspaceWithDifferentCaFails` (TLS
  contract). Existing suites moved to constructor injection; 302 tests, 0 failures.

---

## W6 — Loud failures for missing or empty assets (R6, Medium)

Status: **done 2026-12-09.**

**Provenance.** `buildtool/DependencyLabeler.java:34-49` logs `Loaded {} open-source label patterns` and continues on zero patterns or `IOException`. `buildtool/MavenShaIndex.java:36` logs at DEBUG when the index file is missing. The "Loaded 0" seen on the cluster was caused by a stub test image with an empty file, but the silent-continue behavior is real: an empty or missing index changes dependency labels and binary artifact identification without any error.

**Change.**
1. If `depOpenSourceLabelsFile` or `mavenIndexPath` is **configured** and the file is missing, unreadable or yields zero entries, log at WARN with the path and the consequence ("dependency labels disabled; known-library scoping will not apply").
2. Add a provider-specific config key `strictAssets` (default `false`). When `true`, the same conditions fail `Init`. Set it to `true` in the operator template and in kantra's `GetConfig` for native, so product deployments fail loudly.
3. Document both keys in `README.md`.

**What was done.**
- New `buildtool/AssetValidation`: one check per configured asset — exists, readable, at least one
  non-comment line — returning a name/path/problem. `enforce` WARNs with the consequence
  (labels disabled / binary JARs unidentified) and, when `strictAssets=true`, throws an
  `IOException` naming every failed file.
- `WorkspaceContext` validates `depOpenSourceLabelsFile` and `mavenIndexPath` in its constructor, so
  the check runs at `Init`. `mavenIndexPath` mirrors `mavenIndexFileFrom`: a configured directory
  resolves to its `maven-index.txt`. Unconfigured assets never fail.
- `strictAssets: true` is set in the operator's `javanative` Extension CR template and in kantra's
  `GetConfig` for native (both modes); default remains `false` for bare-image use.
- README documents all provider-specific config keys including `strictAssets`.

**Acceptance.** Unit tests for: missing file (WARN, continue), empty file (WARN, continue), both with
`strictAssets=true` (Init fails with a message naming the file) — `StrictAssetsTest` (7 tests), plus
kantra's native-mode config test asserts `strictAssets: true`. Full suite: 309 tests, 0 failures.

---

## W7 — Binary input paths after removing the `/tmp` fallback (R10, Medium)

Status: **done 2026-12-10.**

**Provenance.** Commit `c4e245a` changed `WorkspaceContext.indexArchive` to throw if `dirname(binary)/java-project` can't be created, instead of decompiling into `/tmp` (where the builtin provider can't see it). Verified only on the hub path (`/shared/bin`, writable).

**Change.** Verify, don't redesign:
1. kantra container mode with a WAR: `kantra analyze --input <dir>/app.war --java-provider=native --run-local=false`. kantra mounts the input's parent; check it's writable from the provider container (`kantra/pkg/provider/env_container.go` volume setup).
2. kantra containerless with a WAR in a read-only directory: expect a clear `Init` error. If that's a realistic user case, have kantra copy the binary to a temp work dir before analysis (as the Go flow effectively does with `cleanExplodedBin`) rather than reintroducing the `/tmp` fallback.
3. `mvn://` input in the hub (`@/shared/bin` destination) and in kantra.

**Acceptance.** Recorded results for all three cases in `testing/BASELINE_COMPARISONS.md`. Builtin rules fire on decompiled `web.xml` (e.g. `javax-to-jakarta-servlet-00130` for acmeair) in each successful case.

**What was done** (full table in `testing/BASELINE_COMPARISONS.md` § W7):
- **1 (kantra container, WAR): pass.** `javax-to-jakarta-servlet-00130` + `windup-discover-web-configuration`
  fired on the decompiled `web.xml` under `/opt/input/source/java-project/`; kantra's input-parent
  volume is writable from the provider container as coded.
- **2 (containerless, read-only binary dir): fails with the intended clear Init error**
  ("cannot decompile binary …: cannot create directory …/java-project"). Left as fail-fast: the Go
  provider has the same constraint (`binary_resolver.ResolveSources` writes into `filepath.Dir(location)`
  with no fallback), so a native-only copy would create a parity gap; a kantra-level copy for both
  providers is upstream kantra work. Writable-dir control case passes with identical incidents.
- **3 (hub `mvn://` with `@/shared/bin`): pass.** derby 10.14.2.0 downloaded, decompiled
  (249 039 symbols), builtin `discover-java-files` (`builtin.file`) fired 1438× on
  `/shared/bin/java-project` files. kantra rejects `mvn://` input at validation (`os.Stat`) for the
  Go flow too — pre-existing upstream behavior, out of scope.
- Side finding: the same derby run OOM'd on the pre-W4 image (default ~512 Mi heap) and passed on
  the W4-sized image — live confirmation of W4's `MaxRAMPercentage=75` being required for large
  binary artifacts.

---

## W8 — Build-tool edge cases (R5, High)

Status: **done 2026-12-10.**

**Provenance.** `TEST_PLAN.md` exit criteria list pending items: full-mode corpus, `mvn://`, Java 8/17/21 bytecode, Gradle compatibility matrix (MTA-8159). Ledger entries `tomcat-legacy-bom-transitive-deps` and `tomcat-legacy-dep-pom-line-numbers` are `fixed-pending-ci` (blocked on a private Azure repo). Under-resolved dependencies silently reduce `java.dependency` findings.

**Change.**
1. Build a dependency-graph oracle test: for each corpus app with a Maven build, compare the native resolved set (`GetDependencies`) against `mvn dependency:list -DincludeScope=runtime` run in a container. Report missing and extra GAVs. Do the same for Gradle with `gradle dependencies --configuration runtimeClasspath`.
2. Corpus: koncur Java tests plus the Gradle apps listed in the `windup-modern-notes` skill (`gradle4-example` … `gradle9-example`, `native-samples` for Kotlin-DSL). Corpus path is `~/Dev/redhat/40SampleApps` on the old Linux machine; on this Mac it must be re-located (removable drive `/Volumes/Yoda/...`; search there) or recreated from public repos.
3. For tomcat-legacy: replicate the private Azure repo with a local mirror of the required artifacts (the same approach as koncur `local-maven-resources`) so the `fixed-pending-ci` entries can be closed.

**Acceptance.** Oracle report committed under `testing/` with zero missing direct dependencies and documented reasons for any missing transitive ones. Both tomcat-legacy ledger entries move to `fixed`.

**What was done.**
- **Oracle harness**: `testing/dependency_oracle.py` + `testing/dependency_oracle_report.md`; curated
  11-app corpus (daytrader7, spring-petclinic, tutorials, gradle4/5/8/9, gradle-multi-project,
  native-samples KTS, tackle-testapp-gradle-8.6/9.0.0) rather than all ~200 40SampleApps entries —
  resolution correctness needs edge-case coverage, not volume, and differential runs supply the
  statistical backstop nightly. Native resolution via a test-source `DependencyDump` entry point;
  truth via `gradle dependencies --configuration runtimeClasspath` / `mvn dependency:tree
  -Dscope=runtime`, engine chosen to match the native detector.
- **Real bug found and fixed (R5's whole point)**: `GradleBuildTool` resolved only
  `compileClasspath`, so `runtimeOnly` dependencies never reached `java.dependency` evaluation
  (spring-petclinic: actuator subtree + webjars = 2 direct + 17 transitive missing). Go resolves
  compile+runtime; now we do too, with GAV dedup keeping compile first. Regression test:
  `GradleResolutionTest.resolvesRuntimeOnlyDependencies` (skips without a local gradle, same as
  its siblings; behavior proven live on the corpus).
- **Final result: 0 missing direct, 0 missing transitive, 0 version conflicts, 0 harness failures
  across all 11 apps.** Extras are scope-overcoverage in the *truth* (provided/test-scope deps
  the native provider reports in line with Maven/Go); version-selection differences in an
  intermediate run were truth-parser artifacts — the native provider reports Gradle's *selected*
  versions, confirmed via `dependencyInsight`.
- **tomcat-legacy ledger entries closed**: both flipped `fixed-pending-ci`→`fixed` after a local
  E2E with the private Azure repo mirrored from koncur's committed `local-maven-resources`
  (settings map repo id `demo-config` to the mirror). micrometer-core transitively present, all
  four golden pom.xml lines exact (86/96/76/91), `koncur_triage.py` rc=0. Koncur PR
  (feature-java-provider-selection `68ac2b4`): test marked `requireMavenSettings: true` so
  SKIP_MAVEN runs skip it instead of running broken, and both differential/e2e workflow settings
  now mirror `demo-config` so settings runs exercise it correctly.

---

## W9 — Observability and rollback (R7, R8, Medium)

Status: **done 2026-12-11** (cluster rollback verification below).

**Provenance.** Which provider produced an analysis is only discoverable from task `extensions` plus attached logs/`pod.yaml`. Rules bind to provider name `java`, so incidents carry no provider identity. Switching provider changes incident sets and line numbers (ledger `go-wrong` entries; `LOCATION_DIFFERENCES.md`).

**Change.**
1. Log provider identity at INFO on startup in `JavaProviderMain`: implementation name, version (from the jar manifest `Implementation-Version`; add it via the shade/jar plugin in `pom.xml`) and git commit.
2. Return the same identity from the `Capabilities` RPC? Only if analyzer-lsp exposes it to the addon; check `analyzer-lsp/provider/grpc` first. Otherwise leave it at the log.
3. Write a rollback runbook section in `README.md`: set `feature_java_native_provider: false` → operator deletes the `javanative` Extension CR → new analyses use `java`. Verify on the minikube cluster that a task already queued with `extensions: ["javanative"]` fails with a clear hub error after the CR is gone, and that existing analyses stay readable.
4. Write a short "expected result changes" note in `README.md` for users moving from JDTLS: annotation matches in source-only mode increase (seam-booking: 158 → 436 incidents), false-positive type matches on `ANNOTATION`-located rules decrease (daytrader `ee-to-quarkus-00020`: 49 → 36), decompiled line numbers differ.

**Acceptance.** Startup log line present in a hub task's `javanative.log`. Rollback steps executed on the cluster with results recorded in the runbook.

**What was done.**
- **Identity**: jar manifest carries `Implementation-Title`/`Implementation-Version`/`-Vendor` via the
  shade plugin (`${project.version} (commit ${git.commit.id.abbrev})`). The commit comes from the
  `GIT_COMMIT` build arg (differential/e2e workflows pass `$(git rev-parse --short HEAD)`; the
  reusable image-build workflow passes `github.sha` through release-tools' `extra-args`); builds
  without it print `(commit unknown)`. `JavaProviderMain` logs
  `Java provider: <title> version: <version>` at INFO on startup — verified in the container image.
  A jgit-based plugin was tried and dropped: it silently yields `unknown` on this filesystem
  (virtiofs/jgit incompatibility), and the build-arg route is deterministic everywhere.
- **Capabilities RPC**: left at the log line, per plan's condition — the RPC carries only
  `name` + `templateContext` (provider/internal/grpc/library.proto), analyzer-lsp's
  `grpcProvider.Capabilities()` forwards names only, and the addon consumes no identity from it.
- **Rollback runbook + expected-changes note** in README (sections "Rollback runbook" and
  "Expected result changes vs JDTLS"; all figures verified against the ledger/plan records).
  Rollback executed live on minikube: flag off → operator deleted the `javanative` Extension CR
  (~15 s); a task submitted *while the flag was on* but not yet started failed on dispatch with
  `Extension: 'javanative' not-found`; a task submitted *after* the flip ran with `provider=java`
  (JDTLS); pre-rollback analyses (insights endpoints) stayed readable throughout.
- **Side fix (real, caught by W9's own image build)**: the re-pulled ubi9/openjdk-17-runtime base
  (17.0.21.1, 2026-12-02) rejects `-XX:+ZGenerational` — both Dockerfiles would have produced
  non-starting images on the next official build. Dropped the flag, kept `-XX:+UseZGC`, verified
  the JVM starts in the rebuilt image.

---

## W10 — Insecure TLS end-to-end proof (R2, Low)

Status: **done 2026-12-11.**

**Provenance.** Initially suspected to be a no-op; **retracted**. `strings` on `maven-resolver-transport-http-1.9.22.jar` shows the transport reads `aether.connector.https.securityMode` with value `insecure`, which `MavenSettingsContext.applyToSession` sets. Only unproven end to end.

**Change.** Integration test with an in-process HTTPS Maven repo using a self-signed certificate (generate it in the test with `keytool` or BouncyCastle-free JDK APIs). Three cases: no flags (fails with a TLS error naming the host), `mavenCaFile` with the cert PEM (succeeds), `mavenInsecure=true` (succeeds). Run through `MavenArtifactDownloader` and `MavenBuildTool`. Do the Gradle variant if Gradle is available in the test container; otherwise document that it was not covered.

**Acceptance.** The test passes; it must fail if you comment out the `securityMode` line in `applyToSession`.

**What was done.**
- Three-case E2E (`InsecureTlsE2EPlainTest` / `...CaFileTest` / `...InsecureTest` over a shared
  `InsecureTlsE2EBase`): in-process HTTPS Maven repo (JDK `HttpsServer`) with a keytool-generated
  self-signed cert (incl. SAN — modern JDK hostname verification rejects SAN-less certs), real
  `MavenArtifactDownloader` resolution. Plain → PKIX rejection with zero requests served;
  CaFile → download succeeds; insecure → download succeeds. Cases are separate classes and surefire
  runs `reuseForks=false` suite-wide (TLS state is process-wide per W5).
- **Mutation acceptance executed**: commenting out the `securityMode` line makes
  `insecureModeSucceeds` fail with the same PKIX rejection — the test is a genuine tripwire for it.
- **Two real bugs found and fixed** (the whole point of R2):
  1. `javax.net.ssl.trustStoreType` was never set: the truststore file is JKS but the JVM default
     on modern JDKs is pkcs12 — the custom CA was silently unparsed. (This alone would have broken
     every real CA-credential deployment.)
  2. Property timing is unreliable: resolver's HTTP transport snapshots
     `SSLConnectionSocketFactory.getSystemSocketFactory()` / `SSLSocketFactory.getDefault()` at
     first use, ignoring truststore properties set later. The context now builds an explicit
     `SSLContext` from the truststore and attaches it to every effective repository via the
     resolver's `ssl.context` authentication key (with a digest marker — an empty digest makes the
     resolver skip the repo's AuthenticationContext entirely).
- **Gradle variant**: not covered by an E2E in-container (Gradle is not in the ubi9 image; Gradle
  tests run in CI with network fixtures). Gradle subprocesses receive the truststore via
  `JAVA_TOOL_OPTIONS`/`GRADLE_OPTS` (W1, property-level tested in MavenSettingsContextTest); the
  child JVM starts fresh, so the property-timing problem does not apply there.

**Depends on** W5 if W5 changes how TLS settings reach Aether; do W5 first or update this test with it.

---

## W11 — Downstream build and ownership (R12, Medium→High)

Status: **deferred 2026-12-11 — user decision: the downstream build method is TBD.** Not started;
revisit when the downstream build method (PNC vs Konflux, migtools fork, etc.) is chosen.

**Provenance.** No `konflux.Dockerfile` in this repo; `gh api repos/migtools/java-analyzer-provider` → 404. Every other MTA component has a `migtools/mta-*` fork and a Konflux build (see `~/Dev/redhat/konveyor-repo-map.md`).

**Change.** Not code-only; produce a proposal document, not an implementation:
1. List the build inputs needing hermetic/PNC builds: Eclipse JDT Core and its OSGi deps, Vineflower, Maven Resolver + `maven-*` artifacts, gRPC/protobuf, Gradle tooling (if any).
2. Draft a `konflux.Dockerfile` mirroring `Dockerfile.kantra`'s runtime stage, with the Maven index sourced as other MTA images do (check `mta-kantra` / `mta-java-analyzer-bundle` for the pattern).
3. Name an owner and a CVE-triage process. This needs a human decision; stop and ask.

**Acceptance.** Proposal in `docs/DOWNSTREAM_BUILD.md` with the dependency list and draft Dockerfile; ownership question raised to the user.

---

## Out of scope

- Running both Java providers in one analysis, or renaming the provider. Blocked by the fixed constraints above.
- Changing analyzer-lsp's 8-minute init timeout. Fix our init time instead (W3).
- Reintroducing the `/tmp` decompile fallback (W7 explains why).
- Editing koncur golden baselines. Divergences go in `testing/koncur-parity-ledger.yaml`.

## Definition of done for "default-ready"

All of: W1, W2, W3, W4, W5, W6, W7 accepted; W8 oracle report with zero missing direct dependencies; W9 runbook executed; W10 passing. W11 can trail as long as the ownership question has an answer.
