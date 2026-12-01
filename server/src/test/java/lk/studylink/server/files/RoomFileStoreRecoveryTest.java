package lk.studylink.server.files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import lk.studylink.server.files.RoomFileStore.StagedUpload;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.RoomDefinition;
import lk.studylink.shared.protocol.FileTransferRules;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Timeout(value = 60, unit = TimeUnit.SECONDS)
class RoomFileStoreRecoveryTest {

    private static final List<RoomDefinition> ROOMS = RoomDefinition.defaultRooms();
    private static final long MAX_SIZE = 5_242_880L;
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @TempDir
    Path tempDir;

    private Path data() {
        return tempDir.resolve("data");
    }

    private RoomFileStore open() throws IOException {
        return new RoomFileStore(data(), ROOMS, 25, MAX_SIZE);
    }

    private RoomFileStore open(int maxFiles) throws IOException {
        return new RoomFileStore(data(), ROOMS, maxFiles, MAX_SIZE);
    }

    private RoomFileStore open(LongSupplier clock) throws IOException {
        return new RoomFileStore(data(), ROOMS, 25, MAX_SIZE, clock, RoomFileStore.ATOMIC_MOVER);
    }

    private static String sha(byte[] bytes) {
        return FileTransferRules.toHex(FileTransferRules.newSha256().digest(bytes));
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static FileRecord commit(RoomFileStore store, String room, String name, byte[] content) throws Exception {
        StagedUpload upload = store.beginUpload(room, name, content.length, sha(content));
        try (OutputStream out = upload.openOutputStream()) {
            out.write(content);
        }
        upload.verify();
        return store.commit(upload);
    }

    private Path bundleDir(String room, String fileId) {
        return data().resolve("rooms").resolve(room).resolve(fileId);
    }

    private static List<String> childNames(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    private static JsonObject readJson(Path file) throws IOException {
        return JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static void writeJson(Path file, JsonObject json) throws IOException {
        Files.writeString(file, json.toString(), StandardCharsets.UTF_8);
    }

    private static boolean exists(Path p) {
        return Files.exists(p, LinkOption.NOFOLLOW_LINKS);
    }

    /** Creates a symbolic link, or skips the calling test if the OS or account does not allow it. */
    private static void symlinkOrSkip(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException | SecurityException e) {
            assumeTrue(false, "Symbolic links not available here (" + e.getClass().getSimpleName()
                    + "; Windows needs Developer Mode or admin rights)");
        }
    }

    /** Creates a Windows directory junction (no admin rights needed), or skips on other platforms. */
    private static void junctionOrSkip(Path link, Path target) throws Exception {
        assumeTrue(WINDOWS, "Directory junctions exist only on Windows");
        Process p = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true)
                .start();
        p.getInputStream().readAllBytes();
        assumeTrue(p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0 && exists(link),
                "mklink /J failed in this environment");
    }

    /** A directory outside data.dir holding a file that must survive every recovery. */
    private Path outsideSecret() throws IOException {
        Path outside = Files.createDirectories(tempDir.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "must survive");
        return outside;
    }

    private void assertOutsideIntact(Path outside) throws IOException {
        assertTrue(Files.exists(outside.resolve("secret.txt")), "file outside data.dir was deleted");
        assertEquals("must survive", Files.readString(outside.resolve("secret.txt")));
    }

    // ---------------------------------------------------------------------------------------------

    @Nested
    class Persistence {

        @Test
        void secondStoreRecoversAllCommittedFilesWithIdenticalRecords() throws Exception {
            RoomFileStore first = open();
            FileRecord a = commit(first, "revision", "revision.pdf", bytes("first copy"));
            FileRecord b = commit(first, "revision", "revision.pdf", bytes("second copy"));
            FileRecord c = commit(first, "netprog", "සිංහල notes.txt", bytes("netprog"));
            List<FileRecord> revisionBefore = first.list("revision");

            RoomFileStore second = open();
            assertEquals(revisionBefore, second.list("revision"));
            assertEquals(List.of(c), second.list("netprog"));
            assertEquals(List.of(), second.list("workshop"));
            assertEquals(2, second.committedCount("revision"));
            assertEquals(1, second.committedCount("netprog"));
            for (FileRecord r : List.of(a, b)) {
                RoomFileStore.StoredFile found = second.find("revision", r.fileId()).orElseThrow();
                assertEquals(r, found.record());
                assertEquals(bundleDir("revision", r.fileId()).resolve("content.bin"), found.contentPath());
                assertEquals(r.sha256(), FileTransferRules.sha256Hex(found.contentPath()));
            }
            RoomFileStore.RecoveryReport report = second.recoveryReport();
            assertEquals(Map.of("netprog", 1, "revision", 2, "workshop", 0), report.recoveredPerRoom());
            assertEquals(3, report.recoveredTotal());
            assertEquals(List.of(), report.rejected());
            assertEquals(0, report.stagingEntriesRemoved());
        }

        @Test
        void recoveryLeavesValidBundlesByteIdentical() throws Exception {
            FileRecord r = commit(open(), "workshop", "w.pdf", bytes("payload"));
            byte[] bundleBefore = Files.readAllBytes(bundleDir("workshop", r.fileId()).resolve("bundle.json"));
            open();
            open();
            assertArrayEquals(bundleBefore, Files.readAllBytes(bundleDir("workshop", r.fileId()).resolve("bundle.json")));
            assertArrayEquals(bytes("payload"), Files.readAllBytes(bundleDir("workshop", r.fileId()).resolve("content.bin")));
            assertEquals(List.of("bundle.json", "content.bin"), childNames(bundleDir("workshop", r.fileId())));
        }

        @Test
        void recoveredStoreKeepsWorkingAcrossFurtherRestarts() throws Exception {
            commit(open(), "netprog", "a.txt", bytes("a"));
            RoomFileStore second = open();
            commit(second, "netprog", "b.txt", bytes("b"));
            RoomFileStore third = open();
            assertEquals(2, third.committedCount("netprog"));
            assertEquals(List.of("a.txt", "b.txt"), third.list("netprog").stream().map(FileRecord::name).sorted().toList());
        }

        @Test
        void recoveredListKeepsDeterministicOrder() throws Exception {
            Deque<Long> times = new ArrayDeque<>(List.of(500L, 100L, 300L, 100L));
            RoomFileStore first = open(() -> times.removeFirst());
            for (String n : List.of("e.txt", "a.txt", "c.txt", "b.txt")) {
                commit(first, "netprog", n, bytes(n));
            }
            List<FileRecord> expected = first.list("netprog");
            assertEquals(List.of(100L, 100L, 300L, 500L), expected.stream().map(FileRecord::uploadedAtEpochMs).toList());
            assertTrue(expected.get(0).fileId().compareTo(expected.get(1).fileId()) < 0);
            assertEquals(expected, open().list("netprog"));
        }

        @Test
        void recoveredRoomsStayIsolated() throws Exception {
            RoomFileStore first = open();
            FileRecord inNetprog = commit(first, "netprog", "n.txt", bytes("n"));
            FileRecord inRevision = commit(first, "revision", "r.txt", bytes("r"));
            RoomFileStore second = open();
            assertTrue(second.find("revision", inNetprog.fileId()).isEmpty());
            assertTrue(second.find("workshop", inNetprog.fileId()).isEmpty());
            assertTrue(second.find("netprog", inRevision.fileId()).isEmpty());
            assertEquals(List.of(inNetprog), second.list("netprog"));
            assertEquals(List.of(inRevision), second.list("revision"));
        }

        @Test
        void bundleCopiedIntoAnotherRoomDirectoryIsRejectedThere() throws Exception {
            FileRecord r = commit(open(), "netprog", "n.txt", bytes("n"));
            Path copy = Files.createDirectories(bundleDir("revision", r.fileId()));
            Files.copy(bundleDir("netprog", r.fileId()).resolve("bundle.json"), copy.resolve("bundle.json"));
            Files.copy(bundleDir("netprog", r.fileId()).resolve("content.bin"), copy.resolve("content.bin"));
            RoomFileStore second = open();
            assertTrue(second.find("revision", r.fileId()).isEmpty());
            assertFalse(exists(copy));
            assertTrue(second.find("netprog", r.fileId()).isPresent());
            assertTrue(second.recoveryReport().rejected().get(0).contains("roomId does not match"));
        }
    }

    @Nested
    class Staging {

        @Test
        void startupEmptiesStagingButKeepsTheDirectory() throws Exception {
            RoomFileStore first = open();
            StagedUpload partial = first.beginUpload("netprog", "p.txt", 100, sha(new byte[100]));
            try (OutputStream out = partial.openOutputStream()) {
                out.write(new byte[40]);
            }
            StagedUpload verified = first.beginUpload("netprog", "v.txt", 1, sha(bytes("v")));
            try (OutputStream out = verified.openOutputStream()) {
                out.write(bytes("v"));
            }
            verified.verify(); // verified but never committed: must not be recovered
            Path staging = data().resolve("staging");
            Files.createDirectories(staging.resolve("u-nested/a/b/c"));
            Files.writeString(staging.resolve("u-nested/a/b/c/deep.bin"), "deep");
            Files.writeString(staging.resolve("stray-file.tmp"), "stray");
            Files.createDirectories(staging.resolve("empty-dir"));

            RoomFileStore second = open();
            assertTrue(Files.isDirectory(staging));
            assertEquals(List.of(), childNames(staging));
            assertEquals(5, second.recoveryReport().stagingEntriesRemoved());
            assertEquals(0, second.committedCount("netprog"));
            assertTrue(second.find("netprog", verified.fileId()).isEmpty());
        }

        @Test
        void stagingCleanupFailureAbortsStartup() throws Exception {
            open();
            Path locked = Files.createDirectories(data().resolve("staging/u-locked"));
            Path file = Files.writeString(locked.resolve("content.bin"), "x");
            Runnable restore = makeUndeletable(locked, file);
            try {
                IOException e = assertThrows(IOException.class, RoomFileStoreRecoveryTest.this::open);
                assertTrue(exists(file), "nothing outside the failed entry may be assumed deleted");
                assertFalse(e.getMessage() == null);
            } finally {
                restore.run();
            }
            open(); // once deletable again, startup succeeds and empties staging
            assertEquals(List.of(), childNames(data().resolve("staging")));
        }
    }

    /**
     * Makes {@code file} undeletable: the DOS read-only attribute on Windows, or a read-only parent
     * directory on POSIX. Skips the test if neither works (for example when running as root).
     */
    private static Runnable makeUndeletable(Path parent, Path file) throws IOException {
        DosFileAttributeView dos = Files.getFileAttributeView(file, DosFileAttributeView.class);
        if (WINDOWS && dos != null) {
            dos.setReadOnly(true);
            return () -> {
                try {
                    dos.setReadOnly(false);
                } catch (IOException ignored) {
                    // @TempDir cleanup will report it
                }
            };
        }
        PosixFileAttributeView posix = Files.getFileAttributeView(parent, PosixFileAttributeView.class);
        assumeTrue(posix != null, "No DOS or POSIX attributes available");
        posix.setPermissions(PosixFilePermissions.fromString("r-xr-xr-x"));
        Runnable restore = () -> {
            try {
                posix.setPermissions(PosixFilePermissions.fromString("rwxr-xr-x"));
            } catch (IOException ignored) {
                // @TempDir cleanup will report it
            }
        };
        if (Files.isWritable(parent)) { // root ignores permissions
            restore.run();
            assumeTrue(false, "Running with privileges that ignore permissions");
        }
        return restore;
    }

    // ---------------------------------------------------------------------------------------------

    /** A mutation that turns a freshly committed valid bundle into an invalid one. */
    @FunctionalInterface
    interface Corruption {
        void apply(Path bundleDir, JsonObject bundle) throws IOException;
    }

    private static Corruption json(java.util.function.Consumer<JsonObject> edit) {
        return (dir, bundle) -> {
            edit.accept(bundle);
            writeJson(dir.resolve("bundle.json"), bundle);
        };
    }

    static Stream<Arguments> corruptions() {
        String otherId = FileTransferRules.newFileId();
        return Stream.of(
                Arguments.of("missing bundle.json", "bundle.json is missing",
                        (Corruption) (dir, b) -> Files.delete(dir.resolve("bundle.json"))),
                Arguments.of("empty bundle.json", "implausible size",
                        (Corruption) (dir, b) -> Files.write(dir.resolve("bundle.json"), new byte[0])),
                Arguments.of("malformed JSON", "not a valid JSON object",
                        (Corruption) (dir, b) -> Files.writeString(dir.resolve("bundle.json"), "{\"fileId\": ")),
                Arguments.of("lenient JSON (unquoted names)", "not a valid JSON object",
                        (Corruption) (dir, b) -> Files.writeString(dir.resolve("bundle.json"),
                                b.toString().replace("\"name\":", "name:"))),
                Arguments.of("JSON array root", "not a valid JSON object",
                        (Corruption) (dir, b) -> Files.writeString(dir.resolve("bundle.json"), "[" + b + "]")),
                Arguments.of("trailing garbage", "not a valid JSON object",
                        (Corruption) (dir, b) -> Files.writeString(dir.resolve("bundle.json"), b + " extra")),
                Arguments.of("missing field name", "exactly the fields", json(b -> b.remove("name"))),
                Arguments.of("missing field roomId", "exactly the fields", json(b -> b.remove("roomId"))),
                Arguments.of("unexpected field", "exactly the fields", json(b -> b.addProperty("owner", "Amal"))),
                Arguments.of("size as string", "metadata is invalid",
                        json(b -> b.add("size", new JsonPrimitive(b.get("size").getAsString())))),
                Arguments.of("size fractional", "metadata is invalid", json(b -> b.addProperty("size", 1.5))),
                Arguments.of("fileId as number", "metadata is invalid", json(b -> b.addProperty("fileId", 42))),
                Arguments.of("roomId as number", "roomId is not a string", json(b -> b.addProperty("roomId", 7))),
                Arguments.of("timestamp as string", "metadata is invalid",
                        json(b -> b.addProperty("uploadedAtEpochMs", "yesterday"))),
                Arguments.of("name null", "metadata is invalid", json(b -> b.add("name", com.google.gson.JsonNull.INSTANCE))),
                Arguments.of("fileId mismatch", "fileId does not match", json(b -> b.addProperty("fileId", otherId))),
                Arguments.of("roomId mismatch", "roomId does not match", json(b -> b.addProperty("roomId", "revision"))),
                Arguments.of("invalid filename", "metadata is invalid", json(b -> b.addProperty("name", "evil.exe"))),
                Arguments.of("traversal filename", "metadata is invalid", json(b -> b.addProperty("name", "../x.pdf"))),
                Arguments.of("zero size", "metadata is invalid", json(b -> b.addProperty("size", 0))),
                Arguments.of("negative size", "metadata is invalid", json(b -> b.addProperty("size", -7))),
                Arguments.of("uppercase digest", "metadata is invalid",
                        json(b -> b.addProperty("sha256", b.get("sha256").getAsString().toUpperCase(Locale.ROOT)))),
                Arguments.of("short digest", "metadata is invalid", json(b -> b.addProperty("sha256", "abc"))),
                Arguments.of("negative timestamp", "metadata is invalid", json(b -> b.addProperty("uploadedAtEpochMs", -1))),
                Arguments.of("missing content.bin", "content.bin is missing",
                        (Corruption) (dir, b) -> Files.delete(dir.resolve("content.bin"))),
                Arguments.of("truncated content.bin", "bytes but metadata declares",
                        (Corruption) (dir, b) -> Files.write(dir.resolve("content.bin"), bytes("trunc"))),
                Arguments.of("extended content.bin", "bytes but metadata declares",
                        (Corruption) (dir, b) -> Files.writeString(dir.resolve("content.bin"), "x".repeat(500))),
                Arguments.of("content.bin is a directory", "content.bin is not a regular file",
                        (Corruption) (dir, b) -> {
                            Files.delete(dir.resolve("content.bin"));
                            Files.createDirectories(dir.resolve("content.bin/inner"));
                        }),
                Arguments.of("bundle.json is a directory", "bundle.json is not a regular file",
                        (Corruption) (dir, b) -> {
                            Files.delete(dir.resolve("bundle.json"));
                            Files.createDirectory(dir.resolve("bundle.json"));
                        })
        );
    }

    @Nested
    class InvalidBundles {

        @ParameterizedTest(name = "{0}")
        @MethodSource("lk.studylink.server.files.RoomFileStoreRecoveryTest#corruptions")
        void invalidBundleIsRemovedAndValidNeighboursSurvive(String label, String reason, Corruption corruption)
                throws Exception {
            RoomFileStore first = open();
            FileRecord keeper = commit(first, "netprog", "keeper.txt", bytes("keep me"));
            FileRecord victim = commit(first, "netprog", "victim.pdf", bytes("victim content 0123456789"));
            FileRecord otherRoom = commit(first, "revision", "other.txt", bytes("other"));
            Path victimDir = bundleDir("netprog", victim.fileId());
            corruption.apply(victimDir, readJsonIfPresent(victimDir));

            RoomFileStore second = open();
            assertTrue(second.find("netprog", victim.fileId()).isEmpty(), label);
            assertFalse(exists(victimDir), label + ": invalid bundle must be removed");
            assertEquals(List.of(keeper), second.list("netprog"));
            assertEquals(List.of(otherRoom), second.list("revision"));
            assertArrayEquals(bytes("keep me"), Files.readAllBytes(bundleDir("netprog", keeper.fileId()).resolve("content.bin")));
            List<String> rejected = second.recoveryReport().rejected();
            assertEquals(1, rejected.size(), label);
            assertTrue(rejected.get(0).startsWith("netprog/" + victim.fileId() + ": "), rejected.get(0));
            assertTrue(rejected.get(0).contains(reason), label + " -> " + rejected.get(0));
            assertFalse(rejected.get(0).contains("victim content"), "content must never be logged");
        }

        private static JsonObject readJsonIfPresent(Path dir) throws IOException {
            return readJson(dir.resolve("bundle.json"));
        }

        @Test
        void entriesWhoseNamesAreNotFileIdsAreRemoved() throws Exception {
            RoomFileStore first = open();
            FileRecord keeper = commit(first, "netprog", "keeper.txt", bytes("keep"));
            Path room = data().resolve("rooms/netprog");
            Path renamed = room.resolve("not-a-file-id");
            Files.createDirectories(renamed);
            Files.copy(bundleDir("netprog", keeper.fileId()).resolve("bundle.json"), renamed.resolve("bundle.json"));
            Files.writeString(room.resolve("stray.txt"), "junk");
            Path upper = Files.createDirectories(room.resolve(FileTransferRules.newFileId().toUpperCase(Locale.ROOT) + "x"));
            Files.writeString(room.resolve(FileTransferRules.newFileId()), "a regular file named like an id");

            RoomFileStore second = open();
            assertEquals(List.of(keeper), second.list("netprog"));
            assertEquals(List.of(keeper.fileId()), childNames(room));
            assertFalse(exists(upper));
            assertEquals(4, second.recoveryReport().rejected().size());
        }

        @Test
        void undeletableInvalidBundleAbortsStartup() throws Exception {
            FileRecord victim = commit(open(), "netprog", "v.txt", bytes("victim"));
            Path dir = bundleDir("netprog", victim.fileId());
            Files.write(dir.resolve("content.bin"), bytes("short")); // now invalid (size mismatch)
            Runnable restore = makeUndeletable(dir, dir.resolve("content.bin"));
            try {
                IOException e = assertThrows(IOException.class, RoomFileStoreRecoveryTest.this::open);
                assertTrue(e.getMessage().contains("Cannot remove invalid file bundle netprog/" + victim.fileId()), e.getMessage());
            } finally {
                restore.run();
            }
            RoomFileStore recovered = open();
            assertFalse(exists(dir));
            assertEquals(0, recovered.committedCount("netprog"));
        }
    }

    @Nested
    class Preservation {

        @Test
        void unknownRoomDirectoriesAreNeverTouched() throws Exception {
            open();
            Path archive = Files.createDirectories(data().resolve("rooms/archive"));
            Path junk = Files.createDirectories(archive.resolve("not-a-bundle"));
            Files.writeString(junk.resolve("notes.txt"), "old notes");
            String id = FileTransferRules.newFileId();
            Files.createDirectories(archive.resolve(id));
            Files.writeString(archive.resolve(id).resolve("content.bin"), "orphan");
            Files.writeString(data().resolve("rooms/README.txt"), "operator note");
            Files.writeString(data().resolve("operator.log"), "log");

            RoomFileStore second = open();
            assertEquals("old notes", Files.readString(junk.resolve("notes.txt")));
            assertEquals("orphan", Files.readString(archive.resolve(id).resolve("content.bin")));
            assertEquals("operator note", Files.readString(data().resolve("rooms/README.txt")));
            assertEquals("log", Files.readString(data().resolve("operator.log")));
            assertEquals(List.of(), second.recoveryReport().rejected());
        }

        @Test
        void roomAboveTheLimitKeepsEveryValidFileAndRefusesNewCommits() throws Exception {
            RoomFileStore generous = open(30);
            for (int i = 0; i < 28; i++) {
                commit(generous, "netprog", "f" + i + ".txt", bytes("f" + i));
            }
            RoomFileStore strict = open(25);
            assertEquals(28, strict.committedCount("netprog"));
            assertEquals(28, strict.list("netprog").size());
            assertEquals(28, childNames(data().resolve("rooms/netprog")).size());
            FileStoreException e = assertThrows(FileStoreException.class,
                    () -> commit(strict, "netprog", "new.txt", bytes("new")));
            assertEquals("ROOM_FILE_LIMIT", e.errorCode());
            assertEquals(28, strict.committedCount("netprog"));
            assertEquals(List.of(), childNames(data().resolve("staging")));
            commit(strict, "revision", "fine.txt", bytes("other rooms are unaffected"));
        }

        @Test
        void limitIsStillEnforcedAfterRecovery() throws Exception {
            RoomFileStore first = open();
            for (int i = 0; i < 24; i++) {
                commit(first, "workshop", "f" + i + ".txt", bytes("f" + i));
            }
            RoomFileStore second = open();
            assertEquals(24, second.committedCount("workshop"));
            commit(second, "workshop", "25th.txt", bytes("25"));
            assertEquals("ROOM_FILE_LIMIT", assertThrows(FileStoreException.class,
                    () -> commit(second, "workshop", "26th.txt", bytes("26"))).errorCode());
            assertEquals(25, open().committedCount("workshop"));
        }
    }

    @Nested
    class LinksAndJunctions {

        @Test
        void symlinkedContentIsRejectedAndItsTargetSurvives() throws Exception {
            Path outside = outsideSecret();
            FileRecord r = commit(open(), "netprog", "s.txt", bytes("must survive"));
            Path content = bundleDir("netprog", r.fileId()).resolve("content.bin");
            Files.delete(content);
            symlinkOrSkip(content, outside.resolve("secret.txt"));

            RoomFileStore second = open();
            assertTrue(second.find("netprog", r.fileId()).isEmpty());
            assertFalse(exists(bundleDir("netprog", r.fileId())));
            assertTrue(second.recoveryReport().rejected().get(0).contains("content.bin is not a regular file"));
            assertOutsideIntact(outside);
        }

        @Test
        void symlinkedBundleDirectoryIsRemovedWithoutFollowing() throws Exception {
            Path outside = outsideSecret();
            open();
            Path link = bundleDir("netprog", FileTransferRules.newFileId());
            symlinkOrSkip(link, outside);
            RoomFileStore second = open();
            assertFalse(exists(link));
            assertEquals(0, second.committedCount("netprog"));
            assertOutsideIntact(outside);
        }

        @Test
        void symlinkInStagingIsRemovedWithoutFollowing() throws Exception {
            Path outside = outsideSecret();
            open();
            symlinkOrSkip(data().resolve("staging/u-link"), outside);
            open();
            assertEquals(List.of(), childNames(data().resolve("staging")));
            assertOutsideIntact(outside);
        }

        @Test
        void junctionInStagingIsRemovedWithoutFollowing() throws Exception {
            Path outside = outsideSecret();
            open();
            Path junction = data().resolve("staging/u-junction");
            junctionOrSkip(junction, outside);
            assertTrue(Files.exists(junction.resolve("secret.txt")), "junction must resolve before recovery");
            open();
            assertFalse(exists(junction));
            assertOutsideIntact(outside);
        }

        @Test
        void junctionAsBundleDirectoryIsRemovedWithoutFollowing() throws Exception {
            Path outside = outsideSecret();
            // Make the outside directory look like a perfectly valid bundle.
            FileRecord r = commit(open(), "netprog", "real.txt", bytes("must survive"));
            Path realDir = bundleDir("netprog", r.fileId());
            Files.copy(realDir.resolve("bundle.json"), outside.resolve("bundle.json"));
            Files.copy(realDir.resolve("content.bin"), outside.resolve("content.bin"));
            String linkId = FileTransferRules.newFileId();
            JsonObject b = readJson(outside.resolve("bundle.json"));
            b.addProperty("fileId", linkId);
            writeJson(outside.resolve("bundle.json"), b);
            Path junction = bundleDir("netprog", linkId);
            junctionOrSkip(junction, outside);

            RoomFileStore second = open();
            assertTrue(second.find("netprog", linkId).isEmpty(), "a junction must never be recovered");
            assertFalse(exists(junction));
            assertTrue(second.recoveryReport().rejected().get(0).contains("not a real directory"));
            assertOutsideIntact(outside);
            assertTrue(Files.exists(outside.resolve("content.bin")));
            assertEquals(List.of(r), second.list("netprog"));
        }

        @Test
        void junctionedRoomDirectoryAbortsStartupWithoutDeletingAnything() throws Exception {
            Path outside = outsideSecret();
            Files.writeString(outside.resolve("stray-junk"), "would be deleted if the room were trusted");
            open();
            Path room = data().resolve("rooms/workshop");
            Files.delete(room);
            junctionOrSkip(room, outside);
            IOException e = assertThrows(IOException.class, RoomFileStoreRecoveryTest.this::open);
            assertTrue(e.getMessage().contains("not a real directory"), e.getMessage());
            assertOutsideIntact(outside);
            assertTrue(Files.exists(outside.resolve("stray-junk")));
        }

        @Test
        void symlinkedRoomDirectoryAbortsStartup() throws Exception {
            Path outside = outsideSecret();
            open();
            Path room = data().resolve("rooms/workshop");
            Files.delete(room);
            symlinkOrSkip(room, outside);
            assertThrows(IOException.class, RoomFileStoreRecoveryTest.this::open);
            assertOutsideIntact(outside);
        }
    }
}
