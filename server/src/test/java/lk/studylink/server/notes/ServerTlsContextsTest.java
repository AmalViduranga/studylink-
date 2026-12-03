package lk.studylink.server.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
class ServerTlsContextsTest {

    @TempDir
    static Path tlsDir;

    private static TestTlsMaterial.Identity host;
    private static TestTlsMaterial.Identity other;
    private static TestTlsMaterial.Identity expired;

    @BeforeAll
    static void generateMaterial() throws Exception {
        host = TestTlsMaterial.create(tlsDir, "host", TestTlsMaterial.SAN_LOOPBACK);
        other = TestTlsMaterial.create(tlsDir, "other", TestTlsMaterial.SAN_LOOPBACK);
        expired = TestTlsMaterial.createExpired(tlsDir, "expired");
    }

    private static Function<String, String> env(String password) {
        return name -> ServerTlsContexts.KEYSTORE_PASSWORD_ENV.equals(name) ? password : null;
    }

    /** Asserts a setup failure whose message contains {@code expected} and none of the passwords. */
    private static TlsSetupException fails(Path store, String password, String expected) throws Exception {
        StudyLinkConfig config = TestTlsMaterial.configWithStore(store);
        TlsSetupException e = assertThrows(TlsSetupException.class,
                () -> ServerTlsContexts.fromConfig(config, env(password)));
        assertTrue(e.getMessage().contains(expected), e.getMessage());
        for (String secret : new String[]{host.keyStorePassword(), other.keyStorePassword(),
                expired.keyStorePassword(), host.trustStorePassword()}) {
            assertFalse(e.getMessage().contains(secret), "message must not contain a password");
        }
        if (password != null && !password.isBlank()) {
            assertFalse(e.getMessage().contains(password), "message must not contain the supplied password");
        }
        return e;
    }

    @Test
    void validKeyStoreBuildsATls13Context() throws Exception {
        SSLContext context = ServerTlsContexts.fromConfig(
                TestTlsMaterial.configWithStore(host.keyStore()), env(host.keyStorePassword()));
        assertEquals("TLSv1.3", context.getProtocol());
        assertNotNull(context.getServerSocketFactory());

        SSLContext direct = ServerTlsContexts.create(host.keyStore(), host.keyStorePasswordChars(), "TLSv1.3");
        assertEquals("TLSv1.3", direct.getProtocol());
    }

    @Test
    void missingKeyStoreIsReportedWithItsAbsolutePath() throws Exception {
        Path missing = tlsDir.resolve("nowhere").resolve("host.p12");
        TlsSetupException e = fails(missing, host.keyStorePassword(), "keystore not found");
        assertTrue(e.getMessage().contains(missing.toAbsolutePath().normalize().toString()), e.getMessage());
    }

    @Test
    void relativeStorePathsResolveAgainstTheWorkingDirectory() {
        assertEquals(Path.of("local", "host.p12").toAbsolutePath().normalize(),
                ServerTlsContexts.resolveStorePath("local/host.p12"));
    }

    @Test
    void missingOrBlankPasswordVariableIsReported() throws Exception {
        fails(host.keyStore(), null, "environment variable STUDYLINK_KEYSTORE_PASSWORD is not set");
        fails(host.keyStore(), "   ", "environment variable STUDYLINK_KEYSTORE_PASSWORD is not set");
    }

    @Test
    void wrongPasswordIsReportedWithoutEchoingIt() throws Exception {
        fails(host.keyStore(), "definitely-wrong-password-123", "wrong password");
        fails(host.keyStore(), other.keyStorePassword(), "wrong password");
    }

    @Test
    void corruptFileIsRejected() throws Exception {
        Path corrupt = tlsDir.resolve("corrupt.p12");
        Files.write(corrupt, "this is not a PKCS12 keystore".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        fails(corrupt, host.keyStorePassword(), "not a valid PKCS12 file");
    }

    @Test
    void truststoreWithoutPrivateKeyIsRejected() throws Exception {
        fails(host.trustStore(), host.trustStorePassword(), "contains no private key");
    }

    @Test
    void keyStoreWithTwoPrivateKeysIsRejected() throws Exception {
        Path two = TestTlsMaterial.writeTwoKeyStore(tlsDir, host, other);
        fails(two, host.keyStorePassword(), "exactly one private key");
    }

    @Test
    void certificateThatDoesNotMatchThePrivateKeyIsRejected() throws Exception {
        Path mismatched = TestTlsMaterial.writeMismatchedKeyStore(tlsDir, host, other);
        fails(mismatched, host.keyStorePassword(), "does not match its private key");
    }

    @Test
    void expiredCertificateIsRejected() throws Exception {
        fails(expired.keyStore(), expired.keyStorePassword(), "expired");
    }

    @Test
    void onlyTls13IsAccepted() throws Exception {
        assertThrows(TlsSetupException.class,
                () -> ServerTlsContexts.create(host.keyStore(), host.keyStorePasswordChars(), "TLSv1.2"));
        TlsSetupException e = assertThrows(TlsSetupException.class,
                () -> ServerTlsContexts.create(host.keyStore(), host.keyStorePasswordChars(), "TLS"));
        assertTrue(e.getMessage().contains("TLSv1.3"), e.getMessage());
        assertTrue(ServerTlsContexts.KEYSTORE_PASSWORD_ENV.equals("STUDYLINK_KEYSTORE_PASSWORD"));
    }

    @Test
    void configuredStorePathIsUsed() throws Exception {
        StudyLinkConfig config = TestTlsMaterial.config(Map.of("tls.serverStore",
                host.keyStore().toAbsolutePath().toString()));
        assertEquals("TLSv1.3", ServerTlsContexts.fromConfig(config, env(host.keyStorePassword())).getProtocol());
    }
}
