package lk.studylink.server.notes;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.UnrecoverableKeyException;
import java.security.cert.Certificate;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import lk.studylink.shared.config.StudyLinkConfig;

/**
 * Builds the host's TLS 1.3 server {@link SSLContext} for private notes from the PKCS12 keystore
 * {@code tls.serverStore} (protocol.md §3.5.1, SRS §5.4).
 *
 * <p>Checks, in order (each failure is a {@link TlsSetupException} with a safe message):
 * <ol>
 *   <li>the protocol is {@code TLSv1.3};</li>
 *   <li>the keystore file exists;</li>
 *   <li>the password environment variable {@value #KEYSTORE_PASSWORD_ENV} is set and non-blank;</li>
 *   <li>the file opens as PKCS12 with that password;</li>
 *   <li>it holds exactly one private-key entry, with an X.509 certificate chain;</li>
 *   <li>the host certificate is currently valid;</li>
 *   <li>the certificate's public key matches the private key (a signature check);</li>
 *   <li>the JVM can build a TLS 1.3 context from it.</li>
 * </ol>
 *
 * <p>The context has an <b>empty trust-manager array</b>: the server requests no client certificates
 * and never consults the JVM default truststore. Passwords are copied into {@code char[]} buffers that
 * are wiped after use, and never appear in a message.
 */
public final class ServerTlsContexts {

    /** Environment variable holding the keystore password (SRS §5.4, Master Prompt §06). */
    public static final String KEYSTORE_PASSWORD_ENV = "STUDYLINK_KEYSTORE_PASSWORD";

    /** The only protocol private notes use. */
    public static final String TLS_PROTOCOL = "TLSv1.3";

    private static final String STORE_TYPE = "PKCS12";

    private ServerTlsContexts() {
    }

    /**
     * Builds the context from {@code config.tlsServerStore()} and the password in {@value #KEYSTORE_PASSWORD_ENV}.
     *
     * @param config the server configuration
     * @param env    environment lookup, normally {@code System::getenv}
     * @throws TlsSetupException if the TLS material is missing or invalid
     */
    public static SSLContext fromConfig(StudyLinkConfig config, Function<String, String> env) throws TlsSetupException {
        Objects.requireNonNull(config, "config must not be null");
        Objects.requireNonNull(env, "env must not be null");
        requireTls13(config.tlsProtocol());
        Path store = resolveStorePath(config.tlsServerStore());
        requireStoreFile(store);
        String password = env.apply(KEYSTORE_PASSWORD_ENV);
        if (password == null || password.isBlank()) {
            throw new TlsSetupException("environment variable " + KEYSTORE_PASSWORD_ENV + " is not set");
        }
        char[] buffer = password.toCharArray();
        try {
            return create(store, buffer, config.tlsProtocol());
        } finally {
            Arrays.fill(buffer, '\0');
        }
    }

    /**
     * Builds the context from an explicit keystore and password. The caller owns {@code password} and
     * should wipe it afterwards.
     *
     * @throws TlsSetupException if the TLS material is missing or invalid
     */
    public static SSLContext create(Path keyStorePath, char[] password, String protocol) throws TlsSetupException {
        Objects.requireNonNull(keyStorePath, "keyStorePath must not be null");
        Objects.requireNonNull(password, "password must not be null");
        requireTls13(protocol);
        Path store = keyStorePath.toAbsolutePath().normalize();
        requireStoreFile(store);

        KeyStore keyStore = load(store, password);
        String alias = requireSinglePrivateKeyAlias(keyStore, store);
        PrivateKey privateKey = privateKey(keyStore, alias, password, store);
        X509Certificate certificate = hostCertificate(keyStore, alias, store);
        requireCurrentlyValid(certificate, store);
        requireMatchingKeyPair(privateKey, certificate.getPublicKey(), store);

        try {
            KeyManagerFactory kmf = KeyManagerFactory.getInstance("PKIX");
            kmf.init(keyStore, password);
            SSLContext context = SSLContext.getInstance(TLS_PROTOCOL);
            // No client authentication: an empty array means no trust anchors, never the JVM default truststore.
            context.init(kmf.getKeyManagers(), new TrustManager[0], new SecureRandom());
            if (!Arrays.asList(context.getSupportedSSLParameters().getProtocols()).contains(TLS_PROTOCOL)) {
                throw new TlsSetupException("this Java runtime does not support " + TLS_PROTOCOL);
            }
            return context;
        } catch (GeneralSecurityException e) {
            throw new TlsSetupException("cannot initialise TLS from keystore " + store
                    + " (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** The configured store path resolved against the working directory, as used and reported. */
    public static Path resolveStorePath(String configuredPath) {
        Objects.requireNonNull(configuredPath, "configuredPath must not be null");
        return Path.of(configuredPath).toAbsolutePath().normalize();
    }

    private static void requireTls13(String protocol) throws TlsSetupException {
        if (!TLS_PROTOCOL.equals(protocol)) {
            throw new TlsSetupException("tls.protocol must be " + TLS_PROTOCOL);
        }
    }

    private static void requireStoreFile(Path store) throws TlsSetupException {
        if (!Files.isRegularFile(store)) {
            throw new TlsSetupException("keystore not found: " + store);
        }
    }

    private static KeyStore load(Path store, char[] password) throws TlsSetupException {
        try (InputStream in = Files.newInputStream(store)) {
            KeyStore keyStore = KeyStore.getInstance(STORE_TYPE);
            keyStore.load(in, password);
            return keyStore;
        } catch (IOException | GeneralSecurityException e) {
            throw new TlsSetupException("cannot open keystore " + store + ": wrong password or not a valid "
                    + STORE_TYPE + " file");
        }
    }

    private static String requireSinglePrivateKeyAlias(KeyStore keyStore, Path store) throws TlsSetupException {
        List<String> keyAliases = new ArrayList<>();
        try {
            for (String alias : Collections.list(keyStore.aliases())) {
                if (keyStore.isKeyEntry(alias)) {
                    keyAliases.add(alias);
                }
            }
        } catch (GeneralSecurityException e) {
            throw new TlsSetupException("cannot read keystore " + store + " (" + e.getClass().getSimpleName() + ")");
        }
        if (keyAliases.isEmpty()) {
            throw new TlsSetupException("keystore " + store + " contains no private key (is it the truststore?)");
        }
        if (keyAliases.size() > 1) {
            throw new TlsSetupException("keystore " + store + " must contain exactly one private key, found "
                    + keyAliases.size());
        }
        return keyAliases.get(0);
    }

    private static PrivateKey privateKey(KeyStore keyStore, String alias, char[] password, Path store)
            throws TlsSetupException {
        try {
            Key key = keyStore.getKey(alias, password);
            if (key instanceof PrivateKey privateKey) {
                return privateKey;
            }
            throw new TlsSetupException("keystore " + store + " entry is not a private key");
        } catch (UnrecoverableKeyException e) {
            throw new TlsSetupException("cannot recover the private key in " + store
                    + " (its password must equal the keystore password)");
        } catch (GeneralSecurityException e) {
            throw new TlsSetupException("cannot read the private key in " + store
                    + " (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static X509Certificate hostCertificate(KeyStore keyStore, String alias, Path store)
            throws TlsSetupException {
        try {
            Certificate[] chain = keyStore.getCertificateChain(alias);
            if (chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate certificate)) {
                throw new TlsSetupException("keystore " + store + " has no X.509 certificate for its private key");
            }
            return certificate;
        } catch (GeneralSecurityException e) {
            throw new TlsSetupException("cannot read the certificate in " + store
                    + " (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static void requireCurrentlyValid(X509Certificate certificate, Path store) throws TlsSetupException {
        try {
            certificate.checkValidity();
        } catch (CertificateExpiredException e) {
            throw new TlsSetupException("host certificate in " + store + " expired on " + certificate.getNotAfter()
                    + "; regenerate the TLS material");
        } catch (CertificateNotYetValidException e) {
            throw new TlsSetupException("host certificate in " + store + " is not valid before "
                    + certificate.getNotBefore());
        }
    }

    /** Signs a random challenge with the private key and verifies it with the certificate's public key. */
    private static void requireMatchingKeyPair(PrivateKey privateKey, PublicKey publicKey, Path store)
            throws TlsSetupException {
        if (!privateKey.getAlgorithm().equals(publicKey.getAlgorithm())) {
            throw new TlsSetupException("host certificate in " + store + " does not match its private key");
        }
        byte[] challenge = new byte[32];
        new SecureRandom().nextBytes(challenge);
        boolean matches;
        try {
            Signature signer = signatureFor(privateKey.getAlgorithm(), store);
            signer.initSign(privateKey);
            signer.update(challenge);
            byte[] signature = signer.sign();

            Signature verifier = signatureFor(publicKey.getAlgorithm(), store);
            verifier.initVerify(publicKey);
            verifier.update(challenge);
            matches = verifier.verify(signature);
        } catch (GeneralSecurityException e) {
            throw new TlsSetupException("cannot check that the host certificate in " + store
                    + " matches its private key (" + e.getClass().getSimpleName() + ")");
        }
        if (!matches) {
            throw new TlsSetupException("host certificate in " + store + " does not match its private key");
        }
    }

    private static Signature signatureFor(String keyAlgorithm, Path store) throws GeneralSecurityException, TlsSetupException {
        switch (keyAlgorithm) {
            case "RSA":
                return Signature.getInstance("SHA256withRSA");
            case "EC":
                return Signature.getInstance("SHA256withECDSA");
            case "RSASSA-PSS": {
                Signature pss = Signature.getInstance("RSASSA-PSS");
                pss.setParameter(new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1));
                return pss;
            }
            case "EdDSA":
            case "Ed25519":
            case "Ed448":
                return Signature.getInstance("EdDSA");
            case "DSA":
                return Signature.getInstance("SHA256withDSA");
            default:
                throw new TlsSetupException("unsupported private key algorithm in " + store + ": " + keyAlgorithm);
        }
    }
}
