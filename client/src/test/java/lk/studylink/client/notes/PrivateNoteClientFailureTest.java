package lk.studylink.client.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import lk.studylink.client.notes.PrivateNoteException.Kind;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.FrameCodec;
import lk.studylink.shared.protocol.NoteProtocol;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@link PrivateNoteClient} failure handling against small fake servers: certificate and identity
 * checks, TLS version, plaintext peers, every server error code, malformed answers, lost answers and
 * retries, local checks that never connect, and log privacy.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PrivateNoteClientFailureTest {

    private static final String MARKER = "PURPLE-ELEPHANT-7731";
    private static final RoomBinding BINDING = new RoomBinding("s-amal", "netprog", 3L);
    private static final String[] TLS13 = {"TLSv1.3"};

    @TempDir
    static Path tlsDir;

    private static ClientTestTlsMaterial.Identity host;
    private static ClientTestTlsMaterial.Identity expired;
    private static ClientTestTlsMaterial.Identity foreignNames;
    private static ClientTestTlsMaterial.Identity ipOnly;
    private static ClientTestTlsMaterial.Identity dnsOnly;

    @BeforeAll
    static void generateMaterial() throws Exception {
        host = ClientTestTlsMaterial.create(tlsDir, "host", ClientTestTlsMaterial.SAN_LOOPBACK);
        expired = ClientTestTlsMaterial.createExpired(tlsDir, "expired");
        foreignNames = ClientTestTlsMaterial.create(tlsDir, "foreign", "DNS:other-host.example,IP:10.0.0.99");
        ipOnly = ClientTestTlsMaterial.create(tlsDir, "iponly", "IP:127.0.0.1");
        dnsOnly = ClientTestTlsMaterial.create(tlsDir, "dnsonly", "DNS:localhost");
    }

    // ---------------------------------------------------------------------------------------------
    // Client construction helpers
    // ---------------------------------------------------------------------------------------------

    /** A client for {@code hostString}:{@code port} trusting {@code trusted}, with the given timeouts. */
    private static PrivateNoteClient client(String hostString, int port, ClientTestTlsMaterial.Identity trusted,
                                            int ioTimeoutMs) throws Exception {
        var config = trusted.clientConfig();
        Function<String, String> env = trusted.trustEnv();
        return new PrivateNoteClient(hostString, port, config.maxNoteTextBytes(), 3_000, ioTimeoutMs,
                () -> ClientTlsContexts.fromConfig(config, env), () -> Optional.of(BINDING));
    }

    private static PrivateNoteClient client(int port, ClientTestTlsMaterial.Identity trusted) throws Exception {
        return client("127.0.0.1", port, trusted, 5_000);
    }

    private static PendingNote note(String text) throws PrivateNoteException {
        return PendingNote.create(BINDING, text, 2048);
    }

    private static PrivateNoteException submitFails(PrivateNoteClient client, PendingNote note) {
        return assertThrows(PrivateNoteException.class, () -> client.submit(note));
    }

    private static JsonObject receiptFor(JsonObject request) {
        JsonObject data = request.getAsJsonObject("data");
        return NoteProtocol.buildReceiptResponse(request.get("id").getAsString(), new NoteReceipt("n-0123456789ab",
                data.get("requestId").getAsString(), data.get("roomId").getAsString(), System.currentTimeMillis()));
    }

    // ---------------------------------------------------------------------------------------------
    // Certificates, identity and TLS version
    // ---------------------------------------------------------------------------------------------

    @Test
    void successfulSubmissionNegotiatesTls13() throws Exception {
        try (FakeServer server = FakeServer.tls(host, TLS13, FakeServer.respond(PrivateNoteClientFailureTest::receiptFor))) {
            PendingNote note = note("hello host");
            NoteReceipt receipt = client(server.port(), host).submit(note);
            assertEquals(note.requestId(), receipt.requestId());
            assertEquals(List.of("TLSv1.3"), server.negotiatedProtocols());
            assertEquals(1, server.requests().size());
        }
    }

    @Test
    void tls12OnlyServerIsRejected() throws Exception {
        try (FakeServer server = FakeServer.tls(host, new String[]{"TLSv1.2"},
                FakeServer.respond(PrivateNoteClientFailureTest::receiptFor))) {
            PrivateNoteException e = submitFails(client(server.port(), host), note(MARKER));
            assertEquals(Kind.HOST_NOT_VERIFIED, e.kind());
            assertFalse(e.isOutcomeUncertain());
            assertTrue(server.requests().isEmpty(), "no note may be sent without TLS 1.3");
            assertTrue(server.negotiatedProtocols().isEmpty());
        }
    }

    @Test
    void expiredHostCertificateIsRejectedEvenWhenItIsInTheTruststore() throws Exception {
        try (FakeServer server = FakeServer.tls(expired, TLS13, FakeServer.respond(PrivateNoteClientFailureTest::receiptFor))) {
            PrivateNoteException e = submitFails(client(server.port(), expired), note(MARKER));
            assertEquals(Kind.HOST_NOT_VERIFIED, e.kind());
            assertTrue(e.getMessage().contains("expired"), e.getMessage());
            assertFalse(e.isOutcomeUncertain());
            assertTrue(server.requests().isEmpty(), "no note may be sent to a host with an expired certificate");
        }
    }

    @Test
    void trustedCertificateForAnotherHostIsRejected() throws Exception {
        try (FakeServer server = FakeServer.tls(foreignNames, TLS13, FakeServer.respond(PrivateNoteClientFailureTest::receiptFor))) {
            PrivateNoteException byIp = submitFails(client(server.port(), foreignNames), note(MARKER));
            assertEquals(Kind.HOST_NOT_VERIFIED, byIp.kind());
            PrivateNoteException byName = submitFails(client("localhost", server.port(), foreignNames, 5_000), note(MARKER));
            assertEquals(Kind.HOST_NOT_VERIFIED, byName.kind());
            assertTrue(server.requests().isEmpty(), "being in the truststore is not enough: the SAN must match");
        }
    }

    @Test
    void certificateIsCheckedAgainstTheExactHostStringUsed() throws Exception {
        try (FakeServer ipServer = FakeServer.tls(ipOnly, TLS13, FakeServer.respond(PrivateNoteClientFailureTest::receiptFor));
             FakeServer dnsServer = FakeServer.tls(dnsOnly, TLS13, FakeServer.respond(PrivateNoteClientFailureTest::receiptFor))) {
            // SAN IP:127.0.0.1 only: accepted for "127.0.0.1", rejected for "localhost".
            assertNotNull(client("127.0.0.1", ipServer.port(), ipOnly, 5_000).submit(note("by ip")));
            assertEquals(Kind.HOST_NOT_VERIFIED,
                    submitFails(client("localhost", ipServer.port(), ipOnly, 5_000), note(MARKER)).kind());
            assertEquals(1, ipServer.requests().size());

            // SAN DNS:localhost only: accepted for "localhost", rejected for "127.0.0.1".
            assertNotNull(client("localhost", dnsServer.port(), dnsOnly, 5_000).submit(note("by name")));
            assertEquals(Kind.HOST_NOT_VERIFIED,
                    submitFails(client("127.0.0.1", dnsServer.port(), dnsOnly, 5_000), note(MARKER)).kind());
            assertEquals(1, dnsServer.requests().size());
        }
    }

    @Test
    void plaintextServerNeverReceivesTheNote() throws Exception {
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        try (FakeServer server = FakeServer.plain((socket, index) -> {
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[4096];
            int n = in.read(buffer); // the client's first bytes
            if (n > 0) {
                synchronized (received) {
                    received.write(buffer, 0, n);
                }
            }
            // Answer in plaintext as if this were a note server.
            JsonObject fakeReceipt = new JsonObject();
            fakeReceipt.addProperty("v", 1);
            fakeReceipt.addProperty("id", "q-plaintext");
            fakeReceipt.addProperty("ok", true);
            FrameCodec.writeFrame(socket.getOutputStream(), fakeReceipt);
            socket.getOutputStream().flush();
            while ((n = in.read(buffer)) != -1) {
                synchronized (received) {
                    received.write(buffer, 0, n);
                }
            }
        })) {
            PrivateNoteException e = submitFails(client(server.port(), host), note(MARKER + " plaintext"));
            assertTrue(e.kind() == Kind.HOST_NOT_VERIFIED || e.kind() == Kind.SERVICE_UNAVAILABLE, e.kind().name());
            assertFalse(e.isOutcomeUncertain());
            assertTrue(server.awaitHandlersDone());
            byte[] bytes;
            synchronized (received) {
                bytes = received.toByteArray();
            }
            assertTrue(bytes.length > 0, "the client must have started a TLS handshake");
            assertEquals(0x16, bytes[0] & 0xFF, "the first byte must be a TLS handshake record, never a frame");
            assertFalse(new String(bytes, StandardCharsets.ISO_8859_1).contains(MARKER),
                    "a plaintext peer must never receive the note text");
        }
    }

    @Test
    void serverThatClosesDuringTheHandshakeIsUnavailable() throws Exception {
        try (FakeServer server = FakeServer.plain((socket, index) -> {
            socket.getInputStream().read(new byte[4096]);
            socket.close();
        })) {
            PrivateNoteException e = submitFails(client(server.port(), host), note(MARKER));
            assertEquals(Kind.SERVICE_UNAVAILABLE, e.kind());
            assertFalse(e.isOutcomeUncertain());
            assertTrue(e.canRetrySameNote());
        }
    }

    @Test
    void serverThatNeverAnswersTheHandshakeTimesOutAsUnavailable() throws Exception {
        try (FakeServer server = FakeServer.plain((socket, index) -> {
            socket.getInputStream().read(new byte[4096]); // the ClientHello, never answered
            FakeServer.sleepUntilClosed(socket);
        })) {
            PrivateNoteException e = submitFails(client("127.0.0.1", server.port(), host, 500), note(MARKER));
            assertEquals(Kind.SERVICE_UNAVAILABLE, e.kind());
            assertFalse(e.isOutcomeUncertain());
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Server answers
    // ---------------------------------------------------------------------------------------------

    static Stream<Arguments> serverErrors() {
        return Stream.of(
                Arguments.of(NoteProtocol.ERR_STALE_BINDING, "You are no longer in this room", true),
                Arguments.of(NoteProtocol.ERR_INBOX_FULL, "inbox for this room is full", false),
                Arguments.of(NoteProtocol.ERR_TOO_LARGE, "longer than the host allows", false),
                Arguments.of(NoteProtocol.ERR_BAD_REQUEST, "rejected the note as invalid", false),
                Arguments.of(NoteProtocol.ERR_UNSUPPORTED_VERSION, "does not support this version", false),
                Arguments.of(NoteProtocol.ERR_UNSUPPORTED_OP, "does not support this version", false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("serverErrors")
    void serverErrorCodesAreReportedAsRejections(String code, String expectedMessage, boolean newNote) throws Exception {
        try (FakeServer server = FakeServer.tls(host, TLS13, FakeServer.respond(request ->
                NoteProtocol.buildErrorResponse(request.get("id").getAsString(), code, "server text " + code)))) {
            PrivateNoteException e = submitFails(client(server.port(), host), note(MARKER));
            assertEquals(Kind.SERVER_REJECTED, e.kind());
            assertTrue(e.hasErrorCode(code));
            assertTrue(e.getMessage().contains(expectedMessage), e.getMessage());
            assertFalse(e.getMessage().contains("server text"), "clients branch on error.code only");
            assertFalse(e.isOutcomeUncertain());
            assertFalse(e.canRetrySameNote());
            assertEquals(newNote, e.requiresNewNote());
        }
    }

    @Test
    void unknownErrorCodeIsStillARejection() throws Exception {
        try (FakeServer server = FakeServer.tls(host, TLS13, FakeServer.respond(request -> {
            JsonObject error = new JsonObject();
            error.addProperty("code", "SOMETHING_NEW");
            error.addProperty("message", "future error");
            JsonObject response = new JsonObject();
            response.addProperty("v", 1);
            response.addProperty("id", request.get("id").getAsString());
            response.addProperty("ok", false);
            response.add("error", error);
            return response;
        }))) {
            PrivateNoteException e = submitFails(client(server.port(), host), note(MARKER));
            assertEquals(Kind.SERVER_REJECTED, e.kind());
            assertTrue(e.hasErrorCode("SOMETHING_NEW"));
            assertEquals("The host rejected the note.", e.getMessage());
        }
    }

    @Test
    void malformedOrMismatchedAnswersAreUncertainProtocolViolations() throws Exception {
        List<Function<JsonObject, JsonObject>> badAnswers = List.of(
                request -> { // ok:true without a receipt
                    JsonObject response = new JsonObject();
                    response.addProperty("v", 1);
                    response.addProperty("id", request.get("id").getAsString());
                    response.addProperty("ok", true);
                    response.add("data", new JsonObject());
                    return response;
                },
                request -> { // receipt for another request
                    JsonObject response = receiptFor(request);
                    response.addProperty("id", "q-someone-else");
                    return response;
                },
                request -> NoteProtocol.buildReceiptResponse(request.get("id").getAsString(), // receipt for another room
                        new NoteReceipt("n-0123456789ab", request.getAsJsonObject("data").get("requestId").getAsString(),
                                "workshop", 1L)));
        for (Function<JsonObject, JsonObject> answer : badAnswers) {
            try (FakeServer server = FakeServer.tls(host, TLS13, FakeServer.respond(answer))) {
                PrivateNoteException e = submitFails(client(server.port(), host), note(MARKER));
                assertEquals(Kind.PROTOCOL_VIOLATION, e.kind());
                assertTrue(e.isOutcomeUncertain(), "the note may have been stored");
                assertTrue(e.canRetrySameNote());
            }
        }
    }

    @Test
    void connectionClosedAfterTheRequestIsAnUncertainOutcome() throws Exception {
        try (FakeServer server = FakeServer.tls(host, TLS13, FakeServer.readThenClose())) {
            PrivateNoteException e = submitFails(client(server.port(), host), note(MARKER));
            assertEquals(Kind.NO_RESPONSE, e.kind());
            assertTrue(e.isOutcomeUncertain());
            assertTrue(e.canRetrySameNote());
            assertEquals(1, server.requests().size(), "the request reached the host");
        }
    }

    @Test
    void missingAnswerTimesOutAsAnUncertainOutcome() throws Exception {
        try (FakeServer server = FakeServer.tls(host, TLS13, (socket, index) -> {
            FakeServer.recordRequest(socket);
            FakeServer.sleepUntilClosed(socket);
        })) {
            PrivateNoteException e = submitFails(client("127.0.0.1", server.port(), host, 500), note(MARKER));
            assertEquals(Kind.NO_RESPONSE, e.kind());
            assertTrue(e.isOutcomeUncertain());
            assertTrue(e.getMessage().contains("did not answer in time"), e.getMessage());
        }
    }

    @Test
    void retryAfterALostAnswerReusesTheSamePendingNoteAndRequestId() throws Exception {
        try (FakeServer server = FakeServer.tls(host, TLS13, (socket, index) -> {
            JsonObject request = FakeServer.recordRequest(socket);
            if (index > 0 && request != null) { // the first answer is "lost"
                FrameCodec.writeFrame(socket.getOutputStream(), receiptFor(request));
                socket.getOutputStream().flush();
            }
        })) {
            PrivateNoteClient client = client(server.port(), host);
            PendingNote note = note("please answer once");

            PrivateNoteException lost = submitFails(client, note);
            assertTrue(lost.isOutcomeUncertain());
            NoteReceipt receipt = client.submit(note);
            assertEquals(note.requestId(), receipt.requestId());

            List<JsonObject> requests = server.requests();
            assertEquals(2, requests.size());
            for (JsonObject request : requests) {
                JsonObject data = request.getAsJsonObject("data");
                assertEquals(note.requestId(), request.get("id").getAsString());
                assertEquals(note.requestId(), data.get("requestId").getAsString());
                assertEquals("s-amal", data.get("sessionId").getAsString());
                assertEquals("netprog", data.get("roomId").getAsString());
                assertEquals(3L, data.get("revision").getAsLong());
                assertEquals("please answer once", data.get("text").getAsString());
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Local checks never connect
    // ---------------------------------------------------------------------------------------------

    @Test
    void localFailuresNeverOpenAConnection() throws Exception {
        try (FakeServer server = FakeServer.tls(host, TLS13, FakeServer.respond(PrivateNoteClientFailureTest::receiptFor))) {
            var config = host.clientConfig();
            Function<String, String> env = host.trustEnv();
            PrivateNoteClient.TlsContextSource tls = () -> ClientTlsContexts.fromConfig(config, env);

            // Text longer than this client's limit (the note was created under a larger one).
            PrivateNoteClient small = new PrivateNoteClient("127.0.0.1", server.port(), 10, 3_000, 5_000, tls,
                    () -> Optional.of(BINDING));
            PrivateNoteException tooLong = submitFails(small, note(MARKER));
            assertEquals(Kind.INVALID_NOTE, tooLong.kind());
            assertTrue(tooLong.hasErrorCode(NoteProtocol.ERR_TOO_LARGE));

            // The student switched rooms or left.
            RoomBinding moved = new RoomBinding("s-amal", "revision", 4L);
            PrivateNoteClient switched = new PrivateNoteClient("127.0.0.1", server.port(), 2048, 3_000, 5_000, tls,
                    () -> Optional.of(moved));
            assertEquals(Kind.BINDING_CHANGED, submitFails(switched, note(MARKER)).kind());
            PrivateNoteClient left = new PrivateNoteClient("127.0.0.1", server.port(), 2048, 3_000, 5_000, tls,
                    Optional::empty);
            assertEquals(Kind.BINDING_CHANGED, submitFails(left, note(MARKER)).kind());
            assertEquals(Kind.BINDING_CHANGED, assertThrows(PrivateNoteException.class, () -> left.prepare("x")).kind());

            // The truststore is missing.
            var missingTrust = ClientTestTlsMaterial.config(Map.of("tls.clientTrustStore",
                    tlsDir.resolve("missing-trust.p12").toAbsolutePath().toString()));
            PrivateNoteClient noTrust = new PrivateNoteClient("127.0.0.1", server.port(), missingTrust,
                    () -> Optional.of(BINDING), env);
            assertEquals(Kind.TRUST_STORE_UNAVAILABLE, submitFails(noTrust, note(MARKER)).kind());

            Thread.sleep(200);
            assertEquals(0, server.connections(), "local failures must not open any connection");
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Privacy
    // ---------------------------------------------------------------------------------------------

    @Test
    void noteTextAndRequestIdNeverAppearInLogsOrMessages() throws Exception {
        List<PrivateNoteException> failures = new ArrayList<>();
        List<PendingNote> notes = new ArrayList<>();
        try (LogCapture logs = new LogCapture()) {
            try (FakeServer ok = FakeServer.tls(host, TLS13, FakeServer.respond(PrivateNoteClientFailureTest::receiptFor));
                 FakeServer rejecting = FakeServer.tls(host, TLS13, FakeServer.respond(request ->
                         NoteProtocol.buildErrorResponse(request.get("id").getAsString(), NoteProtocol.ERR_INBOX_FULL, "full")));
                 FakeServer silent = FakeServer.tls(host, TLS13, FakeServer.readThenClose());
                 FakeServer foreign = FakeServer.tls(foreignNames, TLS13, FakeServer.respond(PrivateNoteClientFailureTest::receiptFor))) {
                PendingNote accepted = note(MARKER + " accepted");
                notes.add(accepted);
                client(ok.port(), host).submit(accepted);

                for (var target : List.of(
                        Map.entry(rejecting.port(), host),
                        Map.entry(silent.port(), host),
                        Map.entry(foreign.port(), foreignNames),
                        Map.entry(freeLoopbackPort(), host))) {
                    PendingNote note = note(MARKER + " failing");
                    notes.add(note);
                    failures.add(submitFails(client(target.getKey(), target.getValue()), note));
                }
                PendingNote local = note(MARKER + " local");
                notes.add(local);
                failures.add(submitFails(new PrivateNoteClient("127.0.0.1", ok.port(), 10, 3_000, 5_000,
                        () -> { throw new AssertionError("must not build TLS"); }, () -> Optional.of(BINDING)), local));
            }

            List<String> messages = logs.messages();
            assertTrue(messages.stream().anyMatch(m -> m.contains("accepted by the host as n-0123456789ab")), messages::toString);
            assertTrue(messages.stream().anyMatch(m -> m.contains("SERVER_REJECTED INBOX_FULL")), messages::toString);
            assertTrue(messages.stream().anyMatch(m -> m.contains("NO_RESPONSE") && m.contains("uncertain")), messages::toString);
            assertTrue(messages.stream().anyMatch(m -> m.contains("HOST_NOT_VERIFIED")), messages::toString);
            assertTrue(messages.stream().anyMatch(m -> m.contains("SERVICE_UNAVAILABLE")), messages::toString);
            for (String message : messages) {
                assertFalse(message.contains(MARKER), () -> "log leaked note text: " + message);
                for (PendingNote note : notes) {
                    assertFalse(message.contains(note.requestId()), () -> "log leaked a request ID: " + message);
                }
            }
            for (LogRecord record : logs.records()) {
                assertTrue(record.getThrown() == null, "exceptions are logged by class name only");
            }
        }
        assertEquals(5, failures.size());
        for (PrivateNoteException failure : failures) {
            for (Throwable t = failure; t != null; t = t.getCause()) {
                assertFalse(String.valueOf(t.getMessage()).contains(MARKER), "exception message leaked note text");
                assertFalse(t.toString().contains(MARKER), "exception toString leaked note text");
            }
        }
    }

    private static int freeLoopbackPort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return probe.getLocalPort();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Fake servers
    // ---------------------------------------------------------------------------------------------

    /** A minimal loopback server; each connection runs {@link ConnectionHandler} on its own thread. */
    static final class FakeServer implements AutoCloseable {

        @FunctionalInterface
        interface ConnectionHandler {
            void handle(Socket socket, int index) throws Exception;
        }

        private static final ThreadLocal<FakeServer> CURRENT = new ThreadLocal<>();

        private final ServerSocket listener;
        private final ConnectionHandler handler;
        private final boolean tls;
        private final AtomicInteger connections = new AtomicInteger();
        private final AtomicInteger running = new AtomicInteger();
        private final List<JsonObject> requests = new CopyOnWriteArrayList<>();
        private final List<String> negotiated = new CopyOnWriteArrayList<>();
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private final Thread acceptor;

        private FakeServer(ServerSocket listener, boolean tls, ConnectionHandler handler) {
            this.listener = listener;
            this.tls = tls;
            this.handler = handler;
            this.acceptor = new Thread(this::acceptLoop, "fake-note-server-" + listener.getLocalPort());
            this.acceptor.setDaemon(true);
            this.acceptor.start();
        }

        /** A TLS listener using {@code identity}'s keystore with exactly {@code protocols} enabled. */
        static FakeServer tls(ClientTestTlsMaterial.Identity identity, String[] protocols, ConnectionHandler handler)
                throws Exception {
            SSLContext context = identity.rawServerContext();
            SSLServerSocket listener = (SSLServerSocket) context.getServerSocketFactory().createServerSocket();
            listener.setEnabledProtocols(protocols);
            listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 50);
            return new FakeServer(listener, true, handler);
        }

        /** A plaintext TCP listener. */
        static FakeServer plain(ConnectionHandler handler) throws IOException {
            ServerSocket listener = new ServerSocket();
            listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 50);
            return new FakeServer(listener, false, handler);
        }

        /** Reads one request and answers with {@code responder(request)}. */
        static ConnectionHandler respond(Function<JsonObject, JsonObject> responder) {
            return (socket, index) -> {
                JsonObject request = recordRequest(socket);
                if (request != null) {
                    OutputStream out = socket.getOutputStream();
                    FrameCodec.writeFrame(out, responder.apply(request));
                    out.flush();
                }
            };
        }

        /** Reads one request and closes without answering. */
        static ConnectionHandler readThenClose() {
            return (socket, index) -> recordRequest(socket);
        }

        /** Reads one frame on the current connection and records it (or returns null). */
        static JsonObject recordRequest(Socket socket) throws IOException {
            JsonObject request = FrameCodec.readFrame(socket.getInputStream());
            if (request != null) {
                CURRENT.get().requests.add(request);
            }
            return request;
        }

        /** Blocks until the peer closes or the server shuts down. */
        static void sleepUntilClosed(Socket socket) {
            try {
                socket.setSoTimeout(0);
                while (socket.getInputStream().read() != -1) {
                    // discard
                }
            } catch (IOException ignored) {
                // closed
            }
        }

        int port() {
            return listener.getLocalPort();
        }

        int connections() {
            return connections.get();
        }

        List<JsonObject> requests() {
            awaitHandlersDone();
            return List.copyOf(requests);
        }

        List<String> negotiatedProtocols() {
            awaitHandlersDone();
            return List.copyOf(negotiated);
        }

        /** Waits (up to 5 s) until every accepted connection's handler has returned. */
        boolean awaitHandlersDone() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (running.get() > 0 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            return running.get() == 0;
        }

        private void acceptLoop() {
            while (!listener.isClosed()) {
                Socket socket;
                try {
                    socket = listener.accept();
                } catch (IOException e) {
                    return;
                }
                int index = connections.getAndIncrement();
                running.incrementAndGet();
                sockets.add(socket);
                Thread worker = new Thread(() -> serve(socket, index), "fake-note-connection-" + index);
                worker.setDaemon(true);
                worker.start();
            }
        }

        private void serve(Socket socket, int index) {
            CURRENT.set(this);
            try (socket) {
                socket.setSoTimeout(10_000);
                if (tls) {
                    SSLSocket ssl = (SSLSocket) socket;
                    ssl.startHandshake();
                    negotiated.add(ssl.getSession().getProtocol());
                }
                handler.handle(socket, index);
            } catch (Exception ignored) {
                // handshake failures and client disconnects are expected in these tests
            } finally {
                CURRENT.remove();
                running.decrementAndGet();
            }
        }

        @Override
        public void close() throws IOException {
            listener.close();
            for (Socket socket : sockets) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // closing
                }
            }
            try {
                acceptor.join(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Captures the {@code lk.studylink.client.notes} loggers (JUL backend of System.Logger) at every level. */
    private static final class LogCapture extends Handler implements AutoCloseable {
        private final Logger logger = Logger.getLogger("lk.studylink.client.notes");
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
            return records.stream().map(r -> String.valueOf(r.getMessage())).toList();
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
