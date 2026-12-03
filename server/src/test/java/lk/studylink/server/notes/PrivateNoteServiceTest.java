package lk.studylink.server.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.NoteProtocol;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Startup policy of private notes (protocol.md §3.5.1): any TLS-material problem leaves only M4
 * unavailable with nothing bound on the notes port; a bind failure is reported to the caller.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PrivateNoteServiceTest {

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

    private static int freeLoopbackPort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return probe.getLocalPort();
        }
    }

    /** Starts with {@code store}/{@code password} and asserts M4 is unavailable and the port unbound. */
    private static String assertUnavailable(Path store, String password, String expectedReason) throws Exception {
        StudyLinkConfig config = TestTlsMaterial.configWithStore(store);
        int port = freeLoopbackPort();
        PrivateNoteService service = PrivateNoteService.start("127.0.0.1", port, config,
                new RoomSessionRegistry(config), env(password));
        try {
            assertFalse(service.isRunning());
            String reason = service.unavailableReason().orElseThrow();
            assertTrue(reason.contains(expectedReason), reason);
            for (String secret : new String[]{host.keyStorePassword(), other.keyStorePassword(),
                    expired.keyStorePassword()}) {
                assertFalse(reason.contains(secret), "the reason must not contain a password");
            }
            assertTrue(service.inbox().isEmpty());
            assertThrows(IllegalStateException.class, service::boundPort);

            // Nothing listens on the notes port: no TLS listener and no plaintext fallback.
            try (Socket client = new Socket()) {
                assertThrows(ConnectException.class,
                        () -> client.connect(new InetSocketAddress("127.0.0.1", port), 1_000));
            }
            try (ServerSocket rebind = new ServerSocket()) {
                rebind.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
                assertTrue(rebind.isBound(), "the notes port must stay free");
            }
            return reason;
        } finally {
            service.close(); // a no-op for an unavailable service
        }
    }

    @Test
    void missingKeyStoreLeavesNotesUnavailableAndThePortUnbound() throws Exception {
        assertUnavailable(tlsDir.resolve("missing").resolve("host.p12"), host.keyStorePassword(), "keystore not found");
    }

    @Test
    void missingPasswordVariableLeavesNotesUnavailable() throws Exception {
        assertUnavailable(host.keyStore(), null, ServerTlsContexts.KEYSTORE_PASSWORD_ENV + " is not set");
    }

    @Test
    void wrongPasswordLeavesNotesUnavailable() throws Exception {
        assertUnavailable(host.keyStore(), other.keyStorePassword(), "wrong password");
    }

    @Test
    void truststoreInsteadOfKeyStoreLeavesNotesUnavailable() throws Exception {
        assertUnavailable(host.trustStore(), host.trustStorePassword(), "contains no private key");
    }

    @Test
    void mismatchedCertificateLeavesNotesUnavailable() throws Exception {
        assertUnavailable(TestTlsMaterial.writeMismatchedKeyStore(tlsDir, host, other), host.keyStorePassword(),
                "does not match its private key");
    }

    @Test
    void expiredCertificateLeavesNotesUnavailable() throws Exception {
        assertUnavailable(expired.keyStore(), expired.keyStorePassword(), "expired");
    }

    @Test
    void validMaterialStartsTheTlsListenerAndCloseReleasesThePort() throws Exception {
        StudyLinkConfig config = TestTlsMaterial.configWithStore(host.keyStore());
        RoomSessionRegistry registry = new RoomSessionRegistry(config);
        PrivateNoteService service = PrivateNoteService.start("127.0.0.1", 0, config, registry,
                env(host.keyStorePassword()));
        int port;
        try {
            assertTrue(service.isRunning());
            assertTrue(service.unavailableReason().isEmpty());
            assertEquals(100, service.inbox().orElseThrow().maxNotesPerRoom());
            port = service.boundPort();

            String sessionId = registry.registerSession("Amal").sessionId();
            RoomBinding binding = registry.joinRoom(sessionId, "netprog");
            NoteReceipt receipt = NoteProtocol.parseReceiptResponse(TestTlsMaterial.submit(host.clientContext(), port,
                    NoteProtocol.buildPrivateNoteRequest(binding, "q-1", "hello host", 2048)), "q-1");
            assertEquals("hello host", service.inbox().orElseThrow().read(receipt.noteId()).orElseThrow().text());
        } finally {
            service.close();
        }
        service.close(); // idempotent
        assertFalse(service.isRunning());
        try (ServerSocket rebind = new ServerSocket()) {
            rebind.setReuseAddress(true);
            rebind.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
            assertTrue(rebind.isBound());
        }
    }

    @Test
    void bindFailureIsReportedToTheCaller() throws Exception {
        StudyLinkConfig config = TestTlsMaterial.configWithStore(host.keyStore());
        try (ServerSocket occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int port = occupied.getLocalPort();
            assertThrows(IOException.class, () -> PrivateNoteService.start("127.0.0.1", port, config,
                    new RoomSessionRegistry(config), env(host.keyStorePassword())));
        }
    }

    @Test
    void configuredPortAndHostAreUsedByTheProductionEntryPoint() throws Exception {
        int port = freeLoopbackPort();
        StudyLinkConfig config = TestTlsMaterial.config(Map.of(
                "tls.serverStore", host.keyStore().toAbsolutePath().toString(),
                "port.notes", Integer.toString(port)));
        try (PrivateNoteService service = PrivateNoteService.start(config, new RoomSessionRegistry(config),
                env(host.keyStorePassword()))) {
            assertTrue(service.isRunning());
            assertEquals(port, service.boundPort());
            assertEquals("127.0.0.1", service.boundAddress().getAddress().getHostAddress());
        }
    }
}
