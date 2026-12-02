package lk.studylink.client.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.net.ssl.SSLContext;
import lk.studylink.client.notes.PrivateNoteException.Kind;
import lk.studylink.server.notes.HostInbox;
import lk.studylink.server.notes.HostNote;
import lk.studylink.server.notes.PrivateNoteServer;
import lk.studylink.server.notes.PrivateNoteService;
import lk.studylink.server.notes.ServerTlsContexts;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.NoteProtocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link PrivateNoteClient} against the real M4 {@link PrivateNoteServer} over TLS 1.3 on loopback port 0.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PrivateNoteClientTest {

    @TempDir
    static Path tlsDir;

    private static ClientTestTlsMaterial.Identity host;
    private static ClientTestTlsMaterial.Identity other;
    private static SSLContext serverContext;

    private StudyLinkConfig serverConfig;
    private RoomSessionRegistry registry;
    private HostInbox inbox;
    private PrivateNoteServer server;

    @BeforeAll
    static void generateMaterial() throws Exception {
        host = ClientTestTlsMaterial.create(tlsDir, "host", ClientTestTlsMaterial.SAN_LOOPBACK);
        other = ClientTestTlsMaterial.create(tlsDir, "other", ClientTestTlsMaterial.SAN_LOOPBACK);
        char[] password = host.keyStorePassword().toCharArray();
        serverContext = ServerTlsContexts.create(host.keyStore(), password, "TLSv1.3");
    }

    @BeforeEach
    void startServer() throws Exception {
        serverConfig = ClientTestTlsMaterial.config(Map.of("limits.maxInboxNotesPerRoom", "2"));
        registry = new RoomSessionRegistry(serverConfig);
        inbox = new HostInbox(serverConfig.maxInboxNotesPerRoom());
        server = new PrivateNoteServer("127.0.0.1", 0, serverConfig, registry, inbox, serverContext);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.close();
    }

    private RoomBinding join(String name, String room) throws Exception {
        return registry.joinRoom(registry.registerSession(name).sessionId(), room);
    }

    /** A client that trusts {@code trusted} and checks the binding against the registry. */
    private PrivateNoteClient client(ClientTestTlsMaterial.Identity trusted, String sessionId) throws Exception {
        Supplier<Optional<RoomBinding>> binding = sessionId == null ? null : () -> registry.currentBinding(sessionId);
        return new PrivateNoteClient("127.0.0.1", server.boundPort(), trusted.clientConfig(), binding, trusted.trustEnv());
    }

    @Test
    void submitsANoteOverVerifiedTls13AndReturnsTheReceipt() throws Exception {
        RoomBinding amal = join("Amal", "netprog");
        PrivateNoteClient client = client(host, amal.sessionId());
        PendingNote note = client.prepare("Could you explain question 3 again? ස 😀");
        assertEquals(amal, note.binding());

        NoteReceipt receipt = client.submit(note);
        assertTrue(NoteProtocol.isValidNoteId(receipt.noteId()));
        assertEquals(note.requestId(), receipt.requestId());
        assertEquals("netprog", receipt.roomId());

        HostNote stored = inbox.read(receipt.noteId()).orElseThrow();
        assertEquals("Could you explain question 3 again? ස 😀", stored.text());
        assertEquals(amal.sessionId(), stored.sessionId());
        assertEquals(1, inbox.size());
    }

    @Test
    void retryingTheSamePendingNoteReturnsTheOriginalReceiptAndStoresOnce() throws Exception {
        RoomBinding amal = join("Amal", "netprog");
        PrivateNoteClient client = client(host, amal.sessionId());
        PendingNote note = client.prepare("Please check my answer");

        NoteReceipt first = client.submit(note);
        NoteReceipt retry = client.submit(note);
        assertEquals(first, retry);
        assertEquals(1, inbox.size());

        // A new PendingNote is a new submission, even with the same text.
        NoteReceipt second = client.submit(client.prepare("Please check my answer"));
        assertNotEquals(first.noteId(), second.noteId());
        assertEquals(2, inbox.size());
    }

    @Test
    void staleBindingIsRejectedByTheHostAndRequiresANewNote() throws Exception {
        RoomBinding amal = join("Amal", "netprog");
        PrivateNoteClient withoutLocalCheck = client(host, null);
        PendingNote note = withoutLocalCheck.prepare(amal, "written in netprog");
        registry.joinRoom(amal.sessionId(), "revision");

        PrivateNoteException e = assertThrows(PrivateNoteException.class, () -> withoutLocalCheck.submit(note));
        assertEquals(Kind.SERVER_REJECTED, e.kind());
        assertTrue(e.hasErrorCode(NoteProtocol.ERR_STALE_BINDING));
        assertTrue(e.requiresNewNote());
        assertFalse(e.canRetrySameNote());
        assertFalse(e.isOutcomeUncertain());
        assertEquals(0, inbox.size());
    }

    @Test
    void roomSwitchIsDetectedLocallyBeforeConnecting() throws Exception {
        RoomBinding amal = join("Amal", "netprog");
        PrivateNoteClient client = client(host, amal.sessionId());
        PendingNote note = client.prepare("written in netprog");
        RoomBinding moved = registry.joinRoom(amal.sessionId(), "revision");

        PrivateNoteException e = assertThrows(PrivateNoteException.class, () -> client.submit(note));
        assertEquals(Kind.BINDING_CHANGED, e.kind());
        assertTrue(e.requiresNewNote());
        assertEquals(0, inbox.size());

        // The same text as a new note from the current room is accepted.
        PendingNote fresh = client.prepare(note.text());
        assertEquals(moved, fresh.binding());
        assertNotEquals(note.requestId(), fresh.requestId());
        assertEquals("revision", client.submit(fresh).roomId());
    }

    @Test
    void fullInboxIsRejectedButARetryOfAStoredNoteStillGetsItsReceipt() throws Exception {
        RoomBinding amal = join("Amal", "netprog");
        PrivateNoteClient client = client(host, amal.sessionId());
        PendingNote first = client.prepare("one");
        NoteReceipt firstReceipt = client.submit(first);
        client.submit(client.prepare("two"));

        PrivateNoteException e = assertThrows(PrivateNoteException.class, () -> client.submit(client.prepare("three")));
        assertEquals(Kind.SERVER_REJECTED, e.kind());
        assertTrue(e.hasErrorCode(NoteProtocol.ERR_INBOX_FULL));
        assertEquals("The host's private-note inbox for this room is full.", e.getMessage());
        assertFalse(e.canRetrySameNote());

        assertEquals(firstReceipt, client.submit(first));
        assertEquals(2, inbox.size());
    }

    @Test
    void untrustedHostCertificateIsRejectedBeforeAnyNoteIsSent() throws Exception {
        RoomBinding amal = join("Amal", "netprog");
        PrivateNoteClient trustsOther = client(other, amal.sessionId());
        PendingNote note = trustsOther.prepare("must never reach an unverified host");

        PrivateNoteException e = assertThrows(PrivateNoteException.class, () -> trustsOther.submit(note));
        assertEquals(Kind.HOST_NOT_VERIFIED, e.kind());
        assertFalse(e.isOutcomeUncertain());
        assertTrue(e.canRetrySameNote());
        assertEquals(0, inbox.size());
    }

    @Test
    void connectionRefusedIsReportedAsServiceUnavailable() throws Exception {
        RoomBinding amal = join("Amal", "netprog");
        int closedPort = freeLoopbackPort();
        PrivateNoteClient client = new PrivateNoteClient("127.0.0.1", closedPort, host.clientConfig(),
                () -> registry.currentBinding(amal.sessionId()), host.trustEnv());

        PrivateNoteException e = assertThrows(PrivateNoteException.class, () -> client.submit(client.prepare("hello")));
        assertEquals(Kind.SERVICE_UNAVAILABLE, e.kind());
        assertFalse(e.isOutcomeUncertain());
        assertTrue(e.canRetrySameNote());
        assertTrue(e.getMessage().contains("not available"), e.getMessage());
    }

    @Test
    void unavailableNotesServiceOnTheHostIsReportedAsServiceUnavailable() throws Exception {
        int notesPort = freeLoopbackPort();
        StudyLinkConfig hostConfig = ClientTestTlsMaterial.config(Map.of(
                "port.notes", Integer.toString(notesPort),
                "tls.serverStore", tlsDir.resolve("missing").resolve("host.p12").toAbsolutePath().toString()));
        RoomSessionRegistry hostRegistry = new RoomSessionRegistry(hostConfig);
        try (PrivateNoteService unavailable = PrivateNoteService.start(hostConfig, hostRegistry,
                name -> host.keyStorePassword())) {
            assertFalse(unavailable.isRunning(), "M4 must be unavailable without the keystore");
            RoomBinding amal = hostRegistry.joinRoom(hostRegistry.registerSession("Amal").sessionId(), "netprog");
            PrivateNoteClient client = new PrivateNoteClient("127.0.0.1", notesPort, host.clientConfig(),
                    () -> hostRegistry.currentBinding(amal.sessionId()), host.trustEnv());

            PrivateNoteException e = assertThrows(PrivateNoteException.class,
                    () -> client.submit(client.prepare("is anyone there?")));
            assertEquals(Kind.SERVICE_UNAVAILABLE, e.kind());
            assertFalse(e.isOutcomeUncertain());
        }
    }

    private static int freeLoopbackPort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return probe.getLocalPort();
        }
    }
}
