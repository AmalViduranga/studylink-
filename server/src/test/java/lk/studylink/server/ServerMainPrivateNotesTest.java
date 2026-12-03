package lk.studylink.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import lk.studylink.server.notes.ServerTlsContexts;
import lk.studylink.server.notes.TestTlsMaterial;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.ChatProtocol;
import lk.studylink.shared.protocol.FileProtocol;
import lk.studylink.shared.protocol.FrameCodec;
import lk.studylink.shared.protocol.NoteProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Member 4 (Milestone 2) integration of the TLS private-note service into {@link ServerMain}.
 *
 * <ul>
 *   <li>Missing or unusable TLS material: the server still starts, rooms, files and chat work, the
 *       banner reports private notes as UNAVAILABLE, and nothing listens on the notes port.</li>
 *   <li>Valid TLS material (subprocess, so the password variable can be set for the child only): the
 *       banner reports TLS 1.3 LISTENING, a note and its retry get the same receipt, and a plaintext
 *       client receives no JSON.</li>
 *   <li>Valid TLS material but an occupied notes port: startup aborts with exit code 1, the core
 *       services are rolled back, and discovery never starts.</li>
 *   <li>Milestone 5 (host inbox console): the in-process {@code run(...)} used by tests never starts the
 *       console. The real {@code main} in a child JVM with piped standard input and output disables it
 *       with a warning, still accepts notes, never runs commands written to its standard input, and never
 *       prints note text or writes it to any file. Without TLS material the console is not started.</li>
 * </ul>
 * Loopback ports are reserved dynamically; TLS material is generated into {@code @TempDir}.
 */
class ServerMainPrivateNotesTest {

    private static final int SOCKET_TIMEOUT_MS = 5_000;
    private static final String MARKER = "PURPLE-ELEPHANT-7731";

    @TempDir
    Path tempDir;

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void missingKeyStoreLeavesOnlyPrivateNotesUnavailable() throws Exception {
        int[] ports = reserveDistinctLoopbackPorts(5);
        Path configFile = writeConfig("missing-store.properties", ports,
                tempDir.resolve("no-such-dir").resolve("host.p12"));

        RunResult run = runInProcess(configFile, ports, () -> {
            assertNotListening(ports[4]);
        });

        assertEquals(0, run.exitCode());
        assertTrue(run.stdout().contains("UNAVAILABLE: keystore not found"), () -> "stdout was:\n" + run.stdout());
        assertTrue(run.stdout().contains("TLS private-note service UNAVAILABLE"), () -> "stdout was:\n" + run.stdout());
        assertTrue(run.stderr().contains("WARNING: TLS private-note service unavailable"), () -> "stderr:\n" + run.stderr());
        assertTrue(run.stderr().contains("notes are never accepted without TLS"), () -> "stderr:\n" + run.stderr());
        assertFalse(run.stdout().contains("TLS private-note service stopped"));
        assertFalse(run.stdout().contains("LISTENING on 127.0.0.1:" + ports[4]),
                "the banner must not claim a notes listener");
        assertCoreServicesReported(run.stdout(), ports);
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void validKeyStoreWithoutItsPasswordInThisProcessIsAlsoUnavailable() throws Exception {
        TestTlsMaterial.Identity host = TestTlsMaterial.create(tempDir.resolve("tls"), "inproc",
                TestTlsMaterial.SAN_LOOPBACK);
        int[] ports = reserveDistinctLoopbackPorts(5);
        Path configFile = writeConfig("no-password.properties", ports, host.keyStore());

        // This JVM never has the generated password in its environment: either the variable is
        // unset ("not set") or it holds an unrelated value ("wrong password").
        RunResult run = runInProcess(configFile, ports, () -> assertNotListening(ports[4]));

        assertEquals(0, run.exitCode());
        assertTrue(run.stdout().contains("TLS private-note service UNAVAILABLE"), () -> "stdout was:\n" + run.stdout());
        assertFalse(run.stdout().contains(host.keyStorePassword()));
        assertFalse(run.stderr().contains(host.keyStorePassword()));
        assertCoreServicesReported(run.stdout(), ports);
    }

    @Test
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    void validTlsMaterialStartsTheTls13ServiceInTheRealServer() throws Exception {
        TestTlsMaterial.Identity host = TestTlsMaterial.create(tempDir.resolve("tls"), "subproc",
                TestTlsMaterial.SAN_LOOPBACK);
        int[] ports = reserveDistinctLoopbackPorts(5);
        int roomsPort = ports[1];
        int notesPort = ports[4];
        Path configFile = writeConfig("valid-tls.properties", ports, host.keyStore());

        try (ChildServer child = ChildServer.start(configFile, tempDir, host.keyStorePassword())) {
            assertTrue(child.awaitOutput("Press Ctrl+C to stop the server.", 45),
                    () -> "server did not finish starting; output:\n" + child.output());
            String banner = child.output();
            assertTrue(banner.contains("LISTENING on 127.0.0.1:" + notesPort + " (TLSv1.3)"), () -> banner);
            assertTrue(banner.contains("TLS 1.3 private-note service listening on 127.0.0.1:" + notesPort), () -> banner);
            assertFalse(banner.contains("UNAVAILABLE"), () -> banner);
            // Piped standard input and output: the host inbox console is disabled, notes are still accepted.
            assertTrue(child.awaitOutput("WARNING: host inbox console disabled: standard input or output is not an "
                    + "interactive terminal (redirected or piped). Private notes are still accepted", 10),
                    () -> "expected the console-disabled warning; output:\n" + child.output());
            assertFalse(child.output().contains("Host inbox console ready"), () -> child.output());

            try (RoomsSession amal = RoomsSession.helloAndJoin(roomsPort, "Amal", "netprog")) {
                assertEquals(notesPort, amal.notesPort, "HELLO must advertise the notes port");
                String text = "Private question for the host " + MARKER;
                JsonObject request = NoteProtocol.buildPrivateNoteRequest(amal.binding, "q-subprocess", text, 2048);
                NoteReceipt first = NoteProtocol.parseReceiptResponse(
                        TestTlsMaterial.submit(host.clientContext(), notesPort, request), "q-subprocess");
                NoteReceipt retry = NoteProtocol.parseReceiptResponse(
                        TestTlsMaterial.submit(host.clientContext(), notesPort, request), "q-subprocess");
                assertEquals(first, retry, "a retry must return the original receipt");
                assertEquals("netprog", first.roomId());
                assertTrue(NoteProtocol.isValidNoteId(first.noteId()));

                // Commands piped into the server's standard input must never run.
                child.typeIntoStandardInput("list\nread " + first.noteId() + "\nhelp\nlist netprog\n");

                // A plaintext client on the notes port never receives JSON.
                try (Socket plain = new Socket()) {
                    plain.connect(new InetSocketAddress("127.0.0.1", notesPort), SOCKET_TIMEOUT_MS);
                    plain.setSoTimeout(SOCKET_TIMEOUT_MS);
                    plain.getOutputStream().write(FrameCodec.encodeFrameBytes(request));
                    plain.getOutputStream().flush();
                    String reply = readUntilClosed(plain.getInputStream());
                    assertFalse(reply.contains("{"), "a plaintext client must never receive JSON");
                }
            }
            // Allow the server's log lines for the requests above to be written.
            assertTrue(child.awaitOutput("Duplicate private-note request q-subprocess", 10),
                    () -> "expected the duplicate log line; output:\n" + child.output());
            Thread.sleep(500); // time for any (wrongly) executed piped command to print
            String output = child.output();
            assertFalse(output.contains(MARKER), "server output must never contain note text");
            assertFalse(output.contains(host.keyStorePassword()), "server output must never contain the password");
            for (String consoleOutput : List.of("inbox> ", "Private notes in memory", "(end of note",
                    "Host inbox commands", "Unknown command")) {
                assertFalse(output.contains(consoleOutput),
                        () -> "a piped command ran (" + consoleOutput + "):\n" + output);
            }
        }
        assertNoFileContains(tempDir, MARKER);
    }

    @Test
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    void withoutTlsMaterialTheRealServerDoesNotStartTheHostInboxConsole() throws Exception {
        int[] ports = reserveDistinctLoopbackPorts(5);
        Path configFile = writeConfig("console-no-tls.properties", ports,
                tempDir.resolve("no-such-dir").resolve("host.p12"));

        try (ChildServer child = ChildServer.start(configFile, tempDir, "unused-test-password")) {
            assertTrue(child.awaitOutput("Host inbox console not started: private notes are unavailable.", 45),
                    () -> "expected the console-not-started line; output:\n" + child.output());
            String output = child.output();
            assertTrue(output.contains("TLS private-note service UNAVAILABLE"), () -> output);
            assertFalse(output.contains("host inbox console disabled"), "the terminal is not checked without notes");
            assertFalse(output.contains("Host inbox console ready"), () -> output);
        }
    }

    @Test
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    void occupiedNotesPortWithValidTlsAbortsStartupAndNeverStartsDiscovery() throws Exception {
        TestTlsMaterial.Identity host = TestTlsMaterial.create(tempDir.resolve("tls"), "occupied",
                TestTlsMaterial.SAN_LOOPBACK);
        int[] ports = reserveDistinctLoopbackPorts(5);
        int notesPort = ports[4];
        Path configFile = writeConfig("notes-occupied.properties", ports, host.keyStore());

        try (ServerSocket occupied = new ServerSocket(notesPort, 10, InetAddress.getByName("127.0.0.1"));
             ChildServer child = ChildServer.start(configFile, tempDir, host.keyStorePassword())) {
            assertTrue(occupied.isBound());
            assertEquals(1, child.awaitExit(45), () -> "expected exit code 1; output:\n" + child.output());
            String output = child.output();
            assertTrue(output.contains("Failed to bind TLS private-note service on 127.0.0.1:" + notesPort),
                    () -> output);
            assertFalse(output.contains("discovery/presence service listening"), () -> output);
            assertFalse(output.contains("Press Ctrl+C"), () -> output);
            assertFalse(output.contains(host.keyStorePassword()));
        }
        for (int i = 1; i <= 3; i++) {
            try (ServerSocket probe = new ServerSocket()) {
                probe.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), ports[i]));
                assertTrue(probe.isBound(), "core TCP ports are released after the rollback");
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // In-process ServerMain
    // ---------------------------------------------------------------------------------------------

    private record RunResult(int exitCode, String stdout, String stderr) {
    }

    @FunctionalInterface
    private interface WhileRunning {
        void run() throws Exception;
    }

    /**
     * Runs ServerMain in-process, verifies rooms (HELLO/JOIN), files (FILE_LIST) and chat
     * (CHAT_SUBSCRIBE) work, runs {@code extraChecks}, then stops the server.
     */
    private RunResult runInProcess(Path configFile, int[] ports, WhileRunning extraChecks) throws Exception {
        CountDownLatch listening = new CountDownLatch(1);
        CountDownLatch stopSignal = new CountDownLatch(1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        ExecutorService runner = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> exit = runner.submit(() -> ServerMain.run(
                    new String[]{"--config", configFile.toString()},
                    new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(err, true, StandardCharsets.UTF_8),
                    stopSignal,
                    addr -> listening.countDown()));
            assertTrue(listening.await(10, TimeUnit.SECONDS),
                    () -> "server did not start; stderr:\n" + err.toString(StandardCharsets.UTF_8));

            assertFalse(hostConsoleThreadAlive(), "run(...) must never start the host inbox console");
            try (RoomsSession kasun = RoomsSession.helloAndJoin(ports[1], "Kasun", "netprog")) {
                assertEquals(ports[4], kasun.notesPort, "HELLO still advertises the configured notes port");
                verifyFileList(ports[3], kasun.binding);
                verifyChatSubscribe(ports[2], kasun.binding);
                extraChecks.run();
            }

            stopSignal.countDown();
            int code = exit.get(15, TimeUnit.SECONDS);
            String stdout = out.toString(StandardCharsets.UTF_8);
            String stderr = err.toString(StandardCharsets.UTF_8);
            assertFalse(stdout.contains("Host inbox console") || stderr.contains("host inbox console"),
                    "run(...) reports nothing about the host inbox console");
            return new RunResult(code, stdout, stderr);
        } finally {
            stopSignal.countDown();
            runner.shutdownNow();
        }
    }

    private static void assertCoreServicesReported(String stdout, int[] ports) {
        assertTrue(stdout.contains("TCP room-control service listening on 127.0.0.1:" + ports[1]), () -> stdout);
        assertTrue(stdout.contains("NIO live room-chat service listening on 127.0.0.1:" + ports[2]), () -> stdout);
        assertTrue(stdout.contains("TCP file-transfer service listening on 127.0.0.1:" + ports[3]), () -> stdout);
        assertTrue(stdout.contains("TCP room-control service stopped (127.0.0.1:" + ports[1] + ")."), () -> stdout);
        assertTrue(stdout.contains("TCP file-transfer service stopped (127.0.0.1:" + ports[3] + ")."), () -> stdout);
    }

    /** Nothing accepts connections on {@code port}, and the port can be bound by someone else. */
    private static void assertNotListening(int port) throws IOException {
        try (Socket client = new Socket()) {
            assertThrows(ConnectException.class,
                    () -> client.connect(new InetSocketAddress("127.0.0.1", port), 1_000));
        }
        try (ServerSocket probe = new ServerSocket()) {
            probe.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
            assertTrue(probe.isBound(), "the notes port must be free when private notes are unavailable");
        }
    }

    private static void verifyFileList(int filesPort, RoomBinding binding) throws IOException {
        try (Socket socket = connectPlain(filesPort)) {
            FrameCodec.writeFrame(socket.getOutputStream(), FileProtocol.buildListRequest("list-1", binding));
            JsonObject response = FrameCodec.readFrame(socket.getInputStream());
            assertNotNull(response);
            assertTrue(response.get("ok").getAsBoolean(), () -> "FILE_LIST failed: " + response);
        }
    }

    private static void verifyChatSubscribe(int chatPort, RoomBinding binding) throws IOException {
        try (Socket socket = connectPlain(chatPort)) {
            FrameCodec.writeFrame(socket.getOutputStream(), ChatProtocol.buildSubscribeRequest("sub-1", binding));
            JsonObject response = FrameCodec.readFrame(socket.getInputStream());
            assertNotNull(response);
            assertTrue(response.get("ok").getAsBoolean(), () -> "CHAT_SUBSCRIBE failed: " + response);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Rooms protocol (HELLO + JOIN, connection kept open so the binding stays current)
    // ---------------------------------------------------------------------------------------------

    private static final class RoomsSession implements AutoCloseable {
        private final Socket socket;
        final RoomBinding binding;
        final int notesPort;

        private RoomsSession(Socket socket, RoomBinding binding, int notesPort) {
            this.socket = socket;
            this.binding = binding;
            this.notesPort = notesPort;
        }

        static RoomsSession helloAndJoin(int roomsPort, String name, String room) throws IOException {
            Socket socket = connectPlain(roomsPort);
            try {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();

                JsonObject helloData = new JsonObject();
                helloData.addProperty("displayName", name);
                FrameCodec.writeFrame(out, envelope("hello-" + name, "HELLO", helloData));
                JsonObject hello = FrameCodec.readFrame(in);
                assertNotNull(hello);
                assertTrue(hello.get("ok").getAsBoolean(), () -> "HELLO failed: " + hello);
                String sessionId = hello.getAsJsonObject("data").get("sessionId").getAsString();
                int notesPort = hello.getAsJsonObject("data").getAsJsonObject("ports").get("notesTlsTcp").getAsInt();

                JsonObject joinData = new JsonObject();
                joinData.addProperty("sessionId", sessionId);
                joinData.addProperty("roomId", room);
                FrameCodec.writeFrame(out, envelope("join-" + name, "JOIN", joinData));
                JsonObject join = FrameCodec.readFrame(in);
                assertNotNull(join);
                assertTrue(join.get("ok").getAsBoolean(), () -> "JOIN failed: " + join);
                long revision = join.getAsJsonObject("data").get("revision").getAsLong();
                return new RoomsSession(socket, new RoomBinding(sessionId, room, revision), notesPort);
            } catch (IOException | RuntimeException | Error e) {
                socket.close();
                throw e;
            }
        }

        private static JsonObject envelope(String id, String op, JsonObject data) {
            JsonObject request = new JsonObject();
            request.addProperty("v", 1);
            request.addProperty("id", id);
            request.addProperty("op", op);
            request.add("data", data);
            return request;
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Child JVM running the real ServerMain with the password variable set only for the child
    // ---------------------------------------------------------------------------------------------

    private static final class ChildServer implements AutoCloseable {
        private final Process process;
        private final StringBuffer output = new StringBuffer();
        private final Thread reader;

        private ChildServer(Process process) {
            this.process = process;
            this.reader = Thread.ofVirtual().start(this::consume);
        }

        static ChildServer start(Path configFile, Path workDir, String keyStorePassword) throws IOException {
            String javaBin = ProcessHandle.current().info().command()
                    .orElseGet(() -> Path.of(System.getProperty("java.home"), "bin", "java").toString());
            ProcessBuilder pb = new ProcessBuilder(javaBin, "-cp", System.getProperty("java.class.path"),
                    ServerMain.class.getName(), "--config", configFile.toString());
            pb.directory(workDir.toFile());
            pb.redirectErrorStream(true);
            pb.environment().keySet().removeIf(name -> name.toUpperCase(java.util.Locale.ROOT).startsWith("STUDYLINK_"));
            pb.environment().put(ServerTlsContexts.KEYSTORE_PASSWORD_ENV, keyStorePassword);
            return new ChildServer(pb.start());
        }

        private void consume() {
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    output.append(line).append('\n');
                }
            } catch (IOException ignored) {
                // process ended
            }
        }

        String output() {
            return output.toString();
        }

        /** Writes text to the child's standard input (a pipe, never an interactive terminal). */
        void typeIntoStandardInput(String text) throws IOException {
            OutputStream stdin = process.getOutputStream();
            stdin.write(text.getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        }

        boolean awaitOutput(String expected, int seconds) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            while (System.nanoTime() < deadline) {
                if (output.indexOf(expected) >= 0) {
                    return true;
                }
                if (!process.isAlive() && !reader.isAlive()) {
                    return output.indexOf(expected) >= 0;
                }
                Thread.sleep(50);
            }
            return output.indexOf(expected) >= 0;
        }

        /** Waits for the child to exit by itself; returns its exit code, or -1 on timeout. */
        int awaitExit(int seconds) throws InterruptedException {
            if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
                return -1;
            }
            reader.join(5_000);
            return process.exitValue();
        }

        @Override
        public void close() throws InterruptedException {
            process.destroy();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
            reader.join(5_000);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private Path writeConfig(String fileName, int[] ports, Path keyStore) throws IOException {
        Path file = tempDir.resolve(fileName);
        String dataDir = tempDir.resolve("data-" + fileName.replace(".properties", ""))
                .toAbsolutePath().toString().replace('\\', '/');
        String store = keyStore.toAbsolutePath().toString().replace('\\', '/');
        String content = """
                server.id=studylink-notes-test
                server.host=127.0.0.1
                network.interface=loopback
                port.discovery=%d
                port.rooms=%d
                port.chat=%d
                port.files=%d
                port.notes=%d
                data.dir=%s
                tls.protocol=TLSv1.3
                tls.serverStore=%s
                tls.clientTrustStore=local/host-trust.p12
                """.formatted(ports[0], ports[1], ports[2], ports[3], ports[4], dataDir, store);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private static boolean hostConsoleThreadAlive() {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> "studylink-host-console".equals(t.getName()) && t.isAlive());
    }

    /** No file under {@code root} (data directory, stores, configuration) contains {@code text} as UTF-8. */
    private static void assertNoFileContains(Path root, String text) throws IOException {
        byte[] needle = text.getBytes(StandardCharsets.UTF_8);
        List<Path> files;
        try (Stream<Path> walk = Files.walk(root)) {
            files = walk.filter(Files::isRegularFile).toList();
        }
        assertFalse(files.isEmpty(), "expected the server's files under " + root);
        for (Path file : files) {
            byte[] content = Files.readAllBytes(file);
            for (int i = 0; i + needle.length <= content.length; i++) {
                int j = 0;
                while (j < needle.length && content[i + j] == needle[j]) {
                    j++;
                }
                if (j == needle.length) {
                    throw new AssertionError("note text found in a durable file: " + root.relativize(file));
                }
            }
        }
    }

    private static Socket connectPlain(int port) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), SOCKET_TIMEOUT_MS);
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            socket.setTcpNoDelay(true);
            return socket;
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    private static String readUntilClosed(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[512];
        try {
            int n;
            while ((n = in.read(buffer)) != -1) {
                bytes.write(buffer, 0, n);
            }
        } catch (SocketTimeoutException timeout) {
            throw new AssertionError("the server did not close the plaintext connection", timeout);
        } catch (IOException closedOrReset) {
            // closed by the server
        }
        return bytes.toString(StandardCharsets.ISO_8859_1);
    }

    /** Distinct free loopback TCP ports (the UDP discovery port is taken from the same set). */
    private static int[] reserveDistinctLoopbackPorts(int count) throws IOException {
        Set<Integer> ports = new LinkedHashSet<>();
        List<ServerSocket> held = new ArrayList<>();
        try {
            while (ports.size() < count) {
                ServerSocket socket = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
                held.add(socket);
                ports.add(socket.getLocalPort());
            }
        } finally {
            for (ServerSocket socket : held) {
                socket.close();
            }
        }
        return ports.stream().mapToInt(Integer::intValue).toArray();
    }
}
