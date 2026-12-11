# Java Analyzer Provider

A **native Java analysis provider for Konveyor**, implementing the `analyzer-lsp`
`ProviderService` gRPC contract. It replaces the Go external provider + JDTLS tandem with a single
JVM that embeds the Java tooling it needs as **libraries**:

- **Eclipse JDT Core** — AST parsing and symbol indexing (no JDTLS language server)
- **Vineflower** — decompilation of binary inputs (JAR/WAR/EAR)
- **Maven Resolver (Aether)** — in-process dependency resolution (no shelling out to `mvn`)

The result is one process instead of three, matching logic we own and can test directly, and a
smaller, more stable footprint. See [`CASE_FOR_JAVA_PROVIDER.md`](CASE_FOR_JAVA_PROVIDER.md) for the
full rationale (and `slides/` for the deck).

## What it does

Speaks the Konveyor `ProviderService` gRPC API (`src/main/proto/library.proto`):

- `Init` / `Stop` — per-workspace lifecycle (directory, binary archive, or `mvn://` input)
- `Evaluate` — the `referenced` (symbol/location matching) and `dependency` capabilities
- `GetDependencies` / `GetDependenciesDAG`, plus code-snippet and dependency-location services

## Build & run

```bash
mvn package                 # builds the shaded fat JAR
java -jar target/*.jar --port=<port>   # entry point: io.konveyor.provider.JavaProviderMain
```

A container image for use with kantra / Tackle Hub is built from `Dockerfile.kantra`.

## Testing & validation

Correctness is established by **differential testing against the reference Go provider's output**,
not by asserting equality blindly. See [`TEST_PLAN.md`](TEST_PLAN.md) and
[`testing/DIFFERENTIAL_HARNESS.md`](testing/DIFFERENTIAL_HARNESS.md).

| Layer | What | When |
|---|---|---|
| **Unit** | JUnit (symbol index, BOM resolution, dependency-location RPC, gRPC contract + error paths, binary WAR/EAR analysis, …) + the triage-harness tests | per PR (`.github/workflows/unit-tests.yaml`) |
| **Gradle** | Real Gradle dependency resolution + source download, **Groovy and Kotlin-DSL**, across Gradle 7.6 (pre-9) and 9.x | per PR (`gradle-tests.yaml`) |
| **Differential (CLI)** | Run the provider vs **vanilla koncur `main`**, diff each result against the Go golden, classify via the parity ledger | nightly + manual, **gating** (`koncur-differential.yaml`) |
| **Differential (Hub)** | Same, but through **Tackle Hub in-cluster** (the production path) | nightly + manual, **gating** (`koncur-hub-e2e.yaml`) |
| **Perf + soak** | Symbol-index perf **regression gate** + long-lived-server soak/leak checks | nightly + manual (`nightly-benchmarks.yaml`) |

How the differential works (`testing/koncur_triage.py`):

1. Run the new provider against koncur `main` and regenerate per-test output.
2. Diff vs the committed Go golden, with a comparator that is **base-dir-, decompiler-line-, and
   ruleset-version-aware** so environmental noise isn't mistaken for a regression, and that compares
   **Java-provider incidents** (tags are engine-derived and excluded).
3. Classify each difference against [`testing/koncur-parity-ledger.yaml`](testing/koncur-parity-ledger.yaml):
   `go-wrong` / benign (accepted) → **explained**; `java-wrong` → known bug; anything else →
   **fails the gate**.

**Current status:** across all Java sample apps, on both the CLI and Tackle Hub paths, the provider
produces **0 unexplained differences and 0 regressions** — every difference is a documented Go-provider
bug (over-/under-matching) or benign. Non-functional hardening (perf regression gate, soak/leak,
resilience & security) and build-tool parity (Maven + Gradle Groovy/Kotlin-DSL + source download,
binary WAR/EAR) are also done and gated. Remaining work is compatibility-matrix breadth (full-mode,
`mvn://`, Java 8/17/21 bytecode) and the parity-ledger sign-off; see `TEST_PLAN.md` exit criteria.

## Provider configuration

The provider reads settings through the gRPC `Config.providerSpecificConfig` map. Keys the hub and
kantra set:

| Key | Meaning |
|---|---|
| `mavenSettingsFile` / `mavenCaFile` / `mavenInsecure` | Maven credentials, custom CA and TLS mode (see W1 in `RISK_MITIGATION_PLAN.md`) |
| `mavenCacheDir` | Local Maven repository for this workspace |
| `mavenIndexPath` | Maven SHA-1 index for binary-JAR identification. kantra passes the install **directory**; the `maven-index.txt` inside it is used |
| `depOpenSourceLabelsFile` | Open-source label patterns for dependency classification |
| `strictAssets` | When `true`, a configured `mavenIndexPath` or `depOpenSourceLabelsFile` that is missing, unreadable or empty **fails Init** instead of degrading silently. The operator's `javanative` Extension CR and kantra's `--java-provider=native` set it to `true`; with it unset (default) the provider logs a WARN naming the file and the consequence and continues |

## Provider identity

Every provider log starts with a line identifying the build:

```
[main] INFO io.konveyor.provider.JavaProviderMain - Java provider: konveyor java-analyzer-provider version: 1.0.0-SNAPSHOT (commit 87b5312)
```

The version comes from the jar manifest (`Implementation-Title`/`Implementation-Version`). Container
builds stamp the commit through the `GIT_COMMIT` build arg (`--build-arg GIT_COMMIT=$(git rev-parse
--short HEAD)`); builds without it fall back to `commit unknown` gracefully.

## Rollback runbook

To switch a Tackle hub deployment back to the JDTLS Java provider:

1. On the Tackle CR, set `spec.feature_java_native_provider: false`:
   `kubectl patch tackle tackle -n konveyor-tackle --type merge -p '{"spec":{"feature_java_native_provider":false}}'`
2. The operator reconciles and **deletes the `javanative` Extension CR** (takes well under a
   minute; verify with `kubectl get extension -n konveyor-tackle` — `javanative` disappears from
   the list; `java` remains and serves all Java analysis).
3. New analyses submitted after this point select `java` (JDTLS). Tasks submitted while the feature
   was on that have **not started yet** keep `extensions: ["javanative"]` in their task record,
   and when the hub dispatches them they fail immediately with
   `Extension: 'javanative' not-found` on the task record — clear, correct, and safe. Cancel and
   resubmit such a task; re-submission re-selects providers and picks `java`. (All of steps 1–3
   executed on a live minikube cluster, 2026-12-11.)
4. **Analyses produced before the rollback stay readable** — issues/insights are rows in the hub
   database tied to the analysis, not to the running provider; only the provider logs referenced
   in the task attachments go away with the pod. Verified on a live cluster (minikube): analysis
   `insights` endpoints keep serving after the Extension CR is deleted.
5. To re-enable: set the flag back to `true`; the operator recreates the `javanative` Extension CR
   from its template.

## Expected result changes vs JDTLS

Moving an application from the JDTLS provider to this one changes reported results in ways that
are not regressions — the two engines match rules at different strictness. Numbers below are
measured (koncur differential, 2026-12):

| Change | Direction | Example |
|---|---|---|
| `ANNOTATION`-located matches in source-only mode | up | seam-booking: 158 → 436 incidents (JDTLS misses some annotations in this mode) |
| False-positive type matches on `ANNOTATION` rules | down | daytrader `ee-to-quarkus-00020`: 49 → 36 |
| Decompiled (binary) line numbers | differ | decompiler output differs from JDTLS's; the differential gate compares decompiled incidents by count per file, not line |
| Gradle `runtimeOnly` dependencies (since the W8 fix) | up | previously missing from `java.dependency` evaluation |

See `testing/koncur-parity-ledger.yaml` for the tracked, explained instances.

## Repository docs

| Doc | Purpose |
|---|---|
| `CASE_FOR_JAVA_PROVIDER.md` + `slides/` | The case for switching (written + deck) |
| `TEST_PLAN.md` | Layered testing strategy + exit criteria |
| `testing/DIFFERENTIAL_HARNESS.md` | How the differential gate works |
| `testing/BASELINE_COMPARISONS.md` | Real-world sample-app runs + current koncur differential status |
| `testing/PERFORMANCE.md` | Perf / robustness procedures + measured baselines |
| `testing/koncur-parity-ledger.yaml` | Tracked record of every known provider-vs-Go difference |
| `LOCATION_DIFFERENCES.md` | Per-`location` matching behavior vs the Go provider |
| `RESOURCE_COMPARISON.md`, `OPTIMIZATIONS.md` | Footprint and performance analysis |
| `FAILING_TESTS.md` | Historical E2E snapshot (superseded by the ledger) |

## Contributing

Commits must be **DCO signed-off** (`git commit -s`); konveyor enforces this.
