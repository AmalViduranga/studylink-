package lk.studylink.client.files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.server.files.FileTransferServer;
import lk.studylink.server.files.RoomFileStore;
import lk.studylink.server.rooms.RoomControlServer;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.FileTransferRules;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** End-to-end FileClient tests against the real FileTransferServer (test-scope server dependency). */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class FileClientIntegrationTest {

    @TempDir
    Path tempDir;

    private StudyLinkConfig config;
    private RoomSessionRegistry registry;
    private RoomFileStore store;
    private FileTransferServer server;
    private final List<Socket> held = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        config = StudyLinkConfig.srsDefaults();
        registry = new RoomSessionRegistry(config);
        store = new RoomFileStore(tempDir.resolve("data"), config.rooms(), config.maxFilesPerRoom(), config.maxFileSizeBytes());
        server = new FileTransferServer("127.0.0.1", 0, config, registry, store);
        server.start();
    }

    @AfterEach
    void tearDown() throws IOException {
        for (Socket s : held) {
            s.close();
        }
        server.close();
    }

    private FileClient client(String sessionId) {
        return new FileClient("127.0.0.1", server.boundPort(), config, () -> registry.currentBinding(sessionId));
    }

    private RoomBinding join(String name, String room) throws Exception {
        return registry.joinRoom(registry.registerSession(name).sessionId(), room);
    }

    private Path file(String name, byte[] content) throws IOException {
        return Files.write(tempDir.resolve(name), content);
    }

    private static byte[] random(int size, long seed) {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        return b;
    }

    private List<Path> staging() throws IOException {
        try (Stream<Path> s = Files.list(store.stagingRoot())) {
            return s.toList();
        }
    }

    private static void waitUntil(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("not reached: " + what);
            }
            Thread.sleep(5);
        }
    }

    @Test
    void uploadThenListThroughTheRealServer() throws Exception {
        RoomBinding amal = join("Amal", "revision");
        RoomBinding kasun = join("Kasun", "revision");
        byte[] pdf = random(1_500_000, 7);
        byte[] txt = "Exam revision checklist\n".getBytes(StandardCharsets.UTF_8);

        List<Long> progress = new ArrayList<>();
        FileRecord a = client(amal.sessionId()).upload(amal, file("revision.pdf", pdf), (d, t) -> progress.add(d));
        FileRecord b = client(kasun.sessionId()).upload(kasun, file("checklist.txt", txt));

        assertEquals(pdf.length, progress.get(progress.size() - 1));
        List<FileRecord> listed = client(kasun.sessionId()).list(kasun);
        assertEquals(store.list("revision"), listed);
        assertTrue(listed.containsAll(List.of(a, b)));
        Path stored = store.find("revision", a.fileId()).orElseThrow().contentPath();
        assertArrayEquals(pdf, Files.readAllBytes(stored));
        assertEquals(a.sha256(), FileTransferRules.sha256Hex(stored));
        assertEquals(List.of(), staging());

        RoomBinding other = join("Nimal", "workshop");
        assertEquals(List.of(), client(other.sessionId()).list(other), "rooms stay isolated");
    }

    @Test
    void staleBindingIsRejectedByTheServer() throws Exception {
        RoomBinding old = join("Amal", "netprog");
        registry.joinRoom(old.sessionId(), "workshop");
        FileClient untracked = new FileClient("127.0.0.1", server.boundPort(), config); // no local room check
        FileTransferException list = assertThrows(FileTransferException.class, () -> untracked.list(old));
        assertTrue(list.hasErrorCode("STALE_BINDING"));
        FileTransferException put = assertThrows(FileTransferException.class,
                () -> untracked.upload(old, file("a.txt", new byte[10])));
        assertTrue(put.hasErrorCode("STALE_BINDING"));
        assertEquals(0, store.committedCount("netprog") + store.committedCount("workshop"));

        // With a binding supplier the stale binding is refused locally, before connecting.
        assertEquals(FileTransferException.Kind.BINDING_CHANGED, assertThrows(FileTransferException.class,
                () -> client(old.sessionId()).list(old)).kind());
    }

    @Test
    void saturatedServerIsReportedAsBusy() throws Exception {
        RoomBinding b = join("Amal", "netprog");
        for (int i = 0; i < config.fileWorkerThreads(); i++) {
            Socket s = new Socket();
            s.connect(new InetSocketAddress("127.0.0.1", server.boundPort()), 2_000);
            held.add(s);
        }
        waitUntil(() -> server.activeWorkerCount() == config.fileWorkerThreads()
                && server.queuedConnectionCount() == 0, "4 workers occupied");
        for (int i = 0; i < config.fileQueueCapacity(); i++) {
            Socket s = new Socket();
            s.connect(new InetSocketAddress("127.0.0.1", server.boundPort()), 2_000);
            held.add(s);
        }
        waitUntil(() -> server.activeWorkerCount() == config.fileWorkerThreads()
                && server.queuedConnectionCount() == config.fileQueueCapacity(), "4 workers + 8 queued");
        FileTransferException e = assertThrows(FileTransferException.class, () -> client(b.sessionId()).list(b));
        assertTrue(e.isBusy(), e.kind() + " " + e.errorCode());
        FileTransferException up = assertThrows(FileTransferException.class,
                () -> client(b.sessionId()).upload(b, file("a.txt", new byte[10])));
        assertTrue(up.isBusy());
        for (Socket s : held) {
            s.close();
        }
        held.clear();
        waitUntil(() -> server.openConnectionCount() == 0, "held sockets released");
        assertEquals(List.of(), client(b.sessionId()).list(b), "service usable again");
    }

    @Test
    void cancellationMidUploadPublishesNothing() throws Exception {
        RoomBinding b = join("Amal", "netprog");
        TransferCancellation cancel = new TransferCancellation();
        FileTransferException e = assertThrows(FileTransferException.class, () -> client(b.sessionId()).upload(b,
                file("big.pdf", random(5_000_000, 8)), (done, total) -> {
                    if (done >= 3 * FileClient.TRANSFER_BUFFER_BYTES) {
                        cancel.cancel();
                    }
                }, cancel));
        assertEquals(FileTransferException.Kind.CANCELLED, e.kind());
        waitUntil(() -> server.openConnectionCount() == 0, "server finished the cancelled connection");
        assertEquals(List.of(), staging(), "the server discarded the staged upload");
        assertEquals(0, store.committedCount("netprog"));
    }

    @Test
    void roomSwitchMidUploadIsReportedAsBindingChangedAndPublishesNothing() throws Exception {
        RoomBinding b = join("Amal", "netprog");
        FileTransferException e = assertThrows(FileTransferException.class, () -> client(b.sessionId()).upload(b,
                file("big.pdf", random(5_000_000, 9)), (done, total) -> {
                    if (done >= 2 * FileClient.TRANSFER_BUFFER_BYTES && registry.currentBinding(b.sessionId())
                            .map(b::equals).orElse(false)) {
                        try {
                            registry.joinRoom(b.sessionId(), "workshop"); // the server's listener cuts the socket
                        } catch (Exception ex) {
                            throw new IllegalStateException(ex);
                        }
                    }
                }));
        assertEquals(FileTransferException.Kind.BINDING_CHANGED, e.kind(), e.getMessage());
        waitUntil(() -> server.openConnectionCount() == 0, "server finished the cancelled upload");
        assertEquals(List.of(), staging());
        assertEquals(0, store.committedCount("netprog"));
        assertEquals(0, store.committedCount("workshop"));
    }

    private List<String> entries(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(x -> x.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void uploadThenDownloadUnderADifferentNameMatchesByteForByte() throws Exception {
        RoomBinding amal = join("Amal", "revision");
        RoomBinding kasun = join("Kasun", "revision");
        byte[] pdf = random(2_000_000, 41);
        FileRecord up = client(amal.sessionId()).upload(amal, file("revision.pdf", pdf));

        Path downloads = Files.createDirectories(tempDir.resolve("kasun-downloads"));
        Path target = downloads.resolve("Revision copy (Kasun).pdf");
        FileRecord got = client(kasun.sessionId()).download(kasun, up.fileId(), target);
        assertEquals(up, got);
        assertArrayEquals(pdf, Files.readAllBytes(target));
        assertEquals(up.sha256(), FileTransferRules.sha256Hex(target));
        assertEquals(List.of("Revision copy (Kasun).pdf"), entries(downloads));
    }

    @Test
    void unknownAndOtherRoomFilesGetTheSameFileNotFound() throws Exception {
        RoomBinding inRevision = join("Amal", "revision");
        FileRecord secret = client(inRevision.sessionId()).upload(inRevision, file("secret.txt", "only revision".getBytes(StandardCharsets.UTF_8)));
        RoomBinding outsider = join("Nimal", "workshop");
        Path downloads = Files.createDirectories(tempDir.resolve("nimal"));

        FileTransferException unknown = assertThrows(FileTransferException.class, () -> client(outsider.sessionId())
                .download(outsider, FileTransferRules.newFileId(), downloads.resolve("a.txt")));
        FileTransferException otherRoom = assertThrows(FileTransferException.class, () -> client(outsider.sessionId())
                .download(outsider, secret.fileId(), downloads.resolve("b.txt")));
        for (FileTransferException e : List.of(unknown, otherRoom)) {
            assertEquals(FileTransferException.Kind.SERVER_REJECTED, e.kind());
            assertTrue(e.hasErrorCode("FILE_NOT_FOUND"));
            assertFalse(e.isOutcomeUncertain());
        }
        assertEquals(unknown.getMessage(), otherRoom.getMessage(), "another room's file must look exactly like a missing one");
        assertEquals(List.of(), entries(downloads));
    }

    @Test
    void roomSwitchDuringADownloadPublishesNothing() throws Exception {
        RoomBinding b = join("Amal", "netprog");
        FileRecord up = client(b.sessionId()).upload(b, file("big.pdf", random(5_000_000, 42)));
        Path downloads = Files.createDirectories(tempDir.resolve("switch"));
        FileTransferException e = assertThrows(FileTransferException.class, () -> client(b.sessionId()).download(b,
                up.fileId(), downloads.resolve("big.pdf"), (done, total) -> {
                    if (done >= 2 * FileClient.TRANSFER_BUFFER_BYTES
                            && registry.currentBinding(b.sessionId()).map(b::equals).orElse(false)) {
                        try {
                            registry.joinRoom(b.sessionId(), "workshop"); // the server's listener closes the download
                        } catch (Exception ex) {
                            throw new IllegalStateException(ex);
                        }
                    }
                }, null));
        assertEquals(FileTransferException.Kind.BINDING_CHANGED, e.kind(), e.getMessage());
        assertFalse(e.isOutcomeUncertain());
        assertEquals(List.of(), entries(downloads), "no partial or unverified file is published");
        waitUntil(() -> server.openConnectionCount() == 0, "server released the download");
    }

    @Test
    void cancelledDownloadCleansUpAndTheServerStaysUsable() throws Exception {
        RoomBinding b = join("Amal", "netprog");
        byte[] content = random(4_000_000, 43);
        FileRecord up = client(b.sessionId()).upload(b, file("big.pdf", content));
        Path downloads = Files.createDirectories(tempDir.resolve("cancel"));
        TransferCancellation cancel = new TransferCancellation();
        FileTransferException e = assertThrows(FileTransferException.class, () -> client(b.sessionId()).download(b,
                up.fileId(), downloads.resolve("big.pdf"), (done, total) -> {
                    if (done >= FileClient.TRANSFER_BUFFER_BYTES) {
                        cancel.cancel();
                    }
                }, cancel));
        assertEquals(FileTransferException.Kind.CANCELLED, e.kind());
        assertFalse(e.isOutcomeUncertain());
        assertEquals(List.of(), entries(downloads));
        waitUntil(() -> server.openConnectionCount() == 0, "server released the cancelled download");

        // A failed download has no server-side effect: list and download again normally.
        assertEquals(List.of(up), client(b.sessionId()).list(b));
        Path again = downloads.resolve("big.pdf");
        client(b.sessionId()).download(b, up.fileId(), again);
        assertArrayEquals(content, Files.readAllBytes(again));
    }

    @Test
    void forRoomClientUsesTheControlHostAndAdvertisedFilesPort() throws Exception {
        try (RoomControlServer rooms = new RoomControlServer("127.0.0.1", 0, config, registry);
                RoomClient roomClient = new RoomClient(config, 3_000, false)) {
            rooms.start();
            assertThrows(IllegalStateException.class, () -> FileClient.forRoomClient(roomClient, config));
            roomClient.connect("127.0.0.1", rooms.boundPort(), "Amal");
            RoomBinding binding = roomClient.join("revision");

            FileClient fc = FileClient.forRoomClient(roomClient, config);
            assertEquals("127.0.0.1", fc.host());
            assertEquals(config.filesPort(), fc.port(), "HELLO advertises the configured files port");
            assertEquals(config.maxFileSizeBytes(), fc.maxFileSizeBytes());

            // Point the same binding source at this test's ephemeral file server and use it for real.
            FileClient live = new FileClient("127.0.0.1", server.boundPort(), config, roomClient::currentBinding);
            FileRecord r = live.upload(binding, file("notes.txt", "hello".getBytes(StandardCharsets.UTF_8)));
            assertEquals(List.of(r), live.list(binding));

            roomClient.join("workshop"); // the client's own binding moves on
            assertEquals(FileTransferException.Kind.BINDING_CHANGED,
                    assertThrows(FileTransferException.class, () -> live.list(binding)).kind());
            assertFalse(roomClient.currentBinding().map(binding::equals).orElse(true));
            assertEquals(Optional.of("workshop"), roomClient.currentBinding().map(RoomBinding::roomId));
        }
    }
}
