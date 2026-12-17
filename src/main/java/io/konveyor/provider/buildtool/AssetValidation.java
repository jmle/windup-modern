package io.konveyor.provider.buildtool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Validates that configured provider assets (dependency-label patterns, Maven SHA index) are actually
 * usable. A missing, unreadable or empty asset silently changes analysis results — dependency labels
 * stop being applied, binary JARs stop being identified — so it is always reported; with
 * {@code strictAssets=true} (set by the operator template and kantra) it fails {@code Init} instead.
 */
public final class AssetValidation {

    private static final Logger LOG = LoggerFactory.getLogger(AssetValidation.class);

    private AssetValidation() {
    }

    /** Result of validating one asset. */
    public record Asset(String name, Path path, boolean usable, String problem) {

        public boolean ok() {
            return usable;
        }
    }

    /**
     * Checks one configured asset file: exists, readable, and yields at least one non-comment line.
     * Returns {@code null} when the asset is not configured (nothing to check).
     */
    public static Asset check(String name, String configuredPath, String whatItDisables) {
        if (configuredPath == null || configuredPath.trim().isEmpty()) {
            return null;
        }
        Path path = Path.of(configuredPath.trim());
        if (!Files.exists(path) || !Files.isRegularFile(path)) {
            return new Asset(name, path, false, "not found");
        }
        if (!Files.isReadable(path)) {
            return new Asset(name, path, false, "not readable");
        }
        // Stream, and stop at the first entry: maven-index.txt is ~1.5 GB in production images —
        // reading it into a List here is an OutOfMemoryError (found by deploying the real image,
        // 2026-12-17). Only the "zero entries" question is asked, so one qualifying line suffices.
        try (java.io.BufferedReader reader = Files.newBufferedReader(path)) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                    return new Asset(name, path, true, null);
                }
            }
        } catch (IOException e) {
            return new Asset(name, path, false, "unreadable: " + e.getMessage());
        }
        return new Asset(name, path, false, "contains no entries");
    }

    /**
     * Reports every failed asset: WARN with the consequence when {@code strict} is false, an
     * {@link IOException} naming each failed file when true.
     */
    public static void enforce(List<Asset> assets, boolean strict) throws IOException {
        List<Asset> failed = assets.stream()
                .filter(a -> a != null && !a.ok())
                .toList();
        if (failed.isEmpty()) {
            return;
        }
        StringBuilder detail = new StringBuilder();
        for (Asset asset : failed) {
            LOG.warn("Configured asset {} at {} is {} — {}", asset.name(), asset.path(),
                    asset.problem(), consequence(asset));
            if (!detail.isEmpty()) {
                detail.append("; ");
            }
            detail.append(asset.name()).append(" ").append(asset.path()).append(" (").append(asset.problem()).append(")");
        }
        if (strict) {
            throw new IOException("strictAssets: refusing to start with unusable Maven assets: " + detail);
        }
    }

    private static String consequence(Asset asset) {
        if ("depOpenSourceLabelsFile".equals(asset.name())) {
            return "dependency labels disabled; open-source/internal classification and "
                    + "known-library scoping will not apply";
        }
        return "binary JARs cannot be identified by SHA-1; dependency analysis for binary input "
                + "falls back to file names";
    }
}
