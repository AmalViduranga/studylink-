package lk.studylink.client.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import lk.studylink.client.notes.PrivateNoteException.Kind;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.server.notes.HostInbox;
import lk.studylink.server.notes.PrivateNoteServer;
import lk.studylink.server.notes.ServerTlsContexts;
import lk.studylink.server.rooms.RoomControlServer;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.model.RoomBinding;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link PrivateNoteClient#forRoomClient} with a real {@link RoomControlServer}, {@link RoomClient} and
 * {@link PrivateNoteServer} sharing one {@link RoomSessionRegistry}: the client uses the room
 * connection's exact host string, the advertised notes port and the room session's binding.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PrivateNoteClientRoomIntegrationTest {

    @TempDir
    static Path tlsDir;

    private static ClientTestTlsMaterial.Identity host;
    private static SSLContext serverContext;

    private RoomSessionRegistry registry;
    private HostInbox inbox;
    private PrivateNoteServer notesServer;
    private RoomControlServer roomsServer;
    private StudyLinkConfig config;

    @BeforeAll
    static void generateMaterial() throws Exception {
        host = ClientTestTlsMaterial.create(tlsDir, "host", ClientTestTlsMaterial.SAN_LOOPBACK);
        serverContext = ServerTlsContexts.create(host.keyStore(), host.keyStorePassword().toCharArray(), "TLSv1.3");
    }

    @BeforeEach
    void startServers() throws Exception {
        StudyLinkConfig bootstrap = ClientTestTlsMaterial.config(Map.of());
        registry = new RoomSessionRegistry(bootstrap);
        inbox = new HostInbox(bootstrap.maxInboxNotesPerRoom());
        notesServer = new PrivateNoteServer("127.0.0.1", 0, bootstrap, registry, inbox, serverContext);
        notesServer.start();
        // HELLO advertises config ports, so advertise the ephemeral notes port actually bound.
        config = ClientTestTlsMaterial.config(Map.of(
                "port.notes", Integer.toString(notesServer.boundPort()),
                "tls.clientTrustStore", host.trustStore().toAbsolutePath().toString()));
        roomsServer = new RoomControlServer("127.0.0.1", 0, config, registry);
        roomsServer.start();
    }

    @AfterEach
    void stopServers() {
        roomsServer.close();
        notesServer.close();
    }

    @Test
    void usesTheRoomConnectionsHostAdvertisedPortAndBinding() throws Exception {
        try (RoomClient roomClient = new RoomClient(config, 3_000, false)) {
            assertThrows(IllegalStateException.class,
                    () -> PrivateNoteClient.forRoomClient(roomClient, config, host.trustEnv()));
            roomClient.connect("127.0.0.1", roomsServer.boundPort(), "Amal");
            RoomBinding binding = roomClient.join("netprog");

            PrivateNoteClient client = PrivateNoteClient.forRoomClient(roomClient, config, host.trustEnv());
            assertEquals("127.0.0.1", client.host());
            assertEquals(notesServer.boundPort(), client.port(), "the notes port comes from HELLO");
            assertEquals(2048, client.maxNoteTextBytes());

            PendingNote note = client.prepare("Could you share the slides from today?");
            assertEquals(binding, note.binding());
            NoteReceipt receipt = client.submit(note);
            assertEquals("netprog", receipt.roomId());
            assertEquals("Could you share the slides from today?", inbox.read(receipt.noteId()).orElseThrow().text());
        }
    }

    @Test
    void roomSwitchMakesOldNotesStaleAndNewNotesUseTheNewRoom() throws Exception {
        try (RoomClient roomClient = new RoomClient(config, 3_000, false)) {
            roomClient.connect("127.0.0.1", roomsServer.boundPort(), "Kasun");
            roomClient.join("netprog");
            PrivateNoteClient client = PrivateNoteClient.forRoomClient(roomClient, config, host.trustEnv());
            PendingNote written = client.prepare("draft written in netprog");

            roomClient.join("revision");
            PrivateNoteException e = assertThrows(PrivateNoteException.class, () -> client.submit(written));
            assertEquals(Kind.BINDING_CHANGED, e.kind());
            assertTrue(e.requiresNewNote());

            PendingNote rewritten = client.prepare(written.text());
            assertNotEquals(written.requestId(), rewritten.requestId());
            assertEquals("revision", client.submit(rewritten).roomId());
            assertEquals(1, inbox.size());

            roomClient.close();
            assertEquals(Kind.BINDING_CHANGED,
                    assertThrows(PrivateNoteException.class, () -> client.submit(rewritten)).kind());
            assertThrows(IllegalStateException.class,
                    () -> PrivateNoteClient.forRoomClient(roomClient, config, host.trustEnv()));
        }
    }

    @Test
    void hostnameTypedForTheRoomConnectionIsTheNameVerified() throws Exception {
        try (RoomClient roomClient = new RoomClient(config, 3_000, false)) {
            roomClient.connect("localhost", roomsServer.boundPort(), "Nimal");
            roomClient.join("workshop");

            PrivateNoteClient client = PrivateNoteClient.forRoomClient(roomClient, config, host.trustEnv());
            assertEquals("localhost", client.host(), "the exact host string typed by the student");
            assertEquals("workshop", client.submit(client.prepare("hello from localhost")).roomId());
        }
    }
}
