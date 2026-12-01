package lk.studylink.server.files;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import lk.studylink.server.files.RoomFileStore.StagedUpload;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.RoomDefinition;
import lk.studylink.shared.protocol.FileProtocol;
import lk.studylink.shared.protocol.FileTransferRules;
import lk.studylink.shared.protocol.FrameCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(value = 60, unit = TimeUnit.SECONDS)
class FileTransferServerTest {

    private static final String HOST = "127.0.0.1";
    private static final int CLIENT_READ_TIMEOUT_MS = 10_000;

    @TempDir
    Path tempDir;

    private StudyLinkConfig config;
    private RoomSessionRegistry registry;
    private RoomFileStore store;
    private final List<FileTransferServer> servers = new ArrayList<>();
    private final List<Peer> peers = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        config = StudyLinkConfig.srsDefaults();
        registry = new RoomSessionRegistry(config);
        store = new RoomFileStore(tempDir.resolve("data"), config.rooms(), config.maxFilesPerRoom(), config.maxFileSizeBytes());
    }

    @AfterEach
    void tearDown() {
        for (Peer p : peers) {
            p.closeQuietly();
        }
        for (FileTransferServer s : servers) {
            s.close();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private FileTransferServer newServer() {
        FileTransferServer server = new FileTransferServer(HOST, 0, config, registry, store);
        servers.add(server);
        return server;
    }

    private FileTransferServer started() throws IOException {
        FileTransferServer server = newServer();
        server.start();
        return server;
    }

    private Peer connect(FileTransferServer server) throws IOException {
        Peer p = new Peer(server.boundPort());
        peers.add(p);
        return p;
    }

    private RoomBinding join(String name, String room) throws Exception {
        String sessionId = registry.registerSession(name).sessionId();
        return registry.joinRoom(sessionId, room);
    }

    private static String sha(byte[] bytes) {
        return FileTransferRules.toHex(FileTransferRules.newSha256().digest(bytes));
    }

    private FileRecord commit(String room, String name, String content) throws Exception {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        StagedUpload upload = store.beginUpload(room, name, bytes.length, sha(bytes));
        try (OutputStream out = upload.openOutputStream()) {
            out.write(bytes);
        }
        upload.verify();
        return store.commit(upload);
    }

    private static void waitUntil(BooleanSupplier condition, String description) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Condition not reached within 10 s: " + description);
            }
            Thread.sleep(5);
        }
    }

    private JsonObject roundTrip(FileTransferServer server, JsonObject request) throws IOException {
        Peer p = connect(server);
        p.send(request);
        JsonObject response = p.read();
        p.assertClosedByServer();
        return response;
    }

    private static String errorCode(JsonObject response) {
        assertFalse(response.get("ok").getAsBoolean(), response.toString());
        return response.getAsJsonObject("error").get("code").getAsString();
    }

    /** A raw blocking test client with bounded timeouts. */
    private static final class Peer {
        final Socket socket;
        final InputStream in;
        final OutputStream out;

        Peer(int port) throws IOException {
            socket = new Socket();
            socket.connect(new InetSocketAddress(InetAddress.getByName(HOST), port), 3_000);
            socket.setSoTimeout(CLIENT_READ_TIMEOUT_MS);
            in = socket.getInputStream();
            out = socket.getOutputStream();
        }

        void send(JsonObject frame) throws IOException {
            FrameCodec.writeFrame(out, frame);
            out.flush();
        }

        void sendRaw(byte[] bytes) throws IOException {
            out.write(bytes);
            out.flush();
        }

        JsonObject read() throws IOException {
            JsonObject frame = FrameCodec.readFrame(in);
            assertTrue(frame != null, "expected a response frame but the server closed the connection");
            return frame;
        }

        /** The server must have closed the connection: EOF, or a reset (Windows). No further data. */
        void assertClosedByServer() throws IOException {
            try {
                assertEquals(-1, in.read(), "expected the server to close the connection");
            } catch (SocketException reset) {
                // Connection reset also proves the server closed its side.
            }
        }

        void closeQuietly() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // test cleanup
            }
        }
    }

    // ---------------------------------------------------------------------------------------------

    @Nested
    class Lifecycle {

        @Test
        void startsOnAnEphemeralPortAndServes() throws Exception {
            FileTransferServer server = started();
            assertTrue(server.isRunning());
            assertTrue(server.boundPort() > 0);
            assertEquals(server.boundPort(), server.boundAddress().getPort());
            assertEquals(InetAddress.getByName(HOST), server.boundAddress().getAddress());
            RoomBinding b = join("Amal", "netprog");
            JsonObject resp = roundTrip(server, FileProtocol.buildListRequest("l1", b));
            assertTrue(resp.get("ok").getAsBoolean());
        }

        @Test
        void accessorsBeforeStartAndDoubleStartAreRejected() throws Exception {
            FileTransferServer server = newServer();
            assertFalse(server.isRunning());
            assertThrows(IllegalStateException.class, server::boundPort);
            server.start();
            assertThrows(IllegalStateException.class, server::start);
            assertThrows(IllegalStateException.class, () -> server.setIoTimeoutMillis(100));
        }

        @Test
        void closeIsIdempotentStopsThreadsAndRefusesNewConnections() throws Exception {
            FileTransferServer server = started();
            int port = server.boundPort();
            server.close();
            server.close();
            assertFalse(server.isRunning());
            assertTrue(server.threadsTerminated());
            assertThrows(ConnectException.class, () -> new Socket(HOST, port).close());
            assertThrows(IllegalStateException.class, server::start);
            assertFalse(liveThreadsNamed("studylink-files-", port));
        }

        @Test
        void closeBeforeStartIsSafeAndPreventsStart() {
            FileTransferServer server = newServer();
            server.close();
            assertThrows(IllegalStateException.class, server::start);
        }

        @Test
        void bindFailureLeavesNothingRunning() throws Exception {
            try (ServerSocket occupied = new ServerSocket()) {
                occupied.bind(new InetSocketAddress(InetAddress.getByName(HOST), 0));
                int port = occupied.getLocalPort();
                FileTransferServer server = new FileTransferServer(HOST, port, config, registry, store);
                servers.add(server);
                assertThrows(IOException.class, server::start);
                assertFalse(server.isRunning());
                assertTrue(server.threadsTerminated());
                assertFalse(liveThreadsNamed("studylink-files-", port));
                server.close();
            }
        }

        @Test
        void constructorValidatesArgumentsAndRoomCoverage() throws Exception {
            assertThrows(IllegalArgumentException.class, () -> new FileTransferServer(" ", 0, config, registry, store));
            assertThrows(IllegalArgumentException.class, () -> new FileTransferServer(HOST, 70_000, config, registry, store));
            assertThrows(NullPointerException.class, () -> new FileTransferServer(HOST, 0, config, null, store));
            RoomFileStore partial = new RoomFileStore(tempDir.resolve("partial"),
                    List.of(new RoomDefinition("netprog", "N")), 25, 1_000L);
            assertThrows(IllegalArgumentException.class, () -> new FileTransferServer(HOST, 0, config, registry, partial));
        }

        @Test
        void configConstructorUsesConfiguredHostAndPort() {
            FileTransferServer server = new FileTransferServer(config, registry, store);
            servers.add(server);
            assertFalse(server.isRunning()); // not started: the default port 45403 is never bound by tests
        }
    }

    private static boolean liveThreadsNamed(String prefix, int port) {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.isAlive() && t.getName().startsWith(prefix) && t.getName().contains("-" + port));
    }

    @Nested
    class FileList {

        @Test
        void returnsTheBindingsRoomInDeterministicOrder() throws Exception {
            FileRecord a = commit("revision", "revision.pdf", "first");
            FileRecord b = commit("revision", "revision.pdf", "second");
            FileRecord c = commit("revision", "notes.txt", "third");
            commit("netprog", "other.txt", "other room");
            FileTransferServer server = started();
            RoomBinding binding = join("Amal", "revision");

            JsonObject resp = roundTrip(server, FileProtocol.buildListRequest("l1", binding));
            FileProtocol.FileListResponse list = FileProtocol.parseListResponse(resp, "l1");
            assertEquals("revision", list.roomId());
            assertEquals(store.list("revision"), list.files());
            assertEquals(3, list.files().size());
            assertTrue(list.files().containsAll(List.of(a, b, c)));
            assertFalse(resp.getAsJsonObject("data").has("status"));
            for (JsonElement record : resp.getAsJsonObject("data").getAsJsonArray("files")) {
                assertEquals(5, record.getAsJsonObject().size(), "five-field FileRecord on the wire");
            }
        }

        @Test
        void emptyRoomReturnsAnEmptyArray() throws Exception {
            commit("netprog", "elsewhere.txt", "x");
            FileTransferServer server = started();
            JsonObject resp = roundTrip(server, FileProtocol.buildListRequest("l1", join("Kasun", "workshop")));
            assertEquals("{\"v\":1,\"id\":\"l1\",\"ok\":true,\"data\":{\"roomId\":\"workshop\",\"files\":[]}}",
                    resp.toString());
        }

        @Test
        void otherRoomsAndUncommittedUploadsAreNeverListed() throws Exception {
            FileRecord visible = commit("netprog", "visible.txt", "v");
            commit("revision", "hidden.txt", "other room");
            StagedUpload staged = store.beginUpload("netprog", "staged.txt", 1, sha(new byte[]{1}));
            StagedUpload verified = store.beginUpload("netprog", "verified.txt", 1, sha(new byte[]{2}));
            try (OutputStream out = verified.openOutputStream()) {
                out.write(2);
            }
            verified.verify();
            FileTransferServer server = started();
            FileProtocol.FileListResponse list = FileProtocol.parseListResponse(
                    roundTrip(server, FileProtocol.buildListRequest("l", join("Amal", "netprog"))), "l");
            assertEquals(List.of(visible), list.files());
            staged.discard();
            verified.discard();
        }

        @Test
        void staleBindingsAreRejectedBeforeTheCatalogueIsRead() throws Exception {
            commit("netprog", "secret.txt", "s");
            FileTransferServer server = started();
            RoomBinding first = join("Amal", "netprog");
            RoomBinding switched = registry.joinRoom(first.sessionId(), "workshop");
            assertNotEquals(first, switched);

            JsonObject stale = roundTrip(server, FileProtocol.buildListRequest("l1", first));
            assertEquals("STALE_BINDING", errorCode(stale));
            assertEquals("l1", stale.get("id").getAsString());
            assertFalse(stale.toString().contains("secret"));

            registry.leaveRoom(first.sessionId());
            assertEquals("STALE_BINDING", errorCode(roundTrip(server, FileProtocol.buildListRequest("l2", switched))));

            RoomBinding other = join("Kasun", "netprog");
            registry.closeSession(other.sessionId());
            assertEquals("STALE_BINDING", errorCode(roundTrip(server, FileProtocol.buildListRequest("l3", other))));

            RoomBinding unknownSession = new RoomBinding("s-not-registered", "netprog", 1L);
            assertEquals("STALE_BINDING", errorCode(roundTrip(server, FileProtocol.buildListRequest("l4", unknownSession))));

            RoomBinding wrongRoom = new RoomBinding(other.sessionId(), "revision", other.revision());
            assertEquals("STALE_BINDING", errorCode(roundTrip(server, FileProtocol.buildListRequest("l5", wrongRoom))));
        }

        @Test
        void malformedBindingIsBadRequest() throws Exception {
            FileTransferServer server = started();
            JsonObject req = FileProtocol.buildListRequest("l1", join("Amal", "netprog"));
            req.getAsJsonObject("data").addProperty("revision", 0);
            assertEquals("BAD_REQUEST", errorCode(roundTrip(server, req)));
            JsonObject noRoom = FileProtocol.buildListRequest("l2", join("Kasun", "netprog"));
            noRoom.getAsJsonObject("data").remove("roomId");
            assertEquals("BAD_REQUEST", errorCode(roundTrip(server, noRoom)));
        }

        @Test
        void requestIdIsEchoedVerbatim() throws Exception {
            FileTransferServer server = started();
            JsonObject req = FileProtocol.buildListRequest("l1", join("Amal", "netprog"));
            req.addProperty("id", "  spaced id  ");
            assertEquals("  spaced id  ", roundTrip(server, req).get("id").getAsString());
        }
    }

    @Nested
    class PutAndGetPlaceholders {

        @Test
        void validPutAndGetAnswerUnsupportedOpAndChangeNothing() throws Exception {
            FileRecord existing = commit("netprog", "a.txt", "abc");
            FileTransferServer server = started();
            RoomBinding binding = join("Amal", "netprog");

            Peer put = connect(server);
            put.send(FileProtocol.buildPutRequest("u1", binding, "new.pdf", 3, sha("xyz".getBytes(StandardCharsets.UTF_8))));
            JsonObject putResp = put.read();
            assertEquals("UNSUPPORTED_OP", errorCode(putResp));
            assertEquals("u1", putResp.get("id").getAsString());
            put.assertClosedByServer();

            JsonObject getResp = roundTrip(server, FileProtocol.buildGetRequest("g1", binding, existing.fileId()));
            assertEquals("UNSUPPORTED_OP", errorCode(getResp));
            assertEquals("g1", getResp.get("id").getAsString());

            assertEquals(List.of(existing), store.list("netprog"));
            try (var staging = Files.list(store.stagingRoot())) {
                assertEquals(0, staging.count(), "no staging directory may be created");
            }
        }

        @Test
        void putAndGetStillApplyValidationAndMembershipFirst() throws Exception {
            FileTransferServer server = started();
            RoomBinding binding = join("Amal", "netprog");
            JsonObject badName = FileProtocol.buildPutRequest("u1", binding, "a.pdf", 3, sha(new byte[3]));
            badName.getAsJsonObject("data").addProperty("name", "evil.exe");
            assertEquals("INVALID_FILE", errorCode(roundTrip(server, badName)));
            JsonObject tooLarge = FileProtocol.buildPutRequest("u2", binding, "a.pdf", 5_242_881L, sha(new byte[3]));
            assertEquals("TOO_LARGE", errorCode(roundTrip(server, tooLarge)));

            RoomBinding stale = binding;
            registry.joinRoom(binding.sessionId(), "revision");
            assertEquals("STALE_BINDING", errorCode(roundTrip(server,
                    FileProtocol.buildPutRequest("u3", stale, "a.pdf", 3, sha(new byte[3])))));
            assertEquals("STALE_BINDING", errorCode(roundTrip(server,
                    FileProtocol.buildGetRequest("g1", stale, FileTransferRules.newFileId()))));
        }
    }

    @Nested
    class MalformedInput {

        @Test
        void unreadableFramesAreClosedWithoutAResponse() throws Exception {
            FileTransferServer server = started();
            List<byte[]> payloads = List.of(
                    new byte[]{0, 0, 0, 0},                                  // zero length
                    new byte[]{0x7F, 0, 0, 0},                               // far above 16 KiB
                    frame("not json at all"),
                    frame("[1,2,3]"),
                    frame("{\"v\":1,\"op\":\"FILE_LIST\",\"data\":{}}"),     // missing id
                    frame("{\"v\":1,\"id\":\"  \",\"op\":\"FILE_LIST\"}"),    // blank id
                    frame("{\"v\":1,\"id\":5,\"op\":\"FILE_LIST\"}")          // non-string id
            );
            for (byte[] payload : payloads) {
                Peer p = connect(server);
                p.sendRaw(payload);
                p.assertClosedByServer();
            }
            assertServerStillServes(server);
        }

        @Test
        void invalidRequestsWithAnIdGetErrorFrames() throws Exception {
            FileTransferServer server = started();
            assertEquals("UNSUPPORTED_VERSION", errorCode(roundTrip(server,
                    JsonParser.parseString("{\"v\":2,\"id\":\"x\",\"op\":\"FILE_LIST\",\"data\":{}}").getAsJsonObject())));
            assertEquals("BAD_REQUEST", errorCode(roundTrip(server,
                    JsonParser.parseString("{\"v\":1,\"id\":\"x\",\"op\":\"FILE_LIST\"}").getAsJsonObject())));
            assertEquals("BAD_REQUEST", errorCode(roundTrip(server,
                    JsonParser.parseString("{\"v\":1,\"id\":\"x\",\"op\":\"\",\"data\":{}}").getAsJsonObject())));
            assertEquals("UNSUPPORTED_OP", errorCode(roundTrip(server,
                    JsonParser.parseString("{\"v\":1,\"id\":\"x\",\"op\":\"FILE_DELETE\",\"data\":{}}").getAsJsonObject())));
            assertServerStillServes(server);
        }

        @Test
        void clientsThatDisconnectEarlyDoNotDisturbOthers() throws Exception {
            FileTransferServer server = started();
            for (int i = 0; i < 6; i++) {
                Peer p = connect(server);
                if (i % 2 == 0) {
                    p.sendRaw(new byte[]{0, 0}); // half a length prefix
                } else {
                    p.sendRaw(new byte[]{0, 0, 0, 50, '{', '"'}); // truncated payload
                }
                p.closeQuietly();
            }
            Peer silent = connect(server);
            silent.closeQuietly();
            assertServerStillServes(server);
            waitUntil(() -> server.openConnectionCount() == 0, "every early-closing socket is released");
        }

        @Test
        void silentOrStalledClientsTimeOut() throws Exception {
            FileTransferServer server = newServer();
            server.setIoTimeoutMillis(300);
            server.start();
            Peer silent = connect(server);
            Peer partial = connect(server);
            partial.sendRaw(new byte[]{0, 0, 0, 40, '{'});
            long t0 = System.nanoTime();
            silent.assertClosedByServer();
            partial.assertClosedByServer();
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < CLIENT_READ_TIMEOUT_MS,
                    "server-side timeout must close the connection before the client's own timeout");
            waitUntil(() -> server.openConnectionCount() == 0, "timed-out sockets released");
            assertServerStillServes(server);
        }

        private byte[] frame(String json) throws IOException {
            byte[] payload = json.getBytes(StandardCharsets.UTF_8);
            byte[] bytes = new byte[4 + payload.length];
            System.arraycopy(FrameCodec.encodeLengthPrefix(payload.length), 0, bytes, 0, 4);
            System.arraycopy(payload, 0, bytes, 4, payload.length);
            return bytes;
        }
    }

    private void assertServerStillServes(FileTransferServer server) throws Exception {
        RoomBinding b = join("Probe" + System.nanoTime() % 100_000, "netprog");
        JsonObject resp = roundTrip(server, FileProtocol.buildListRequest("probe", b));
        assertTrue(resp.get("ok").getAsBoolean(), resp.toString());
    }

    @Nested
    class Saturation {

        /** Opens {@code count} silent clients and waits until the pool is exactly saturated (4 active + 8 queued). */
        private Deque<Peer> saturate(FileTransferServer server) throws Exception {
            Deque<Peer> holders = new ArrayDeque<>();
            for (int i = 0; i < 12; i++) {
                holders.add(connect(server));
            }
            waitUntil(() -> server.activeWorkerCount() == 4 && server.queuedConnectionCount() == 8,
                    "4 workers blocked in readFrame and 8 connections queued");
            return holders;
        }

        @Test
        void thirteenthConnectionGetsBusyAndServiceRecoversAfterwards() throws Exception {
            FileTransferServer server = newServer();
            server.setIoTimeoutMillis(30_000); // holders stay blocked until the test releases them
            server.start();
            Deque<Peer> holders = saturate(server);

            RoomBinding binding = join("Amal", "netprog");
            Peer withId = connect(server);
            withId.send(FileProtocol.buildListRequest("busy-1", binding));
            JsonObject busy = withId.read();
            assertEquals("BUSY", errorCode(busy));
            assertEquals("busy-1", busy.get("id").getAsString());
            assertTrue(busy.getAsJsonObject("error").get("message").getAsString().contains("4 active, 8 queued"));
            withId.assertClosedByServer();

            Peer silent = connect(server); // sends nothing: the responder times out (~1 s) and replies with id null
            JsonObject busyNull = silent.read();
            assertEquals("BUSY", errorCode(busyNull));
            assertTrue(busyNull.get("id").isJsonNull());
            silent.assertClosedByServer();
            assertTrue(FileProtocol.ERR_BUSY.equals(assertThrows(lk.studylink.shared.protocol.FileProtocolException.class,
                    () -> FileProtocol.parseListResponse(busyNull, "anything")).errorCode()));

            assertEquals(4, server.activeWorkerCount(), "BUSY handling never used a worker");
            assertEquals(8, server.queuedConnectionCount());

            // Release: every holder now sends its request; the 4 active and then the 8 queued are all served.
            int i = 0;
            for (Peer holder : holders) {
                holder.send(FileProtocol.buildListRequest("h" + i++, binding));
            }
            i = 0;
            for (Peer holder : holders) {
                JsonObject resp = holder.read();
                assertTrue(resp.get("ok").getAsBoolean(), resp.toString());
                assertEquals("h" + i++, resp.get("id").getAsString());
                holder.assertClosedByServer();
            }
            assertServerStillServes(server);
            waitUntil(() -> server.openConnectionCount() == 0 && server.activeWorkerCount() == 0,
                    "no leaked sockets or busy workers");
        }

        @Test
        void fullBusyQueueClosesExcessConnectionsImmediately() throws Exception {
            FileTransferServer server = newServer();
            server.setIoTimeoutMillis(30_000);
            server.setBusyTimeoutsMillis(2_000, 200);
            CountDownLatch gate = new CountDownLatch(1);
            server.setBusyResponderGate(gate); // responder takes nothing until the gate opens
            server.start();
            Deque<Peer> holders = saturate(server);

            RoomBinding binding = join("Amal", "netprog");
            List<Peer> queued = new ArrayList<>();
            for (int i = 0; i < FileTransferServer.BUSY_QUEUE_CAPACITY; i++) {
                Peer p = connect(server);
                p.send(FileProtocol.buildListRequest("q" + i, binding));
                queued.add(p);
            }
            waitUntil(() -> server.busyQueueSize() == 16, "BUSY queue filled to its capacity of 16");

            Peer overflow = connect(server);
            overflow.send(FileProtocol.buildListRequest("overflow", binding));
            try {
                assertNull(FrameCodec.readFrame(overflow.in), "overflow connection must be closed without a response");
            } catch (SocketException reset) {
                // closed immediately; a reset is also acceptable
            }
            assertEquals(16, server.busyQueueSize());
            assertEquals(4, server.activeWorkerCount());
            assertEquals(8, server.queuedConnectionCount());

            gate.countDown();
            for (int i = 0; i < queued.size(); i++) {
                JsonObject resp = queued.get(i).read();
                assertEquals("BUSY", errorCode(resp));
                assertEquals("q" + i, resp.get("id").getAsString(), "queued BUSY replies echo the request id");
                queued.get(i).assertClosedByServer();
            }

            for (Peer holder : holders) {
                holder.closeQuietly(); // workers see EOF and finish
            }
            waitUntil(() -> server.openConnectionCount() == 0 && server.activeWorkerCount() == 0
                    && server.queuedConnectionCount() == 0, "all sockets released after holders disconnect");
            assertServerStillServes(server);
        }

        @Test
        void acceptorStaysResponsiveWhileSaturated() throws Exception {
            FileTransferServer server = newServer();
            server.setIoTimeoutMillis(30_000);
            CountDownLatch gate = new CountDownLatch(1);
            server.setBusyResponderGate(gate);
            server.start();
            saturate(server);
            // Far more connections than workers + queue + BUSY queue: each must still be accepted and
            // either queued for BUSY or closed promptly, never left hanging in the backlog.
            List<Peer> flood = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                flood.add(connect(server));
            }
            waitUntil(() -> server.busyQueueSize() == 16 && server.openConnectionCount() == 12 + 16,
                    "16 BUSY-queued, 24 closed at once");
            gate.countDown();
            server.close();
            assertTrue(server.threadsTerminated());
            assertEquals(0, server.openConnectionCount());
        }
    }

    @Nested
    class Shutdown {

        @Test
        void closeReleasesActiveQueuedAndBusyQueuedClients() throws Exception {
            FileTransferServer server = newServer();
            server.setIoTimeoutMillis(60_000);
            CountDownLatch gate = new CountDownLatch(1);
            server.setBusyResponderGate(gate);
            server.start();
            int port = server.boundPort();
            List<Peer> all = new ArrayList<>();
            for (int i = 0; i < 15; i++) {
                all.add(connect(server));
            }
            waitUntil(() -> server.activeWorkerCount() == 4 && server.queuedConnectionCount() == 8
                    && server.busyQueueSize() == 3, "4 active, 8 queued, 3 BUSY-queued");

            long t0 = System.nanoTime();
            server.close();
            long closeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(closeMillis < 10_000, "close() must not wait for silent clients (took " + closeMillis + " ms)");

            for (Peer p : all) {
                p.assertClosedByServer(); // blocked reads on the client side are released too
            }
            assertEquals(0, server.openConnectionCount());
            assertTrue(server.threadsTerminated());
            assertFalse(liveThreadsNamed("studylink-files-", port));
            assertThrows(ConnectException.class, () -> new Socket(HOST, port).close());
            server.close(); // second close is a no-op
        }

        @Test
        void clientsCannotUseAConnectionAfterShutdown() throws Exception {
            FileTransferServer server = newServer();
            server.setIoTimeoutMillis(60_000);
            server.start();
            Peer p = connect(server);
            waitUntil(() -> server.activeWorkerCount() == 1, "worker blocked on the silent client");
            server.close();
            p.assertClosedByServer();
            assertThrows(IOException.class, () -> {
                for (int i = 0; i < 50; i++) { // the first write may still succeed into the local buffer
                    p.send(FileProtocol.buildListRequest("late", join("Late" + i, "netprog")));
                    Thread.sleep(10);
                }
            });
        }
    }

    @Test
    void responseNeverLeaksServerPaths() throws Exception {
        commit("netprog", "a.txt", "abc");
        FileTransferServer server = started();
        JsonObject resp = roundTrip(server, FileProtocol.buildListRequest("l1", join("Amal", "netprog")));
        String text = resp.toString();
        assertFalse(text.contains(store.dataRoot().toString().replace("\\", "\\\\")));
        assertFalse(text.contains("content.bin"));
        JsonArray files = resp.getAsJsonObject("data").getAsJsonArray("files");
        assertEquals(1, files.size());
    }

    @Test
    void socketTimeoutConstantMatchesProtocol() {
        assertEquals(15_000, FileTransferServer.DEFAULT_IO_TIMEOUT_MS);
        assertEquals(16, FileTransferServer.BUSY_QUEUE_CAPACITY);
        assertEquals(4, config.fileWorkerThreads());
        assertEquals(8, config.fileQueueCapacity());
    }

    @Test
    void clientReadTimeoutIsBounded() throws Exception {
        // Guard for the helper itself: a server that never answers must not hang a test.
        try (ServerSocket mute = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
            Peer p = new Peer(mute.getLocalPort());
            peers.add(p);
            p.socket.setSoTimeout(200);
            assertThrows(SocketTimeoutException.class, () -> p.in.read());
        }
    }
}
