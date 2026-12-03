package lk.studylink.client.ui;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import lk.studylink.client.files.FileClient;
import lk.studylink.client.files.FileTransferException;
import lk.studylink.server.files.FileTransferServer;
import lk.studylink.server.files.RoomFileStore;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.FileProtocol;
import lk.studylink.shared.protocol.FileTransferRules;
import lk.studylink.shared.protocol.FrameCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Headless tests: no frame is shown and no file chooser is opened (the package-private seams are used). */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class SharedFilesPanelTest {

    @TempDir
    Path tempDir;

    private StudyLinkConfig config;
    private RoomSessionRegistry registry;
    private RoomFileStore store;
    private FileTransferServer server;
    private SharedFilesPanel panel;
    private final List<AutoCloseable> closeables = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        config = StudyLinkConfig.srsDefaults();
        registry = new RoomSessionRegistry(config);
        store = new RoomFileStore(tempDir.resolve("data"), config.rooms(), config.maxFilesPerRoom(), config.maxFileSizeBytes());
        server = new FileTransferServer("127.0.0.1", 0, config, registry, store);
        server.start();
        panel = onEdt(SharedFilesPanel::new);
    }

    @AfterEach
    void tearDown() throws Exception {
        panel.dispose();
        for (AutoCloseable c : closeables) {
            c.close();
        }
        server.close();
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private static <T> T onEdt(Callable<T> action) throws Exception {
        Object[] holder = new Object[1];
        Exception[] error = new Exception[1];
        SwingUtilities.invokeAndWait(() -> {
            try {
                holder[0] = action.call();
            } catch (Exception e) {
                error[0] = e;
            }
        });
        if (error[0] != null) {
            throw error[0];
        }
        @SuppressWarnings("unchecked")
        T result = (T) holder[0];
        return result;
    }

    private static void flushEdt() throws Exception {
        SwingUtilities.invokeAndWait(() -> { });
    }

    private RoomBinding join(String name, String room) throws Exception {
        return registry.joinRoom(registry.registerSession(name).sessionId(), room);
    }

    private FileClient realClient(RoomBinding binding) {
        return new FileClient("127.0.0.1", server.boundPort(), config, () -> registry.currentBinding(binding.sessionId()));
    }

    private static String sha(byte[] b) {
        return FileTransferRules.toHex(FileTransferRules.newSha256().digest(b));
    }

    private static byte[] random(int size, long seed) {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        return b;
    }

    private FileRecord commitDirectly(String room, String name, byte[] content) throws Exception {
        RoomFileStore.StagedUpload u = store.beginUpload(room, name, content.length, sha(content));
        try (OutputStream out = u.openOutputStream()) {
            out.write(content);
        }
        u.verify();
        return store.commit(u);
    }

    private static void await(CompletableFuture<Void> f) throws Exception {
        f.get(30, TimeUnit.SECONDS);
        flushEdt();
    }

    private static void waitUntil(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("not reached: " + what);
            }
            Thread.sleep(5);
        }
    }

    private String[] newestRow() throws Exception {
        return onEdt(() -> panel.transferSnapshot().get(0));
    }

    /** A scripted file server: each connection reads one request and runs the handler for it. */
    private final class FakeServer implements AutoCloseable {
        final ServerSocket listener;
        final List<String> ops = new CopyOnWriteArrayList<>();
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch requestSeen = new CountDownLatch(1);

        FakeServer(Handler handler) throws IOException {
            listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            closeables.add(this);
            Thread t = new Thread(() -> {
                while (!listener.isClosed()) {
                    try {
                        Socket s = listener.accept();
                        Thread c = new Thread(() -> {
                            try (s) {
                                s.setSoTimeout(20_000);
                                JsonObject request = FrameCodec.readFrame(s.getInputStream());
                                if (request != null) {
                                    ops.add(request.get("op").getAsString());
                                    requestSeen.countDown();
                                    handler.handle(this, request, s.getInputStream(), s.getOutputStream());
                                }
                            } catch (Exception ignored) {
                                // the client may cancel or disconnect at any point
                            }
                        });
                        c.setDaemon(true);
                        c.start();
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        FileClient client() {
            return new FileClient("127.0.0.1", listener.getLocalPort(), config, null);
        }

        @Override
        public void close() throws IOException {
            release.countDown();
            listener.close();
        }
    }

    @FunctionalInterface
    private interface Handler {
        void handle(FakeServer fake, JsonObject request, InputStream in, OutputStream out) throws Exception;
    }

    private static void send(OutputStream out, JsonObject frame) throws IOException {
        FrameCodec.writeFrame(out, frame);
        out.flush();
    }

    // ---------------------------------------------------------------------------------------------

    @Test
    void attachListsTheRoomAndShowsAnEmptyStateWhenThereAreNoFiles() throws Exception {
        assertEquals("Join a room to see and share its files.", onEdt(panel::statusText));
        assertFalse(onEdt(() -> panel.uploadButton().isEnabled()));

        FileRecord a = commitDirectly("netprog", "Lecture 01.pdf", random(2_000, 1));
        FileRecord b = commitDirectly("netprog", "notes.txt", "hello".getBytes(StandardCharsets.UTF_8));
        RoomBinding amal = join("Amal", "netprog");
        panel.attachRoom(realClient(amal), amal, "Network Programming");
        await(panel.refresh());

        assertEquals(store.list("netprog"), onEdt(panel::listedFiles));
        assertTrue(onEdt(panel::listedFiles).containsAll(List.of(a, b)));
        assertEquals("Shared files — Network Programming", onEdt(panel::titleText));
        assertEquals("2 files in this room", onEdt(panel::statusText));
        assertTrue(onEdt(() -> panel.refreshButton().isEnabled() && panel.uploadButton().isEnabled()));
        assertFalse(onEdt(() -> panel.downloadButton().isEnabled()), "nothing selected yet");
        onEdt(() -> {
            panel.table().setRowSelectionInterval(0, 0);
            return null;
        });
        assertTrue(onEdt(() -> panel.downloadButton().isEnabled()));
        assertTrue(panel.lastNetworkWorkRanOffEdt(), "listing must run off the EDT");
        assertTrue(panel.lastUiUpdateRanOnEdt(), "the table must be updated on the EDT");

        RoomBinding nimal = join("Nimal", "workshop");
        panel.attachRoom(realClient(nimal), nimal);
        await(panel.refresh());
        assertTrue(onEdt(panel::emptyStateShown));
        assertEquals("No files have been shared in this room yet.", onEdt(panel::statusText));
        assertEquals("Shared files — workshop", onEdt(panel::titleText));
    }

    @Test
    void uploadShowsProgressCompletesAndRefreshesTheList() throws Exception {
        RoomBinding amal = join("Amal", "revision");
        panel.attachRoom(realClient(amal), amal);
        await(panel.refresh());
        byte[] content = random(800_000, 2);
        Path source = Files.write(tempDir.resolve("Revision Pack.pdf"), content);

        await(panel.startUpload(source));
        String[] row = newestRow();
        assertEquals("Upload", row[0]);
        assertEquals("Uploaded \"Revision Pack.pdf\"", row[2]);
        assertEquals("true", row[3]);
        assertEquals("1000", row[4], "progress bar full");
        waitUntil(() -> {
            try {
                return onEdt(panel::listedFiles).size() == 1;
            } catch (Exception e) {
                return false;
            }
        }, "automatic refresh after the upload");
        assertEquals("Uploaded \"Revision Pack.pdf\"", onEdt(panel::statusText), "the result stays visible after the refresh");
        assertEquals(sha(content), onEdt(panel::listedFiles).get(0).sha256());
        assertTrue(panel.lastNetworkWorkRanOffEdt());
        assertTrue(panel.lastUiUpdateRanOnEdt());
    }

    @Test
    void downloadSavesAVerifiedCopyAndNeverOverwrites() throws Exception {
        byte[] content = random(300_000, 3);
        FileRecord r = commitDirectly("revision", "slides.pdf", content);
        RoomBinding kasun = join("Kasun", "revision");
        panel.attachRoom(realClient(kasun), kasun);
        await(panel.refresh());

        Path target = tempDir.resolve("my slides.pdf");
        await(panel.startDownload(r, target));
        assertArrayEquals(content, Files.readAllBytes(target));
        assertEquals("Saved \"slides.pdf\" as \"my slides.pdf\"", newestRow()[2]);
        assertEquals("Saved \"slides.pdf\" as \"my slides.pdf\"", onEdt(panel::statusText));

        Path existing = Files.writeString(tempDir.resolve("keep.pdf"), "mine");
        await(panel.startDownload(r, existing));
        assertTrue(newestRow()[2].contains("already exists"), newestRow()[2]);
        assertEquals("mine", Files.readString(existing), "existing files are never overwritten");
    }

    @Test
    void busyServerIsExplained() throws Exception {
        RoomBinding amal = join("Amal", "netprog");
        panel.attachRoom(realClient(amal), amal);
        await(panel.refresh());
        waitUntil(() -> server.openConnectionCount() == 0
                && server.activeWorkerCount() == 0
                && server.queuedConnectionCount() == 0,
                "initial refresh connections closed before saturating the server");
        List<Socket> held = new ArrayList<>();
        try {
            // Fill all 4 worker threads first so already-created idle workers drain their tasks before queuing 8 more.
            for (int i = 0; i < config.fileWorkerThreads(); i++) {
                Socket s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", server.boundPort()), 2_000);
                held.add(s);
            }
            waitUntil(() -> server.activeWorkerCount() == config.fileWorkerThreads()
                    && server.queuedConnectionCount() == 0,
                    "all 4 worker threads occupied by silent connections");

            // Now fill all 8 bounded queue slots deterministically.
            for (int i = 0; i < config.fileQueueCapacity(); i++) {
                Socket s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", server.boundPort()), 2_000);
                held.add(s);
            }
            waitUntil(() -> server.activeWorkerCount() == config.fileWorkerThreads()
                    && server.queuedConnectionCount() == config.fileQueueCapacity(),
                    "4 workers active and 8 connections queued");

            await(panel.refresh());
            assertEquals("The file service is busy right now. Please try again in a moment.", onEdt(panel::statusText));
            assertTrue(onEdt(() -> panel.refreshButton().isEnabled()), "the user can try again");
        } finally {
            for (Socket s : held) {
                s.close();
            }
        }
        waitUntil(() -> server.openConnectionCount() == 0
                && server.activeWorkerCount() == 0
                && server.queuedConnectionCount() == 0,
                "held sockets released after saturation");
        await(panel.refresh());
        assertEquals("No files have been shared in this room yet.", onEdt(panel::statusText));
        assertTrue(onEdt(() -> panel.refreshButton().isEnabled()));
    }

    @Test
    void uncertainUploadWarnsRefreshesAndNeverRetries() throws Exception {
        FakeServer fake = new FakeServer((f, req, in, out) -> {
            String op = req.get("op").getAsString();
            String id = req.get("id").getAsString();
            if (op.equals("FILE_PUT")) {
                send(out, FileProtocol.buildReadyResponse(id));
                in.readNBytes((int) req.getAsJsonObject("data").get("size").getAsLong());
                // committed or not: the receipt is lost because the connection closes here
            } else if (op.equals("FILE_LIST")) {
                send(out, FileProtocol.buildListResponse(id, "netprog", List.of()));
            }
        });
        RoomBinding b = new RoomBinding("s-demo", "netprog", 1L);
        panel.attachRoom(fake.client(), b);
        await(panel.refresh());
        Path source = Files.writeString(tempDir.resolve("answers.txt"), "42");
        long listsBefore = fake.ops.stream().filter("FILE_LIST"::equals).count();

        await(panel.startUpload(source));
        assertTrue(newestRow()[2].contains("may or may not have been saved"), newestRow()[2]);
        waitUntil(() -> fake.ops.stream().filter("FILE_LIST"::equals).count() > listsBefore,
                "automatic refresh after the uncertain upload (R34)");
        waitUntil(() -> {
            try {
                String status = onEdt(panel::statusText);
                return status.contains("may or may not have been saved") && !onEdt(() -> panel.refreshButton().isEnabled()) == false;
            } catch (Exception e) {
                return false;
            }
        }, "the warning stays visible after the refresh completes");
        assertEquals(1, fake.ops.stream().filter("FILE_PUT"::equals).count(), "never retried automatically");
    }

    @Test
    void cancelButtonCancelsOnlyItsOwnTransfer() throws Exception {
        FakeServer holding = new FakeServer((f, req, in, out) -> f.release.await(20, TimeUnit.SECONDS));
        RoomBinding b = new RoomBinding("s-demo", "netprog", 1L);
        panel.attachRoom(holding.client(), b);
        Path source = Files.writeString(tempDir.resolve("a.txt"), "abc");

        CompletableFuture<Void> first = panel.startUpload(source);
        CompletableFuture<Void> second = panel.startUpload(source);
        waitUntil(() -> holding.ops.stream().filter("FILE_PUT"::equals).count() == 2, "both uploads waiting for READY");
        onEdt(() -> {
            panel.cancelNewestTransfer(); // the second upload's own Cancel button
            return null;
        });
        await(second);
        List<String[]> rows = onEdt(panel::transferSnapshot);
        assertEquals("Cancelled", rows.get(0)[2]);
        assertEquals("true", rows.get(0)[3]);
        assertEquals("false", rows.get(1)[3], "the other transfer keeps running");
        assertFalse(first.isDone());
        holding.release.countDown();
        await(first);
    }

    @Test
    void detachCancelsInFlightTransfersAndDisablesActions() throws Exception {
        FakeServer holding = new FakeServer((f, req, in, out) -> f.release.await(20, TimeUnit.SECONDS));
        RoomBinding b = new RoomBinding("s-demo", "netprog", 1L);
        panel.attachRoom(holding.client(), b);
        CompletableFuture<Void> upload = panel.startUpload(Files.writeString(tempDir.resolve("a.txt"), "abc"));
        holding.requestSeen.await(10, TimeUnit.SECONDS);

        panel.detachRoom();
        await(upload);
        assertEquals("Cancelled: you left the room", newestRow()[2]);
        assertEquals("Join a room to see and share its files.", onEdt(panel::statusText));
        assertEquals("Shared files", onEdt(panel::titleText));
        assertFalse(onEdt(() -> panel.uploadButton().isEnabled() || panel.refreshButton().isEnabled()
                || panel.downloadButton().isEnabled()));
        assertTrue(panel.startUpload(tempDir.resolve("a.txt")).isDone(), "no transfer can start while detached");
        assertEquals(1, onEdt(panel::transferSnapshot).size(), "and no new transfer row appears");
    }

    @Test
    void roomChangeCancelsOldTransfersAndDiscardsStaleResults() throws Exception {
        FakeServer slowOld = new FakeServer((f, req, in, out) -> {
            f.release.await(20, TimeUnit.SECONDS);
            String id = req.get("id").getAsString();
            if (req.get("op").getAsString().equals("FILE_LIST")) {
                FileRecord stale = new FileRecord(FileTransferRules.newFileId(), "old-room.txt", 1, sha(new byte[1]), 1L);
                send(out, FileProtocol.buildListResponse(id, "netprog", List.of(stale)));
            }
        });
        RoomBinding oldBinding = new RoomBinding("s-old", "netprog", 1L);
        panel.attachRoom(slowOld.client(), oldBinding);
        CompletableFuture<Void> staleList = panel.refresh();
        CompletableFuture<Void> oldUpload = panel.startUpload(Files.writeString(tempDir.resolve("a.txt"), "abc"));
        waitUntil(() -> slowOld.ops.contains("FILE_PUT"), "old upload in flight");

        FileRecord fresh = commitDirectly("revision", "new-room.pdf", random(1_000, 4));
        RoomBinding newBinding = join("Amal", "revision");
        panel.attachRoom(realClient(newBinding), newBinding, "Exam Revision");
        await(oldUpload);
        assertEquals("Cancelled: the room changed", newestRow()[2]);
        await(panel.refresh());
        assertEquals(List.of(fresh), onEdt(panel::listedFiles));

        slowOld.release.countDown(); // too late: the old room's listings were cancelled when the room changed
        await(staleList);
        assertEquals(List.of(fresh), onEdt(panel::listedFiles), "a stale list must never replace the new room's");
        assertEquals("Shared files — Exam Revision", onEdt(panel::titleText));
    }

    @Test
    void reattachingTheSameBindingKeepsRunningTransfers() throws Exception {
        FakeServer holding = new FakeServer((f, req, in, out) -> f.release.await(20, TimeUnit.SECONDS));
        RoomBinding b = new RoomBinding("s-demo", "netprog", 1L);
        panel.attachRoom(holding.client(), b);
        CompletableFuture<Void> upload = panel.startUpload(Files.writeString(tempDir.resolve("a.txt"), "abc"));
        holding.requestSeen.await(10, TimeUnit.SECONDS);
        panel.attachRoom(holding.client(), b); // e.g. a periodic sync with a fresh FileClient instance
        flushEdt();
        assertEquals("false", newestRow()[3], "same room and revision: nothing is cancelled");
        assertFalse(upload.isDone());
        panel.detachRoom();
        await(upload);
    }

    @Test
    void twoParallelTransfersKeepTheEdtResponsive() throws Exception {
        RoomBinding amal = join("Amal", "workshop");
        panel.attachRoom(realClient(amal), amal);
        await(panel.refresh());
        Path a = Files.write(tempDir.resolve("a.pdf"), random(5_000_000, 5));
        Path b = Files.write(tempDir.resolve("b.pdf"), random(5_000_000, 6));

        AtomicLong maxLateMs = new AtomicLong();
        AtomicLong last = new AtomicLong(System.nanoTime());
        Timer timer = onEdt(() -> {
            Timer t = new Timer(100, e -> {
                long now = System.nanoTime();
                long late = TimeUnit.NANOSECONDS.toMillis(now - last.getAndSet(now)) - 100;
                maxLateMs.accumulateAndGet(late, Math::max);
            });
            last.set(System.nanoTime());
            t.start();
            return t;
        });
        try {
            CompletableFuture<Void> first = panel.startUpload(a);
            CompletableFuture<Void> second = panel.startUpload(b);
            await(first);
            await(second);
        } finally {
            onEdt(() -> {
                timer.stop();
                return null;
            });
        }
        List<String[]> rows = onEdt(panel::transferSnapshot);
        assertTrue(rows.stream().allMatch(r -> r[2].startsWith("Uploaded")), "both uploads succeeded");
        assertTrue(maxLateMs.get() <= 500, "a 100 ms Swing timer was " + maxLateMs.get() + " ms late (Q02 limit: 500 ms)");
        System.out.println("[S12 Q02 Observation] two parallel 5 MB uploads, max Swing timer lateness = " + maxLateMs.get() + " ms");
    }

    @Test
    void disposeCancelsTransfersStopsThreadsAndIgnoresLaterCalls() throws Exception {
        FakeServer holding = new FakeServer((f, req, in, out) -> f.release.await(20, TimeUnit.SECONDS));
        RoomBinding b = new RoomBinding("s-demo", "netprog", 1L);
        panel.attachRoom(holding.client(), b);
        CompletableFuture<Void> upload = panel.startUpload(Files.writeString(tempDir.resolve("a.txt"), "abc"));
        holding.requestSeen.await(10, TimeUnit.SECONDS);

        panel.dispose();
        panel.dispose(); // idempotent
        flushEdt();
        assertEquals("Cancelled", newestRow()[2]);
        assertTrue(panel.awaitExecutorsTerminated(10, TimeUnit.SECONDS), "background threads stop");
        upload.get(10, TimeUnit.SECONDS);

        panel.attachRoom(holding.client(), b);
        assertTrue(panel.refresh().isDone(), "a disposed panel does no work");
        flushEdt();
        assertFalse(onEdt(() -> panel.uploadButton().isEnabled()));
    }

    // ---------------------------------------------------------------------------------------------
    // Automatic refresh (polling)
    // ---------------------------------------------------------------------------------------------

    private SharedFilesPanel pollingPanel(int intervalMs, BooleanSupplier allowed) throws Exception {
        SharedFilesPanel p = onEdt(() -> new SharedFilesPanel(intervalMs, allowed));
        closeables.add(p::dispose);
        return p;
    }

    private static List<FileRecord> listed(SharedFilesPanel p) {
        try {
            return onEdt(p::listedFiles);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static long countOps(FakeServer fake, String op) {
        return fake.ops.stream().filter(op::equals).count();
    }

    @Test
    void defaultIntervalIsAboutThreeSecondsAndAHiddenPanelNeverPolls() throws Exception {
        assertEquals(3_000, SharedFilesPanel.AUTO_REFRESH_INTERVAL_MS);
        FakeServer fake = new FakeServer((f, req, in, out) ->
                send(out, FileProtocol.buildListResponse(req.get("id").getAsString(), "netprog", List.of())));
        // The default panel polls only while it is showing; in a headless test it never is.
        SharedFilesPanel hidden = pollingPanel(30, null);
        hidden.attachRoom(fake.client(), new RoomBinding("s-demo", "netprog", 1L));
        waitUntil(() -> countOps(fake, "FILE_LIST") == 1, "the attach listing");
        assertTrue(onEdt(hidden::pollingActive), "the timer runs while attached");
        Thread.sleep(400);
        assertEquals(1, countOps(fake, "FILE_LIST"), "no polls while the tab is not visible");
    }

    @Test
    void filesUploadedByAnotherClientAppearWithoutPressingRefresh() throws Exception {
        SharedFilesPanel watcher = pollingPanel(100, () -> true);
        RoomBinding amal = join("Amal", "netprog");
        watcher.attachRoom(realClient(amal), amal);
        waitUntil(() -> "No files have been shared in this room yet.".equals(statusOf(watcher)), "initial empty list");

        // Another student (another client and session) uploads over the real file service.
        RoomBinding nimal = join("Nimal", "netprog");
        byte[] content = random(300_000, 9);
        Path source = Files.write(tempDir.resolve("shared by nimal.pdf"), content);
        FileRecord committed = realClient(nimal).upload(nimal, source);

        waitUntil(() -> listed(watcher).equals(List.of(committed)), "the new file appears by polling");
        assertEquals("1 file in this room", statusOf(watcher));
        assertTrue(watcher.lastNetworkWorkRanOffEdt(), "polling runs off the EDT");
        assertTrue(watcher.lastUiUpdateRanOnEdt(), "polled results are applied on the EDT");

        // Transfers keep working while polling is running (a poll never touches them).
        await(watcher.startUpload(Files.write(tempDir.resolve("mine.txt"), random(200_000, 10))));
        assertEquals("Uploaded \"mine.txt\"", onEdt(() -> watcher.transferSnapshot().get(0))[2]);
        Path target = tempDir.resolve("copy.pdf");
        await(watcher.startDownload(committed, target));
        String[] download = onEdt(() -> watcher.transferSnapshot().get(0));
        assertEquals("true", download[3]);
        assertTrue(download[2].startsWith("Saved"), download[2]);
        assertArrayEquals(content, Files.readAllBytes(target));
        waitUntil(() -> listed(watcher).size() == 2, "both files listed");
    }

    private static String statusOf(SharedFilesPanel p) {
        try {
            return onEdt(p::statusText);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void pollsNeverOverlapAndUnchangedListsCauseNoTableUpdates() throws Exception {
        FileRecord fixed = new FileRecord(FileTransferRules.newFileId(), "same.txt", 1, sha(new byte[1]), 1L);
        java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger maxInFlight = new java.util.concurrent.atomic.AtomicInteger();
        FakeServer slow = new FakeServer((f, req, in, out) -> {
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                Thread.sleep(250); // each listing takes much longer than the 20 ms poll interval
                send(out, FileProtocol.buildListResponse(req.get("id").getAsString(), "netprog", List.of(fixed)));
            } finally {
                inFlight.decrementAndGet();
            }
        });
        SharedFilesPanel p = pollingPanel(20, () -> true);
        p.attachRoom(slow.client(), new RoomBinding("s-demo", "netprog", 1L));
        waitUntil(() -> listed(p).equals(List.of(fixed)), "first listing");

        java.util.concurrent.atomic.AtomicInteger tableEvents = new java.util.concurrent.atomic.AtomicInteger();
        onEdt(() -> {
            p.table().setRowSelectionInterval(0, 0);
            p.table().getModel().addTableModelListener(e -> tableEvents.incrementAndGet());
            return null;
        });
        long before = countOps(slow, "FILE_LIST");
        waitUntil(() -> countOps(slow, "FILE_LIST") >= before + 4, "several polls");
        assertEquals(1, maxInFlight.get(), "a poll never starts while the previous listing is running");
        assertEquals(0, tableEvents.get(), "an unchanged list does not touch the table");
        assertEquals(0, onEdt(() -> p.table().getSelectedRow()), "the selection survives polling");
    }

    @Test
    void temporaryPollFailuresAreQuietAndALaterPollRecovers() throws Exception {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean healthy = new java.util.concurrent.atomic.AtomicBoolean(false);
        FileRecord later = new FileRecord(FileTransferRules.newFileId(), "later.txt", 1, sha(new byte[1]), 1L);
        FakeServer flaky = new FakeServer((f, req, in, out) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                send(out, FileProtocol.buildListResponse(req.get("id").getAsString(), "netprog", List.of()));
            } else if (healthy.get()) {
                send(out, FileProtocol.buildListResponse(req.get("id").getAsString(), "netprog", List.of(later)));
            }
            // otherwise: close without answering, like a dropped connection
        });
        SharedFilesPanel p = pollingPanel(30, () -> true);
        p.attachRoom(flaky.client(), new RoomBinding("s-demo", "netprog", 1L));
        waitUntil(() -> calls.get() >= 5, "several failed polls");
        flushEdt();
        assertEquals("No files have been shared in this room yet.", onEdt(p::statusText), "failed polls are not shown");
        assertTrue(onEdt(() -> p.refreshButton().isEnabled()), "polls never disable Refresh");

        healthy.set(true);
        waitUntil(() -> listed(p).equals(List.of(later)), "a later poll recovers");
        assertEquals("1 file in this room", onEdt(p::statusText));
    }

    @Test
    void pollingStopsOnDetachAndDisposeAndResumesOnAttach() throws Exception {
        FakeServer fake = new FakeServer((f, req, in, out) ->
                send(out, FileProtocol.buildListResponse(req.get("id").getAsString(), "netprog", List.of())));
        SharedFilesPanel p = pollingPanel(30, () -> true);
        RoomBinding b = new RoomBinding("s-demo", "netprog", 1L);
        p.attachRoom(fake.client(), b);
        waitUntil(() -> countOps(fake, "FILE_LIST") >= 4, "polling while attached");

        p.detachRoom();
        flushEdt();
        assertFalse(onEdt(p::pollingActive));
        Thread.sleep(150); // let a request that was already on its way finish
        long afterDetach = countOps(fake, "FILE_LIST");
        Thread.sleep(400);
        assertEquals(afterDetach, countOps(fake, "FILE_LIST"), "no polls after leaving the room");

        p.attachRoom(fake.client(), b);
        waitUntil(() -> countOps(fake, "FILE_LIST") >= afterDetach + 3, "polling resumes after rejoining");

        p.dispose();
        flushEdt();
        assertFalse(onEdt(p::pollingActive));
        assertTrue(p.awaitExecutorsTerminated(10, TimeUnit.SECONDS));
        long afterDispose = countOps(fake, "FILE_LIST");
        Thread.sleep(400);
        assertEquals(afterDispose, countOps(fake, "FILE_LIST"), "no polls after dispose");
    }

    @Test
    void aPollForTheOldRoomNeverOverwritesTheNewRoom() throws Exception {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        FileRecord stale = new FileRecord(FileTransferRules.newFileId(), "old-room.txt", 1, sha(new byte[1]), 1L);
        FakeServer slowOld = new FakeServer((f, req, in, out) -> {
            if (calls.incrementAndGet() > 1) {
                f.release.await(20, TimeUnit.SECONDS); // every poll after the first one hangs
            }
            send(out, FileProtocol.buildListResponse(req.get("id").getAsString(), "netprog", List.of(stale)));
        });
        SharedFilesPanel p = pollingPanel(30, () -> true);
        p.attachRoom(slowOld.client(), new RoomBinding("s-old", "netprog", 1L));
        waitUntil(() -> calls.get() >= 2, "a poll for the old room is in flight");

        FileRecord fresh = commitDirectly("revision", "new-room.pdf", random(1_000, 11));
        RoomBinding newBinding = join("Amal", "revision");
        p.attachRoom(realClient(newBinding), newBinding, "Exam Revision");
        waitUntil(() -> listed(p).equals(List.of(fresh)), "the new room is listed");

        slowOld.release.countDown(); // the old room's answer arrives too late
        Thread.sleep(300);
        assertEquals(List.of(fresh), listed(p), "a stale poll must never replace the new room's list");
        assertEquals("Shared files — Exam Revision", onEdt(p::titleText));
    }

    @Test
    void manualRefreshButtonStillWorks() throws Exception {
        RoomBinding amal = join("Amal", "workshop");
        panel.attachRoom(realClient(amal), amal); // default panel: not showing, so only manual refreshes run
        await(panel.refresh());
        assertTrue(onEdt(panel::emptyStateShown));
        FileRecord added = commitDirectly("workshop", "handout.txt", "hi".getBytes(StandardCharsets.UTF_8));
        Thread.sleep(200);
        assertEquals(List.of(), listed(panel), "nothing changes without polling or a click");
        onEdt(() -> {
            panel.refreshButton().doClick();
            return null;
        });
        waitUntil(() -> listed(panel).equals(List.of(added)), "the Refresh button reloads the list");
        assertEquals("1 file in this room", onEdt(panel::statusText));
    }

    @Test
    void failureMessagesAreFriendlyAndNeverStackTraces() {
        assertEquals("The file service is busy right now. Please try again in a moment.", SharedFilesPanel.describe(
                new FileTransferException(FileTransferException.Kind.SERVER_REJECTED, "BUSY", "busy", null, false)));
        assertEquals("You are no longer in this room. Rejoin the room and try again.", SharedFilesPanel.describe(
                new FileTransferException(FileTransferException.Kind.BINDING_CHANGED, null, "x", null, false)));
        assertEquals("You are no longer in this room. Rejoin the room and try again.", SharedFilesPanel.describe(
                new FileTransferException(FileTransferException.Kind.SERVER_REJECTED, "STALE_BINDING", "x", null, false)));
        assertEquals("This room already holds the maximum number of shared files.", SharedFilesPanel.describe(
                new FileTransferException(FileTransferException.Kind.SERVER_REJECTED, "ROOM_FILE_LIMIT", "x", null, false)));
        assertTrue(SharedFilesPanel.describe(new FileTransferException(FileTransferException.Kind.CONNECTION_FAILED, null,
                "The upload connection failed", null, true)).contains("may or may not have been saved"));
        assertEquals("Cancelled", SharedFilesPanel.describe(
                new FileTransferException(FileTransferException.Kind.CANCELLED, null, "Transfer cancelled", null, false)));
        assertEquals("Only .pdf and .txt files…", SharedFilesPanel.describe(
                new FileTransferException(FileTransferException.Kind.LOCAL_VALIDATION, "INVALID_FILE", "Only .pdf and .txt files…", null, false)));
        assertEquals("2.00 MB", SharedFilesPanel.humanSize(2L * 1024 * 1024));
        assertEquals("1.5 KB", SharedFilesPanel.humanSize(1536));
        assertEquals("999 B", SharedFilesPanel.humanSize(999));
        assertTrue(Optional.of(SharedFilesPanel.TRANSFER_THREADS).filter(n -> n >= 2).isPresent(), "two parallel transfers (Q02)");
    }
}
