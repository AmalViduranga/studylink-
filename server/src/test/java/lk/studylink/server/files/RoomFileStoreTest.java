package lk.studylink.server.files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import lk.studylink.server.files.RoomFileStore.StagedUpload;
import lk.studylink.server.files.RoomFileStore.StoredFile;
import lk.studylink.shared.config.ConfigLoader;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.RoomDefinition;
import lk.studylink.shared.protocol.FileTransferRules;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 60, unit = TimeUnit.SECONDS)
class RoomFileStoreTest {

    private static final List<RoomDefinition> ROOMS = RoomDefinition.defaultRooms();
    private static final long MAX_SIZE = 5_242_880L;

    @TempDir
    Path tempDir;

    private RoomFileStore newStore() throws IOException {
        return new RoomFileStore(tempDir.resolve("data"), ROOMS, 25, MAX_SIZE);
    }

    private RoomFileStore newStore(int maxFiles, LongSupplier clock, RoomFileStore.DirectoryMover mover) throws IOException {
        return new RoomFileStore(tempDir.resolve("data"), ROOMS, maxFiles, MAX_SIZE, clock, mover);
    }

    private static String sha(byte[] bytes) {
        return FileTransferRules.toHex(FileTransferRules.newSha256().digest(bytes));
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** Begins an upload declaring {@code content}'s length and digest, then writes {@code content}. */
    private static StagedUpload stage(RoomFileStore store, String room, String name, byte[] content) throws Exception {
        StagedUpload upload = store.beginUpload(room, name, content.length, sha(content));
        try (OutputStream out = upload.openOutputStream()) {
            out.write(content);
        }
        return upload;
    }

    private static FileRecord commitNew(RoomFileStore store, String room, String name, byte[] content) throws Exception {
        StagedUpload upload = stage(store, room, name, content);
        upload.verify();
        return store.commit(upload);
    }

    private static List<Path> children(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.sorted().toList();
        }
    }

    private static List<String> childNames(Path dir) throws IOException {
        return children(dir).stream().map(p -> p.getFileName().toString()).sorted().toList();
    }

    private static FileStoreException storeError(ThrowingRunnable r) {
        return assertThrows(FileStoreException.class, r::run);
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    // ---------------------------------------------------------------------------------------------

    @Nested
    class Construction {

        @Test
        void createsLayoutUnderAnAbsoluteNormalizedRoot() throws Exception {
            RoomFileStore store = new RoomFileStore(tempDir.resolve("x/../data/./"), ROOMS, 25, MAX_SIZE);
            Path expected = tempDir.resolve("data").toAbsolutePath().normalize();
            assertEquals(expected, store.dataRoot());
            assertTrue(store.dataRoot().isAbsolute());
            assertEquals(expected.resolve("staging"), store.stagingRoot());
            assertEquals(expected.resolve("rooms"), store.roomsRoot());
            assertTrue(Files.isDirectory(store.stagingRoot()));
            assertEquals(List.of("netprog", "revision", "workshop"), childNames(store.roomsRoot()));
            assertEquals(List.of("netprog", "revision", "workshop"), store.roomIds());
            assertEquals(25, store.maxFilesPerRoom());
            assertEquals(MAX_SIZE, store.maxFileSizeBytes());
        }

        @Test
        void reopeningAnExistingLayoutRecoversItsCommittedFiles() throws Exception {
            RoomFileStore first = newStore();
            FileRecord committed = commitNew(first, "netprog", "a.txt", bytes("a"));
            RoomFileStore second = newStore(); // S05: recovery rebuilds the catalogue (see RoomFileStoreRecoveryTest)
            assertEquals(List.of(committed), second.list("netprog"));
            assertEquals(1, children(second.roomsRoot().resolve("netprog")).size(), "existing bundle is left in place");
        }

        @Test
        void buildsFromStudyLinkConfig() throws Exception {
            Path data = tempDir.resolve("cfg-data");
            Path props = tempDir.resolve("studylink.properties");
            Files.writeString(props, """
                    server.id=test
                    server.host=127.0.0.1
                    network.interface=loopback
                    port.discovery=45400
                    port.rooms=45401
                    port.chat=45402
                    port.files=45403
                    port.notes=45404
                    data.dir=%s
                    tls.protocol=TLSv1.3
                    tls.serverStore=local/host.p12
                    tls.clientTrustStore=local/host-trust.p12
                    limits.maxFilesPerRoom=7
                    limits.maxFileSizeBytes=1000
                    """.formatted(data.toAbsolutePath().toString().replace('\\', '/')));
            StudyLinkConfig config = ConfigLoader.load(props);
            RoomFileStore store = new RoomFileStore(config);
            assertEquals(data.toAbsolutePath().normalize(), store.dataRoot());
            assertEquals(7, store.maxFilesPerRoom());
            assertEquals(1000L, store.maxFileSizeBytes());
            assertEquals(List.of("netprog", "revision", "workshop"), store.roomIds());
        }

        @ParameterizedTest
        @ValueSource(strings = {"../escape", "a/b", "a\\b", "..", ".", "a.b", "a b", "-lead", "_lead",
                "con", "CON", "nul", "Aux", "com1", "LPT9", "café"})
        void rejectsUnsafeRoomIds(String id) {
            List<RoomDefinition> rooms = List.of(new RoomDefinition("netprog", "N"), new RoomDefinition(id, "X"));
            assertThrows(IllegalArgumentException.class, () -> new RoomFileStore(tempDir.resolve("d"), rooms, 25, MAX_SIZE));
            assertFalse(Files.exists(tempDir.resolve("escape")));
        }

        @Test
        void rejectsOverlongAndCaseInsensitiveDuplicateRoomIds() {
            List<RoomDefinition> longId = List.of(new RoomDefinition("a".repeat(65), "X"));
            assertThrows(IllegalArgumentException.class, () -> new RoomFileStore(tempDir.resolve("d"), longId, 25, MAX_SIZE));
            assertDoesNotThrow(() -> new RoomFileStore(tempDir.resolve("d2"),
                    List.of(new RoomDefinition("a".repeat(64), "X")), 25, MAX_SIZE));
            List<RoomDefinition> dupes = List.of(new RoomDefinition("NetProg", "A"), new RoomDefinition("netprog", "B"));
            assertThrows(IllegalArgumentException.class, () -> new RoomFileStore(tempDir.resolve("d3"), dupes, 25, MAX_SIZE));
        }

        @Test
        void rejectsInvalidArguments() {
            assertThrows(IllegalArgumentException.class, () -> new RoomFileStore(tempDir, List.of(), 25, MAX_SIZE));
            assertThrows(IllegalArgumentException.class, () -> new RoomFileStore(tempDir, ROOMS, 0, MAX_SIZE));
            assertThrows(IllegalArgumentException.class, () -> new RoomFileStore(tempDir, ROOMS, 25, 0L));
            assertThrows(NullPointerException.class, () -> new RoomFileStore((Path) null, ROOMS, 25, MAX_SIZE));
        }

        @Test
        void reportsInitializationFailureWhenARootIsAFile() throws Exception {
            Path fileAsRoot = tempDir.resolve("root-file");
            Files.writeString(fileAsRoot, "x");
            assertThrows(IOException.class, () -> new RoomFileStore(fileAsRoot, ROOMS, 25, MAX_SIZE));

            Path data = tempDir.resolve("data2");
            Files.createDirectories(data);
            Files.writeString(data.resolve("staging"), "not a dir");
            assertThrows(IOException.class, () -> new RoomFileStore(data, ROOMS, 25, MAX_SIZE));
        }

        @ParameterizedTest
        @ValueSource(strings = {"lobby", "NETPROG", "../netprog", "netprog/..", ""})
        void unknownRoomsAreRejectedByEveryOperation(String room) throws Exception {
            RoomFileStore store = newStore();
            assertThrows(IllegalArgumentException.class, () -> store.list(room));
            assertThrows(IllegalArgumentException.class, () -> store.committedCount(room));
            assertThrows(IllegalArgumentException.class, () -> store.find(room, FileTransferRules.newFileId()));
            assertThrows(IllegalArgumentException.class, () -> store.beginUpload(room, "a.txt", 1, sha(bytes("a"))));
            assertThrows(IllegalArgumentException.class, () -> store.list(null));
            assertEquals(List.of("netprog", "revision", "workshop"), childNames(store.roomsRoot()));
        }
    }

    @Nested
    class Staging {

        @Test
        void beginUploadCreatesAUniquePrivateStagingDirectory() throws Exception {
            RoomFileStore store = newStore();
            StagedUpload a = store.beginUpload("netprog", "a.pdf", 3, sha(bytes("abc")));
            StagedUpload b = store.beginUpload("netprog", "a.pdf", 3, sha(bytes("abc")));
            assertNotEquals(a.stagingDirectory(), b.stagingDirectory());
            for (StagedUpload u : List.of(a, b)) {
                assertTrue(Files.isDirectory(u.stagingDirectory()));
                assertEquals(store.stagingRoot(), u.stagingDirectory().getParent());
                assertTrue(u.stagingDirectory().getFileName().toString().startsWith("u-"));
                assertEquals(u.stagingDirectory().resolve("content.bin"), u.contentPath());
                assertFalse(Files.exists(u.contentPath()));
                assertTrue(FileTransferRules.isValidFileId(u.fileId()));
            }
            assertNotEquals(a.fileId(), b.fileId());
            assertEquals(2, children(store.stagingRoot()).size());
        }

        @Test
        void discardRemovesStagedDataAndIsIdempotent() throws Exception {
            RoomFileStore store = newStore();
            StagedUpload upload = store.beginUpload("netprog", "a.txt", 10, sha(new byte[10]));
            OutputStream out = upload.openOutputStream();
            out.write(new byte[4]); // stream deliberately left open: Windows would block deletion of an open file
            upload.discard();
            assertFalse(Files.exists(upload.stagingDirectory()));
            assertDoesNotThrow(upload::discard);
            assertDoesNotThrow(upload::discard);
            assertThrows(IOException.class, () -> out.write(1));
            assertEquals(List.of(), children(store.stagingRoot()));
        }

        @Test
        void discardOnlyDeletesItsOwnStagingDirectory() throws Exception {
            RoomFileStore store = newStore();
            StagedUpload keep = stage(store, "netprog", "keep.txt", bytes("keep"));
            StagedUpload drop = stage(store, "netprog", "drop.txt", bytes("drop"));
            drop.discard();
            assertTrue(Files.exists(keep.contentPath()));
            assertEquals(List.of(keep.stagingDirectory()), children(store.stagingRoot()));
        }

        @Test
        void discardedUploadCannotBeWrittenVerifiedOrCommitted() throws Exception {
            RoomFileStore store = newStore();
            StagedUpload upload = stage(store, "netprog", "a.txt", bytes("abc"));
            upload.discard();
            assertThrows(IllegalStateException.class, upload::openOutputStream);
            assertThrows(IllegalStateException.class, upload::verify);
            assertThrows(IllegalStateException.class, () -> store.commit(upload));
            assertEquals(0, store.committedCount("netprog"));
        }

        @Test
        void outputStreamCanBeOpenedOnlyOnce() throws Exception {
            RoomFileStore store = newStore();
            StagedUpload upload = store.beginUpload("netprog", "a.txt", 1, sha(bytes("a")));
            upload.openOutputStream().close();
            assertThrows(IllegalStateException.class, upload::openOutputStream);
            upload.discard();
        }

        @Test
        void beginUploadValidatesMetadataAndLeavesNoStaging() throws Exception {
            RoomFileStore store = newStore();
            String good = sha(bytes("a"));
            assertEquals("INVALID_FILE", storeError(() -> store.beginUpload("netprog", "a.exe", 1, good)).errorCode());
            assertEquals("INVALID_FILE", storeError(() -> store.beginUpload("netprog", "../a.pdf", 1, good)).errorCode());
            assertEquals("INVALID_FILE", storeError(() -> store.beginUpload("netprog", "a.pdf", 0, good)).errorCode());
            assertEquals("INVALID_FILE", storeError(() -> store.beginUpload("netprog", "a.pdf", -5, good)).errorCode());
            assertEquals("TOO_LARGE", storeError(() -> store.beginUpload("netprog", "a.pdf", MAX_SIZE + 1, good)).errorCode());
            assertEquals("BAD_REQUEST", storeError(() -> store.beginUpload("netprog", "a.pdf", 1, "abc")).errorCode());
            assertEquals("BAD_REQUEST", storeError(() -> store.beginUpload("netprog", "a.pdf", 1, null)).errorCode());
            assertThrows(NullPointerException.class, () -> store.beginUpload("netprog", null, 1, good));
            assertEquals(List.of(), children(store.stagingRoot()));
        }
    }

    @Nested
    class CommitAndVerification {

        @Test
        void validUploadCommitsAndIsPublishedAsACompleteBundle() throws Exception {
            AtomicLong clock = new AtomicLong(1_764_590_000_000L);
            RoomFileStore store = newStore(25, clock::get, RoomFileStore.ATOMIC_MOVER);
            byte[] content = bytes("Lecture 07: Selector and non-blocking channels\n");
            StagedUpload upload = stage(store, "revision", "Lecture 07.TXT", content);
            assertEquals(content.length, upload.bytesWritten());

            FileRecord verified = upload.verify();
            assertEquals(List.of(), store.list("revision"), "verified but uncommitted uploads are not visible");
            FileRecord record = store.commit(upload);

            assertEquals(verified, record);
            assertEquals(upload.fileId(), record.fileId());
            assertEquals("Lecture 07.TXT", record.name());
            assertEquals(content.length, record.size());
            assertEquals(sha(content), record.sha256());
            assertEquals(1_764_590_000_000L, record.uploadedAtEpochMs());

            Path bundleDir = store.roomsRoot().resolve("revision").resolve(record.fileId());
            assertEquals(List.of("bundle.json", "content.bin"), childNames(bundleDir));
            assertArrayEquals(content, Files.readAllBytes(bundleDir.resolve("content.bin")));

            JsonObject bundle = JsonParser.parseString(
                    Files.readString(bundleDir.resolve("bundle.json"), StandardCharsets.UTF_8)).getAsJsonObject();
            assertEquals(Set.of("fileId", "roomId", "name", "size", "sha256", "uploadedAtEpochMs"), bundle.keySet());
            assertEquals(record.fileId(), bundle.get("fileId").getAsString());
            assertEquals("revision", bundle.get("roomId").getAsString());
            assertEquals("Lecture 07.TXT", bundle.get("name").getAsString());
            assertEquals(content.length, bundle.get("size").getAsLong());
            assertEquals(sha(content), bundle.get("sha256").getAsString());
            assertEquals(1_764_590_000_000L, bundle.get("uploadedAtEpochMs").getAsLong());

            assertEquals(List.of(), children(store.stagingRoot()), "staging is empty after a successful commit");
            assertEquals(List.of(record), store.list("revision"));
            Optional<StoredFile> found = store.find("revision", record.fileId());
            assertTrue(found.isPresent());
            assertEquals(record, found.get().record());
            assertEquals(bundleDir.resolve("content.bin"), found.get().contentPath());
            assertEquals(1, store.committedCount("revision"));
        }

        @Test
        void uppercaseDeclaredDigestIsStoredCanonically() throws Exception {
            RoomFileStore store = newStore();
            byte[] content = bytes("abc");
            StagedUpload upload = store.beginUpload("netprog", "abc.txt", 3, sha(content).toUpperCase());
            assertEquals(sha(content), upload.declaredSha256());
            try (OutputStream out = upload.openOutputStream()) {
                out.write(content);
            }
            upload.verify();
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", store.commit(upload).sha256());
        }

        @Test
        void commitIsOnlyAllowedOnceAndDiscardAfterCommitKeepsTheBundle() throws Exception {
            RoomFileStore store = newStore();
            StagedUpload upload = stage(store, "netprog", "a.txt", bytes("abc"));
            upload.verify();
            FileRecord record = store.commit(upload);
            assertThrows(IllegalStateException.class, () -> store.commit(upload));
            assertThrows(IllegalStateException.class, upload::verify);
            upload.discard();
            assertTrue(Files.exists(store.find("netprog", record.fileId()).orElseThrow().contentPath()));
            assertEquals(1, store.committedCount("netprog"));
        }

        @Test
        void commitRequiresAPriorVerify() throws Exception {
            RoomFileStore store = newStore();
            StagedUpload upload = stage(store, "netprog", "a.txt", bytes("abc"));
            assertThrows(IllegalStateException.class, () -> store.commit(upload));
            upload.discard();
        }

        @Test
        void wrongDigestIsInvalidFileAndNothingIsPublished() throws Exception {
            RoomFileStore store = newStore();
            StagedUpload upload = store.beginUpload("netprog", "a.txt", 3, sha(bytes("abd")));
            try (OutputStream out = upload.openOutputStream()) {
                out.write(bytes("abc"));
            }
            FileStoreException e = storeError(upload::verify);
            assertEquals("INVALID_FILE", e.errorCode());
            assertEquals("SHA-256 mismatch", e.getMessage());
            assertEquals(List.of(), children(store.stagingRoot()));
            assertEquals(List.of(), children(store.roomsRoot().resolve("netprog")));
            assertEquals(List.of(), store.list("netprog"));
            assertThrows(IllegalStateException.class, () -> store.commit(upload));
        }

        @Test
        void shortContentIsInvalidFile() throws Exception {
            RoomFileStore store = newStore();
            StagedUpload upload = store.beginUpload("netprog", "a.txt", 10, sha(new byte[10]));
            try (OutputStream out = upload.openOutputStream()) {
                out.write(new byte[7]);
            }
            FileStoreException e = storeError(upload::verify);
            assertEquals("INVALID_FILE", e.errorCode());
            assertEquals("Upload truncated after 7 of 10 bytes", e.getMessage());
            assertEquals(List.of(), children(store.stagingRoot()));
        }

        @Test
        void emptyContentIsInvalidFile() throws Exception {
            RoomFileStore store = newStore();
            StagedUpload neverOpened = store.beginUpload("netprog", "a.txt", 4, sha(bytes("abcd")));
            assertEquals("Upload truncated after 0 of 4 bytes", storeError(neverOpened::verify).getMessage());
            StagedUpload openedEmpty = store.beginUpload("netprog", "b.txt", 4, sha(bytes("abcd")));
            openedEmpty.openOutputStream().close();
            assertEquals("INVALID_FILE", storeError(openedEmpty::verify).errorCode());
            assertEquals(List.of(), children(store.stagingRoot()));
        }

        @Test
        void overlongContentIsRefusedWhileWritingAndRejectedAtVerify() throws Exception {
            RoomFileStore store = newStore();
            byte[] declared = bytes("abc");
            StagedUpload upload = store.beginUpload("netprog", "a.txt", 3, sha(declared));
            OutputStream out = upload.openOutputStream();
            out.write(declared);
            assertThrows(IOException.class, () -> out.write('d'));
            assertThrows(IOException.class, () -> out.write(new byte[]{1, 2}, 0, 2));
            FileStoreException e = storeError(upload::verify);
            assertEquals("INVALID_FILE", e.errorCode());
            assertTrue(e.getMessage().contains("exceeded"));
            assertEquals(List.of(), children(store.stagingRoot()));
            assertEquals(0, store.committedCount("netprog"));
        }

        @Test
        void contentExactlyAtTheMaximumSizeIsStreamedAndVerified() throws Exception {
            RoomFileStore store = newStore();
            byte[] content = new byte[(int) MAX_SIZE];
            new Random(42).nextBytes(content);
            StagedUpload upload = store.beginUpload("workshop", "big.pdf", content.length, sha(content));
            try (OutputStream out = upload.openOutputStream()) {
                for (int off = 0; off < content.length; off += 8_192) {
                    out.write(content, off, Math.min(8_192, content.length - off));
                }
            }
            upload.verify();
            FileRecord record = store.commit(upload);
            assertEquals(MAX_SIZE, record.size());
            assertEquals(sha(content), FileTransferRules.sha256Hex(store.find("workshop", record.fileId()).orElseThrow().contentPath()));
        }

        @Test
        void sameDisplayNameGetsDistinctIds() throws Exception {
            RoomFileStore store = newStore();
            FileRecord a = commitNew(store, "revision", "revision.pdf", bytes("first"));
            FileRecord b = commitNew(store, "revision", "revision.pdf", bytes("first"));
            assertNotEquals(a.fileId(), b.fileId());
            assertEquals(2, store.list("revision").size());
            assertEquals(2, children(store.roomsRoot().resolve("revision")).size());
        }

        @Test
        void uploadFromAnotherStoreIsRejected() throws Exception {
            RoomFileStore store = newStore();
            RoomFileStore other = new RoomFileStore(tempDir.resolve("other"), ROOMS, 25, MAX_SIZE);
            StagedUpload foreign = stage(other, "netprog", "a.txt", bytes("abc"));
            foreign.verify();
            assertThrows(IllegalArgumentException.class, () -> store.commit(foreign));
            foreign.discard();
        }
    }

    @Nested
    class Catalogue {

        @Test
        void listIsAnImmutableSortedSnapshotOfCommittedFilesOnly() throws Exception {
            Deque<Long> times = new ArrayDeque<>(List.of(300L, 100L, 100L, 200L));
            RoomFileStore store = newStore(25, () -> times.removeFirst(), RoomFileStore.ATOMIC_MOVER);
            FileRecord t300 = commitNew(store, "netprog", "c.txt", bytes("c"));
            FileRecord t100a = commitNew(store, "netprog", "a.txt", bytes("a"));
            FileRecord t100b = commitNew(store, "netprog", "b.txt", bytes("b"));
            StagedUpload staged = stage(store, "netprog", "staged.txt", bytes("s"));
            staged.verify(); // uses 200, verified but never committed

            List<FileRecord> list = store.list("netprog");
            List<FileRecord> sameTime = new ArrayList<>(List.of(t100a, t100b));
            sameTime.sort((x, y) -> x.fileId().compareTo(y.fileId()));
            assertEquals(List.of(sameTime.get(0), sameTime.get(1), t300), list);
            assertThrows(UnsupportedOperationException.class, () -> list.add(t300));
            assertThrows(UnsupportedOperationException.class, list::clear);
            staged.discard();
        }

        @Test
        void snapshotDoesNotChangeAfterLaterCommits() throws Exception {
            RoomFileStore store = newStore();
            commitNew(store, "netprog", "a.txt", bytes("a"));
            List<FileRecord> before = store.list("netprog");
            commitNew(store, "netprog", "b.txt", bytes("b"));
            assertEquals(1, before.size());
            assertEquals(2, store.list("netprog").size());
        }

        @Test
        void findAndCountAreIsolatedPerRoom() throws Exception {
            RoomFileStore store = newStore();
            FileRecord inRevision = commitNew(store, "revision", "revision.pdf", bytes("rev"));
            commitNew(store, "netprog", "n1.txt", bytes("n1"));
            commitNew(store, "netprog", "n2.txt", bytes("n2"));

            assertTrue(store.find("revision", inRevision.fileId()).isPresent());
            assertEquals(Optional.empty(), store.find("workshop", inRevision.fileId()), "another room's ID");
            assertEquals(Optional.empty(), store.find("netprog", inRevision.fileId()), "another room's ID");
            assertEquals(Optional.empty(), store.find("revision", FileTransferRules.newFileId()), "unknown ID");
            assertEquals(List.of(), store.list("workshop"));
            assertEquals(1, store.committedCount("revision"));
            assertEquals(2, store.committedCount("netprog"));
            assertEquals(0, store.committedCount("workshop"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "f-1", "../rooms/revision", "..", "content.bin",
                "F-3F2A9C4E-8B1D-4C7A-9E2F-0A1B2C3D4E5F", "f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f/../x"})
        void malformedIdsReturnEmpty(String fileId) throws Exception {
            RoomFileStore store = newStore();
            commitNew(store, "revision", "revision.pdf", bytes("rev"));
            assertEquals(Optional.empty(), store.find("revision", fileId));
            assertEquals(Optional.empty(), store.find("revision", null));
        }

        @Test
        void uppercaseVariantOfACommittedIdIsNotFound() throws Exception {
            RoomFileStore store = newStore();
            FileRecord r = commitNew(store, "revision", "revision.pdf", bytes("rev"));
            assertEquals(Optional.empty(), store.find("revision", r.fileId().toUpperCase()));
        }

        @Test
        void filesPresentOnDiskButNotCommittedByThisStoreAreInvisible() throws Exception {
            RoomFileStore store = newStore();
            String id = FileTransferRules.newFileId();
            Path planted = store.roomsRoot().resolve("netprog").resolve(id);
            Files.createDirectories(planted);
            Files.writeString(planted.resolve("content.bin"), "x");
            assertEquals(Optional.empty(), store.find("netprog", id));
            assertEquals(0, store.committedCount("netprog"));
        }
    }

    @Nested
    class Limit {

        @Test
        void twentySixthCommitIsRoomFileLimitAndItsStagingIsDeleted() throws Exception {
            RoomFileStore store = newStore();
            for (int i = 0; i < 25; i++) {
                commitNew(store, "netprog", "f" + i + ".txt", bytes("content " + i));
            }
            assertEquals(25, store.committedCount("netprog"));

            StagedUpload extra = stage(store, "netprog", "extra.txt", bytes("extra"));
            extra.verify();
            FileStoreException e = storeError(() -> store.commit(extra));
            assertEquals("ROOM_FILE_LIMIT", e.errorCode());
            assertFalse(Files.exists(extra.stagingDirectory()));
            assertEquals(List.of(), children(store.stagingRoot()));
            assertEquals(25, store.committedCount("netprog"));
            assertEquals(25, children(store.roomsRoot().resolve("netprog")).size());
            assertEquals(Optional.empty(), store.find("netprog", extra.fileId()));

            // The limit is per room.
            commitNew(store, "revision", "other.txt", bytes("other"));
            assertEquals(1, store.committedCount("revision"));
        }

        @Test
        void configuredLimitIsHonoured() throws Exception {
            RoomFileStore store = newStore(2, System::currentTimeMillis, RoomFileStore.ATOMIC_MOVER);
            commitNew(store, "netprog", "a.txt", bytes("a"));
            commitNew(store, "netprog", "b.txt", bytes("b"));
            assertEquals("ROOM_FILE_LIMIT", storeError(() -> commitNew(store, "netprog", "c.txt", bytes("c"))).errorCode());
        }

        @Test
        void concurrentCommitsAtTheLimitEdgeNeverExceedTheLimit() throws Exception {
            for (int round = 0; round < 5; round++) {
                Path data = tempDir.resolve("edge-" + round);
                RoomFileStore store = new RoomFileStore(data, ROOMS, 25, MAX_SIZE);
                for (int i = 0; i < 21; i++) {
                    commitNew(store, "netprog", "pre" + i + ".txt", bytes("pre" + i));
                }
                int threads = 8;
                List<StagedUpload> ready = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    StagedUpload u = stage(store, "netprog", "race.txt", bytes("race " + i));
                    u.verify();
                    ready.add(u);
                }
                CyclicBarrier start = new CyclicBarrier(threads);
                ExecutorService pool = Executors.newFixedThreadPool(threads);
                try {
                    List<Future<String>> results = new ArrayList<>();
                    for (StagedUpload u : ready) {
                        results.add(pool.submit(() -> {
                            start.await(10, TimeUnit.SECONDS);
                            try {
                                return store.commit(u).fileId();
                            } catch (FileStoreException e) {
                                return e.errorCode();
                            }
                        }));
                    }
                    int committed = 0;
                    int limited = 0;
                    Set<String> ids = new HashSet<>();
                    for (Future<String> f : results) {
                        String r = f.get(30, TimeUnit.SECONDS);
                        if ("ROOM_FILE_LIMIT".equals(r)) {
                            limited++;
                        } else {
                            assertTrue(FileTransferRules.isValidFileId(r), r);
                            assertTrue(ids.add(r));
                            committed++;
                        }
                    }
                    assertEquals(4, committed, "round " + round);
                    assertEquals(4, limited, "round " + round);
                } finally {
                    pool.shutdownNow();
                }
                assertEquals(25, store.committedCount("netprog"));
                assertEquals(25, store.list("netprog").size());
                assertEquals(25, children(store.roomsRoot().resolve("netprog")).size());
                assertEquals(List.of(), children(store.stagingRoot()));
                assertEquals(25, new HashSet<>(store.list("netprog").stream().map(FileRecord::fileId).toList()).size());
            }
        }

        @Test
        void concurrentUploadsAcrossRoomsKeepTheCatalogueConsistent() throws Exception {
            RoomFileStore store = newStore();
            int perRoom = 10;
            List<String> rooms = store.roomIds();
            ExecutorService pool = Executors.newFixedThreadPool(12);
            AtomicBoolean done = new AtomicBoolean();
            ConcurrentLinkedQueue<String> problems = new ConcurrentLinkedQueue<>();
            Thread reader = new Thread(() -> {
                while (!done.get()) {
                    for (String room : rooms) {
                        List<FileRecord> snap = store.list(room);
                        if (snap.size() > 25) {
                            problems.add("over limit");
                        }
                        for (int i = 1; i < snap.size(); i++) {
                            FileRecord p = snap.get(i - 1);
                            FileRecord c = snap.get(i);
                            if (p.uploadedAtEpochMs() > c.uploadedAtEpochMs()
                                    || (p.uploadedAtEpochMs() == c.uploadedAtEpochMs() && p.fileId().compareTo(c.fileId()) >= 0)) {
                                problems.add("unsorted snapshot");
                            }
                        }
                    }
                }
            });
            reader.start();
            try {
                List<Future<FileRecord>> futures = new ArrayList<>();
                for (String room : rooms) {
                    for (int i = 0; i < perRoom; i++) {
                        byte[] content = bytes(room + "-" + i);
                        futures.add(pool.submit(() -> commitNew(store, room, "same.txt", content)));
                    }
                }
                Set<String> ids = new HashSet<>();
                for (Future<FileRecord> f : futures) {
                    assertTrue(ids.add(f.get(30, TimeUnit.SECONDS).fileId()));
                }
                assertEquals(rooms.size() * perRoom, ids.size());
            } finally {
                done.set(true);
                reader.join(10_000);
                pool.shutdownNow();
            }
            assertEquals(List.of(), List.copyOf(problems));
            for (String room : rooms) {
                assertEquals(perRoom, store.committedCount(room));
                assertEquals(perRoom, children(store.roomsRoot().resolve(room)).size());
            }
            assertEquals(List.of(), children(store.stagingRoot()));
        }
    }

    @Nested
    class AtomicPublication {

        @Test
        void hostFileSystemSupportsAtomicDirectoryMove() throws Exception {
            // Environment check required by plan S04 risk 14: a non-empty directory rename with ATOMIC_MOVE.
            Path source = Files.createDirectories(tempDir.resolve("stage/u-1"));
            Files.writeString(source.resolve("content.bin"), "payload");
            Files.writeString(source.resolve("bundle.json"), "{}");
            Path target = Files.createDirectories(tempDir.resolve("rooms/r")).resolve("f-1");
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
            assertFalse(Files.exists(source));
            assertEquals(List.of("bundle.json", "content.bin"), childNames(target));
            assertEquals("payload", Files.readString(target.resolve("content.bin")));
            System.out.println("[S04 Atomic-Move Observation] os=" + System.getProperty("os.name")
                    + ", fileStore=" + Files.getFileStore(target).type()
                    + ", directory ATOMIC_MOVE=supported");
        }

        @Test
        void observersNeverSeeAPartialBundle() throws Exception {
            RoomFileStore store = newStore();
            Path roomDir = store.roomsRoot().resolve("workshop");
            byte[] content = new byte[256 * 1024];
            new Random(7).nextBytes(content);
            AtomicBoolean done = new AtomicBoolean();
            AtomicInteger observations = new AtomicInteger();
            ConcurrentLinkedQueue<String> problems = new ConcurrentLinkedQueue<>();
            Thread observer = new Thread(() -> {
                while (!done.get()) {
                    try (Stream<Path> dirs = Files.list(roomDir)) {
                        for (Path dir : dirs.toList()) {
                            observations.incrementAndGet();
                            if (!Files.exists(dir.resolve("bundle.json")) || !Files.exists(dir.resolve("content.bin"))) {
                                if (Files.exists(dir)) {
                                    problems.add("incomplete bundle visible: " + dir.getFileName());
                                }
                            } else if (Files.size(dir.resolve("content.bin")) != content.length) {
                                problems.add("short content visible: " + dir.getFileName());
                            }
                        }
                    } catch (IOException e) {
                        // Directory listing raced with a rename on Windows; retry.
                    }
                }
            });
            observer.start();
            try {
                for (int i = 0; i < 15; i++) {
                    commitNew(store, "workshop", "w" + i + ".pdf", content);
                }
            } finally {
                done.set(true);
                observer.join(10_000);
            }
            assertEquals(List.of(), List.copyOf(problems));
            assertTrue(observations.get() > 0, "observer must have seen bundles");
            assertEquals(15, children(roomDir).size());
        }

        @Test
        void unsupportedAtomicMoveIsStorageErrorWithNoFallback() throws Exception {
            AtomicInteger calls = new AtomicInteger();
            RoomFileStore store = newStore(25, System::currentTimeMillis, (source, target) -> {
                calls.incrementAndGet();
                throw new AtomicMoveNotSupportedException(source.toString(), target.toString(), "simulated");
            });
            StagedUpload upload = stage(store, "netprog", "a.txt", bytes("abc"));
            upload.verify();
            FileStoreException e = storeError(() -> store.commit(upload));
            assertEquals("STORAGE_ERROR", e.errorCode());
            assertTrue(e.getMessage().contains("Atomic"));
            assertEquals(1, calls.get(), "exactly one atomic attempt, no retry or copy fallback");
            assertFalse(Files.exists(store.roomsRoot().resolve("netprog").resolve(upload.fileId())));
            assertEquals(List.of(), children(store.roomsRoot().resolve("netprog")));
            assertEquals(List.of(), children(store.stagingRoot()));
            assertEquals(0, store.committedCount("netprog"));
            assertThrows(IllegalStateException.class, () -> store.commit(upload));
        }

        @Test
        void otherMoveFailuresAreStorageErrors() throws Exception {
            RoomFileStore store = newStore(25, System::currentTimeMillis, (s, t) -> {
                throw new IOException("disk full");
            });
            StagedUpload upload = stage(store, "netprog", "a.txt", bytes("abc"));
            upload.verify();
            FileStoreException e = storeError(() -> store.commit(upload));
            assertEquals("STORAGE_ERROR", e.errorCode());
            assertTrue(e.getMessage().contains("disk full"));
            assertEquals(List.of(), children(store.stagingRoot()));
            assertEquals(0, store.committedCount("netprog"));
        }

        @Test
        void existingTargetIsNeverOverwritten() throws Exception {
            RoomFileStore store = newStore();
            StagedUpload upload = stage(store, "netprog", "a.txt", bytes("new"));
            upload.verify();
            Path target = store.roomsRoot().resolve("netprog").resolve(upload.fileId());
            Files.createDirectories(target);
            Files.writeString(target.resolve("content.bin"), "original");
            FileStoreException e = storeError(() -> store.commit(upload));
            assertEquals("STORAGE_ERROR", e.errorCode());
            assertEquals("original", Files.readString(target.resolve("content.bin")));
            assertEquals(List.of("content.bin"), childNames(target));
            assertEquals(List.of(), children(store.stagingRoot()));
            assertEquals(0, store.committedCount("netprog"));
        }

        @Test
        void productionMoverRefusesToReplaceAnExistingDirectory() throws Exception {
            Path source = Files.createDirectories(tempDir.resolve("s/u"));
            Files.writeString(source.resolve("content.bin"), "new");
            Path target = Files.createDirectories(tempDir.resolve("t/f"));
            Files.writeString(target.resolve("content.bin"), "old");
            assertThrows(IOException.class, () -> RoomFileStore.ATOMIC_MOVER.move(source, target));
            assertEquals("old", Files.readString(target.resolve("content.bin")));
            assertTrue(Files.exists(source.resolve("content.bin")));
        }
    }

    @Test
    void failedVerificationsReleaseEveryHandle() throws Exception {
        // A failed verification must release every handle, or Windows would refuse to delete staging and @TempDir.
        RoomFileStore store = newStore();
        List<StagedUpload> uploads = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            StagedUpload u = store.beginUpload("netprog", "a.txt", 100, sha(new byte[100]));
            u.openOutputStream().write(new byte[50]);
            uploads.add(u);
        }
        Collections.shuffle(uploads, new Random(1));
        for (StagedUpload u : uploads) {
            assertEquals("INVALID_FILE", storeError(u::verify).errorCode());
        }
        assertEquals(List.of(), children(store.stagingRoot()));
    }
}
