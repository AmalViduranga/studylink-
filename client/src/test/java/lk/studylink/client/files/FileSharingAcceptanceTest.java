package lk.studylink.client.files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import lk.studylink.server.files.FileTransferServer;
import lk.studylink.server.files.RoomFileStore;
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

/**
 * M3 S14 end-to-end acceptance scenarios from SRS §7.1 (T07, T08, T10, T12), run through the real client
 * ({@link FileClient}) against the real file server, store and room registry over loopback.
 *
 * <p>Unit and integration tests already cover each rule in isolation (see
 * {@code docs/testing/T07-T08-T10-T12-file-sharing.md} for the full map). These tests prove the SRS
 * journeys end to end. Parts that need other members' services (chat during T07, private notes in T12,
 * the 20-second control expiry in T10) are covered by their owners' tests and the manual checklist.
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class FileSharingAcceptanceTest {

    @TempDir
    Path tempDir;

    private final StudyLinkConfig config = StudyLinkConfig.srsDefaults();
    private Path dataDir;
    private RoomSessionRegistry registry;
    private RoomFileStore store;
    private FileTransferServer server;
    private final List<FileTransferServer> stopped = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        dataDir = tempDir.resolve("host-data");
        startHost();
    }

    @AfterEach
    void tearDown() {
        server.close();
        stopped.forEach(FileTransferServer::close);
    }

    /** Starts (or restarts) the host's file service on {@code dataDir}, with a fresh room registry. */
    private void startHost() throws IOException {
        registry = new RoomSessionRegistry(config);
        store = new RoomFileStore(dataDir, config.rooms(), config.maxFilesPerRoom(), config.maxFileSizeBytes());
        server = new FileTransferServer("127.0.0.1", 0, config, registry, store);
        server.start();
    }

    private void restartHost() throws IOException {
        server.close();
        stopped.add(server);
        startHost();
    }

    private RoomBinding join(String name, String room) throws Exception {
        return registry.joinRoom(registry.registerSession(name).sessionId(), room);
    }

    /** A student's client: tracks that student's current binding, like {@code roomClient::currentBinding}. */
    private FileClient clientOf(RoomBinding binding) {
        RoomSessionRegistry reg = registry;
        return new FileClient("127.0.0.1", server.boundPort(), config, () -> reg.currentBinding(binding.sessionId()));
    }

    /** A client without local room tracking, so stale requests really reach the server. */
    private FileClient untrackedClient() {
        return new FileClient("127.0.0.1", server.boundPort(), config);
    }

    private Path file(String name, byte[] content) throws IOException {
        Path dir = Files.createDirectories(tempDir.resolve("student-files"));
        return Files.write(dir.resolve(name), content);
    }

    private Path downloads(String who) throws IOException {
        return Files.createDirectories(tempDir.resolve("downloads-" + who));
    }

    private static byte[] random(int size, long seed) {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        return b;
    }

    private static String sha(byte[] bytes) {
        return FileTransferRules.toHex(FileTransferRules.newSha256().digest(bytes));
    }

    private List<String> stagingEntries() throws IOException {
        try (Stream<Path> s = Files.list(store.stagingRoot())) {
            return s.map(p -> p.getFileName().toString()).toList();
        }
    }

    private static void waitUntil(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("not reached: " + what);
            }
            Thread.sleep(10);
        }
    }

    // ---------------------------------------------------------------------------------------------

    /**
     * T07: an upload and a download run at the same time (provably overlapping); both are verified by
     * SHA-256, and the room's listing is correct afterwards.
     */
    @Test
    void t07TwoSimultaneousTransfersBothVerifyAndListInTheRightRoom() throws Exception {
        RoomBinding amal = join("Amal", "revision");
        RoomBinding kasun = join("Kasun", "revision");
        byte[] existing = random(4_000_000, 71);
        FileRecord shared = clientOf(amal).upload(amal, file("lecture.pdf", existing));
        byte[] fresh = random(4_000_000, 72);

        CountDownLatch bothRunning = new CountDownLatch(2);
        TransferProgressListener overlap = (done, total) -> {
            if (done > 0 && bothRunning.getCount() > 0) {
                bothRunning.countDown();
                try {
                    // Hold until the other transfer has also moved bytes: they are in flight together.
                    assertTrue(bothRunning.await(20, TimeUnit.SECONDS), "transfers did not overlap");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        ExecutorService students = Executors.newFixedThreadPool(2);
        try {
            Future<FileRecord> upload = students.submit(() ->
                    clientOf(amal).upload(amal, file("notes.pdf", fresh), overlap, null));
            Path target = downloads("kasun").resolve("lecture copy.pdf");
            Future<FileRecord> download = students.submit(() ->
                    clientOf(kasun).download(kasun, shared.fileId(), target, overlap, null));

            FileRecord uploaded = upload.get(60, TimeUnit.SECONDS);
            assertEquals(shared, download.get(60, TimeUnit.SECONDS));
            assertEquals(sha(fresh), uploaded.sha256());
            assertEquals(sha(existing), FileTransferRules.sha256Hex(target), "downloaded digest matches the source");
            assertArrayEquals(existing, Files.readAllBytes(target));
        } finally {
            students.shutdownNow();
        }
        List<FileRecord> listed = clientOf(kasun).list(kasun);
        assertEquals(2, listed.size());
        assertTrue(listed.stream().anyMatch(r -> r.name().equals("notes.pdf") && r.sha256().equals(sha(fresh))));
        RoomBinding outsider = join("Nimal", "workshop");
        assertEquals(List.of(), clientOf(outsider).list(outsider), "listing stays in the correct room");
    }

    /**
     * T08: the 5 MiB boundary, one byte above it, a bad digest, a prohibited name and two equal display
     * names; nothing partial ever appears in the room list.
     */
    @Test
    void t08LimitsDigestNamesAndDuplicates() throws Exception {
        RoomBinding b = join("Amal", "netprog");
        FileClient fc = clientOf(b);

        FileRecord atLimit = fc.upload(b, file("max.pdf", random(5_242_880, 81)));
        assertEquals(5_242_880L, atLimit.size());

        FileTransferException tooLarge = assertThrows(FileTransferException.class,
                () -> fc.upload(b, file("over.pdf", random(5_242_881, 82))));
        assertTrue(tooLarge.hasErrorCode("TOO_LARGE"));

        FileTransferException prohibited = assertThrows(FileTransferException.class,
                () -> fc.upload(b, file("tool.exe", random(10, 83))));
        assertTrue(prohibited.hasErrorCode("INVALID_FILE"));

        FileRecord first = fc.upload(b, file("same.txt", "first".getBytes(StandardCharsets.UTF_8)));
        Path secondCopy = Files.writeString(Files.createDirectories(tempDir.resolve("other")).resolve("same.txt"), "second");
        FileRecord second = fc.upload(b, secondCopy);
        assertEquals(first.name(), second.name());
        assertNotEquals(first.fileId(), second.fileId(), "equal display names get distinct server IDs");

        // Bad digest: the source changes after hashing; the server's check rejects it and publishes nothing.
        Path changing = file("changing.txt", "original text".getBytes(StandardCharsets.UTF_8));
        TransferProgressListener tamper = (done, total) -> {
            if (done == 0) {
                try {
                    Files.writeString(changing, "ORIGINAL TEXT"); // same length, different bytes
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        FileTransferException mismatch = assertThrows(FileTransferException.class,
                () -> fc.upload(b, changing, tamper, null));
        assertTrue(mismatch.hasErrorCode("INVALID_FILE"), mismatch.kind() + " " + mismatch.getMessage());
        assertFalse(mismatch.isOutcomeUncertain());

        List<FileRecord> listed = fc.list(b);
        assertEquals(List.of("max.pdf", "same.txt", "same.txt"), listed.stream().map(FileRecord::name).sorted().toList(),
                "only complete, verified uploads are listed");
        waitUntil(() -> server.openConnectionCount() == 0, "connections released");
        assertEquals(List.of(), stagingEntries(), "no partial upload left in staging");
    }

    /**
     * T10: one upload completes and another is interrupted; the host restarts. The completed file survives
     * and downloads intact, the partial one is absent, old sessions are gone, and a rejoining student can
     * work normally.
     */
    @Test
    void t10RestartKeepsCompletedFilesDropsPartialOnesAndClearsSessions() throws Exception {
        RoomBinding amal = join("Amal", "revision");
        byte[] content = "revision.pdf body".getBytes(StandardCharsets.UTF_8);
        FileRecord completed = clientOf(amal).upload(amal, file("revision.pdf", content));

        TransferCancellation interrupt = new TransferCancellation();
        assertThrows(FileTransferException.class, () -> clientOf(amal).upload(amal,
                file("half.pdf", random(5_000_000, 101)), (done, total) -> {
                    if (done >= 2 * FileClient.TRANSFER_BUFFER_BYTES) {
                        interrupt.cancel(); // the student's connection drops mid-upload
                    }
                }, interrupt));
        waitUntil(() -> server.openConnectionCount() == 0, "the interrupted upload was cleaned up");
        // A crash could also leave staging behind; plant some to show the restart discards it.
        Files.createDirectories(store.stagingRoot().resolve("u-crashed")).resolve("content.bin").toFile().createNewFile();

        restartHost();

        assertEquals(List.of(), stagingEntries(), "incomplete staging discarded at startup");
        assertEquals(1, store.recoveryReport().recoveredTotal());
        FileTransferException oldSession = assertThrows(FileTransferException.class, () -> untrackedClient().list(amal));
        assertTrue(oldSession.hasErrorCode("STALE_BINDING"), "sessions from before the restart are cleared");

        RoomBinding rejoined = join("Amal", "revision");
        List<FileRecord> listed = clientOf(rejoined).list(rejoined);
        assertEquals(List.of(completed), listed, "the completed file survived; the partial one is absent");
        Path copy = downloads("amal").resolve("revision.pdf");
        clientOf(rejoined).download(rejoined, completed.fileId(), copy);
        assertArrayEquals(content, Files.readAllBytes(copy));
        clientOf(rejoined).upload(rejoined, file("after-restart.txt", "works".getBytes(StandardCharsets.UTF_8)));
        assertEquals(2, clientOf(rejoined).list(rejoined).size());
    }

    /**
     * T12 (file parts): switching rooms during an upload commits nothing in either room; reusing the old
     * binding for a file list, a file read or a new upload is rejected; the fresh binding works and cannot
     * see the old room's files.
     */
    @Test
    void t12StaleBindingsAreRejectedEverywhereAndAFreshBindingWorks() throws Exception {
        RoomBinding old = join("Amal", "netprog");
        FileRecord inOldRoom = clientOf(old).upload(old, file("old-room.pdf", random(10_000, 121)));

        // Switch rooms while an upload is streaming: the server cuts it, nothing is published anywhere.
        FileTransferException switched = assertThrows(FileTransferException.class, () -> clientOf(old).upload(old,
                file("in-flight.pdf", random(5_000_000, 122)), (done, total) -> {
                    if (done >= 2 * FileClient.TRANSFER_BUFFER_BYTES
                            && registry.currentBinding(old.sessionId()).map(old::equals).orElse(false)) {
                        try {
                            registry.joinRoom(old.sessionId(), "revision");
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    }
                }, null));
        assertEquals(FileTransferException.Kind.BINDING_CHANGED, switched.kind());
        waitUntil(() -> server.openConnectionCount() == 0, "server finished the cancelled upload");
        assertEquals(List.of(inOldRoom), store.list("netprog"), "no old-room commit");
        assertEquals(List.of(), store.list("revision"), "nothing leaked into the new room");

        // Reuse the old binding directly against the server: every file operation is rejected.
        FileClient raw = untrackedClient();
        assertTrue(assertThrows(FileTransferException.class, () -> raw.list(old)).hasErrorCode("STALE_BINDING"));
        assertTrue(assertThrows(FileTransferException.class,
                () -> raw.download(old, inOldRoom.fileId(), downloads("x").resolve("a.pdf"))).hasErrorCode("STALE_BINDING"));
        assertTrue(assertThrows(FileTransferException.class,
                () -> raw.upload(old, file("late.txt", "late".getBytes(StandardCharsets.UTF_8)))).hasErrorCode("STALE_BINDING"));
        assertEquals(1, store.committedCount("netprog"));

        // The fresh binding works, sees only its own room, and cannot read the old room's file by ID.
        RoomBinding fresh = registry.currentBinding(old.sessionId()).orElseThrow();
        assertEquals("revision", fresh.roomId());
        assertEquals(List.of(), clientOf(fresh).list(fresh));
        assertTrue(assertThrows(FileTransferException.class, () -> clientOf(fresh).download(fresh, inOldRoom.fileId(),
                downloads("y").resolve("a.pdf"))).hasErrorCode("FILE_NOT_FOUND"), "no cross-room read");
        FileRecord ok = clientOf(fresh).upload(fresh, file("fresh.txt", "fresh".getBytes(StandardCharsets.UTF_8)));
        assertEquals(List.of(ok), clientOf(fresh).list(fresh));
    }
}
