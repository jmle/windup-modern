package io.konveyor.provider.buildtool;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * W10 case 2: mavenCaFile with the server's certificate PEM — resolution succeeds and fetches
 * the artifact over HTTPS.
 */
class InsecureTlsE2ECaFileTest extends InsecureTlsE2EBase {

    @Test
    void customTruststoreViaCaFileSucceeds() throws Exception {
        requireCleanTls("cafile");
        MavenSettingsContext ctx = context(false, certPem.toString());
        System.out.println("W10DBG trustStore=" + System.getProperty("javax.net.ssl.trustStore")
                + " type=" + System.getProperty("javax.net.ssl.trustStoreType"));

        Path out = downloadWith(ctx);

        // artifact bytes came over TLS from the self-signed server: impossible unless the
        // custom truststore was honored by the resolver transport.
        assertThat(Files.readString(out)).isEqualTo("tls-probe-jar");
        assertThat(requestsServed.get()).isGreaterThanOrEqualTo(1);
    }
}
