package lk.studylink.client.notes;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import lk.studylink.shared.config.ConfigException;
import lk.studylink.shared.config.ConfigLoader;
import lk.studylink.shared.config.StudyLinkConfig;

/**
 * Test-only TLS material for the M4 client tests (a client-side copy of the server module's
 * {@code TestTlsMaterial}, because client tests cannot see server test classes).
 *
 * <p>Key pairs are generated at test time by the running JDK's {@code keytool} (EC P-256, self-signed)
 * into a JUnit {@code @TempDir}; nothing is committed. Store passwords are random per run and reach
 * {@code keytool} only through an environment variable ({@code -storepass:env}).
 */
public final class ClientTestTlsMaterial {

    /** SAN for loopback tests. */
    public static final String SAN_LOOPBACK = "IP:127.0.0.1,DNS:localhost";

    private static final String ALIAS = "studylink-host";
    private static final String STORE_TYPE = "PKCS12";
    private static final String PASSWORD_ENV = "STUDYLINK_TEST_STOREPASS";

    private ClientTestTlsMaterial() {
    }

    /** A host identity: keystore (key + self-signed certificate) and a truststore holding only the certificate. */
    public record Identity(Path keyStore, String keyStorePassword, Path trustStore, String trustStorePassword) {

        /** Environment lookup that supplies this identity's truststore password. */
        public Function<String, String> trustEnv() {
            return name -> ClientTlsContexts.TRUSTSTORE_PASSWORD_ENV.equals(name) ? trustStorePassword : null;
        }

        /** A configuration whose {@code tls.clientTrustStore} is this identity's truststore. */
        public StudyLinkConfig clientConfig() throws ConfigException {
            return config(Map.of("tls.clientTrustStore", trustStore.toAbsolutePath().toString()));
        }

        /**
         * A raw server context from this keystore (no validity checks), for fake test servers. The caller
         * restricts the listener's protocols.
         */
        public SSLContext rawServerContext() throws IOException, GeneralSecurityException {
            KeyStore keyStore = KeyStore.getInstance(STORE_TYPE);
            try (InputStream in = Files.newInputStream(this.keyStore)) {
                keyStore.load(in, keyStorePassword.toCharArray());
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance("PKIX");
            kmf.init(keyStore, keyStorePassword.toCharArray());
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(kmf.getKeyManagers(), new TrustManager[0], new SecureRandom());
            return context;
        }
    }

    /** Generates a valid identity (30 days) with the given SAN. */
    public static Identity create(Path dir, String name, String san) throws IOException, GeneralSecurityException {
        return generate(dir, name, san, null, 30);
    }

    /** Generates an identity whose certificate expired yesterday. */
    public static Identity createExpired(Path dir, String name) throws IOException, GeneralSecurityException {
        return generate(dir, name, SAN_LOOPBACK, "-10d", 9);
    }

    /** Writes an empty PKCS12 store protected by {@code password}. */
    public static Path writeEmptyStore(Path dir, String password) throws IOException, GeneralSecurityException {
        KeyStore empty = KeyStore.getInstance(STORE_TYPE);
        empty.load(null, null);
        Path file = dir.resolve("empty-" + UUID.randomUUID() + ".p12");
        store(empty, file, password);
        return file;
    }

    /** A real configuration on loopback with the given overrides; nothing is bound or created. */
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
        return ConfigLoader.fromProperties(props, "client-notes-test");
    }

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

        KeyStore source = KeyStore.getInstance(STORE_TYPE);
        try (InputStream in = Files.newInputStream(keyStore)) {
            source.load(in, keyStorePassword.toCharArray());
        }
        KeyStore trust = KeyStore.getInstance(STORE_TYPE);
        trust.load(null, null);
        trust.setCertificateEntry(ALIAS, source.getCertificate(ALIAS));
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

    private static void store(KeyStore keyStore, Path file, String password) throws IOException, GeneralSecurityException {
        try (OutputStream out = Files.newOutputStream(file)) {
            keyStore.store(out, password.toCharArray());
        }
    }
}
