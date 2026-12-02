package lk.studylink.server.files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import lk.studylink.server.files.RoomFileStore.StagedUpload;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.BindingInvalidationListener;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.MembershipView;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.FileProtocol;
import lk.studylink.shared.protocol.FileTransferRules;
import lk.studylink.shared.protocol.FrameCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 60, unit = TimeUnit.SECONDS)
class FileTransferServerUploadTest {

    private static final String HOST = "127.0.0.1";
    private static final String READY_U1 = "{\"v\":1,\"id\":\"u1\",\"ok\":true,\"data\":{\"status\":\"READY\"}}";

    @TempDir
    Path tempDir;

    private StudyLinkConfig config;
    private RoomSessionRegistry registry;
    private RoomFileStore store;
    private final List<FileTransferServer> servers = new ArrayList<>();
    private final List<Peer> peers = new ArrayList<>();
    private final List<CountDownLatch> gatesToOpen = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        config = StudyLinkConfig.srsDefaults();
        registry = new RoomSessionRegistry(config);
        store = new RoomFileStore(tempDir.resolve("data"), config.rooms(), config.maxFilesPerRoom(), config.maxFileSizeBytes());
    }

    @AfterEach
    void tearDown() {
        gatesToOpen.forEach(CountDownLatch::countDown);
        peers.forEach(Peer::closeQuietly);
        servers.forEach(FileTransferServer::close);
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private FileTransferServer server(MembershipView membership) {
        FileTransferServer s = new FileTransferServer(HOST, 0, config, membership, store);
        servers.add(s);
        return s;
    }

    private FileTransferServer started() throws IOException {
        FileTransferServer s = server(registry);
        s.start();
        return s;
    }

    private Peer connect(FileTransferServer s) throws IOException {
        Peer p = new Peer(s.boundPort());
        peers.add(p);
        return p;
    }

    private RoomBinding join(String name, String room) throws Exception {
        return registry.joinRoom(registry.registerSession(name).sessionId(), room);
    }

    private static String sha(byte[] bytes) {
        return FileTransferRules.toHex(FileTransferRules.newSha256().digest(bytes));
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] pdf(int size, long seed) {
        byte[] content = new byte[size];
        new Random(seed).nextBytes(content);
        byte[] header = bytes("%PDF-1.4\n");
        System.arraycopy(header, 0, content, 0, Math.min(header.length, size));
        return content;
    }

    private FileRecord commitDirectly(String room, String name, byte[] content) throws Exception {
        StagedUpload u = store.beginUpload(room, name, content.length, sha(content));
        try (OutputStream out = u.openOutputStream()) {
            out.write(content);
        }
        u.verify();
        return store.commit(u);
    }

    /** Performs a full well-behaved upload and returns the final response frame. */
    private JsonObject upload(FileTransferServer s, RoomBinding b, String id, String name, byte[] content) throws Exception {
        Peer p = connect(s);
        p.send(FileProtocol.buildPutRequest(id, b, name, content.length, sha(content)));
        FileProtocol.parseReadyResponse(p.readFrameOrFail(), id); // throws if not READY
        p.sendRaw(content);
        JsonObject result = p.readFrameOrFail();
        p.assertClosedByServer();
        return result;
    }

    private static String errorCode(JsonObject response) {
        assertFalse(response.get("ok").getAsBoolean(), response.toString());
        return response.getAsJsonObject("error").get("code").getAsString();
    }

    private static String errorMessage(JsonObject response) {
        return response.getAsJsonObject("error").get("message").getAsString();
    }

    private List<Path> stagingEntries() throws IOException {
        try (Stream<Path> s = Files.list(store.stagingRoot())) {
            return s.toList();
        }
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

    /** Waits until the server has finished every connection, then checks that nothing was left behind. */
    private void assertNoLeftovers(FileTransferServer s) throws Exception {
        waitUntil(() -> s.openConnectionCount() == 0 && s.activeWorkerCount() == 0, "connections and workers released");
        assertEquals(List.of(), stagingEntries(), "staging must be empty");
    }

    private static final class Peer {
        final Socket socket;
        final InputStream in;
        final OutputStream out;

        Peer(int port) throws IOException {
            socket = new Socket();
            socket.connect(new InetSocketAddress(InetAddress.getByName(HOST), port), 3_000);
            socket.setSoTimeout(15_000);
            in = socket.getInputStream();
            out = socket.getOutputStream();
        }

        void send(JsonObject frame) throws IOException {
            FrameCodec.writeFrame(out, frame);
            out.flush();
        }

        void sendRaw(byte[] data) throws IOException {
            out.write(data);
            out.flush();
        }

        JsonObject readFrameOrFail() throws IOException {
            JsonObject frame = FrameCodec.readFrame(in);
            assertTrue(frame != null, "expected a frame, got EOF");
            return frame;
        }

        void assertClosedByServer() throws IOException {
            try {
                assertEquals(-1, in.read(), "expected the server to close the connection");
            } catch (SocketException reset) {
                // a reset also proves the server side closed
            }
        }

        void closeQuietly() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // cleanup
            }
        }
    }

    /**
     * Delegates to the real registry, but parks every {@code executeIfCurrent} call until {@code release}
     * opens. That point is reached only after the bytes are received and {@code verify()} has passed, so
     * tests can change membership, or line up concurrent commits, right before the guarded commit.
     */
    private static final class GatedMembership implements MembershipView {
        final MembershipView delegate;
        final CountDownLatch arrived;
        final CountDownLatch release = new CountDownLatch(1);

        /** When false, listener registration is swallowed, so only the commit-time guard can catch staleness. */
        volatile boolean forwardListeners = true;

        GatedMembership(MembershipView delegate, int expectedArrivals) {
            this.delegate = delegate;
            this.arrived = new CountDownLatch(expectedArrivals);
        }

        @Override
        public boolean isCurrent(RoomBinding binding) {
            return delegate.isCurrent(binding);
        }

        @Override
        public <T, E extends Exception> Optional<T> executeIfCurrent(RoomBinding binding, GuardedAction<T, E> action)
                throws E {
            arrived.countDown();
            try {
                if (!release.await(20, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test gate never released");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return delegate.executeIfCurrent(binding, action);
        }

        @Override
        public void addInvalidationListener(BindingInvalidationListener listener) {
            if (forwardListeners) {
                delegate.addInvalidationListener(listener);
            }
        }

        @Override
        public void removeInvalidationListener(BindingInvalidationListener listener) {
            delegate.removeInvalidationListener(listener);
        }
    }

    private GatedMembership gated(int arrivals) {
        GatedMembership g = new GatedMembership(registry, arrivals);
        gatesToOpen.add(g.release);
        return g;
    }

    // ---------------------------------------------------------------------------------------------

    @Nested
    class SuccessfulUploads {

        @Test
        void textUploadIsCommittedVerifiedAndListed() throws Exception {
            FileTransferServer s = started();
            RoomBinding b = join("Amal", "revision");
            byte[] content = bytes("Lecture 07: Selector, SelectionKey and non-blocking channels.\n");

            Peer p = connect(s);
            p.send(FileProtocol.buildPutRequest("u1", b, "Lecture 07.txt", content.length, sha(content)));
            JsonObject ready = p.readFrameOrFail();
            assertEquals(READY_U1, ready.toString(), "exact READY frame before any raw byte");
            assertEquals(0, p.in.available(), "nothing may follow READY until the client sends its bytes");
            assertEquals(List.of(), store.list("revision"), "nothing is visible before the bytes arrive");

            p.sendRaw(content);
            JsonObject committed = p.readFrameOrFail();
            p.assertClosedByServer();
            FileRecord record = FileProtocol.parseCommittedResponse(committed, "u1");

            assertEquals("Lecture 07.txt", record.name());
            assertEquals(content.length, record.size());
            assertEquals(sha(content), record.sha256());
            assertTrue(FileTransferRules.isValidFileId(record.fileId()));

            RoomFileStore.StoredFile stored = store.find("revision", record.fileId()).orElseThrow();
            assertEquals(record, stored.record());
            assertArrayEquals(content, Files.readAllBytes(stored.contentPath()));
            assertEquals(record.sha256(), FileTransferRules.sha256Hex(stored.contentPath()));
            assertEquals(List.of(record), store.list("revision"));

            Peer lister = connect(s);
            lister.send(FileProtocol.buildListRequest("l1", b));
            assertEquals(List.of(record), FileProtocol.parseListResponse(lister.readFrameOrFail(), "l1").files());
            assertNoLeftovers(s);
        }

        @Test
        void pdfAtTheMaximumSizeIsStreamedInChunks() throws Exception {
            FileTransferServer s = started();
            RoomBinding b = join("Kasun", "workshop");
            byte[] content = pdf(5_242_880, 11);
            assertTrue(content.length > FileTransferServer.COPY_BUFFER_BYTES * 10);

            FileRecord record = FileProtocol.parseCommittedResponse(upload(s, b, "big", "Project Spec.PDF", content), "big");
            assertEquals(5_242_880L, record.size());
            Path stored = store.find("workshop", record.fileId()).orElseThrow().contentPath();
            assertEquals(5_242_880L, Files.size(stored));
            assertEquals(sha(content), FileTransferRules.sha256Hex(stored));
            assertNoLeftovers(s);
        }

        @Test
        void uppercaseDeclaredDigestIsAcceptedAndReturnedLowercase() throws Exception {
            FileTransferServer s = started();
            RoomBinding b = join("Amal", "netprog");
            byte[] content = bytes("abc");
            JsonObject req = FileProtocol.buildPutRequest("u2", b, "abc.txt", 3, sha(content));
            req.getAsJsonObject("data").addProperty("sha256", sha(content).toUpperCase());
            Peer q = connect(s);
            q.send(req);
            FileProtocol.parseReadyResponse(q.readFrameOrFail(), "u2");
            q.sendRaw(content);
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    FileProtocol.parseCommittedResponse(q.readFrameOrFail(), "u2").sha256());
        }

        @Test
        void sameNameTwiceGetsDistinctIds() throws Exception {
            FileTransferServer s = started();
            RoomBinding b = join("Amal", "revision");
            FileRecord first = FileProtocol.parseCommittedResponse(upload(s, b, "a", "revision.pdf", pdf(2_000, 1)), "a");
            FileRecord second = FileProtocol.parseCommittedResponse(upload(s, b, "b", "revision.pdf", pdf(2_000, 1)), "b");
            assertNotEquals(first.fileId(), second.fileId());
            assertEquals(2, store.committedCount("revision"));
        }

        @Test
        void sameNameInDifferentRoomsStaysIsolated() throws Exception {
            FileTransferServer s = started();
            RoomBinding inNetprog = join("Amal", "netprog");
            RoomBinding inRevision = join("Kasun", "revision");
            FileRecord n = FileProtocol.parseCommittedResponse(upload(s, inNetprog, "n", "notes.txt", bytes("netprog")), "n");
            FileRecord r = FileProtocol.parseCommittedResponse(upload(s, inRevision, "r", "notes.txt", bytes("revision")), "r");
            assertEquals(List.of(n), store.list("netprog"));
            assertEquals(List.of(r), store.list("revision"));
            assertTrue(store.find("revision", n.fileId()).isEmpty());
            assertTrue(store.find("netprog", r.fileId()).isEmpty());

            Peer lister = connect(s);
            lister.send(FileProtocol.buildListRequest("l", inRevision));
            assertEquals(List.of(r), FileProtocol.parseListResponse(lister.readFrameOrFail(), "l").files());
        }
    }

    @Nested
    class FailuresBeforeReady {

        private void assertRejectedBeforeReady(FileTransferServer s, JsonObject request, String code) throws Exception {
            int before = store.committedCount("netprog");
            Peer p = connect(s);
            p.send(request);
            JsonObject response = p.readFrameOrFail();
            assertEquals(code, errorCode(response), response.toString());
            assertFalse(response.has("data"), "no READY may be sent");
            p.assertClosedByServer();
            assertNoLeftovers(s);
            assertEquals(before, store.committedCount("netprog"));
        }

        private JsonObject put(RoomBinding b, String field, Object value) {
            byte[] content = bytes("hello");
            JsonObject req = FileProtocol.buildPutRequest("u1", b, "a.txt", content.length, sha(content));
            JsonObject data = req.getAsJsonObject("data");
            if (value instanceof String str) {
                data.addProperty(field, str);
            } else if (value instanceof Number num) {
                data.addProperty(field, num);
            }
            return req;
        }

        @ParameterizedTest
        @ValueSource(strings = {"../escape.txt", "a/b.txt", "evil.exe", "notes.docx", ".pdf", "no-extension"})
        void invalidOrUnsupportedNamesAreInvalidFile(String name) throws Exception {
            FileTransferServer s = started();
            assertRejectedBeforeReady(s, put(join("Amal", "netprog"), "name", name), "INVALID_FILE");
        }

        @Test
        void sizeAndDigestAndShapeErrors() throws Exception {
            FileTransferServer s = started();
            RoomBinding b = join("Amal", "netprog");
            assertRejectedBeforeReady(s, put(b, "size", 0), "INVALID_FILE");
            assertRejectedBeforeReady(s, put(b, "size", -4), "INVALID_FILE");
            assertRejectedBeforeReady(s, put(b, "size", 5_242_881L), "TOO_LARGE");
            assertRejectedBeforeReady(s, put(b, "sha256", "zz"), "BAD_REQUEST");
            assertRejectedBeforeReady(s, put(b, "size", "five"), "BAD_REQUEST");
        }

        @Test
        void staleBindingIsRejected() throws Exception {
            FileTransferServer s = started();
            RoomBinding b = join("Amal", "netprog");
            registry.joinRoom(b.sessionId(), "revision");
            assertRejectedBeforeReady(s, put(b, "name", "a.txt"), "STALE_BINDING");
        }

        @Test
        void fullRoomIsRejectedWithoutStaging() throws Exception {
            for (int i = 0; i < 25; i++) {
                commitDirectly("netprog", "f" + i + ".txt", bytes("f" + i));
            }
            FileTransferServer s = started();
            assertRejectedBeforeReady(s, put(join("Amal", "netprog"), "name", "one-more.txt"), "ROOM_FILE_LIMIT");
            assertEquals(25, store.committedCount("netprog"));
        }

        @Test
        void stagingCreationFailureIsStorageErrorWithoutLeakingPaths() throws Exception {
            FileTransferServer s = started();
            RoomBinding b = join("Amal", "netprog");
            Path staging = store.stagingRoot();
            Files.delete(staging);
            Files.writeString(staging, "not a directory"); // beginUpload can no longer create its directory
            try {
                Peer p = connect(s);
                p.send(put(b, "name", "a.txt"));
                JsonObject response = p.readFrameOrFail();
                assertEquals("STORAGE_ERROR", errorCode(response));
                assertFalse(errorMessage(response).contains(store.dataRoot().toString()), "host paths must not leak");
                assertFalse(errorMessage(response).contains("staging"), "host paths must not leak");
                p.assertClosedByServer();
                assertEquals(0, store.committedCount("netprog"));
            } finally {
                Files.delete(staging);
                Files.createDirectory(staging);
            }
        }
    }

    @Nested
    class FailuresAfterReady {

        private Peer startUpload(FileTransferServer s, RoomBinding b, String name, int declaredSize, String digest)
                throws IOException {
            Peer p = connect(s);
            p.send(FileProtocol.buildPutRequest("u1", b, name, declaredSize, digest));
            assertEquals(READY_U1, p.readFrameOrFail().toString());
            return p;
        }

        @Test
        void disconnectBeforeAnyByteDiscardsTheUpload() throws Exception {
            FileTransferServer s = started();
            Peer p = startUpload(s, join("Amal", "netprog"), "a.txt", 10, sha(new byte[10]));
            p.closeQuietly();
            assertNoLeftovers(s);
            assertEquals(0, store.committedCount("netprog"));
        }

        @Test
        void shortUploadWithHalfCloseGetsInvalidFile() throws Exception {
            FileTransferServer s = started();
            Peer p = startUpload(s, join("Amal", "netprog"), "a.txt", 10, sha(new byte[10]));
            p.sendRaw(new byte[3]);
            p.socket.shutdownOutput(); // EOF for the server, but the client can still read the verdict
            JsonObject response = p.readFrameOrFail();
            assertEquals("INVALID_FILE", errorCode(response));
            assertEquals("Upload truncated after 3 of 10 bytes", errorMessage(response));
            assertNoLeftovers(s);
            assertEquals(0, store.committedCount("netprog"));
        }

        @Test
        void shortUploadWithFullCloseIsCleanedUp() throws Exception {
            FileTransferServer s = started();
            Peer p = startUpload(s, join("Amal", "netprog"), "a.txt", 100_000, sha(new byte[100_000]));
            p.sendRaw(new byte[70_000]);
            p.closeQuietly();
            assertNoLeftovers(s);
            assertEquals(0, store.committedCount("netprog"));
        }

        @Test
        void stalledUploadTimesOutWithInvalidFile() throws Exception {
            FileTransferServer s = server(registry);
            s.setIoTimeoutMillis(300);
            s.start();
            Peer p = startUpload(s, join("Amal", "netprog"), "a.txt", 1_000, sha(new byte[1_000]));
            p.sendRaw(new byte[400]);
            JsonObject response = p.readFrameOrFail(); // the client keeps the connection open and just stops
            assertEquals("INVALID_FILE", errorCode(response));
            assertEquals("Upload truncated or stalled after 400 of 1000 bytes", errorMessage(response));
            p.assertClosedByServer();
            assertNoLeftovers(s);
        }

        @Test
        void wrongDigestIsInvalidFileAndNotPublished() throws Exception {
            FileTransferServer s = started();
            byte[] content = bytes("real content");
            Peer p = startUpload(s, join("Amal", "netprog"), "a.txt", content.length, sha(bytes("different!!!")));
            p.sendRaw(content);
            JsonObject response = p.readFrameOrFail();
            assertEquals("INVALID_FILE", errorCode(response));
            assertEquals("SHA-256 mismatch", errorMessage(response));
            p.assertClosedByServer();
            assertNoLeftovers(s);
            assertEquals(List.of(), store.list("netprog"));
        }

        @Test
        void stagingWriteFailureIsStorageErrorAndTheErrorStillArrives() throws Exception {
            FileTransferServer s = server(registry);
            s.setStagedOutputDecorator(out -> new FilterOutputStream(out) {
                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    throw new IOException("simulated disk full");
                }
            });
            s.start();
            byte[] content = pdf(600_000, 5); // many chunks: the server must keep reading after the disk fails
            Peer p = startUpload(s, join("Amal", "netprog"), "a.pdf", content.length, sha(content));
            p.sendRaw(content);
            JsonObject response = p.readFrameOrFail();
            assertEquals("STORAGE_ERROR", errorCode(response));
            assertEquals("Could not write the upload to storage", errorMessage(response));
            p.assertClosedByServer();
            assertNoLeftovers(s);
            assertEquals(0, store.committedCount("netprog"));
        }

        @Test
        void stagingCloseFailureIsStorageError() throws Exception {
            FileTransferServer s = server(registry);
            s.setStagedOutputDecorator(out -> new FilterOutputStream(out) {
                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    out.write(b, off, len);
                }

                @Override
                public void close() throws IOException {
                    throw new IOException("simulated fsync failure");
                }
            });
            s.start();
            byte[] content = bytes("abc");
            Peer p = startUpload(s, join("Amal", "netprog"), "a.txt", 3, sha(content));
            p.sendRaw(content);
            assertEquals("STORAGE_ERROR", errorCode(p.readFrameOrFail()));
            assertNoLeftovers(s); // discard() closed the real stream, so the staging directory could be deleted
            assertEquals(0, store.committedCount("netprog"));
        }
    }

    @Nested
    class MembershipChanges {

        @ParameterizedTest
        @ValueSource(strings = {"switch", "rejoin-same-room", "leave", "close-session",
                "switch/guard-only", "rejoin-same-room/guard-only", "leave/guard-only", "close-session/guard-only"})
        void bindingInvalidatedBeforeTheFinalCommitPublishesNothing(String scenario) throws Exception {
            // Default: the S08 invalidation listener closes the socket at once, so the client sees the
            // connection end without a frame (allowed by protocol.md §3.4.6).
            // "/guard-only": listener notifications are withheld, proving that the commit-time
            // executeIfCurrent check alone still refuses publication and answers STALE_BINDING.
            boolean guardOnly = scenario.endsWith("/guard-only");
            String change = scenario.replace("/guard-only", "");
            GatedMembership gate = gated(1);
            gate.forwardListeners = !guardOnly;
            FileTransferServer s = server(gate);
            s.start();
            RoomBinding b = join("Amal", "netprog");
            byte[] content = bytes("uploaded just before switching rooms");

            Peer p = connect(s);
            p.send(FileProtocol.buildPutRequest("u1", b, "late.txt", content.length, sha(content)));
            FileProtocol.parseReadyResponse(p.readFrameOrFail(), "u1");
            p.sendRaw(content);
            assertTrue(gate.arrived.await(10, TimeUnit.SECONDS), "upload must reach the guarded commit");

            switch (change) {
                case "switch" -> registry.joinRoom(b.sessionId(), "workshop");
                case "rejoin-same-room" -> registry.joinRoom(b.sessionId(), "netprog");
                case "leave" -> registry.leaveRoom(b.sessionId());
                case "close-session" -> registry.closeSession(b.sessionId());
                default -> throw new IllegalArgumentException(change);
            }
            gate.release.countDown();

            if (guardOnly) {
                JsonObject response = p.readFrameOrFail();
                assertEquals("STALE_BINDING", errorCode(response));
                p.assertClosedByServer();
            } else {
                assertEquals(1, s.cancelledTransferCount(), "the listener cancelled the upload");
                try {
                    assertEquals(null, FrameCodec.readFrame(p.in), "cancelled: closed without a final frame");
                } catch (SocketException reset) {
                    // closed by the server; a reset is equally acceptable
                }
            }
            assertNoLeftovers(s);
            assertEquals(List.of(), store.list("netprog"), "nothing published into the old room");
            assertEquals(List.of(), store.list("workshop"), "nothing published into the new room");
        }

        @Test
        void membershipIsNotLockedWhileBytesAreStreaming() throws Exception {
            FileTransferServer s = started();
            RoomBinding b = join("Amal", "netprog");
            Peer p = connect(s);
            p.send(FileProtocol.buildPutRequest("u1", b, "slow.txt", 1_000, sha(new byte[1_000])));
            FileProtocol.parseReadyResponse(p.readFrameOrFail(), "u1");
            p.sendRaw(new byte[500]); // the worker now waits for the rest of the bytes

            ExecutorService other = Executors.newSingleThreadExecutor();
            try {
                Future<RoomBinding> joined = other.submit(() -> join("Kasun", "revision"));
                assertEquals("revision", joined.get(5, TimeUnit.SECONDS).roomId(),
                        "registry must stay usable while an upload streams");
            } finally {
                other.shutdownNow();
            }
            p.sendRaw(new byte[500]);
            FileProtocol.parseCommittedResponse(p.readFrameOrFail(), "u1");
        }
    }

    @Nested
    class RoomLimitRace {

        @Test
        void twoUploadsRacingForTheLastSlotCommitExactlyOne() throws Exception {
            for (int i = 0; i < 24; i++) {
                commitDirectly("netprog", "pre" + i + ".txt", bytes("pre" + i));
            }
            GatedMembership gate = gated(2);
            FileTransferServer s = server(gate);
            s.start();
            RoomBinding a = join("Amal", "netprog");
            RoomBinding b = join("Kasun", "netprog");

            ExecutorService clients = Executors.newFixedThreadPool(2);
            try {
                Future<JsonObject> first = clients.submit(() -> upload(s, a, "a", "race.txt", bytes("from Amal")));
                Future<JsonObject> second = clients.submit(() -> upload(s, b, "b", "race.txt", bytes("from Kasun")));
                assertTrue(gate.arrived.await(10, TimeUnit.SECONDS),
                        "both uploads passed the soft check, sent their bytes and verified");
                assertEquals(24, store.committedCount("netprog"));
                gate.release.countDown(); // both final commits are released together

                List<JsonObject> results = List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
                long committed = results.stream().filter(r -> r.get("ok").getAsBoolean()).count();
                long limited = results.stream().filter(r -> !r.get("ok").getAsBoolean())
                        .filter(r -> "ROOM_FILE_LIMIT".equals(errorCode(r))).count();
                assertEquals(1, committed, results.toString());
                assertEquals(1, limited, results.toString());
            } finally {
                clients.shutdownNow();
            }
            assertEquals(25, store.committedCount("netprog"));
            assertNoLeftovers(s);
            try (Stream<Path> dirs = Files.list(store.roomsRoot().resolve("netprog"))) {
                assertEquals(25, dirs.count());
            }
        }
    }

    @Test
    void serverKeepsServingAfterManyFailedUploads() throws Exception {
        FileTransferServer s = server(registry);
        s.setIoTimeoutMillis(500);
        s.start();
        RoomBinding b = join("Amal", "netprog");
        for (int round = 0; round < 3; round++) {
            Peer stalled = connect(s);
            stalled.send(FileProtocol.buildPutRequest("s" + round, b, "s.txt", 100, sha(new byte[100])));
            stalled.readFrameOrFail();
            stalled.sendRaw(new byte[10]);

            Peer truncated = connect(s);
            truncated.send(FileProtocol.buildPutRequest("t" + round, b, "t.txt", 100, sha(new byte[100])));
            truncated.readFrameOrFail();
            truncated.sendRaw(new byte[10]);
            truncated.closeQuietly();

            Peer mismatch = connect(s);
            mismatch.send(FileProtocol.buildPutRequest("m" + round, b, "m.txt", 4, sha(bytes("good"))));
            mismatch.readFrameOrFail();
            mismatch.sendRaw(bytes("evil"));
            assertEquals("INVALID_FILE", errorCode(mismatch.readFrameOrFail()));

            Peer vanished = connect(s);
            vanished.send(FileProtocol.buildPutRequest("v" + round, b, "v.txt", 100, sha(new byte[100])));
            vanished.readFrameOrFail();
            vanished.closeQuietly();

            assertEquals("INVALID_FILE", errorCode(stalled.readFrameOrFail()));
        }
        assertNoLeftovers(s);
        assertEquals(0, store.committedCount("netprog"));

        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 6; i++) { // more uploads than workers: the pool is fully usable again
            ids.add(FileProtocol.parseCommittedResponse(upload(s, b, "ok" + i, "ok.txt", bytes("ok " + i)), "ok" + i).fileId());
        }
        assertEquals(6, ids.size());
        Peer lister = connect(s);
        lister.send(FileProtocol.buildListRequest("l", b));
        assertEquals(6, FileProtocol.parseListResponse(lister.readFrameOrFail(), "l").files().size());
        assertNoLeftovers(s);
    }
}
