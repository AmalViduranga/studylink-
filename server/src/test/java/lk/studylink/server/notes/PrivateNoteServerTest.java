package lk.studylink.server.notes;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.BindingInvalidationListener;
import lk.studylink.shared.model.MembershipView;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.FrameCodec;
import lk.studylink.shared.protocol.NoteProtocol;
import lk.studylink.shared.protocol.NoteProtocolException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Member 4 server tests over real TLS 1.3 on loopback port 0 (protocol.md §3.5; SRS F11, F12, Q05).
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class PrivateNoteServerTest {

    private static final String MARKER = "PURPLE-ELEPHANT-7731";
    private static final int MAX_TEXT = 2048;

    @TempDir
    static Path tlsDir;

    private static TestTlsMaterial.Identity host;
    private static SSLContext serverContext;
    private static SSLContext clientContext;

    private StudyLinkConfig config;
    private RoomSessionRegistry registry;
    private HostInbox inbox;
    private PrivateNoteServer server;

    @BeforeAll
    static void generateMaterial() throws Exception {
        host = TestTlsMaterial.create(tlsDir, "host", TestTlsMaterial.SAN_LOOPBACK);
        serverContext = ServerTlsContexts.create(host.keyStore(), host.keyStorePasswordChars(), "TLSv1.3");
        clientContext = host.clientContext();
    }

    @BeforeEach
    void setUp() throws Exception {
        config = TestTlsMaterial.config(Map.of("limits.maxInboxNotesPerRoom", "3"));
        registry = new RoomSessionRegistry(config);
        inbox = new HostInbox(config.maxInboxNotesPerRoom());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    private PrivateNoteServer start(MembershipView membership) throws IOException {
        server = new PrivateNoteServer("127.0.0.1", 0, config, membership, inbox, serverContext);
        server.start();
        return server;
    }

    private PrivateNoteServer start() throws IOException {
        return start(registry);
    }

    private RoomBinding join(String name, String room) throws Exception {
        String sessionId = registry.registerSession(name).sessionId();
        return registry.joinRoom(sessionId, room);
    }

    private JsonObject send(JsonObject request) throws IOException {
        return TestTlsMaterial.submit(clientContext, server.boundPort(), request);
    }

    private NoteReceipt submitNote(RoomBinding binding, String requestId, String text) throws Exception {
        JsonObject response = send(NoteProtocol.buildPrivateNoteRequest(binding, requestId, text, MAX_TEXT));
        assertNotNull(response, "expected a response");
        return NoteProtocol.parseReceiptResponse(response, requestId);
    }

    private String submitExpectingError(RoomBinding binding, String requestId, String text) throws Exception {
        JsonObject response = send(NoteProtocol.buildPrivateNoteRequest(binding, requestId, text, MAX_TEXT));
        assertNotNull(response, "expected a response");
        NoteProtocolException e = assertThrows(NoteProtocolException.class,
                () -> NoteProtocol.parseReceiptResponse(response, requestId));
        return e.errorCode();
    }

    private static JsonObject rawRequest(String id, RoomBinding binding, String requestId, String text) {
        JsonObject data = new JsonObject();
        data.addProperty("sessionId", binding.sessionId());
        data.addProperty("roomId", binding.roomId());
        data.addProperty("revision", binding.revision());
        data.addProperty("requestId", requestId);
        data.addProperty("text", text);
        JsonObject request = new JsonObject();
        request.addProperty("v", 1);
        if (id != null) {
            request.addProperty("id", id);
        }
        request.addProperty("op", NoteProtocol.OP_PRIVATE_NOTE);
        request.add("data", data);
        return request;
    }

    private static String errorCode(JsonObject response) {
        assertNotNull(response, "expected an error response");
        assertFalse(response.get("ok").getAsBoolean(), () -> "expected an error: " + response);
        return response.getAsJsonObject("error").get("code").getAsString();
    }

    // ---------------------------------------------------------------------------------------------
    // Transport
    // ---------------------------------------------------------------------------------------------

    @Test
    void listenerEnablesOnlyTls13() throws Exception {
        start();
        assertArrayEquals(new String[]{"TLSv1.3"}, server.enabledProtocols());
        try (SSLSocket socket = TestTlsMaterial.connect(clientContext, server.boundPort(), "127.0.0.1")) {
            assertEquals("TLSv1.3", socket.getSession().getProtocol());
        }
    }

    @Test
    void tls12ClientIsRejectedDuringTheHandshake() throws Exception {
        start();
        RoomBinding amal = join("Amal", "netprog");
        // The server answers a TLS 1.2-only ClientHello with a protocol_version alert.
        assertThrows(SSLException.class, () -> TestTlsMaterial.connect(
                host.clientContext("TLSv1.2"), server.boundPort(), "127.0.0.1", new String[]{"TLSv1.2"}));
        assertEquals(0, inbox.size());
        // The server keeps serving TLS 1.3 clients afterwards.
        assertNotNull(submitNote(amal, "q-after-tls12", "still works"));
    }

    @Test
    void plaintextClientCannotSubmitANote() throws Exception {
        start();
        RoomBinding amal = join("Amal", "netprog");
        byte[] plaintextFrame = FrameCodec.encodeFrameBytes(
                NoteProtocol.buildPrivateNoteRequest(amal, "q-plain", MARKER, MAX_TEXT));

        try (Socket plain = new Socket()) {
            plain.connect(new InetSocketAddress("127.0.0.1", server.boundPort()), 3_000);
            plain.setSoTimeout(5_000);
            OutputStream out = plain.getOutputStream();
            out.write(plaintextFrame);
            out.flush();
            assertClosedWithoutJson(plain.getInputStream());
        }
        assertEquals(0, inbox.size(), "a plaintext request must never be stored");
        assertTrue(waitUntil(() -> server.openConnectionCount() == 0), "connection must be closed");
    }

    @Test
    void clientThatNeverHandshakesIsDisconnectedAfterTheTimeout() throws Exception {
        server = new PrivateNoteServer("127.0.0.1", 0, config, registry, inbox, serverContext);
        server.setIoTimeoutMillis(300);
        server.start();
        try (Socket idle = new Socket()) {
            idle.connect(new InetSocketAddress("127.0.0.1", server.boundPort()), 3_000);
            idle.setSoTimeout(5_000);
            long startNanos = System.nanoTime();
            assertClosedWithoutJson(idle.getInputStream());
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos) < 4_000);
        }
        assertTrue(waitUntil(() -> server.openConnectionCount() == 0));
    }

    @Test
    void saturatedServiceClosesExtraConnectionsImmediately() throws Exception {
        server = new PrivateNoteServer("127.0.0.1", 0, config, registry, inbox, serverContext);
        server.setIoTimeoutMillis(10_000);
        server.start();
        int capacity = PrivateNoteServer.WORKER_THREADS + PrivateNoteServer.QUEUE_CAPACITY;
        List<Socket> idle = new ArrayList<>();
        try {
            for (int i = 0; i < capacity; i++) {
                Socket s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", server.boundPort()), 3_000);
                idle.add(s);
            }
            assertTrue(waitUntil(() -> server.openConnectionCount() == capacity));
            try (Socket extra = new Socket()) {
                extra.connect(new InetSocketAddress("127.0.0.1", server.boundPort()), 3_000);
                extra.setSoTimeout(5_000);
                assertClosedWithoutJson(extra.getInputStream());
            }
            assertEquals(capacity, server.openConnectionCount());
        } finally {
            for (Socket s : idle) {
                s.close();
            }
        }
    }

    @Test
    void lifecycleBindsPortZeroRejectsRestartAndReleasesThePort() throws Exception {
        start();
        int port = server.boundPort();
        assertTrue(port > 0);
        assertTrue(server.isRunning());
        assertThrows(IllegalStateException.class, server::start);

        server.close();
        server.close(); // idempotent
        assertFalse(server.isRunning());
        assertThrows(IllegalStateException.class, server::start);
        try (ServerSocket rebind = new ServerSocket()) {
            rebind.setReuseAddress(true);
            rebind.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
            assertTrue(rebind.isBound(), "the notes port must be released after close()");
        }
        assertTrue(waitUntil(() -> Thread.getAllStackTraces().keySet().stream()
                .map(Thread::getName)
                .noneMatch(name -> name.equals("studylink-notes-acceptor-" + port)
                        || name.startsWith("studylink-notes-worker-" + port + "-"))),
                "no notes thread may survive close()");
    }

    @Test
    void boundPortBeforeStartIsAnError() {
        server = new PrivateNoteServer("127.0.0.1", 0, config, registry, inbox, serverContext);
        assertThrows(IllegalStateException.class, server::boundPort);
        assertFalse(server.isRunning());
    }

    // ---------------------------------------------------------------------------------------------
    // Accepting, duplicates and membership
    // ---------------------------------------------------------------------------------------------

    @Test
    void validNoteIsStoredAndTheReceiptContainsNoText() throws Exception {
        start();
        RoomBinding amal = join("Amal", "netprog");
        String text = "Could you explain question 3 again? " + MARKER + " ස 😀";
        JsonObject response = send(NoteProtocol.buildPrivateNoteRequest(amal, "q-1", text, MAX_TEXT));

        assertNotNull(response);
        assertFalse(response.toString().contains(MARKER), "the receipt must never contain the text");
        assertEquals("q-1", response.get("id").getAsString());
        NoteReceipt receipt = NoteProtocol.parseReceiptResponse(response, "q-1");
        assertTrue(NoteProtocol.isValidNoteId(receipt.noteId()));
        assertEquals("netprog", receipt.roomId());

        HostNote stored = inbox.read(receipt.noteId()).orElseThrow();
        assertEquals(text, stored.text());
        assertEquals(amal.sessionId(), stored.sessionId());
        assertEquals(1, inbox.size());
    }

    @Test
    void retryOfTheSameRequestReturnsTheOriginalReceipt() throws Exception {
        start();
        RoomBinding amal = join("Amal", "netprog");
        NoteReceipt first = submitNote(amal, "q-retry", "please check my answer");
        NoteReceipt second = submitNote(amal, "q-retry", "please check my answer");
        assertEquals(first, second);
        assertEquals(1, inbox.size());
    }

    @Test
    void staleBindingIsRejectedAndRetriesAfterARoomSwitchAreStale() throws Exception {
        start();
        RoomBinding amal = join("Amal", "netprog");
        NoteReceipt accepted = submitNote(amal, "q-1", "first");

        RoomBinding moved = registry.joinRoom(amal.sessionId(), "revision");
        assertEquals(NoteProtocol.ERR_STALE_BINDING, submitExpectingError(amal, "q-1", "first"));
        assertEquals(NoteProtocol.ERR_STALE_BINDING, submitExpectingError(amal, "q-2", "new note, old binding"));

        // Revision-only mismatch and an unknown session are stale too.
        RoomBinding oldRevision = new RoomBinding(moved.sessionId(), moved.roomId(), moved.revision() + 7);
        assertEquals(NoteProtocol.ERR_STALE_BINDING, submitExpectingError(oldRevision, "q-3", "x"));
        RoomBinding unknown = new RoomBinding("s-unknown", "netprog", 1L);
        assertEquals(NoteProtocol.ERR_STALE_BINDING, submitExpectingError(unknown, "q-4", "x"));

        assertEquals(1, inbox.size());
        assertEquals(accepted, inbox.read(accepted.noteId()).orElseThrow().receipt());

        // The new binding works normally.
        NoteReceipt fromRevision = submitNote(moved, "q-5", "from revision");
        assertEquals("revision", fromRevision.roomId());
    }

    @Test
    void fullInboxRejectsNewNotesButStillAnswersDuplicates() throws Exception {
        start();
        RoomBinding amal = join("Amal", "netprog");
        RoomBinding kasun = join("Kasun", "netprog");
        NoteReceipt first = submitNote(amal, "q-1", "one");
        submitNote(amal, "q-2", "two");
        submitNote(kasun, "q-1", "three");

        assertEquals(NoteProtocol.ERR_INBOX_FULL, submitExpectingError(kasun, "q-2", "four"));
        assertEquals(first, submitNote(amal, "q-1", "one"));
        assertEquals(3, inbox.size("netprog"));

        RoomBinding nimal = join("Nimal", "workshop");
        assertEquals("workshop", submitNote(nimal, "q-1", "other room").roomId());
    }

    @Test
    void concurrentRetriesOfOneRequestCreateExactlyOneNote() throws Exception {
        start();
        RoomBinding amal = join("Amal", "netprog");
        int clients = 8;
        ExecutorService pool = Executors.newFixedThreadPool(clients);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<NoteReceipt>> futures = new ArrayList<>();
            for (int i = 0; i < clients; i++) {
                futures.add(pool.submit(() -> {
                    go.await();
                    return submitNote(amal, "q-same", "the same note");
                }));
            }
            go.countDown();
            Set<NoteReceipt> receipts = new HashSet<>();
            for (Future<NoteReceipt> f : futures) {
                receipts.add(f.get(20, TimeUnit.SECONDS));
            }
            assertEquals(1, receipts.size(), "every retry must get the original receipt");
            assertEquals(1, inbox.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDistinctNotesAreAllStoredWithDistinctIds() throws Exception {
        config = TestTlsMaterial.config(Map.of());
        inbox = new HostInbox(config.maxInboxNotesPerRoom());
        registry = new RoomSessionRegistry(config);
        start();
        RoomBinding amal = join("Amal", "netprog");
        RoomBinding kasun = join("Kasun", "netprog");
        int perClient = 6;
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<NoteReceipt>> futures = new ArrayList<>();
            for (int i = 0; i < perClient; i++) {
                String requestId = "q-" + i;
                futures.add(pool.submit(() -> submitNote(amal, requestId, "amal " + requestId)));
                futures.add(pool.submit(() -> submitNote(kasun, requestId, "kasun " + requestId)));
            }
            Set<String> noteIds = new HashSet<>();
            for (Future<NoteReceipt> f : futures) {
                noteIds.add(f.get(20, TimeUnit.SECONDS).noteId());
            }
            assertEquals(2 * perClient, noteIds.size());
            assertEquals(2 * perClient, inbox.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void roomSwitchCannotHappenBetweenValidationAndInsertion() throws Exception {
        RoomBinding amal = join("Amal", "netprog");
        AtomicBoolean leaveFinishedInsideGuard = new AtomicBoolean(true);
        AtomicReference<Thread> leaver = new AtomicReference<>();
        CountDownLatch leaveDone = new CountDownLatch(1);

        // Inside the guarded action, a concurrent leaveRoom must block on the registry lock until the
        // inbox insert has finished and the guard is released.
        ProbeMembership probe = new ProbeMembership(registry) {
            @Override
            void insideGuard() {
                Thread t = new Thread(() -> {
                    try {
                        registry.leaveRoom(amal.sessionId());
                    } catch (Exception ignored) {
                        // reported through the latch
                    } finally {
                        leaveDone.countDown();
                    }
                }, "test-leaver");
                leaver.set(t);
                t.start();
                waitForBlocked(t);
                leaveFinishedInsideGuard.set(leaveDone.getCount() == 0);
            }
        };
        start(probe);

        NoteReceipt receipt = submitNote(amal, "q-guarded", "inserted under the guard");
        assertFalse(leaveFinishedInsideGuard.get(), "leaveRoom must not complete while the guard is held");
        assertTrue(leaveDone.await(5, TimeUnit.SECONDS), "leaveRoom completes once the guard is released");
        leaver.get().join(5_000);

        assertEquals(1, inbox.size());
        assertEquals(receipt, inbox.read(receipt.noteId()).orElseThrow().receipt());
        assertFalse(registry.isCurrent(amal));
        assertEquals(NoteProtocol.ERR_STALE_BINDING, submitExpectingError(amal, "q-guarded", "retry"));
    }

    @Test
    void roomSwitchAfterThePrecheckLeadsToStaleBindingAndNothingIsStored() throws Exception {
        RoomBinding amal = join("Amal", "netprog");
        ProbeMembership probe = new ProbeMembership(registry) {
            @Override
            void afterPrecheck(RoomBinding binding) {
                try {
                    registry.joinRoom(binding.sessionId(), "workshop"); // switch rooms in the gap
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        start(probe);

        assertEquals(NoteProtocol.ERR_STALE_BINDING, submitExpectingError(amal, "q-gap", "must not be stored"));
        assertEquals(0, inbox.size());
        assertEquals(1, probe.guardedCalls.get(), "the commit step must have run under the guard");
    }

    // ---------------------------------------------------------------------------------------------
    // Malformed requests and connection handling
    // ---------------------------------------------------------------------------------------------

    @Test
    void invalidTextIsRejectedWithBadRequestOrTooLarge() throws Exception {
        start();
        RoomBinding amal = join("Amal", "netprog");
        assertEquals(NoteProtocol.ERR_BAD_REQUEST, errorCode(send(rawRequest("q-a", amal, "q-a", ""))));
        assertEquals(NoteProtocol.ERR_BAD_REQUEST, errorCode(send(rawRequest("q-b", amal, "q-b", "   \n\t "))));
        assertEquals(NoteProtocol.ERR_BAD_REQUEST, errorCode(send(rawRequest("q-c", amal, "q-c", "bell\u0007"))));
        assertEquals(NoteProtocol.ERR_TOO_LARGE, errorCode(send(rawRequest("q-d", amal, "q-d", "x".repeat(2049)))));
        assertEquals(NoteProtocol.ERR_TOO_LARGE,
                errorCode(send(rawRequest("q-e", amal, "q-e", "ස".repeat(683)))));
        assertEquals(0, inbox.size());

        // Exactly 2,048 UTF-8 bytes is accepted.
        assertEquals("netprog", submitNote(amal, "q-f", "ස".repeat(682) + "ab").roomId());
    }

    @Test
    void studentsCannotListOrReadTheHostInboxOverTheNetwork() throws Exception {
        // SRS T12 / protocol.md §3.5.9: the inbox is read only at the host's local console.
        start();
        RoomBinding amal = join("Amal", "netprog");
        NoteReceipt stored = submitNote(amal, "q-stored", MARKER + " stored for the host");
        for (String op : List.of("INBOX_LIST", "LIST_NOTES", "LIST", "READ_NOTE", "READ", "HOST_INBOX")) {
            JsonObject request = rawRequest("q-" + op, amal, "q-" + op, "please show me the inbox");
            request.addProperty("op", op);
            request.getAsJsonObject("data").addProperty("noteId", stored.noteId());
            request.getAsJsonObject("data").addProperty("roomId", "netprog");
            JsonObject response = send(request);
            assertEquals(NoteProtocol.ERR_UNSUPPORTED_OP, errorCode(response), op);
            assertFalse(response.toString().contains(MARKER), "the reply never contains a stored note's text");
            assertFalse(response.toString().contains(stored.noteId()), "nor its note ID");
        }
        assertEquals(1, inbox.size(), "the refused requests stored nothing");
    }

    @Test
    void wrongVersionOperationOrBindingGetAnErrorResponse() throws Exception {
        start();
        RoomBinding amal = join("Amal", "netprog");

        JsonObject version = rawRequest("q-v", amal, "q-v", "hi");
        version.addProperty("v", 2);
        assertEquals(NoteProtocol.ERR_UNSUPPORTED_VERSION, errorCode(send(version)));

        JsonObject op = rawRequest("q-o", amal, "q-o", "hi");
        op.addProperty("op", "CHAT_SEND");
        assertEquals(NoteProtocol.ERR_UNSUPPORTED_OP, errorCode(send(op)));

        JsonObject noBinding = rawRequest("q-b", amal, "q-b", "hi");
        noBinding.getAsJsonObject("data").remove("revision");
        assertEquals(NoteProtocol.ERR_BAD_REQUEST, errorCode(send(noBinding)));

        JsonObject badRequestId = rawRequest("q-r", amal, "has spaces", "hi");
        assertEquals(NoteProtocol.ERR_BAD_REQUEST, errorCode(send(badRequestId)));
        assertEquals(0, inbox.size());
    }

    @Test
    void requestWithoutIdIsClosedWithoutAResponse() throws Exception {
        start();
        RoomBinding amal = join("Amal", "netprog");
        assertNull(send(rawRequest(null, amal, "q-x", "no envelope id")));
        assertEquals(0, inbox.size());
    }

    @Test
    void malformedFramesAreClosedWithoutAResponse() throws Exception {
        start();
        // Oversized length prefix.
        try (SSLSocket socket = TestTlsMaterial.connect(clientContext, server.boundPort(), "127.0.0.1")) {
            OutputStream out = socket.getOutputStream();
            out.write(new byte[]{0x00, 0x01, 0x00, 0x00});
            out.flush();
            assertTlsClosedWithoutData(socket.getInputStream());
        }
        // Invalid JSON payload.
        try (SSLSocket socket = TestTlsMaterial.connect(clientContext, server.boundPort(), "127.0.0.1")) {
            OutputStream out = socket.getOutputStream();
            byte[] payload = "not json {".getBytes(StandardCharsets.UTF_8);
            out.write(FrameCodec.encodeLengthPrefix(payload.length));
            out.write(payload);
            out.flush();
            assertTlsClosedWithoutData(socket.getInputStream());
        }
        // Truncated frame, then EOF from the client.
        try (SSLSocket socket = TestTlsMaterial.connect(clientContext, server.boundPort(), "127.0.0.1")) {
            OutputStream out = socket.getOutputStream();
            out.write(new byte[]{0x00, 0x00, 0x00, 0x20, '{'});
            out.flush();
            socket.shutdownOutput();
            assertTlsClosedWithoutData(socket.getInputStream());
        }
        assertEquals(0, inbox.size());
        assertTrue(waitUntil(() -> server.openConnectionCount() == 0));
    }

    @Test
    void onlyOneRequestIsServedPerConnection() throws Exception {
        start();
        RoomBinding amal = join("Amal", "netprog");
        try (SSLSocket socket = TestTlsMaterial.connect(clientContext, server.boundPort(), "127.0.0.1")) {
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            FrameCodec.writeFrame(out, NoteProtocol.buildPrivateNoteRequest(amal, "q-1", "first", MAX_TEXT));
            out.flush();
            assertNotNull(NoteProtocol.parseReceiptResponse(FrameCodec.readFrame(in), "q-1"));
            // The server has finished with this connection; a second request is never processed.
            try {
                FrameCodec.writeFrame(out, NoteProtocol.buildPrivateNoteRequest(amal, "q-2", "second", MAX_TEXT));
                out.flush();
            } catch (IOException alreadyClosed) {
                // expected when the close has already arrived
            }
            assertTlsClosedWithoutData(in);
        }
        assertEquals(1, inbox.size());
        assertTrue(waitUntil(() -> server.openConnectionCount() == 0));
    }

    // ---------------------------------------------------------------------------------------------
    // Privacy of logs (SRS Q05)
    // ---------------------------------------------------------------------------------------------

    @Test
    void noteTextNeverAppearsInLogs() throws Exception {
        try (LogCapture logs = new LogCapture()) {
            start();
            RoomBinding amal = join("Amal", "netprog");
            RoomBinding kasun = join("Kasun", "netprog");
            submitNote(amal, "q-1", MARKER + " accepted");
            submitNote(amal, "q-1", MARKER + " duplicate");
            submitNote(kasun, "q-1", MARKER + " second");
            submitNote(kasun, "q-2", MARKER + " third");
            assertEquals(NoteProtocol.ERR_INBOX_FULL, submitExpectingError(kasun, "q-3", MARKER + " full"));
            assertEquals(NoteProtocol.ERR_TOO_LARGE,
                    errorCode(send(rawRequest("q-big", amal, "q-big", MARKER.repeat(200)))));
            assertEquals(NoteProtocol.ERR_BAD_REQUEST,
                    errorCode(send(rawRequest("q-ctl", amal, "q-ctl", MARKER + "\u0000"))));
            JsonObject op = rawRequest("q-op-" + MARKER, amal, "q-op", MARKER);
            op.addProperty("op", "NOT_" + MARKER);
            assertEquals(NoteProtocol.ERR_UNSUPPORTED_OP, errorCode(send(op)));
            assertNull(send(rawRequest(null, amal, "q-noid", MARKER + " no id")));
            RoomBinding forged = new RoomBinding("s-" + MARKER, "netprog-" + MARKER, 1L);
            assertEquals(NoteProtocol.ERR_STALE_BINDING, submitExpectingError(forged, "q-forged", MARKER));
            registry.joinRoom(amal.sessionId(), "revision");
            assertEquals(NoteProtocol.ERR_STALE_BINDING, submitExpectingError(amal, "q-9", MARKER + " stale"));

            // Plaintext attempt carrying the marker.
            try (Socket plain = new Socket()) {
                plain.connect(new InetSocketAddress("127.0.0.1", server.boundPort()), 3_000);
                plain.setSoTimeout(5_000);
                plain.getOutputStream().write(FrameCodec.encodeFrameBytes(rawRequest("q-p", amal, "q-p", MARKER)));
                plain.getOutputStream().flush();
                readUntilClosed(plain.getInputStream());
            }
            server.close();

            List<LogRecord> records = logs.records();
            assertTrue(records.stream().anyMatch(r -> r.getMessage().contains("accepted for room netprog")),
                    () -> "log capture must see the acceptance line: " + logs.messages());
            assertTrue(records.stream().anyMatch(r -> r.getMessage().contains("INBOX_FULL")
                    || r.getMessage().contains("is full")));
            for (LogRecord record : records) {
                String message = String.valueOf(record.getMessage());
                assertFalse(message.contains(MARKER), () -> "log leaked user input: " + message);
                if (record.getParameters() != null) {
                    for (Object parameter : record.getParameters()) {
                        assertFalse(String.valueOf(parameter).contains(MARKER), "log parameter leaked user input");
                    }
                }
                Throwable thrown = record.getThrown();
                while (thrown != null) {
                    assertFalse(String.valueOf(thrown.getMessage()).contains(MARKER), "logged exception leaked input");
                    thrown = thrown.getCause();
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    /** What a peer received before the connection ended. */
    private record Received(byte[] bytes, boolean timedOut) {
        String asText() {
            return new String(bytes, StandardCharsets.ISO_8859_1);
        }
    }

    /** Reads until EOF or a reset (both mean "closed by the server") or the socket's read timeout. */
    private static Received readUntilClosed(InputStream in) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[512];
        try {
            int n;
            while ((n = in.read(buffer)) != -1) {
                bytes.write(buffer, 0, n);
            }
        } catch (SocketTimeoutException timeout) {
            return new Received(bytes.toByteArray(), true);
        } catch (IOException closedOrReset) {
            // A reset or an abrupt TLS close also means the server closed the connection.
        }
        return new Received(bytes.toByteArray(), false);
    }

    /**
     * Asserts that the server closed a raw TCP connection without sending a JSON frame. A raw peer may
     * see a TLS alert record before the close, which is not application data.
     */
    private static void assertClosedWithoutJson(InputStream in) {
        Received received = readUntilClosed(in);
        assertFalse(received.timedOut(), "the server must close the connection");
        assertFalse(received.asText().contains("{"), "no JSON may be sent to this peer");
    }

    /** Asserts that the server closed a TLS connection without sending any application data. */
    private static void assertTlsClosedWithoutData(InputStream in) {
        Received received = readUntilClosed(in);
        assertFalse(received.timedOut(), "the server must close the connection");
        assertEquals(0, received.bytes().length, "no response may be sent");
    }

    private static boolean waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20);
        }
        return condition.getAsBoolean();
    }

    /** Waits until {@code t} is parked or blocked (on the registry lock) or has finished. */
    private static void waitForBlocked(Thread t) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            Thread.State state = t.getState();
            if (state == Thread.State.WAITING || state == Thread.State.BLOCKED
                    || state == Thread.State.TERMINATED) {
                return;
            }
            Thread.onSpinWait();
        }
    }

    /** Delegates to the real registry and lets a test act at the precheck and inside the guard. */
    private static class ProbeMembership implements MembershipView {
        private final RoomSessionRegistry delegate;
        final java.util.concurrent.atomic.AtomicInteger guardedCalls = new java.util.concurrent.atomic.AtomicInteger();

        ProbeMembership(RoomSessionRegistry delegate) {
            this.delegate = delegate;
        }

        void afterPrecheck(RoomBinding binding) {
        }

        void insideGuard() {
        }

        @Override
        public boolean isCurrent(RoomBinding binding) {
            boolean current = delegate.isCurrent(binding);
            if (current) {
                afterPrecheck(binding);
            }
            return current;
        }

        @Override
        public <T, E extends Exception> Optional<T> executeIfCurrent(RoomBinding binding, GuardedAction<T, E> action)
                throws E {
            guardedCalls.incrementAndGet();
            return delegate.executeIfCurrent(binding, () -> {
                insideGuard();
                return action.execute();
            });
        }

        @Override
        public void addInvalidationListener(BindingInvalidationListener listener) {
            delegate.addInvalidationListener(listener);
        }

        @Override
        public void removeInvalidationListener(BindingInvalidationListener listener) {
            delegate.removeInvalidationListener(listener);
        }
    }

    /** Captures every record of the {@code lk.studylink.server.notes} loggers (JUL backend of System.Logger). */
    private static final class LogCapture extends Handler implements AutoCloseable {
        private final Logger logger = Logger.getLogger("lk.studylink.server.notes");
        private final Level previousLevel;
        private final List<LogRecord> records = new CopyOnWriteArrayList<>();

        LogCapture() {
            previousLevel = logger.getLevel();
            setLevel(Level.ALL);
            logger.setLevel(Level.ALL);
            logger.addHandler(this);
        }

        List<LogRecord> records() {
            return List.copyOf(records);
        }

        List<String> messages() {
            return records.stream().map(LogRecord::getMessage).toList();
        }

        @Override
        public void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
            logger.removeHandler(this);
            logger.setLevel(previousLevel);
        }
    }
}
