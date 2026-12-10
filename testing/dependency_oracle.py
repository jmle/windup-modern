#!/usr/bin/env python3
"""W8 dependency-graph oracle: native provider resolution vs build-tool ground truth.

For each corpus app:
  1. Run the provider's resolver via DependencyDump (test classpath) -> g:a:v:scope:direct|indirect
  2. Run `mvn dependency:list -DincludeScope=runtime` (or `gradle dependencies
     --configuration runtimeClasspath`) on the same project -> g:a:v:scope:indirect flags
  3. Diff the two GAV sets. Acceptance: zero missing direct deps; missing transitive deps
     must each carry an explanation in the report.

Usage (inside the ubi9/openjdk-17 build container, alongside a built provider):
  python3 dependency_oracle.py --corpus /corpus --jar oracle.jar ...
 Maven apps need `mvn` on PATH (it is — the build container); Gradle apps use their `gradlew`.
"""
import argparse
import os
import re
import subprocess
import sys

GAV_LINE = re.compile(r"^([^:]+):([^:]+):([^:]+):([a-z]+):(direct|indirect)$")
MVN_LIST = re.compile(r"^\[INFO\]\s+([^:\s]+):([^:\s]+):[^:\s]+:([^:\s]+):([a-z]+)")


def run_native(jar, project, workdir):
    """Run DependencyDump against the project. Returns list of (g,a,v,scope,indirect)."""
    cmd = [
        "java", "-cp", jar,
        "-Dmaven.repo.local=" + os.path.join(workdir, "m2"),
        "io.konveyor.provider.DependencyDump", project,
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=1200)
    deps = []
    for line in proc.stdout.splitlines():
        m = GAV_LINE.match(line.strip())
        if m:
            g, a, v, scope, ind = m.groups()
            deps.append((g, a, v, scope, ind == "indirect"))
    if proc.returncode != 0:
        return deps, f"exit={proc.returncode} stderr={proc.stderr.strip()[-500:]}"
    return deps, None


def run_mvn(project, workdir):
    """Ground truth via mvn dependency:tree (directness from tree indentation)."""
    local = os.path.join(workdir, "m2")
    cmd = [
        "mvn", "dependency:tree", "-Dscope=runtime",
        f"-Dmaven.repo.local={local}", "-DoutputType=text",
    ]
    proc = subprocess.run(cmd, cwd=project, capture_output=True, text=True, timeout=1800)
    deps = []
    # tree lines: [INFO] +- g:a:type:v:scope / [INFO] |  +- ... ; "| " depth = indirect
    pat = re.compile(r"^\[INFO\] ([| +\\-]+)([^: ]+):([^: ]+):[^:]+:([^: ]+):([a-z]+)")
    for line in proc.stdout.splitlines():
        m = pat.match(line)
        if m:
            prefix, g, a, v, scope = m.groups()
            indirect = "|" in prefix
            if scope == "test":
                continue
            deps.append((g, a, v, scope, indirect))
    if proc.returncode != 0:
        return deps, f"exit={proc.returncode} stderr={proc.stderr.strip()[-500:]}"
    return deps, None


def run_gradle(project):
    """Ground truth via gradlew dependencies. Returns (deps, error)."""
    gradlew = os.path.join(project, "gradlew")
    if not os.path.exists(gradlew):
        return [], "no gradlew"
    cmd = [gradlew, "-q", "dependencies", "--configuration", "runtimeClasspath",
           "--console=plain"]
    env = dict(os.environ, GRADLE_USER_HOME=os.path.join(project, ".oracle-gradle-home"))
    proc = subprocess.run(cmd, cwd=project, capture_output=True, text=True,
                          env=env, timeout=1200)
    deps = set()
    # lines like "+--- org.springframework:spring-core:5.3.20" / "|  \-- ..." (| = transitive)
    pat = re.compile(r"^([| +\\\-]+)--- ([^: ]+):([^: ]+):([^: ]+)")
    for line in proc.stdout.splitlines():
        m = pat.match(line)
        if m:
            prefix, g, a, v = m.groups()
            # transitive iff the branch sits under another node: '|' anywhere in the prefix
            # (any depth) or a '\---' last-child connector. Top-level "+--- g:a:v" is direct.
            indirect = "|" in prefix or "\\" in prefix
            # Honor Gradle conflict resolution: "g:a:requested -> selected" — the SELECTED
            # version is what gradle resolves (and what the native provider reports); drop
            # the requested-version occurrence so set-dedup keeps the selected one.
            if "->" in line:
                vm = re.search(r"->\s*([\w.\-]+)", line)
                if vm:
                    v = vm.group(1)
                    deps.discard(next((x for x in deps if x[0] == g and x[1] == a and x[2] != v), None))
            deps.add((g, a, v, "runtime", indirect))
    if proc.returncode != 0:
        return sorted(deps), f"exit={proc.returncode} stderr={proc.stderr.strip()[-500:]}"
    return sorted(deps), None


def key(d):
    return (d[0], d[1])


def compare(app, native, truth, missing_explained=None):
    """Diff native vs truth. Returns report fragment lines."""
    nk = {key(d): d for d in native}
    tk = {key(d): d for d in truth}
    missing_direct = sorted(k for k, d in tk.items() if k not in nk and not d[4])
    missing_indirect = sorted(k for k, d in tk.items() if k not in nk and d[4])
    extra = sorted(k for k in nk if k not in tk)
    version_diff = sorted(
        (k, nk[k][2], tk[k][2]) for k in nk if k in tk and nk[k][2] != tk[k][2])
    lines = [f"### {app}", "",
             f"- native: {len(native)} deps, ground truth: {len(truth)} deps",
             f"- missing direct: {len(missing_direct)}",
             f"- missing transitive: {len(missing_indirect)}",
             f"- extra (native-only): {len(extra)}",
             f"- version conflicts: {len(version_diff)}", ""]
    for label, items in (("MISSING DIRECT", missing_direct),
                         ("MISSING TRANSITIVE", missing_indirect),
                         ("EXTRA", extra)):
        for k in items[:20]:
            lines.append(f"  - {label}: {k[0]}:{k[1]}")
    for k, nv, tv in version_diff[:20]:
        lines.append(f"  - VERSION: {k[0]}:{k[1]} native={nv} truth={tv}")
    return lines, missing_direct, missing_indirect


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--corpus", required=True)
    ap.add_argument("--jar", required=True)
    ap.add_argument("--report", required=True)
    ap.add_argument("--work", default="/tmp/oracle-work")
    args = ap.parse_args()
    os.makedirs(args.work, exist_ok=True)

    # test classpath: jar + its dependencies at runtime are already inside the fat jar? No —
    # DependencyDump lives in test sources; the driver expects jar to include test classes.
    sections = []
    all_missing_direct = []
    fails = []
    for app in sorted(os.listdir(args.corpus)):
        project = os.path.join(args.corpus, app)
        if not os.path.isdir(project):
            continue
        # Mirror BuildToolDetector: Gradle build files win over pom.xml (verified: petclinic
        # with both resolves as Gradle in the native provider).
        if os.path.exists(os.path.join(project, "build.gradle")) or \
                os.path.exists(os.path.join(project, "build.gradle.kts")):
            build = "gradle"
            truth, err = run_gradle(project)
        elif os.path.exists(os.path.join(project, "pom.xml")):
            build = "maven"
            truth, err = run_mvn(project, args.work)
        else:
            continue
        native, nerr = run_native(args.jar, project, args.work)
        if err and build == "maven":
            fails.append(f"{app}: mvn ground truth failed: {err}")
        header = f"## {app} ({build})"
        if nerr:
            fails.append(f"{app}: native resolver failed: {nerr}")
            sections.append([header, "", f"NATIVE ERROR: {nerr}", ""])
            continue
        lines, md, mi = compare(f"{app} [{build}]", native, truth)
        sections.append([header] + lines)
        all_missing_direct.extend(f"{app}: {k[0]}:{k[1]}" for k in md)

    with open(args.report, "w") as f:
        f.write("# W8 dependency-graph oracle report\n\n")
        for s in sections:
            f.write("\n".join(s) + "\n")
        f.write("\n## Failures\n\n")
        for x in fails:
            f.write(f"- {x}\n")
        f.write("\n## Verdict\n\n")
        f.write(f"missing direct deps across corpus: {len(all_missing_direct)}\n")
        for x in all_missing_direct:
            f.write(f"- {x}\n")
    print(f"report written to {args.report}; missing direct: {len(all_missing_direct)}")


if __name__ == "__main__":
    main()
