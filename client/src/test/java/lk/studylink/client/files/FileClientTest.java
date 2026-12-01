package lk.studylink.client.files;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.ChatProtocol;
import lk.studylink.shared.protocol.FileProtocol;
import lk.studylink.shared.protocol.FileTransferRules;
import lk.studylink.shared.protocol.FrameCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Protocol-level client tests against a scripted loopback server that emulates protocol.md §3.4. */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class FileClientTest {

    private static final RoomBinding BINDING = new RoomBinding("s-demo", "revision", 3L);
    private static final RoomBinding OTHER = new RoomBinding("s-demo", "workshop", 4L);
    private static final long MAX = 5_242_880L;

    @TempDir
    Path tempDir;

    private final List<ScriptedServer> servers = new ArrayList<>();

    @AfterEach
    void tearDown() {
        servers.forEach(ScriptedServer::close);
    }

    // ---------------------------------------------------------------------------------------------
    // Scripted server
    // ---------------------------------------------------------------------------------------------

    @FunctionalInterface
    interface Script {
        void run(Conn c) throws Exception;
    }

    /** One accepted connection, with helpers for the frozen framing. */
    static final class Conn {
        final Socket socket;
        final InputStream in;
        final OutputStream out;
        final List<String> events;

        Conn(Socket socket, List<String> events) throws IOException {
            this.socket = socket;
            this.socket.setSoTimeout(10_000);
            this.in = socket.getInputStream();
            this.out = socket.getOutputStream();
            this.events = events;
        }

        JsonObject readRequest() throws IOException {
            JsonObject frame = FrameCodec.readFrame(in);
            assertTrue(frame != null, "client closed before sending a request");
            events.add("REQUEST " + frame.get("op").getAsString());
            return frame;
        }

        void send(JsonObject frame) throws IOException {
            FrameCodec.writeFrame(out, frame);
            out.flush();
        }

        void sendRaw(byte[] bytes) throws IOException {
            out.write(bytes);
            out.flush();
        }

        byte[] readExactly(long n) throws IOException {
            byte[] data = in.readNBytes((int) n);
            events.add("BYTES " + data.length);
            return data;
        }

        /** Asserts nothing arrives within {@code millis}: the client is waiting for us. */
        void expectSilence(int millis, String label) throws IOException {
            int old = socket.getSoTimeout();
            socket.setSoTimeout(millis);
            try {
                int b = in.read();
                events.add(label + " VIOLATED (read " + b + ")");
            } catch (SocketTimeoutException expected) {
                events.add(label);
            } finally {
                socket.setSoTimeout(old);
            }
        }

        /** Records how the client ended the connection, and how many unexpected bytes it sent first. */
        void expectClientClose() throws IOException {
            long extra = 0;
            try {
                while (in.read() >= 0) {
                    extra++;
                }
            } catch (SocketException reset) {
                // closed abruptly
            }
            events.add("CLOSED extra=" + extra);
        }
    }

    final class ScriptedServer implements AutoCloseable {
        final ServerSocket listener;
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<Throwable> failures = new CopyOnWriteArrayList<>();
        final AtomicInteger accepted = new AtomicInteger();
        final Thread thread;

        ScriptedServer(Script script) throws IOException {
            listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> {
                while (!listener.isClosed()) {
                    try (Socket s = listener.accept()) {
                        accepted.incrementAndGet();
                        script.run(new Conn(s, events));
                    } catch (SocketException closed) {
                        if (listener.isClosed()) {
                            return;
                        }
                        failures.add(closed);
                    } catch (Throwable t) {
                        failures.add(t);
                    }
                }
            }, "scripted-file-server");
            thread.setDaemon(true);
            thread.start();
            servers.add(this);
        }

        int port() {
            return listener.getLocalPort();
        }

        /** Waits until the script finished its last connection. */
        void awaitEvent(String prefix) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (events.stream().noneMatch(e -> e.startsWith(prefix))) {
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("event " + prefix + " not seen; events=" + events + " failures=" + failures);
                }
                Thread.sleep(5);
            }
        }

        void assertNoScriptFailures() {
            assertEquals(List.of(), List.copyOf(failures), "scripted server failures");
        }

        @Override
        public void close() {
            try {
                listener.close();
            } catch (IOException ignored) {
                // cleanup
            }
        }
    }

    private FileClient client(ScriptedServer server) {
        return new FileClient("127.0.0.1", server.port(), MAX, 2_000, 3_000, 3_000, null);
    }

    private FileClient client(ScriptedServer server, AtomicReference<RoomBinding> current) {
        return new FileClient("127.0.0.1", server.port(), MAX, 2_000, 3_000, 3_000,
                () -> Optional.ofNullable(current.get()));
    }

    private static String sha(byte[] bytes) {
        return FileTransferRules.toHex(FileTransferRules.newSha256().digest(bytes));
    }

    private static FileRecord record(String name, byte[] content) {
        return new FileRecord(FileTransferRules.newFileId(), name, content.length, sha(content), 1_764_590_000_000L);
    }

    private Path file(String name, byte[] content) throws IOException {
        return Files.write(tempDir.resolve(name), content);
    }

    private static byte[] random(int size, long seed) {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        return b;
    }

    private static String id(JsonObject request) {
        return request.get("id").getAsString();
    }

    /** A well-behaved server: READY, read the declared bytes, then COMMITTED with a matching record. */
    private static Script honestUpload(AtomicReference<byte[]> received) {
        return c -> {
            JsonObject req = c.readRequest();
            JsonObject data = req.getAsJsonObject("data");
            c.expectSilence(200, "NO BYTES BEFORE READY");
            c.send(FileProtocol.buildReadyResponse(id(req)));
            c.events.add("READY");
            byte[] bytes = c.readExactly(data.get("size").getAsLong());
            received.set(bytes);
            c.expectSilence(200, "NO EXTRA BYTES");
            c.send(FileProtocol.buildCommittedResponse(id(req), new FileRecord(FileTransferRules.newFileId(),
                    data.get("name").getAsString(), bytes.length, data.get("sha256").getAsString(), 1L)));
            c.events.add("COMMITTED");
            c.expectClientClose();
        };
    }

    // ---------------------------------------------------------------------------------------------

    @Nested
    class ListFiles {

        @Test
        void returnsTheRoomsRecordsAsAnImmutableList() throws Exception {
            List<FileRecord> records = List.of(record("a.pdf", new byte[]{1}), record("b.txt", new byte[]{2}));
            ScriptedServer server = new ScriptedServer(c -> {
                JsonObject req = c.readRequest();
                JsonObject data = req.getAsJsonObject("data");
                assertEquals("s-demo", data.get("sessionId").getAsString());
                assertEquals("revision", data.get("roomId").getAsString());
                assertEquals(3L, data.get("revision").getAsLong());
                c.send(FileProtocol.buildListResponse(id(req), "revision", records));
                c.expectClientClose();
            });
            List<FileRecord> listed = client(server).list(BINDING);
            assertEquals(records, listed);
            assertThrows(UnsupportedOperationException.class, () -> listed.add(records.get(0)));
            server.awaitEvent("CLOSED");
            assertTrue(server.events.contains("CLOSED extra=0"));
            server.assertNoScriptFailures();
        }

        @Test
        void emptyRoomGivesAnEmptyImmutableList() throws Exception {
            ScriptedServer server = new ScriptedServer(c -> c.send(FileProtocol.buildListResponse(id(c.readRequest()), "revision", List.of())));
            List<FileRecord> listed = client(server).list(BINDING);
            assertEquals(List.of(), listed);
            assertThrows(UnsupportedOperationException.class, () -> listed.add(record("x.txt", new byte[]{1})));
        }

        @Test
        void responseForAnotherRoomIsRejected() throws Exception {
            ScriptedServer server = new ScriptedServer(c -> c.send(FileProtocol.buildListResponse(id(c.readRequest()), "workshop", List.of())));
            FileTransferException e = assertThrows(FileTransferException.class, () -> client(server).list(BINDING));
            assertEquals(FileTransferException.Kind.PROTOCOL_VIOLATION, e.kind());
        }

        @ParameterizedTest
        @ValueSource(strings = {"STALE_BINDING", "BAD_REQUEST", "STORAGE_ERROR", "UNSUPPORTED_VERSION"})
        void serverErrorsAreExposedWithTheirCode(String code) throws Exception {
            ScriptedServer server = new ScriptedServer(c ->
                    c.send(FileProtocol.buildErrorResponse(id(c.readRequest()), code, "nope")));
            FileTransferException e = assertThrows(FileTransferException.class, () -> client(server).list(BINDING));
            assertEquals(FileTransferException.Kind.SERVER_REJECTED, e.kind());
            assertTrue(e.hasErrorCode(code));
            assertEquals("nope", e.getMessage());
            assertFalse(e.isBusy());
        }

        @Test
        void busyWithANullIdIsReportedAsBusy() throws Exception {
            ScriptedServer server = new ScriptedServer(c -> {
                c.readRequest();
                c.send(FileProtocol.buildErrorResponse(null, FileProtocol.ERR_BUSY, "busy"));
            });
            FileTransferException e = assertThrows(FileTransferException.class, () -> client(server).list(BINDING));
            assertTrue(e.isBusy());
            assertEquals(FileTransferException.Kind.SERVER_REJECTED, e.kind());
        }

        @Test
        void malformedOrMissingResponsesAreRejected() throws Exception {
            List<Script> scripts = List.of(
                    c -> { c.readRequest(); c.sendRaw(new byte[]{0, 0, 0, 3, 'x', 'y', 'z'}); },                       // not JSON
                    c -> c.send(ChatProtocol.buildSuccessResponse(id(c.readRequest()), new JsonObject())),               // no files
                    c -> c.send(FileProtocol.buildListResponse("other-id", "revision", List.of())),                      // wrong id
                    c -> { JsonObject r = c.readRequest(); c.send(JsonParser.parseString(
                            "{\"v\":2,\"id\":\"" + id(r) + "\",\"ok\":true,\"data\":{\"roomId\":\"revision\",\"files\":[]}}").getAsJsonObject()); }
            );
            for (Script script : scripts) {
                ScriptedServer server = new ScriptedServer(script);
                FileTransferException e = assertThrows(FileTransferException.class, () -> client(server).list(BINDING));
                assertEquals(FileTransferException.Kind.PROTOCOL_VIOLATION, e.kind(), e.getMessage());
            }
            ScriptedServer silentClose = new ScriptedServer(Conn::readRequest);
            FileTransferException closed = assertThrows(FileTransferException.class, () -> client(silentClose).list(BINDING));
            assertEquals(FileTransferException.Kind.CONNECTION_FAILED, closed.kind());
        }

        @Test
        void unreachableServerIsAConnectionFailure() throws Exception {
            int freePort;
            try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                freePort = s.getLocalPort();
            }
            FileClient fc = new FileClient("127.0.0.1", freePort, MAX, 1_000, 1_000, 1_000, null);
            assertEquals(FileTransferException.Kind.CONNECTION_FAILED,
                    assertThrows(FileTransferException.class, () -> fc.list(BINDING)).kind());
        }

        @Test
        void bindingChangesAreDetectedBeforeConnectingAndBeforeReturning() throws Exception {
            AtomicReference<RoomBinding> current = new AtomicReference<>(OTHER);
            ScriptedServer server = new ScriptedServer(c -> {
                JsonObject req = c.readRequest();
                current.set(OTHER); // the user switched rooms while the list was in flight
                c.send(FileProtocol.buildListResponse(id(req), "revision", List.of()));
            });
            FileClient fc = client(server, current);
            assertEquals(FileTransferException.Kind.BINDING_CHANGED,
                    assertThrows(FileTransferException.class, () -> fc.list(BINDING)).kind());
            assertEquals(0, server.accepted.get(), "no connection for a binding that is already stale");

            current.set(BINDING);
            assertEquals(FileTransferException.Kind.BINDING_CHANGED,
                    assertThrows(FileTransferException.class, () -> fc.list(BINDING)).kind());
            assertEquals(1, server.accepted.get());
        }

        @Test
        void repeatedListsCloseEveryConnection() throws Exception {
            ScriptedServer server = new ScriptedServer(c -> {
                c.send(FileProtocol.buildListResponse(id(c.readRequest()), "revision", List.of()));
                c.expectClientClose();
            });
            FileClient fc = client(server);
            for (int i = 0; i < 30; i++) {
                fc.list(BINDING);
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (server.events.stream().filter(e -> e.startsWith("CLOSED")).count() < 30 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(30, server.events.stream().filter("CLOSED extra=0"::equals).count());
            server.assertNoScriptFailures();
        }
    }

    @Nested
    class Upload {

        @Test
        void textUploadFollowsRequestReadyBytesCommitted() throws Exception {
            byte[] content = "Lecture 07 notes\n".getBytes(StandardCharsets.UTF_8);
            AtomicReference<byte[]> received = new AtomicReference<>();
            ScriptedServer server = new ScriptedServer(honestUpload(received));
            FileRecord r = client(server).upload(BINDING, file("Lecture 07.txt", content));

            assertEquals("Lecture 07.txt", r.name());
            assertEquals(content.length, r.size());
            assertEquals(sha(content), r.sha256());
            assertArrayEquals(content, received.get());
            server.awaitEvent("CLOSED");
            assertEquals(List.of("REQUEST FILE_PUT", "NO BYTES BEFORE READY", "READY", "BYTES " + content.length,
                    "NO EXTRA BYTES", "COMMITTED", "CLOSED extra=0"), List.copyOf(server.events));
            server.assertNoScriptFailures();
        }

        @Test
        void pdfUploadSendsExactBytesWithMatchingDigestAndMonotonicProgress() throws Exception {
            byte[] content = random(300_000, 1);
            AtomicReference<byte[]> received = new AtomicReference<>();
            AtomicReference<JsonObject> request = new AtomicReference<>();
            ScriptedServer server = new ScriptedServer(c -> {
                JsonObject req = c.readRequest();
                request.set(req);
                c.send(FileProtocol.buildReadyResponse(id(req)));
                byte[] bytes = c.readExactly(content.length);
                received.set(bytes);
                c.send(FileProtocol.buildCommittedResponse(id(req), new FileRecord(FileTransferRules.newFileId(),
                        "Spec.PDF", bytes.length, sha(bytes), 1L)));
            });
            List<long[]> progress = new CopyOnWriteArrayList<>();
            FileRecord r = client(server).upload(BINDING, file("Spec.PDF", content), (d, t) -> progress.add(new long[]{d, t}));

            assertArrayEquals(content, received.get());
            JsonObject data = request.get().getAsJsonObject("data");
            assertEquals(sha(content), data.get("sha256").getAsString(), "declared digest is the content's SHA-256");
            assertEquals(content.length, data.get("size").getAsLong());
            assertEquals("Spec.PDF", data.get("name").getAsString());
            assertFalse(data.has("binding"));
            assertEquals(sha(content), r.sha256());
            long last = -1;
            for (long[] p : progress) {
                assertTrue(p[0] >= last && p[0] <= content.length && p[1] == content.length);
                last = p[0];
            }
            assertEquals(content.length, last, "progress ends at the total");
        }

        @ParameterizedTest
        @ValueSource(strings = {"report.exe", "notes.docx", "noextension", "archive.pdf.zip"})
        void disallowedNamesAreRejectedBeforeConnecting(String name) throws Exception {
            ScriptedServer server = new ScriptedServer(Conn::readRequest);
            FileTransferException e = assertThrows(FileTransferException.class,
                    () -> client(server).upload(BINDING, file(name, new byte[]{1, 2, 3})));
            assertEquals(FileTransferException.Kind.LOCAL_VALIDATION, e.kind());
            assertTrue(e.hasErrorCode("INVALID_FILE"));
            assertFalse(e.getMessage().contains(tempDir.toString()), "no local absolute paths in messages");
            assertEquals(0, server.accepted.get());
        }

        @Test
        void emptyMissingDirectoryAndOversizedFilesAreRejectedLocally() throws Exception {
            ScriptedServer server = new ScriptedServer(Conn::readRequest);
            FileClient small = new FileClient("127.0.0.1", server.port(), 1_000, 2_000, 3_000, 3_000, null);

            FileTransferException empty = assertThrows(FileTransferException.class,
                    () -> small.upload(BINDING, file("empty.txt", new byte[0])));
            assertTrue(empty.hasErrorCode("INVALID_FILE"));
            FileTransferException tooLarge = assertThrows(FileTransferException.class,
                    () -> small.upload(BINDING, file("big.pdf", new byte[1_001])));
            assertTrue(tooLarge.hasErrorCode("TOO_LARGE"));
            assertEquals(FileTransferException.Kind.LOCAL_VALIDATION, tooLarge.kind());
            assertEquals(FileTransferException.Kind.LOCAL_VALIDATION, assertThrows(FileTransferException.class,
                    () -> small.upload(BINDING, tempDir.resolve("missing.pdf"))).kind());
            Path dir = Files.createDirectory(tempDir.resolve("folder.pdf"));
            assertEquals(FileTransferException.Kind.LOCAL_VALIDATION, assertThrows(FileTransferException.class,
                    () -> small.upload(BINDING, dir)).kind());
            assertEquals(0, server.accepted.get());
        }

        @ParameterizedTest
        @ValueSource(strings = {"INVALID_FILE", "TOO_LARGE", "ROOM_FILE_LIMIT", "STALE_BINDING", "STORAGE_ERROR", "BAD_REQUEST"})
        void rejectionBeforeReadySendsNoFileBytes(String code) throws Exception {
            ScriptedServer server = new ScriptedServer(c -> {
                JsonObject req = c.readRequest();
                c.send(FileProtocol.buildErrorResponse(id(req), code, "rejected: " + code));
                c.expectClientClose();
            });
            FileTransferException e = assertThrows(FileTransferException.class,
                    () -> client(server).upload(BINDING, file("a.txt", new byte[5_000])));
            assertEquals(FileTransferException.Kind.SERVER_REJECTED, e.kind());
            assertTrue(e.hasErrorCode(code));
            assertFalse(e.isOutcomeUncertain());
            server.awaitEvent("CLOSED");
            assertTrue(server.events.contains("CLOSED extra=0"), "no raw byte may follow a rejection: " + server.events);
        }

        @Test
        void busyBeforeReadyIsReportedAsBusy() throws Exception {
            ScriptedServer server = new ScriptedServer(c -> {
                c.readRequest();
                c.send(FileProtocol.buildErrorResponse(null, FileProtocol.ERR_BUSY, "busy"));
                c.expectClientClose();
            });
            FileTransferException e = assertThrows(FileTransferException.class,
                    () -> client(server).upload(BINDING, file("a.txt", new byte[10])));
            assertTrue(e.isBusy());
            server.awaitEvent("CLOSED");
            assertTrue(server.events.contains("CLOSED extra=0"));
        }

        @Test
        void wrongOrMalformedReadyIsRejectedWithoutSendingBytes() throws Exception {
            List<Script> scripts = List.of(
                    c -> { JsonObject r = c.readRequest(); c.send(FileProtocol.buildCommittedResponse(id(r), record("a.txt", new byte[10]))); c.expectClientClose(); },
                    c -> { c.readRequest(); c.send(FileProtocol.buildReadyResponse("someone-else")); c.expectClientClose(); },
                    c -> { c.readRequest(); c.sendRaw(new byte[]{0, 0, 0, 2, '{', '}'}); c.expectClientClose(); },
                    c -> { JsonObject r = c.readRequest(); c.send(ChatProtocol.buildSuccessResponse(id(r), new JsonObject())); c.expectClientClose(); }
            );
            for (Script script : scripts) {
                ScriptedServer server = new ScriptedServer(script);
                FileTransferException e = assertThrows(FileTransferException.class,
                        () -> client(server).upload(BINDING, file("a.txt", new byte[10])));
                assertEquals(FileTransferException.Kind.PROTOCOL_VIOLATION, e.kind(), e.getMessage());
                assertFalse(e.isOutcomeUncertain());
                server.awaitEvent("CLOSED");
                assertTrue(server.events.contains("CLOSED extra=0"), server.events.toString());
            }
        }

        @Test
        void wrongOrMalformedCommittedIsRejectedAsUncertain() throws Exception {
            byte[] content = "abc".getBytes(StandardCharsets.UTF_8);
            List<Script> scripts = List.of(
                    afterBytes(req -> FileProtocol.buildReadyResponse(id(req))),                                   // READY twice
                    afterBytes(req -> JsonParser.parseString("{\"v\":1,\"id\":\"" + id(req)
                            + "\",\"ok\":true,\"data\":{\"status\":\"COMMITTED\",\"file\":{\"fileId\":\"f-1\"}}}").getAsJsonObject()),
                    afterBytes(req -> FileProtocol.buildCommittedResponse(id(req),
                            new FileRecord(FileTransferRules.newFileId(), "other.txt", 3, sha(content), 1L))),      // name mismatch
                    afterBytes(req -> FileProtocol.buildCommittedResponse(id(req),
                            new FileRecord(FileTransferRules.newFileId(), "a.txt", 4, sha(content), 1L))),          // size mismatch
                    afterBytes(req -> FileProtocol.buildCommittedResponse(id(req),
                            new FileRecord(FileTransferRules.newFileId(), "a.txt", 3, sha(new byte[3]), 1L)))       // digest mismatch
            );
            for (Script script : scripts) {
                ScriptedServer server = new ScriptedServer(script);
                FileTransferException e = assertThrows(FileTransferException.class,
                        () -> client(server).upload(BINDING, file("a.txt", content)));
                assertEquals(FileTransferException.Kind.PROTOCOL_VIOLATION, e.kind(), e.getMessage());
                assertTrue(e.isOutcomeUncertain(), "the server may have committed something: refresh first");
            }
        }

        /** READY, read every declared byte, then answer with {@code reply(request)}. */
        private Script afterBytes(java.util.function.Function<JsonObject, JsonObject> reply) {
            return c -> {
                JsonObject req = c.readRequest();
                c.send(FileProtocol.buildReadyResponse(id(req)));
                c.readExactly(req.getAsJsonObject("data").get("size").getAsLong());
                c.send(reply.apply(req));
            };
        }

        @Test
        void serverRejectionAfterTheBytesIsDefinite() throws Exception {
            ScriptedServer server = new ScriptedServer(c -> {
                JsonObject req = c.readRequest();
                c.send(FileProtocol.buildReadyResponse(id(req)));
                c.readExactly(req.getAsJsonObject("data").get("size").getAsLong());
                c.send(FileProtocol.buildErrorResponse(id(req), "INVALID_FILE", "SHA-256 mismatch"));
            });
            FileTransferException e = assertThrows(FileTransferException.class,
                    () -> client(server).upload(BINDING, file("a.txt", new byte[100])));
            assertEquals(FileTransferException.Kind.SERVER_REJECTED, e.kind());
            assertEquals("SHA-256 mismatch", e.getMessage());
            assertFalse(e.isOutcomeUncertain());
        }

        @Test
        void disconnectBeforeReadyIsADefiniteConnectionFailure() throws Exception {
            ScriptedServer server = new ScriptedServer(Conn::readRequest); // reads the request, then closes
            FileTransferException e = assertThrows(FileTransferException.class,
                    () -> client(server).upload(BINDING, file("a.txt", new byte[10])));
            assertEquals(FileTransferException.Kind.CONNECTION_FAILED, e.kind());
            assertFalse(e.isOutcomeUncertain());
        }

        @Test
        void disconnectDuringTheBytesIsADefiniteConnectionFailure() throws Exception {
            ScriptedServer server = new ScriptedServer(c -> {
                JsonObject req = c.readRequest();
                c.send(FileProtocol.buildReadyResponse(id(req)));
                c.readExactly(64 * 1024);
                c.socket.setSoLinger(true, 0); // abort: reset the connection mid-upload
            });
            FileTransferException e = assertThrows(FileTransferException.class,
                    () -> client(server).upload(BINDING, file("big.pdf", random(5_000_000, 2))));
            assertEquals(FileTransferException.Kind.CONNECTION_FAILED, e.kind(), e.getMessage());
            assertFalse(e.isOutcomeUncertain(), "not every byte was sent, so nothing can have been committed");
        }

        @Test
        void lossAfterAllBytesIsUncertainAndNeverRetried() throws Exception {
            ScriptedServer closes = new ScriptedServer(c -> {
                JsonObject req = c.readRequest();
                c.send(FileProtocol.buildReadyResponse(id(req)));
                c.readExactly(req.getAsJsonObject("data").get("size").getAsLong());
                // committed (perhaps), but the receipt is lost: close without COMMITTED
            });
            FileTransferException e = assertThrows(FileTransferException.class,
                    () -> client(closes).upload(BINDING, file("a.txt", new byte[1_000])));
            assertEquals(FileTransferException.Kind.CONNECTION_FAILED, e.kind());
            assertTrue(e.isOutcomeUncertain());
            assertTrue(e.getMessage().contains("Refresh the file list"));
            Thread.sleep(300);
            assertEquals(1, closes.accepted.get(), "no automatic retry");

            ScriptedServer silent = new ScriptedServer(c -> {
                JsonObject req = c.readRequest();
                c.send(FileProtocol.buildReadyResponse(id(req)));
                c.readExactly(req.getAsJsonObject("data").get("size").getAsLong());
                c.expectSilence(5_000, "WAITED"); // never answers: the client's 3 s read timeout fires
            });
            FileTransferException timedOut = assertThrows(FileTransferException.class,
                    () -> client(silent).upload(BINDING, file("b.txt", new byte[1_000])));
            assertTrue(timedOut.isOutcomeUncertain());
            assertEquals(1, silent.accepted.get());
        }

        @Test
        void sourceFileShrinkingBeforeTheBytesStopsTheUpload() throws Exception {
            Path source = file("shrink.pdf", random(200_000, 3));
            ScriptedServer server = new ScriptedServer(c -> {
                JsonObject req = c.readRequest();
                Files.write(source, new byte[1_000]); // the user overwrote the file after it was hashed
                c.send(FileProtocol.buildReadyResponse(id(req)));
                c.expectClientClose();
            });
            FileTransferException e = assertThrows(FileTransferException.class, () -> client(server).upload(BINDING, source));
            assertEquals(FileTransferException.Kind.SOURCE_CHANGED, e.kind());
            assertFalse(e.isOutcomeUncertain());
            server.awaitEvent("CLOSED");
            // The client aborts without flushing, so the server sees at most the bytes that existed and never
            // the declared 200,000: the server can only discard the upload.
            long received = server.events.stream().filter(ev -> ev.startsWith("CLOSED extra="))
                    .mapToLong(ev -> Long.parseLong(ev.substring("CLOSED extra=".length()))).findFirst().orElseThrow();
            assertTrue(received <= 1_000, "the client stopped at the short end: " + server.events);
        }

        @Test
        void sourceFileGrowingNeverSendsMoreThanTheDeclaredSize() throws Exception {
            byte[] original = random(100_000, 4);
            Path source = file("grow.pdf", original);
            AtomicReference<byte[]> received = new AtomicReference<>();
            ScriptedServer server = new ScriptedServer(c -> {
                JsonObject req = c.readRequest();
                Files.write(source, random(50_000, 5), StandardOpenOption.APPEND); // appended after hashing
                c.send(FileProtocol.buildReadyResponse(id(req)));
                byte[] bytes = c.readExactly(original.length);
                received.set(bytes);
                c.expectSilence(200, "NO EXTRA BYTES");
                JsonObject data = req.getAsJsonObject("data");
                c.send(FileProtocol.buildCommittedResponse(id(req), new FileRecord(FileTransferRules.newFileId(),
                        "grow.pdf", bytes.length, data.get("sha256").getAsString(), 1L)));
            });
            FileRecord r = client(server).upload(BINDING, source);
            assertEquals(original.length, r.size());
            assertArrayEquals(original, received.get());
            assertTrue(server.events.contains("NO EXTRA BYTES"), server.events.toString());
        }

        @Test
        void roomSwitchDuringAnUploadNeverReportsSuccess() throws Exception {
            AtomicReference<RoomBinding> current = new AtomicReference<>(BINDING);
            AtomicReference<byte[]> received = new AtomicReference<>();
            Script honest = honestUpload(received);
            ScriptedServer server = new ScriptedServer(c -> {
                current.set(OTHER); // the user switches rooms while the upload is in progress
                honest.run(c);
            });
            FileTransferException e = assertThrows(FileTransferException.class,
                    () -> client(server, current).upload(BINDING, file("a.txt", new byte[10])));
            assertEquals(FileTransferException.Kind.BINDING_CHANGED, e.kind());

            assertEquals(FileTransferException.Kind.BINDING_CHANGED, assertThrows(FileTransferException.class,
                    () -> client(server, current).upload(BINDING, file("b.txt", new byte[10]))).kind());
            assertEquals(1, server.accepted.get(), "a stale binding is refused before connecting");
        }

        @Test
        void cancellationStopsTheTransfer() throws Exception {
            ScriptedServer server = new ScriptedServer(c -> {
                JsonObject req = c.readRequest();
                c.send(FileProtocol.buildReadyResponse(id(req)));
                c.expectClientClose();
            });
            TransferCancellation cancel = new TransferCancellation();
            FileTransferException e = assertThrows(FileTransferException.class, () -> client(server).upload(BINDING,
                    file("big.pdf", random(3_000_000, 6)), (done, total) -> {
                        if (done > 0) {
                            cancel.cancel();
                        }
                    }, cancel));
            assertEquals(FileTransferException.Kind.CANCELLED, e.kind());
            assertTrue(cancel.isCancelled());
            server.awaitEvent("CLOSED");

            TransferCancellation early = new TransferCancellation();
            early.cancel();
            assertEquals(FileTransferException.Kind.CANCELLED, assertThrows(FileTransferException.class,
                    () -> client(server).upload(BINDING, file("c.txt", new byte[10]), null, early)).kind());
            assertEquals(1, server.accepted.get(), "a pre-cancelled upload never connects");
        }

        @Test
        void repeatedUploadsCloseEveryConnection() throws Exception {
            ScriptedServer server = new ScriptedServer(honestUpload(new AtomicReference<>()));
            FileClient fc = client(server);
            Path source = file("r.txt", "repeat".getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 15; i++) {
                fc.upload(BINDING, source);
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (server.events.stream().filter(e -> e.startsWith("CLOSED")).count() < 15 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(15, server.events.stream().filter("CLOSED extra=0"::equals).count());
            server.assertNoScriptFailures();
            Files.delete(source); // nothing keeps the source file open (Windows would refuse)
        }
    }

    @Test
    void constructorValidatesArguments() {
        assertThrows(IllegalArgumentException.class, () -> new FileClient(" ", 45403, MAX, 1, 1, 1, null));
        assertThrows(IllegalArgumentException.class, () -> new FileClient("h", 0, MAX, 1, 1, 1, null));
        assertThrows(IllegalArgumentException.class, () -> new FileClient("h", 1, 0, 1, 1, 1, null));
        assertEquals(64 * 1024, FileClient.TRANSFER_BUFFER_BYTES);
        assertEquals(60_000, FileClient.DEFAULT_FIRST_RESPONSE_TIMEOUT_MS);
        assertEquals(30_000, FileClient.DEFAULT_IO_TIMEOUT_MS);
    }
}
