package lk.studylink.server.files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonObject;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;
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

@Timeout(value = 60, unit = TimeUnit.SECONDS)
class FileTransferServerDownloadTest {

    private static final String HOST = "127.0.0.1";

    @TempDir
    Path tempDir;

    private StudyLinkConfig config;
    private RoomSessionRegistry registry;
    private RoomFileStore store;
    private final List<FileTransferServer> servers = new ArrayList<>();
    private final List<Peer> peers = new ArrayList<>();
    private final List<WriteGate> gates = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        config = StudyLinkConfig.srsDefaults();
        registry = new RoomSessionRegistry(config);
        store = new RoomFileStore(tempDir.resolve("data"), config.rooms(), config.maxFilesPerRoom(), config.maxFileSizeBytes());
    }

    @AfterEach
    void tearDown() {
        gates.forEach(g -> g.release.countDown());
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
        Peer p = new Peer(s.boundPort(), 0);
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

    private static byte[] random(int size, long seed) {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        return b;
    }

    private FileRecord commitDirectly(String room, String name, byte[] content) throws Exception {
        StagedUpload u = store.beginUpload(room, name, content.length, sha(content));
        try (OutputStream out = u.openOutputStream()) {
            out.write(content);
        }
        u.verify();
        return store.commit(u);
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

    /** Every connection, worker, tracked transfer and watched download is gone, and staging is empty. */
    private void assertQuiescent(FileTransferServer s) throws Exception {
        waitUntil(() -> s.openConnectionCount() == 0 && s.activeWorkerCount() == 0
                        && s.activeTransferCount() == 0 && s.trackedBindingCount() == 0 && s.activeDownloadCount() == 0,
                "connections, workers, tracked transfers and watched downloads released");
        assertEquals(List.of(), stagingEntries(), "staging must be empty");
    }

    private static String errorCode(JsonObject response) {
        assertFalse(response.get("ok").getAsBoolean(), response.toString());
        return response.getAsJsonObject("error").get("code").getAsString();
    }

    private static final class Peer {
        final Socket socket;
        final InputStream in;
        final OutputStream out;

        Peer(int port, int receiveBufferBytes) throws IOException {
            socket = new Socket();
            if (receiveBufferBytes > 0) {
                socket.setReceiveBufferSize(receiveBufferBytes); // must be set before connect
            }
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

        /** The server closed the connection: EOF, or a reset (Windows, when data was unread). */
        void assertClosedByServer() throws IOException {
            try {
                assertEquals(-1, in.read(), "expected the server to close the connection");
            } catch (SocketException reset) {
                // a reset also proves the server side closed
            }
        }

        /** Drains whatever arrives until the server closes; fails if the connection is still open after the timeout. */
        void assertEventuallyClosedByServer() throws IOException {
            byte[] sink = new byte[64 * 1024];
            try {
                while (in.read(sink) >= 0) {
                    // discard
                }
            } catch (SocketException reset) {
                // closed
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
     * Test seam for "the client stopped reading". Every download payload write parks on {@code release},
     * exactly like a blocking socket write against a full peer window. Header frames are not affected.
     * The wait can be interrupted, so server shutdown (which interrupts workers) is observed too. After
     * release, the real write proceeds; it fails if the socket was closed meanwhile.
     */
    private static final class WriteGate implements UnaryOperator<OutputStream> {
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger blockedWriters = new AtomicInteger();

        @Override
        public OutputStream apply(OutputStream out) {
            return new FilterOutputStream(out) {
                private boolean waited;

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    if (!waited) {
                        waited = true;
                        blockedWriters.incrementAndGet();
                        try {
                            if (!release.await(30, TimeUnit.SECONDS)) {
                                throw new IOException("test gate never released");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new InterruptedIOException("interrupted while blocked");
                        } finally {
                            blockedWriters.decrementAndGet();
                        }
                    }
                    out.write(b, off, len);
                }
            };
        }
    }

    private FileTransferServer gatedServer(WriteGate gate, int ioTimeoutMs) throws IOException {
        FileTransferServer s = server(registry);
        s.setDownloadOutputDecorator(gate);
        if (ioTimeoutMs > 0) {
            s.setIoTimeoutMillis(ioTimeoutMs);
        }
        gates.add(gate);
        s.start();
        return s;
    }

    /** A {@link MembershipView} over the real registry that runs a hook around the n-th {@code isCurrent} call. */
    private static final class HookedMembership implements MembershipView {
        final MembershipView delegate;
        final int hookCall;
        final boolean hookBefore;
        final ThrowingRunnable hook;
        final AtomicInteger calls = new AtomicInteger();
        final List<BindingInvalidationListener> listeners = new CopyOnWriteArrayList<>();

        HookedMembership(MembershipView delegate, int hookCall, boolean hookBefore, ThrowingRunnable hook) {
            this.delegate = delegate;
            this.hookCall = hookCall;
            this.hookBefore = hookBefore;
            this.hook = hook;
        }

        @Override
        public boolean isCurrent(RoomBinding binding) {
            int n = calls.incrementAndGet();
            if (n == hookCall && hookBefore) {
                hook.runUnchecked();
            }
            boolean current = delegate.isCurrent(binding);
            if (n == hookCall && !hookBefore) {
                hook.runUnchecked();
            }
            return current;
        }

        @Override
        public <T, E extends Exception> Optional<T> executeIfCurrent(RoomBinding binding, GuardedAction<T, E> action) throws E {
            return delegate.executeIfCurrent(binding, action);
        }

        @Override
        public void addInvalidationListener(BindingInvalidationListener listener) {
            listeners.add(listener);
            delegate.addInvalidationListener(listener);
        }

        @Override
        public void removeInvalidationListener(BindingInvalidationListener listener) {
            listeners.remove(listener);
            delegate.removeInvalidationListener(listener);
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;

        default void runUnchecked() {
            try {
                run();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------

    @Nested
    class Downloads {

        @Test
        void uploadedFileDownloadsByteForByteToAnotherMemberOfTheRoom() throws Exception {
            FileTransferServer s = started();
            RoomBinding uploader = join("Amal", "revision");
            RoomBinding reader = join("Kasun", "revision");
            byte[] content = random(300_000, 3);

            Peer put = connect(s);
            put.send(FileProtocol.buildPutRequest("u1", uploader, "revision.pdf", content.length, sha(content)));
            FileProtocol.parseReadyResponse(put.readFrameOrFail(), "u1");
            put.sendRaw(content);
            FileRecord uploaded = FileProtocol.parseCommittedResponse(put.readFrameOrFail(), "u1");

            Peer get = connect(s);
            get.send(FileProtocol.buildGetRequest("g1", reader, uploaded.fileId()));
            FileRecord header = FileProtocol.parseSendingResponse(get.readFrameOrFail(), "g1");
            assertEquals(uploaded, header);
            byte[] received = get.in.readNBytes((int) header.size());
            assertEquals(content.length, received.length);
            assertArrayEquals(content, received);
            assertEquals(header.sha256(), sha(received));
            get.assertClosedByServer(); // nothing beyond exactly `size` bytes
            assertQuiescent(s);
        }

        @Test
        void maximumSizeDownloadIsStreamedInChunks() throws Exception {
            byte[] content = random(5_242_880, 9);
            FileRecord r = commitDirectly("workshop", "big.pdf", content);
            FileTransferServer s = started();
            Peer get = connect(s);
            get.send(FileProtocol.buildGetRequest("g", join("Amal", "workshop"), r.fileId()));
            assertEquals(r, FileProtocol.parseSendingResponse(get.readFrameOrFail(), "g"));
            assertArrayEquals(content, get.in.readNBytes(content.length));
            get.assertClosedByServer();
            assertQuiescent(s);
        }

        @Test
        void parallelDownloadsAreIndependent() throws Exception {
            byte[] a = random(400_000, 1);
            byte[] b = random(250_000, 2);
            FileRecord ra = commitDirectly("netprog", "a.pdf", a);
            FileRecord rb = commitDirectly("netprog", "b.txt", b);
            FileTransferServer s = started();
            RoomBinding binding = join("Amal", "netprog");
            ExecutorService clients = Executors.newFixedThreadPool(4);
            try {
                List<Future<byte[]>> results = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    FileRecord r = (i % 2 == 0) ? ra : rb;
                    String id = "g" + i;
                    results.add(clients.submit(() -> {
                        Peer p = connect(s);
                        p.send(FileProtocol.buildGetRequest(id, binding, r.fileId()));
                        FileRecord h = FileProtocol.parseSendingResponse(p.readFrameOrFail(), id);
                        byte[] data = p.in.readNBytes((int) h.size());
                        p.assertClosedByServer();
                        return data;
                    }));
                }
                for (int i = 0; i < 4; i++) {
                    assertArrayEquals((i % 2 == 0) ? a : b, results.get(i).get(30, TimeUnit.SECONDS));
                }
            } finally {
                clients.shutdownNow();
            }
            assertQuiescent(s);
        }
    }

    @Nested
    class Rejections {

        @Test
        void malformedUnknownAndOtherRoomIdsAreIndistinguishable() throws Exception {
            FileRecord elsewhere = commitDirectly("revision", "secret.pdf", bytes("other room"));
            FileTransferServer s = started();
            RoomBinding b = join("Amal", "netprog");

            List<JsonObject> errors = new ArrayList<>();
            for (String fileId : List.of("f-1", "../../rooms/revision", "F-" + elsewhere.fileId().substring(2).toUpperCase(),
                    FileTransferRules.newFileId(), elsewhere.fileId())) {
                JsonObject req = FileProtocol.buildGetRequest("g", b, FileTransferRules.newFileId());
                req.getAsJsonObject("data").addProperty("fileId", fileId);
                Peer p = connect(s);
                p.send(req);
                JsonObject resp = p.readFrameOrFail();
                p.assertClosedByServer();
                assertEquals("FILE_NOT_FOUND", errorCode(resp));
                errors.add(resp);
            }
            for (JsonObject e : errors) {
                assertEquals(errors.get(0), e, "every FILE_NOT_FOUND must be byte-identical");
            }
            assertEquals("No such file in this room",
                    errors.get(0).getAsJsonObject("error").get("message").getAsString());
            assertQuiescent(s);
        }

        @Test
        void staleBindingIsRejectedBeforeLookup() throws Exception {
            FileRecord r = commitDirectly("netprog", "a.txt", bytes("abc"));
            FileTransferServer s = started();
            RoomBinding b = join("Amal", "netprog");
            registry.joinRoom(b.sessionId(), "workshop");
            Peer p = connect(s);
            p.send(FileProtocol.buildGetRequest("g", b, r.fileId()));
            assertEquals("STALE_BINDING", errorCode(p.readFrameOrFail()));
            p.assertClosedByServer();
            assertQuiescent(s);
        }

        @Test
        void unreadableStoredContentIsAGenericStorageErrorBeforeSending() throws Exception {
            FileRecord r = commitDirectly("netprog", "a.txt", bytes("abc"));
            Path content = store.find("netprog", r.fileId()).orElseThrow().contentPath();
            Files.delete(content);
            FileTransferServer s = started();
            Peer p = connect(s);
            p.send(FileProtocol.buildGetRequest("g", join("Amal", "netprog"), r.fileId()));
            JsonObject resp = p.readFrameOrFail();
            assertEquals("STORAGE_ERROR", errorCode(resp));
            String message = resp.getAsJsonObject("error").get("message").getAsString();
            assertEquals("The host could not read the file; try again later", message);
            assertFalse(resp.toString().contains(store.dataRoot().getFileName().toString()), "no host paths");
            p.assertClosedByServer();
            assertQuiescent(s);
        }

        @Test
        void storedFileShorterThanItsRecordEndsTheDownloadWithoutAnErrorFrame() throws Exception {
            FileRecord r = commitDirectly("netprog", "a.pdf", random(1_000, 4));
            Files.write(store.find("netprog", r.fileId()).orElseThrow().contentPath(), random(400, 4));
            FileTransferServer s = started();
            Peer p = connect(s);
            p.send(FileProtocol.buildGetRequest("g", join("Amal", "netprog"), r.fileId()));
            assertEquals(1_000L, FileProtocol.parseSendingResponse(p.readFrameOrFail(), "g").size());
            byte[] received = p.in.readNBytes(1_000); // returns early at EOF
            assertEquals(400, received.length, "the client sees a short body and must treat the download as failed");
            assertQuiescent(s);
        }
    }

    @Nested
    class Cancellation {

        @Test
        void uploadIsAbortedWhenItsBindingIsInvalidated() throws Exception {
            FileTransferServer s = started();
            RoomBinding b = join("Amal", "netprog");
            Peer p = connect(s);
            p.send(FileProtocol.buildPutRequest("u1", b, "half.pdf", 1_000, sha(new byte[1_000])));
            FileProtocol.parseReadyResponse(p.readFrameOrFail(), "u1");
            p.sendRaw(new byte[500]);
            waitUntil(() -> s.activeTransferCount() == 1, "upload registered");

            registry.joinRoom(b.sessionId(), "workshop"); // the real registry fires the listener synchronously
            assertEquals(1, s.cancelledTransferCount());
            p.socket.setSoTimeout(5_000);
            p.assertEventuallyClosedByServer(); // EOF or reset, never a 5 s read timeout
            assertQuiescent(s);
            assertEquals(0, store.committedCount("netprog"));
            assertEquals(0, store.committedCount("workshop"));
        }

        @Test
        void uploadIsAbortedWhenTheSessionLeaves() throws Exception {
            FileTransferServer s = started();
            RoomBinding b = join("Amal", "netprog");
            Peer p = connect(s);
            p.send(FileProtocol.buildPutRequest("u1", b, "half.txt", 100, sha(new byte[100])));
            FileProtocol.parseReadyResponse(p.readFrameOrFail(), "u1");
            p.sendRaw(new byte[10]);
            registry.leaveRoom(b.sessionId());
            p.assertEventuallyClosedByServer();
            assertQuiescent(s);
            assertEquals(0, store.committedCount("netprog"));
        }

        @Test
        void downloadIsAbortedOnlyForTheInvalidatedBinding() throws Exception {
            byte[] content = random(200_000, 6);
            FileRecord r = commitDirectly("netprog", "shared.pdf", content);
            WriteGate gate = new WriteGate();
            FileTransferServer s = gatedServer(gate, 0); // default 15 s timeout: the watchdog stays out of it
            RoomBinding amal = join("Amal", "netprog");
            RoomBinding kasun = join("Kasun", "netprog");

            Peer amalGet = connect(s);
            amalGet.send(FileProtocol.buildGetRequest("ga", amal, r.fileId()));
            FileProtocol.parseSendingResponse(amalGet.readFrameOrFail(), "ga");
            Peer kasunGet = connect(s);
            kasunGet.send(FileProtocol.buildGetRequest("gk", kasun, r.fileId()));
            FileProtocol.parseSendingResponse(kasunGet.readFrameOrFail(), "gk");
            waitUntil(() -> gate.blockedWriters.get() == 2, "both downloads blocked mid-payload");
            assertEquals(2, s.trackedBindingCount());

            registry.joinRoom(amal.sessionId(), "revision");
            assertEquals(1, s.cancelledTransferCount(), "only Amal's socket is closed");
            amalGet.assertEventuallyClosedByServer();

            kasunGet.socket.setSoTimeout(300);
            assertThrows(SocketTimeoutException.class, () -> kasunGet.in.read(), "Kasun's download must stay open");

            gate.release.countDown();
            kasunGet.socket.setSoTimeout(15_000);
            assertArrayEquals(content, kasunGet.in.readNBytes(content.length), "Kasun receives the full file");
            kasunGet.assertClosedByServer();
            assertQuiescent(s);
        }

        @Test
        void invalidationBetweenFirstCheckAndRegistrationIsCaughtByTheRecheck() throws Exception {
            RoomBinding b = join("Amal", "netprog");
            HookedMembership hooked = new HookedMembership(registry, 1, false,
                    () -> registry.joinRoom(b.sessionId(), "workshop")); // fires after the first check returned true
            FileTransferServer s = server(hooked);
            s.start();
            Peer p = connect(s);
            p.send(FileProtocol.buildPutRequest("u1", b, "a.txt", 3, sha(bytes("abc"))));
            JsonObject resp = p.readFrameOrFail();
            assertEquals("STALE_BINDING", errorCode(resp), "no READY may be sent");
            p.assertClosedByServer();
            assertEquals(2, hooked.calls.get(), "initial check plus re-check after registration");
            assertEquals(0, s.cancelledTransferCount(), "listener ran before registration and found nothing");
            assertQuiescent(s);
        }

        @Test
        void invalidationAfterRegistrationIsCaughtByTheListener() throws Exception {
            FileRecord r = commitDirectly("netprog", "a.txt", bytes("abc"));
            RoomBinding b = join("Amal", "netprog");
            HookedMembership hooked = new HookedMembership(registry, 2, true,
                    () -> registry.joinRoom(b.sessionId(), "workshop")); // fires during the re-check, after registration
            FileTransferServer s = server(hooked);
            s.start();
            Peer p = connect(s);
            p.send(FileProtocol.buildGetRequest("g1", b, r.fileId()));
            p.assertEventuallyClosedByServer(); // the listener closed the socket; no SENDING was sent
            // The listener ran on the server's worker thread and counts *after* closing the socket, so the
            // client may observe EOF just before the counter is updated: wait for it rather than racing it.
            waitUntil(() -> s.cancelledTransferCount() == 1, "listener recorded exactly one cancellation");
            assertQuiescent(s);
        }
    }

    @Nested
    class Watchdog {

        @Test
        void stalledDownloadIsClosedAndTheServerStaysUsable() throws Exception {
            byte[] content = random(100_000, 8);
            FileRecord r = commitDirectly("netprog", "a.pdf", content);
            WriteGate gate = new WriteGate();
            FileTransferServer s = gatedServer(gate, 300);
            RoomBinding b = join("Amal", "netprog");

            Peer p = connect(s);
            p.send(FileProtocol.buildGetRequest("g", b, r.fileId()));
            FileProtocol.parseSendingResponse(p.readFrameOrFail(), "g");
            waitUntil(() -> gate.blockedWriters.get() == 1, "download write stalled");
            waitUntil(() -> s.watchdogClosureCount() == 1, "watchdog closed the stalled download");
            p.assertEventuallyClosedByServer();
            gate.release.countDown(); // the parked write proceeds onto a closed socket and fails
            assertQuiescent(s);

            Peer again = connect(s); // gate is open now: a normal download works
            again.send(FileProtocol.buildGetRequest("g2", b, r.fileId()));
            FileProtocol.parseSendingResponse(again.readFrameOrFail(), "g2");
            assertArrayEquals(content, again.in.readNBytes(content.length));
            assertQuiescent(s);
            assertEquals(1, s.watchdogClosureCount(), "a progressing download is never closed");
        }

        @Test
        void slowButProgressingDownloadIsNotClosed() throws Exception {
            byte[] content = random(6 * FileTransferServer.COPY_BUFFER_BYTES, 10);
            FileRecord r = commitDirectly("netprog", "slow.pdf", content);
            FileTransferServer s = server(registry);
            s.setIoTimeoutMillis(400);
            s.setDownloadOutputDecorator(out -> new FilterOutputStream(out) {
                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    try {
                        Thread.sleep(150); // each chunk is slow, but well within the 400 ms progress window
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException();
                    }
                    out.write(b, off, len);
                }
            });
            s.start();
            Peer p = connect(s);
            p.send(FileProtocol.buildGetRequest("g", join("Amal", "netprog"), r.fileId()));
            FileProtocol.parseSendingResponse(p.readFrameOrFail(), "g");
            assertArrayEquals(content, p.in.readNBytes(content.length)); // total ~0.9 s > 400 ms timeout
            assertEquals(0, s.watchdogClosureCount());
            assertQuiescent(s);
        }

        @Test
        void realBlockedWriteIsReleasedByTheWatchdog() throws Exception {
            // No seam: a real client that never reads after the header. Whether the OS blocks the write
            // depends on loopback buffer sizes, so the test is skipped if the whole file fit in the buffers.
            byte[] content = random(5_242_880, 12);
            FileRecord r = commitDirectly("netprog", "big.pdf", content);
            FileTransferServer s = server(registry);
            s.setIoTimeoutMillis(500);
            s.start();
            Peer p = new Peer(s.boundPort(), 4_096);
            peers.add(p);
            p.send(FileProtocol.buildGetRequest("g", join("Amal", "netprog"), r.fileId()));
            FileProtocol.parseSendingResponse(p.readFrameOrFail(), "g");
            waitUntil(() -> s.activeDownloadCount() == 0, "download finished or was closed");
            assumeTrue(s.watchdogClosureCount() == 1,
                    "OS socket buffers absorbed 5 MiB; the blocking-write path was not exercised here");
            waitUntil(() -> s.activeWorkerCount() == 0 && s.openConnectionCount() == 0, "worker released");
        }
    }

    @Nested
    class Lifecycle {

        @Test
        void listenerIsRegisteredOnStartAndRemovedOnClose() throws Exception {
            HookedMembership recording = new HookedMembership(registry, Integer.MAX_VALUE, false, () -> { });
            FileTransferServer s = server(recording);
            assertEquals(0, recording.listeners.size());
            s.start();
            assertEquals(1, recording.listeners.size());
            int port = s.boundPort();
            s.close();
            assertEquals(0, recording.listeners.size());
            s.close();
            assertEquals(0, recording.listeners.size(), "repeated close is safe");
            assertTrue(s.threadsTerminated(), "acceptor, workers, BUSY responder and watchdog stopped");
            assertFalse(Thread.getAllStackTraces().keySet().stream()
                    .anyMatch(t -> t.isAlive() && t.getName().startsWith("studylink-files-") && t.getName().contains("-" + port)));
            RoomBinding b = join("Amal", "netprog");
            registry.joinRoom(b.sessionId(), "workshop"); // invalidations after close reach no listener of ours
            assertEquals(0, s.cancelledTransferCount());
        }

        @Test
        void failedStartRegistersNoListener() throws Exception {
            HookedMembership recording = new HookedMembership(registry, Integer.MAX_VALUE, false, () -> { });
            try (java.net.ServerSocket occupied = new java.net.ServerSocket(0, 1, InetAddress.getByName(HOST))) {
                FileTransferServer s = new FileTransferServer(HOST, occupied.getLocalPort(), config, recording, store);
                servers.add(s);
                assertThrows(IOException.class, s::start);
                assertEquals(0, recording.listeners.size());
                s.close();
                assertEquals(0, recording.listeners.size());
            }
        }

        @Test
        void shutdownClosesActiveUploadsAndDownloads() throws Exception {
            FileRecord r = commitDirectly("netprog", "a.pdf", random(100_000, 13));
            WriteGate gate = new WriteGate();
            FileTransferServer s = gatedServer(gate, 0);
            RoomBinding b = join("Amal", "netprog");

            Peer put = connect(s);
            put.send(FileProtocol.buildPutRequest("u", b, "up.txt", 1_000, sha(new byte[1_000])));
            FileProtocol.parseReadyResponse(put.readFrameOrFail(), "u");
            put.sendRaw(new byte[100]);
            Peer get = connect(s);
            get.send(FileProtocol.buildGetRequest("g", b, r.fileId()));
            FileProtocol.parseSendingResponse(get.readFrameOrFail(), "g");
            waitUntil(() -> gate.blockedWriters.get() == 1 && s.activeTransferCount() == 2, "one upload and one download in flight");

            s.close();
            put.assertEventuallyClosedByServer();
            get.assertEventuallyClosedByServer();
            assertTrue(s.threadsTerminated(), "shutdown interrupted the parked download writer");
            assertEquals(0, s.openConnectionCount());
            assertEquals(0, s.activeTransferCount());
            assertEquals(0, s.trackedBindingCount());
            assertEquals(List.of(), stagingEntries(), "the interrupted upload's staging was discarded");
            assertEquals(1, store.committedCount("netprog"));
        }
    }
}
