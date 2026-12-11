package io.konveyor.provider.buildtool;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * W10 case 1: default TLS — a self-signed repository certificate must fail resolution with a
 * TLS error naming the handshake failure, and the server must observe no successful artifact
 * request.
 */
class InsecureTlsE2EPlainTest extends InsecureTlsE2EBase {

    @Test
    void plainHttpsFailsWithSelfSignedCertificate() throws Exception {
        requireCleanTls("plain");
        MavenSettingsContext ctx = context(false, null);

        // the TLS failure surfaces as SSLHandshakeException wrapping the SunCertPathBuilder
        // "unable to find valid certification path" — i.e. the self-signed cert is rejected.
        assertThatThrownBy(() -> downloadWith(ctx))
                .hasStackTraceContaining("unable to find valid certification path");
        assertThat(requestsServed.get()).isZero();
    }
}
