package io.konveyor.provider.buildtool;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * W10 case 3: mavenInsecure=true — resolution succeeds against the self-signed certificate via
 * Aether's aether.connector.https.securityMode=insecure. Acceptance: this test FAILS if the
 * securityMode line in MavenSettingsContext.applyToSession is removed (the download then hits the
 * same handshake rejection as the plain case).
 */
class InsecureTlsE2EInsecureTest extends InsecureTlsE2EBase {

    @Test
    void insecureModeSucceeds() throws Exception {
        requireCleanTls("insecure");
        MavenSettingsContext ctx = context(true, null);

        Path out = downloadWith(ctx);

        assertThat(Files.readString(out)).isEqualTo("tls-probe-jar");
    }
}
