package lk.studylink.client.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import javax.net.ssl.SSLContext;
import lk.studylink.shared.config.StudyLinkConfig;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ClientTlsContextsTest {

    @TempDir
    static Path tlsDir;

    private static ClientTestTlsMaterial.Identity host;

    @BeforeAll
    static void generateMaterial() throws Exception {
        host = ClientTestTlsMaterial.create(tlsDir, "host", ClientTestTlsMaterial.SAN_LOOPBACK);
    }

    private static Function<String, String> env(String password) {
        return name -> ClientTlsContexts.TRUSTSTORE_PASSWORD_ENV.equals(name) ? password : null;
    }

    private static StudyLinkConfig configFor(Path trustStore) throws Exception {
        return ClientTestTlsMaterial.config(Map.of("tls.clientTrustStore", trustStore.toAbsolutePath().toString()));
    }

    /** Asserts TRUST_STORE_UNAVAILABLE with {@code expected} in a message that holds no password. */
    private static PrivateNoteException fails(Path trustStore, String password, String expected) throws Exception {
        StudyLinkConfig config = configFor(trustStore);
        PrivateNoteException e = assertThrows(PrivateNoteException.class,
                () -> ClientTlsContexts.fromConfig(config, env(password)));
        assertEquals(PrivateNoteException.Kind.TRUST_STORE_UNAVAILABLE, e.kind());
        assertTrue(e.getMessage().contains(expected), e.getMessage());
        assertFalse(e.isOutcomeUncertain());
        assertTrue(e.canRetrySameNote());
        for (String secret : new String[]{host.keyStorePassword(), host.trustStorePassword()}) {
            assertFalse(e.getMessage().contains(secret), "the message must not contain a password");
        }
        if (password != null && !password.isBlank()) {
            assertFalse(e.getMessage().contains(password), "the message must not contain the supplied password");
        }
        return e;
    }

    @Test
    void validTruststoreBuildsATls13ClientContext() throws Exception {
        SSLContext context = ClientTlsContexts.fromConfig(configFor(host.trustStore()), env(host.trustStorePassword()));
        assertEquals("TLSv1.3", context.getProtocol());

        SSLContext direct = ClientTlsContexts.create(host.trustStore(), host.trustStorePassword().toCharArray());
        assertEquals("TLSv1.3", direct.getProtocol());
    }

    @Test
    void missingTruststoreIsReportedWithItsPath() throws Exception {
        Path missing = tlsDir.resolve("nowhere").resolve("host-trust.p12");
        PrivateNoteException e = fails(missing, host.trustStorePassword(), "truststore was not found");
        assertTrue(e.getMessage().contains(missing.toAbsolutePath().normalize().toString()), e.getMessage());
    }

    @Test
    void missingOrBlankPasswordVariableIsReported() throws Exception {
        fails(host.trustStore(), null, ClientTlsContexts.TRUSTSTORE_PASSWORD_ENV + " is not set");
        fails(host.trustStore(), " ", ClientTlsContexts.TRUSTSTORE_PASSWORD_ENV + " is not set");
    }

    @Test
    void wrongPasswordIsReportedWithoutEchoingIt() throws Exception {
        fails(host.trustStore(), "not-the-password-42", "wrong password");
        fails(host.trustStore(), host.keyStorePassword(), "wrong password");
    }

    @Test
    void corruptFileIsRejected() throws Exception {
        Path corrupt = tlsDir.resolve("corrupt-trust.p12");
        Files.write(corrupt, "definitely not PKCS12".getBytes(StandardCharsets.US_ASCII));
        fails(corrupt, host.trustStorePassword(), "not a valid PKCS12 file");
    }

    @Test
    void truststoreWithoutCertificatesIsRejected() throws Exception {
        Path empty = ClientTestTlsMaterial.writeEmptyStore(tlsDir, host.trustStorePassword());
        fails(empty, host.trustStorePassword(), "contains no trusted certificate");
    }

    @Test
    void hostKeystoreWithAPrivateKeyIsNeverUsedAsATruststore() throws Exception {
        PrivateNoteException e = fails(host.keyStore(), host.keyStorePassword(), "contains a private key");
        assertTrue(e.getMessage().contains("never distribute host.p12"), e.getMessage());
    }

    @Test
    void relativePathsResolveAgainstTheWorkingDirectory() {
        assertEquals(Path.of("local", "host-trust.p12").toAbsolutePath().normalize(),
                ClientTlsContexts.resolveStorePath("local/host-trust.p12"));
    }
}
