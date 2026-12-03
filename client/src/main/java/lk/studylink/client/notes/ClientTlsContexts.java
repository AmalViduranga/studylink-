package lk.studylink.client.notes;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collections;
import java.util.Objects;
import java.util.function.Function;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import lk.studylink.shared.config.StudyLinkConfig;

/**
 * Builds the student client's TLS 1.3 {@link SSLContext} for private notes (protocol.md §3.5.1).
 *
 * <p>The context trusts <b>only</b> the certificates in the PKCS12 truststore
 * {@code tls.clientTrustStore} (default {@code local/host-trust.p12}), whose password comes from
 * {@value #TRUSTSTORE_PASSWORD_ENV}. It uses the JDK's standard PKIX trust manager over that store:
 * never the JVM default truststore ({@code cacerts}), never {@code SSLContext.getDefault()}, and no
 * custom trust manager or hostname verifier. Hostname/IP verification is enabled per socket by
 * {@link PrivateNoteClient}.
 *
 * <p>Checks, in order (each failure is {@link PrivateNoteException.Kind#TRUST_STORE_UNAVAILABLE}):
 * the protocol is {@code TLSv1.3}; the file exists; the password variable is set; the file opens as
 * PKCS12 with that password; it contains <b>no private key</b> (a store with a private key is the
 * host's keystore and must never be given to students); it contains at least one X.509 certificate.
 */
public final class ClientTlsContexts {

    /** Environment variable holding the truststore password. */
    public static final String TRUSTSTORE_PASSWORD_ENV = "STUDYLINK_TRUSTSTORE_PASSWORD";

    /** The only protocol private notes use. */
    public static final String TLS_PROTOCOL = "TLSv1.3";

    private static final String STORE_TYPE = "PKCS12";

    private ClientTlsContexts() {
    }

    /**
     * Builds the context from {@code config.tlsClientTrustStore()} and the password in
     * {@value #TRUSTSTORE_PASSWORD_ENV}.
     *
     * @param env environment lookup, normally {@code System::getenv}
     * @throws PrivateNoteException {@link PrivateNoteException.Kind#TRUST_STORE_UNAVAILABLE}
     */
    public static SSLContext fromConfig(StudyLinkConfig config, Function<String, String> env) throws PrivateNoteException {
        Objects.requireNonNull(config, "config must not be null");
        Objects.requireNonNull(env, "env must not be null");
        requireTls13(config.tlsProtocol());
        Path store = resolveStorePath(config.tlsClientTrustStore());
        requireStoreFile(store);
        String password = env.apply(TRUSTSTORE_PASSWORD_ENV);
        if (password == null || password.isBlank()) {
            throw unavailable("Private notes need the host's truststore password: the environment variable "
                    + TRUSTSTORE_PASSWORD_ENV + " is not set.", null);
        }
        char[] buffer = password.toCharArray();
        try {
            return create(store, buffer);
        } finally {
            Arrays.fill(buffer, '\0');
        }
    }

    /**
     * Builds the context from an explicit truststore. The caller owns {@code password} and should wipe it.
     *
     * @throws PrivateNoteException {@link PrivateNoteException.Kind#TRUST_STORE_UNAVAILABLE}
     */
    public static SSLContext create(Path trustStorePath, char[] password) throws PrivateNoteException {
        Objects.requireNonNull(trustStorePath, "trustStorePath must not be null");
        Objects.requireNonNull(password, "password must not be null");
        Path store = trustStorePath.toAbsolutePath().normalize();
        requireStoreFile(store);

        KeyStore trustStore = load(store, password);
        requireCertificatesOnly(trustStore, store);
        try {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
            tmf.init(trustStore);
            SSLContext context = SSLContext.getInstance(TLS_PROTOCOL);
            context.init(null, tmf.getTrustManagers(), new SecureRandom());
            if (!Arrays.asList(context.getSupportedSSLParameters().getProtocols()).contains(TLS_PROTOCOL)) {
                throw unavailable("This Java runtime does not support " + TLS_PROTOCOL + ".", null);
            }
            return context;
        } catch (GeneralSecurityException e) {
            throw unavailable("The truststore " + store + " cannot be used for TLS ("
                    + e.getClass().getSimpleName() + ").", e);
        }
    }

    /** The configured truststore path resolved against the working directory. */
    public static Path resolveStorePath(String configuredPath) {
        Objects.requireNonNull(configuredPath, "configuredPath must not be null");
        return Path.of(configuredPath).toAbsolutePath().normalize();
    }

    private static void requireTls13(String protocol) throws PrivateNoteException {
        if (!TLS_PROTOCOL.equals(protocol)) {
            throw unavailable("tls.protocol must be " + TLS_PROTOCOL + ".", null);
        }
    }

    private static void requireStoreFile(Path store) throws PrivateNoteException {
        if (!Files.isRegularFile(store)) {
            throw unavailable("The host's truststore was not found: " + store
                    + ". Ask the host for host-trust.p12.", null);
        }
    }

    private static KeyStore load(Path store, char[] password) throws PrivateNoteException {
        try (InputStream in = Files.newInputStream(store)) {
            KeyStore keyStore = KeyStore.getInstance(STORE_TYPE);
            keyStore.load(in, password);
            return keyStore;
        } catch (IOException | GeneralSecurityException e) {
            throw unavailable("The truststore " + store + " cannot be opened: wrong password or not a valid "
                    + STORE_TYPE + " file.", null);
        }
    }

    private static void requireCertificatesOnly(KeyStore trustStore, Path store) throws PrivateNoteException {
        int certificates = 0;
        try {
            for (String alias : Collections.list(trustStore.aliases())) {
                if (trustStore.isKeyEntry(alias)) {
                    throw unavailable("The file " + store + " contains a private key, so it is a host keystore, "
                            + "not a truststore. Use host-trust.p12; never distribute host.p12.", null);
                }
                Certificate certificate = trustStore.getCertificate(alias);
                if (trustStore.isCertificateEntry(alias) && certificate instanceof X509Certificate) {
                    certificates++;
                }
            }
        } catch (GeneralSecurityException e) {
            throw unavailable("The truststore " + store + " cannot be read (" + e.getClass().getSimpleName() + ").", e);
        }
        if (certificates == 0) {
            throw unavailable("The truststore " + store + " contains no trusted certificate.", null);
        }
    }

    private static PrivateNoteException unavailable(String message, Throwable cause) {
        return new PrivateNoteException(PrivateNoteException.Kind.TRUST_STORE_UNAVAILABLE, null, message, cause, false);
    }
}
