package lk.studylink.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.awt.GraphicsEnvironment;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.server.files.FileTransferServer;
import lk.studylink.server.files.RoomFileStore;
import lk.studylink.server.rooms.RoomControlServer;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.ConfigLoader;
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
 * M3 S13: the Shared Files tab follows the joined room. Uses the real room-control server, the real
 * file server (on its ephemeral port, advertised through HELLO) and the real {@link RoomLifecyclePanel}.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class SharedFilesRoomSyncTest {

    @TempDir
    Path tempDir;

    private RoomSessionRegistry registry;
    private RoomFileStore store;
    private FileTransferServer fileServer;
    private RoomControlServer roomServer;
    private StudyLinkConfig clientConfig;
    private final List<Runnable> cleanups = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        StudyLinkConfig serverConfig = StudyLinkConfig.srsDefaults();
        registry = new RoomSessionRegistry(serverConfig);
        store = new RoomFileStore(tempDir.resolve("data"), serverConfig.rooms(), 25, serverConfig.maxFileSizeBytes());
        fileServer = new FileTransferServer("127.0.0.1", 0, serverConfig, registry, store);
        fileServer.start();
        // The client's view of the server: port.files points at the test file server, so HELLO advertises it.
        clientConfig = ConfigLoader.fromProperties(configWithFilesPort(fileServer.boundPort()), "s13-test");
        roomServer = new RoomControlServer("127.0.0.1", 0, clientConfig, registry);
        roomServer.start();
    }

    @AfterEach
    void tearDown() {
        for (int i = cleanups.size() - 1; i >= 0; i--) {
            cleanups.get(i).run();
        }
        roomServer.close();
        fileServer.close();
    }

    private static Properties configWithFilesPort(int filesPort) {
        Properties p = new Properties();
        p.setProperty("server.id", "s13");
        p.setProperty("server.host", "127.0.0.1");
        p.setProperty("network.interface", "loopback");
        p.setProperty("port.discovery", "45400");
        p.setProperty("port.rooms", "45401");
        p.setProperty("port.chat", "45402");
        p.setProperty("port.files", Integer.toString(filesPort));
        p.setProperty("port.notes", "45404");
        p.setProperty("data.dir", "unused-by-the-client");
        p.setProperty("tls.protocol", "TLSv1.3");
        p.setProperty("tls.serverStore", "local/host.p12");
        p.setProperty("tls.clientTrustStore", "local/host-trust.p12");
        return p;
    }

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

    private static void waitUntil(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("not reached: " + what);
            }
            Thread.sleep(10);
        }
    }

    private static boolean safely(Callable<Boolean> check) {
        try {
            return check.call();
        } catch (Exception e) {
            return false;
        }
    }

    private FileRecord commitDirectly(String room, String name, byte[] content) throws Exception {
        String sha = FileTransferRules.toHex(FileTransferRules.newSha256().digest(content));
        RoomFileStore.StagedUpload u = store.beginUpload(room, name, content.length, sha);
        try (OutputStream out = u.openOutputStream()) {
            out.write(content);
        }
        u.verify();
        return store.commit(u);
    }

    /** The real room panel and files panel, wired exactly as StarterFrame wires them. */
    private final class Rig {
        final RoomClient roomClient = new RoomClient(clientConfig, 3_000, false);
        final RoomLifecyclePanel roomPanel;
        final SharedFilesPanel filesPanel;
        final SharedFilesRoomSync sync;

        Rig() throws Exception {
            roomPanel = onEdt(() -> new RoomLifecyclePanel(clientConfig, roomClient));
            filesPanel = onEdt(SharedFilesPanel::new);
            sync = new SharedFilesRoomSync(filesPanel, roomClient, clientConfig,
                    () -> roomPanel.isConnectedInUi() ? roomPanel.currentBinding() : Optional.empty(),
                    roomPanel::listedRooms);
            cleanups.add(() -> {
                filesPanel.dispose();
                try {
                    SwingUtilities.invokeAndWait(roomPanel::dispose);
                } catch (Exception ignored) {
                    // cleanup
                }
            });
        }

        void connect(String name) throws Exception {
            onEdt(() -> {
                roomPanel.hostField().setText("127.0.0.1");
                roomPanel.portField().setText(Integer.toString(roomServer.boundPort()));
                roomPanel.displayNameField().setText(name);
                return null;
            });
            roomPanel.connectAsync().get(10, TimeUnit.SECONDS).orElseThrow();
        }

        void join(String roomId) throws Exception {
            roomPanel.joinRoomAsync(roomId).get(10, TimeUnit.SECONDS).orElseThrow();
        }

        void sync() throws Exception {
            onEdt(() -> {
                sync.sync();
                return null;
            });
        }

        String title() throws Exception {
            return onEdt(filesPanel::titleText);
        }

        RoomBinding attached() throws Exception {
            return onEdt(filesPanel::attachedBinding);
        }
    }

    // ---------------------------------------------------------------------------------------------

    @Test
    void joiningAttachesWithTheRoomNameAndTheAdvertisedFilesPort() throws Exception {
        FileRecord existing = commitDirectly("netprog", "Lecture 07.pdf", "selector".getBytes(StandardCharsets.UTF_8));
        Rig rig = new Rig();
        rig.sync();
        assertEquals(0, rig.sync.attachCount(), "not connected: nothing to attach");
        assertEquals(0, rig.sync.detachCount(), "already detached: no redundant detach");

        rig.connect("Amal");
        rig.sync();
        assertEquals(0, rig.sync.attachCount(), "connected but outside all rooms");

        rig.join("netprog");
        rig.sync();
        assertEquals(1, rig.sync.attachCount());
        assertEquals(rig.roomClient.currentBinding().orElseThrow(), rig.attached());
        assertEquals("Shared files — Network Programming", rig.title());

        rig.filesPanel.refresh().get(15, TimeUnit.SECONDS);
        assertEquals(List.of(existing), onEdt(rig.filesPanel::listedFiles),
                "the file client used the HELLO-advertised files port of this server");

        for (int i = 0; i < 5; i++) {
            rig.sync();
        }
        assertEquals(1, rig.sync.attachCount(), "an unchanged room causes no attach churn");
        assertEquals(0, rig.sync.detachCount());
    }

    @Test
    void switchingRoomsReattachesWithTheNewBindingAndTitle() throws Exception {
        Rig rig = new Rig();
        rig.connect("Kasun");
        rig.join("netprog");
        rig.sync();
        RoomBinding first = rig.attached();

        rig.join("revision");
        rig.sync();
        RoomBinding second = rig.attached();
        assertEquals(2, rig.sync.attachCount());
        assertEquals("revision", second.roomId());
        assertTrue(second.revision() > first.revision());
        assertEquals("Shared files — Exam Revision", rig.title());

        Path source = Files.writeString(tempDir.resolve("checklist.txt"), "revise chapter 7");
        rig.filesPanel.startUpload(source).get(15, TimeUnit.SECONDS);
        assertEquals(1, store.committedCount("revision"), "uploads go to the room the student is in now");
        assertEquals(0, store.committedCount("netprog"));
    }

    @Test
    void leavingAndDisconnectingDetachTheTab() throws Exception {
        Rig rig = new Rig();
        rig.connect("Nimal");
        rig.join("workshop");
        rig.sync();
        assertEquals(1, rig.sync.attachCount());

        rig.roomPanel.leaveRoomAsync().get(10, TimeUnit.SECONDS);
        rig.sync();
        rig.sync();
        assertEquals(1, rig.sync.detachCount(), "exactly one detach, however often sync runs");
        assertNull(rig.attached());
        assertEquals("Shared files", rig.title());
        assertEquals("Join a room to see and share its files.", onEdt(rig.filesPanel::statusText));
        assertTrue(onEdt(rig.filesPanel::listedFiles).isEmpty(), "no files of the previous room remain visible");

        rig.join("netprog");
        rig.sync();
        assertEquals(2, rig.sync.attachCount(), "the same panel is reused after rejoining");

        rig.roomPanel.disconnectAsync().get(10, TimeUnit.SECONDS);
        rig.sync();
        assertEquals(2, rig.sync.detachCount());
        assertNull(rig.attached());
        assertFalse(onEdt(() -> rig.filesPanel.uploadButton().isEnabled()));
    }

    @Test
    void lostSessionDetachesOnceTheRoomPanelNoticesIt() throws Exception {
        Rig rig = new Rig();
        rig.connect("Sunil");
        rig.join("netprog");
        rig.sync();
        String sessionId = rig.roomClient.sessionInfo().orElseThrow().sessionId();

        roomServer.close(); // the host goes away; the room panel's next exchange observes the loss
        rig.roomPanel.refreshRoomsAsync();
        waitUntil(() -> safely(() -> !onEdt(rig.roomPanel::isConnectedInUi)), "room panel shows Disconnected");
        rig.sync();
        assertEquals(1, rig.sync.detachCount());
        assertNull(rig.attached());
        assertFalse(registry.findSession(sessionId).isPresent(), "server released the session");
    }

    @Test
    void aBindingWithoutALiveConnectionNeverAttaches() throws Exception {
        SharedFilesPanel files = onEdt(SharedFilesPanel::new);
        cleanups.add(files::dispose);
        RoomClient neverConnected = new RoomClient(clientConfig, 1_000, false);
        SharedFilesRoomSync sync = new SharedFilesRoomSync(files, neverConnected, clientConfig,
                () -> Optional.of(new RoomBinding("s-ghost", "netprog", 1L)), List::of);
        onEdt(() -> {
            sync.sync();
            sync.sync();
            return null;
        });
        assertEquals(0, sync.attachCount());
        assertEquals(0, sync.detachCount());
        assertNull(onEdt(files::attachedBinding));
    }

    @Test
    void starterFrameShowsOneSharedFilesTabFollowsTheRoomAndDisposesThePanel() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "StarterFrame is a JFrame and needs a display (as in RoomLifecyclePanelTest)");
        RoomClient roomClient = new RoomClient(clientConfig, 3_000, false);
        StarterFrame frame = onEdt(() -> new StarterFrame(clientConfig, "s13-test", roomClient));
        try {
            List<String> titles = onEdt(frame::tabTitles);
            assertEquals(1, titles.stream().filter("Shared Files"::equals).count(), "exactly one Shared Files tab: " + titles);
            SharedFilesPanel files = frame.sharedFilesPanel();
            assertEquals("Shared files", onEdt(files::titleText));

            RoomLifecyclePanel roomPanel = frame.roomLifecyclePanel();
            onEdt(() -> {
                roomPanel.hostField().setText("127.0.0.1");
                roomPanel.portField().setText(Integer.toString(roomServer.boundPort()));
                roomPanel.displayNameField().setText("Frame Student");
                return null;
            });
            roomPanel.connectAsync().get(10, TimeUnit.SECONDS).orElseThrow();
            roomPanel.joinRoomAsync("revision").get(10, TimeUnit.SECONDS).orElseThrow();
            waitUntil(() -> safely(() -> onEdt(files::attachedBinding) != null), "the existing 250 ms room sync attaches the tab");
            assertEquals("Shared files — Exam Revision", onEdt(files::titleText));
            assertEquals(1, onEdt(() -> frame.sharedFilesSync().attachCount()));

            roomPanel.joinRoomAsync("workshop").get(10, TimeUnit.SECONDS).orElseThrow();
            waitUntil(() -> safely(() -> "Shared files — Project Workshop".equals(onEdt(files::titleText))), "room switch follows");

            roomPanel.leaveRoomAsync().get(10, TimeUnit.SECONDS);
            waitUntil(() -> safely(() -> onEdt(files::attachedBinding) == null), "leaving detaches the tab");
            assertEquals(1, onEdt(() -> frame.sharedFilesSync().detachCount()));
            assertEquals(1, onEdt(frame::tabTitles).stream().filter("Shared Files"::equals).count(), "still one tab");

            SwingUtilities.invokeAndWait(frame::dispose);
            SwingUtilities.invokeAndWait(frame::dispose); // cleanup is idempotent
            assertTrue(files.awaitExecutorsTerminated(10, TimeUnit.SECONDS), "the files panel's threads stop with the window");
            assertTrue(files.refresh().isDone(), "a disposed panel does no more work");
        } finally {
            SwingUtilities.invokeAndWait(frame::dispose);
        }
    }
}
