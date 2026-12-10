package io.konveyor.provider;

import io.konveyor.provider.buildtool.BuildTool;
import io.konveyor.provider.buildtool.BuildToolDetector;
import io.konveyor.provider.buildtool.MavenSettingsContext;

import java.nio.file.Path;
import java.util.List;

/**
 * W8 oracle entry point — NOT a JUnit test. Prints the provider's resolved dependency
 * set for a project so the oracle driver can diff it against {@code mvn dependency:list}
 * / {@code gradle dependencies} ground truth.
 *
 * Usage: java -cp ... io.konveyor.provider.DependencyDump &lt;projectDir&gt;
 * Output: one line per dependency — g:a:v:scope:direct|indirect
 */
public final class DependencyDump {

    public static void main(String[] args) throws Exception {
        Path projectDir = Path.of(args[0]);
        BuildTool tool = BuildToolDetector.detect(projectDir, null, new MavenSettingsContext());
        List<BuildTool.ResolvedDependency> deps = tool.getDependencies(projectDir);
        for (BuildTool.ResolvedDependency dep : deps) {
            System.out.printf("%s:%s:%s:%s:%s%n",
                    dep.groupId(), dep.artifactId(), dep.version(),
                    dep.scope(), dep.indirect() ? "indirect" : "direct");
        }
        System.err.println("resolved " + deps.size() + " dependencies");
    }

    private DependencyDump() {
    }
}
