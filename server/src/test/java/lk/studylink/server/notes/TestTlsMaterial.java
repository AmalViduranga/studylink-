package lk.studylink.server.notes;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import lk.studylink.shared.config.ConfigException;
import lk.studylink.shared.config.ConfigLoader;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.protocol.FrameCodec;

/**
 * Test-only TLS material and TLS client helpers for M4.
 *
 * <p>Key pairs are generated at test time by the running JDK's own {@code keytool} (EC P-256,
 * self-signed) into a JUnit {@code @TempDir}; nothing is committed (the repository ignores
 * {@code *.p12}). Store passwords are random per run and reach {@code keytool} only through an
 * environment variable ({@code -storepass:env}), never on its command line. Truststores are built with
 * the {@link KeyStore} API.
 */
public final class TestTlsMaterial {

    /** SAN for loopback tests: the client verifies {@code 127.0.0.1} or {@code localhost}. */
    public static final String SAN_LOOPBACK = "IP:127.0.0.1,DNS:localhost";

    private static final String ALIAS = "studylink-host";
    private static final String STORE_TYPE = "PKCS12";
    private static final String PASSWORD_ENV = "STUDYLINK_TEST_STOREPASS";

    private TestTlsMaterial() {
    }

    /**
     * A generated host identity: keystore (private key + self-signed certificate) and a truststore that
     * holds only the certificate.
     */
    public record Identity(Path keyStore, String keyStorePassword, Path trustStore, String trustStorePassword) {

        public char[] keyStorePasswordChars() {
            return keyStorePassword.toCharArray();
        }

        public X509Certificate certificate() throws IOException, GeneralSecurityException {
            return (X509Certificate) loadKeyStore(keyStore, keyStorePassword).getCertificate(ALIAS);
        }

        public PrivateKey privateKey() throws IOException, GeneralSecurityException {
            return (PrivateKey) loadKeyStore(keyStore, keyStorePassword).getKey(ALIAS, keyStorePassword.toCharArray());
        }

        /** A TLS 1.3 client context that trusts only this identity's certificate. */
        public SSLContext clientContext() throws IOException, GeneralSecurityException {
            return clientContext("TLSv1.3");
        }

        /** A client context for {@code protocol} that trusts only this identity's certificate. */
        public SSLContext clientContext(String protocol) throws IOException, GeneralSecurityException {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
            tmf.init(loadKeyStore(trustStore, trustStorePassword));
            SSLContext context = SSLContext.getInstance(protocol);
            context.init(null, tmf.getTrustManagers(), null);
            return context;
        }
    }

    /** Generates a valid identity (30 days) with the given SAN, e.g. {@link #SAN_LOOPBACK}. */
    public static Identity create(Path dir, String name, String san) throws IOException, GeneralSecurityException {
        return generate(dir, name, san, null, 30);
    }

    /** Generates an identity whose certificate expired yesterday. */
    public static Identity createExpired(Path dir, String name) throws IOException, GeneralSecurityException {
        return generate(dir, name, SAN_LOOPBACK, "-10d", 9);
    }

    /**
     * Writes a keystore that pairs {@code keyOwner}'s private key with {@code certOwner}'s certificate
     * (same algorithm, so the JDK accepts it), protected by {@code keyOwner}'s password.
     */
    public static Path writeMismatchedKeyStore(Path dir, Identity keyOwner, Identity certOwner)
            throws IOException, GeneralSecurityException {
        KeyStore mismatched = KeyStore.getInstance(STORE_TYPE);
        mismatched.load(null, null);
        mismatched.setKeyEntry(ALIAS, keyOwner.privateKey(), keyOwner.keyStorePasswordChars(),
                new Certificate[]{certOwner.certificate()});
        Path file = dir.resolve("mismatched-" + UUID.randomUUID() + ".p12");
        store(mismatched, file, keyOwner.keyStorePassword());
        return file;
    }

    /** Writes a keystore holding two private-key entries (both from {@code first} and {@code second}). */
    public static Path writeTwoKeyStore(Path dir, Identity first, Identity second)
            throws IOException, GeneralSecurityException {
        KeyStore two = KeyStore.getInstance(STORE_TYPE);
        two.load(null, null);
        char[] password = first.keyStorePasswordChars();
        two.setKeyEntry("first", first.privateKey(), password, new Certificate[]{first.certificate()});
        two.setKeyEntry("second", second.privateKey(), password, new Certificate[]{second.certificate()});
        Path file = dir.resolve("two-keys-" + UUID.randomUUID() + ".p12");
        store(two, file, first.keyStorePassword());
        return file;
    }

    /**
     * A real configuration (through {@link ConfigLoader#fromProperties}) on loopback with the given
     * overrides, for example {@code tls.serverStore} or {@code port.notes}. Nothing is bound or created.
     */
    public static StudyLinkConfig config(Map<String, String> overrides) throws ConfigException {
        Properties props = new Properties();
        props.setProperty("server.host", "127.0.0.1");
        props.setProperty("port.discovery", "45400");
        props.setProperty("port.rooms", "45401");
        props.setProperty("port.chat", "45402");
        props.setProperty("port.files", "45403");
        props.setProperty("port.notes", "45404");
        props.setProperty("data.dir", "var/unused-by-notes-tests");
        props.setProperty("tls.protocol", "TLSv1.3");
        props.setProperty("tls.serverStore", "local/host.p12");
        props.setProperty("tls.clientTrustStore", "local/host-trust.p12");
        overrides.forEach(props::setProperty);
        return ConfigLoader.fromProperties(props, "notes-test");
    }

    /** {@link #config(Map)} with {@code tls.serverStore} set to {@code keyStore}'s absolute path. */
    public static StudyLinkConfig configWithStore(Path keyStore) throws ConfigException {
        return config(Map.of("tls.serverStore", keyStore.toAbsolutePath().toString()));
    }

    // ---------------------------------------------------------------------------------------------
    // TLS client helpers
    // ---------------------------------------------------------------------------------------------

    /**
     * Connects to {@code 127.0.0.1:port}, verifies the server against {@code verifiedHost} with HTTPS
     * endpoint identification, and completes the handshake before returning (TLS 1.3 only).
     */
    public static SSLSocket connect(SSLContext context, int port, String verifiedHost) throws IOException {
        return connect(context, port, verifiedHost, new String[]{"TLSv1.3"});
    }

    /** As {@link #connect(SSLContext, int, String)}, with explicit client protocols. */
    public static SSLSocket connect(SSLContext context, int port, String verifiedHost, String[] protocols)
            throws IOException {
        Socket plain = new Socket();
        try {
            plain.connect(new InetSocketAddress("127.0.0.1", port), 3_000);
            plain.setSoTimeout(10_000);
            SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(plain, verifiedHost, port, true);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            parameters.setProtocols(protocols);
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            return socket;
        } catch (IOException | RuntimeException e) {
            plain.close();
            throw e;
        }
    }

    /** One request over TLS: connect, send the frame, read one response frame (or {@code null} on EOF). */
    public static JsonObject submit(SSLContext context, int port, JsonObject request) throws IOException {
        try (SSLSocket socket = connect(context, port, "127.0.0.1")) {
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            FrameCodec.writeFrame(out, request);
            out.flush();
            return FrameCodec.readFrame(in);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------------------------------

    private static Identity generate(Path dir, String name, String san, String startDate, int validityDays)
            throws IOException, GeneralSecurityException {
        Files.createDirectories(dir);
        Path keyStore = dir.resolve(name + "-host.p12");
        Path trustStore = dir.resolve(name + "-host-trust.p12");
        String keyStorePassword = "ks-" + UUID.randomUUID();
        String trustStorePassword = "ts-" + UUID.randomUUID();

        List<String> args = new ArrayList<>(List.of(
                "-genkeypair", "-alias", ALIAS,
                "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg", "SHA256withECDSA",
                "-dname", "CN=StudyLink Test Host " + name,
                "-ext", "SAN=" + san,
                "-validity", Integer.toString(validityDays),
                "-keystore", keyStore.toString(), "-storetype", STORE_TYPE,
                "-storepass:env", PASSWORD_ENV));
        if (startDate != null) {
            args.add("-startdate");
            args.add(startDate);
        }
        keytool(dir, keyStorePassword, args);

        KeyStore trust = KeyStore.getInstance(STORE_TYPE);
        trust.load(null, null);
        trust.setCertificateEntry(ALIAS, loadKeyStore(keyStore, keyStorePassword).getCertificate(ALIAS));
        store(trust, trustStore, trustStorePassword);
        return new Identity(keyStore, keyStorePassword, trustStore, trustStorePassword);
    }

    private static void keytool(Path workDir, String storePassword, List<String> args) throws IOException {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", windows ? "keytool.exe" : "keytool");
        List<String> command = new ArrayList<>();
        command.add(keytool.toString());
        command.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(command).directory(workDir.toFile()).redirectErrorStream(true);
        pb.environment().put(PASSWORD_ENV, storePassword);
        Process process = pb.start();
        String output;
        try (InputStream in = process.getInputStream()) {
            output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        try {
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("keytool timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("Interrupted while waiting for keytool", e);
        }
        if (process.exitValue() != 0) {
            throw new IOException("keytool failed (exit " + process.exitValue() + "): " + output);
        }
    }

    private static KeyStore loadKeyStore(Path file, String password) throws IOException, GeneralSecurityException {
        KeyStore keyStore = KeyStore.getInstance(STORE_TYPE);
        try (InputStream in = Files.newInputStream(file)) {
            keyStore.load(in, password.toCharArray());
        }
        return keyStore;
    }

    private static void store(KeyStore keyStore, Path file, String password) throws IOException, GeneralSecurityException {
        try (OutputStream out = Files.newOutputStream(file)) {
            keyStore.store(out, password.toCharArray());
        }
    }
}
