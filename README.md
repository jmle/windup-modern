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
