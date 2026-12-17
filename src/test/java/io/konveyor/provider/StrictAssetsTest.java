package io.konveyor.provider;

import io.konveyor.provider.grpc.Config;
import com.google.protobuf.Value;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * W6: a configured-but-unusable asset (label patterns, Maven SHA index) must not silently change
 * results. Default: WARN and continue. {@code strictAssets=true}: Init fails naming the file.
 */
class StrictAssetsTest {

    @TempDir
    Path tempDir;

    private Config config(String labelsPath, String indexPath, boolean strict) {
        Config.Builder builder = Config.newBuilder()
                .setLocation(tempDir.toString())
                .setAnalysisMode("source-only");
        if (labelsPath != null) {
            builder.setProviderSpecificConfig(com.google.protobuf.Struct.newBuilder()
                    .putFields("depOpenSourceLabelsFile",
                            Value.newBuilder().setStringValue(labelsPath).build()));
        }
        if (indexPath != null) {
            builder.getProviderSpecificConfigBuilder()
                    .putFields("mavenIndexPath",
                            Value.newBuilder().setStringValue(indexPath).build());
        }
        if (strict) {
            builder.getProviderSpecificConfigBuilder()
                    .putFields("strictAssets", Value.newBuilder().setBoolValue(true).build());
        }
        return builder.build();
    }

    @Test
    void missingLabelsFileWarnsAndContinuesByDefault() {
        String missing = tempDir.resolve("no-such-maven.default.index").toString();
        assertThatCode(() -> new WorkspaceContext(0, tempDir.toString(), "source-only",
                config(missing, null, false), 10))
                .doesNotThrowAnyException();
    }

    @Test
    void emptyLabelsFileWarnsAndContinuesByDefault() throws IOException {
        Path empty = tempDir.resolve("maven.default.index");
        Files.createFile(empty);

        assertThatCode(() -> new WorkspaceContext(0, tempDir.toString(), "source-only",
                config(empty.toString(), null, false), 10))
                .doesNotThrowAnyException();
    }

    @Test
    void missingLabelsFileFailsInitWithStrictAssets() {
        String missing = tempDir.resolve("no-such-maven.default.index").toString();
        assertThatThrownBy(() -> new WorkspaceContext(0, tempDir.toString(), "source-only",
                config(missing, null, true), 10))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("strictAssets")
                .hasMessageContaining(missing);
    }

    @Test
    void emptyLabelsFileFailsInitWithStrictAssets() throws IOException {
        Path empty = tempDir.resolve("maven.default.index");
        Files.createFile(empty);

        assertThatThrownBy(() -> new WorkspaceContext(0, tempDir.toString(), "source-only",
                config(empty.toString(), null, true), 10))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("strictAssets")
                .hasMessageContaining("contains no entries");
    }

    @Test
    void emptyMavenIndexFailsInitWithStrictAssets() throws IOException {
        Path indexDir = tempDir.resolve("index-dir");
        Files.createDirectories(indexDir);
        Files.createFile(indexDir.resolve("maven-index.txt"));

        assertThatThrownBy(() -> new WorkspaceContext(0, tempDir.toString(), "source-only",
                config(null, indexDir.toString(), true), 10))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("strictAssets")
                .hasMessageContaining("maven-index.txt");
    }

    @Test
    void populatedAssetsPassStrictMode() throws IOException {
        Path labels = tempDir.resolve("maven.default.index");
        Files.writeString(labels, "# comment\n^org\\.(springframework|apache)\\..*\n");
        Path indexDir = tempDir.resolve("index-dir");
        Files.createDirectories(indexDir);
        Files.writeString(indexDir.resolve("maven-index.txt"),
                "0123456789abcdef0123456789abcdef01234567 g:a:jar:1.0\n");

        WorkspaceContext ctx = new WorkspaceContext(0, tempDir.toString(), "source-only",
                config(labels.toString(), indexDir.toString(), true), 10);
        assertThat(ctx).isNotNull();
    }

    @Test
    void largeCommentPrefixWithEntryAtEndIsUsable() throws IOException {
        // Streaming regression: AssetValidation must not read the whole asset into memory (the
        // production maven-index.txt is ~1.5 GB; a readAllLines there OOMs Init).
        Path labels = tempDir.resolve("big-labels.index");
        StringBuilder sb = new StringBuilder(200_000 * 8);
        for (int i = 0; i < 200_000; i++) {
            sb.append("# filler line ").append(i).append('\n');
        }
        sb.append("^org\\.example\\..*\n");
        Files.writeString(labels, sb);

        WorkspaceContext ctx = new WorkspaceContext(0, tempDir.toString(), "source-only",
                config(labels.toString(), null, true), 10);
        assertThat(ctx).isNotNull();
    }

    @Test
    void unconfiguredAssetsNeverFail() {
        assertThatCode(() -> new WorkspaceContext(0, tempDir.toString(), "source-only",
                config(null, null, true), 10))
                .doesNotThrowAnyException();
    }
}
