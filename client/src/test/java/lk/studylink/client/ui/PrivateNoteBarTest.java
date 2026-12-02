package lk.studylink.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.awt.Dialog;
import java.awt.GraphicsEnvironment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import javax.net.ssl.SSLContext;
import javax.swing.SwingUtilities;
import lk.studylink.client.notes.ClientTestTlsMaterial;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.server.notes.HostInbox;
import lk.studylink.server.notes.HostNote;
import lk.studylink.server.notes.PrivateNoteServer;
import lk.studylink.server.notes.ServerTlsContexts;
import lk.studylink.server.rooms.RoomControlServer;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Member 4 Milestone 4: the "Private note to host…" strip with the real room-control server, the real
 * {@link RoomClient} and the real TLS 1.3 {@link PrivateNoteServer} sharing one registry. The last test
 * opens the real {@link StarterFrame} and needs a display.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PrivateNoteBarTest {

    private static final String MARKER = "TANGERINE-OCTOPUS-4410";

    @TempDir
    static Path tlsDir;

    private static ClientTestTlsMaterial.Identity host;
    private static ClientTestTlsMaterial.Identity rogue;
    private static SSLContext serverContext;

    private RoomSessionRegistry registry;
    private HostInbox inbox;
    private PrivateNoteServer notesServer;
    private RoomControlServer roomsServer;
    private StudyLinkConfig config;
    private final List<Runnable> cleanups = new ArrayList<>();

    @BeforeAll
    static void generateMaterial() throws Exception {
        host = ClientTestTlsMaterial.create(tlsDir, "host", ClientTestTlsMaterial.SAN_LOOPBACK);
        rogue = ClientTestTlsMaterial.create(tlsDir, "rogue", ClientTestTlsMaterial.SAN_LOOPBACK);
        serverContext = ServerTlsContexts.create(host.keyStore(), host.keyStorePassword().toCharArray(), "TLSv1.3");
    }

    @BeforeEach
    void startServers() throws Exception {
        StudyLinkConfig bootstrap = ClientTestTlsMaterial.config(Map.of());
        registry = new RoomSessionRegistry(bootstrap);
        inbox = new HostInbox(bootstrap.maxInboxNotesPerRoom());
        notesServer = new PrivateNoteServer("127.0.0.1", 0, bootstrap, registry, inbox, serverContext);
        notesServer.start();
        // HELLO advertises the configured notes port, so point it at the ephemeral port actually bound.
        config = configTrusting(host);
        roomsServer = new RoomControlServer("127.0.0.1", 0, config, registry);
        roomsServer.start();
    }

    @AfterEach
    void stopServers() throws Exception {
        for (int i = cleanups.size() - 1; i >= 0; i--) {
            cleanups.get(i).run();
        }
        roomsServer.close();
        notesServer.close();
    }

    // ---------------------------------------------------------------------------------------------
    // Room following
    // ---------------------------------------------------------------------------------------------

    @Test
    void buttonAndPanelFollowJoinSwitchLeaveAndDisconnect() throws Exception {
        Rig rig = rig(config, host.trustEnv());
        rig.sync();
        assertFalse(onEdt(() -> rig.bar.openButton().isEnabled()), "not connected: disabled");
        assertEquals(PrivateNoteBar.BUTTON_LABEL, onEdt(() -> rig.bar.openButton().getText()));
        assertEquals(0, onEdt(rig.bar::attachCount));

        rig.roomClient.connect("127.0.0.1", roomsServer.boundPort(), "Amal");
        rig.sync();
        assertFalse(onEdt(() -> rig.bar.openButton().isEnabled()), "connected but not in a room: disabled");

        rig.roomClient.join("netprog");
        rig.sync();
        assertTrue(onEdt(() -> rig.bar.openButton().isEnabled()));
        assertEquals(1, onEdt(rig.bar::attachCount));
        assertTrue(onEdt(rig.panel::headerText).endsWith("Room: Network Programming"), onEdt(rig.panel::headerText));
        assertEquals("127.0.0.1", onEdt(() -> rig.bar.lastClient().host()), "the room connection's exact host");
        assertEquals(notesServer.boundPort(), onEdt(() -> rig.bar.lastClient().port()), "the port advertised in HELLO");
        assertEquals(rig.roomClient.currentBinding().orElseThrow(), onEdt(rig.panel::attachedBinding));

        rig.sync();
        assertEquals(1, onEdt(rig.bar::attachCount), "an unchanged binding does nothing");

        rig.roomClient.join("revision");
        rig.sync();
        assertEquals(2, onEdt(rig.bar::attachCount));
        assertTrue(onEdt(rig.panel::headerText).endsWith("Room: Exam Revision"));

        rig.roomClient.leave();
        rig.sync();
        assertFalse(onEdt(() -> rig.bar.openButton().isEnabled()), "left the room: disabled");
        assertEquals(1, onEdt(rig.bar::detachCount));
        assertFalse(onEdt(rig.panel::isAttached));

        rig.roomClient.join("workshop");
        rig.sync();
        assertEquals(3, onEdt(rig.bar::attachCount));

        rig.roomClient.close();
        rig.sync();
        assertFalse(onEdt(() -> rig.bar.openButton().isEnabled()), "disconnected: disabled");
        assertEquals(2, onEdt(rig.bar::detachCount));
        assertNull(onEdt(rig.bar::lastClient));
    }

    // ---------------------------------------------------------------------------------------------
    // Real TLS submissions through the panel
    // ---------------------------------------------------------------------------------------------

    @Test
    void sendDeliversOverRealTlsAndStoresTheNoteInTheHostInbox() throws Exception {
        Rig rig = rig(config, host.trustEnv());
        rig.roomClient.connect("127.0.0.1", roomsServer.boundPort(), "Kasun");
        rig.roomClient.join("netprog");
        rig.sync();

        String text = "Could you go over question 4 again? ස 😀 " + MARKER;
        rig.type(text);
        rig.clickSendAndWait();

        String result = onEdt(rig.panel::resultText);
        assertTrue(result.startsWith("Delivered to the host from Network Programming · receipt n-"), result);
        assertFalse(result.contains(MARKER), "the receipt line never repeats the note");
        assertEquals("", onEdt(() -> rig.panel.textArea().getText()), "the delivered draft is cleared");
        assertEquals("studylink-notes-ui-submit", onEdt(rig.panel::lastSubmitThread).getName(),
                "submitted on the panel's background thread, not the EDT");

        assertEquals(1, inbox.size());
        HostNote stored = inbox.list("netprog").stream().findFirst()
                .flatMap(summary -> inbox.read(summary.noteId())).orElseThrow();
        assertEquals(text, stored.text());
        assertTrue(result.contains(stored.noteId()), "the receipt shows the host's note ID");
    }

    @Test
    void aNoteFromTheOldRoomIsNeverSentWithTheNewRoomsBinding() throws Exception {
        Rig rig = rig(config, host.trustEnv());
        rig.roomClient.connect("127.0.0.1", roomsServer.boundPort(), "Nimal");
        rig.roomClient.join("netprog");
        rig.sync();
        rig.type("written while in netprog");

        rig.roomClient.join("revision"); // the timer has not ticked yet: the panel still shows netprog
        rig.clickSendAndWait();
        String result = onEdt(rig.panel::resultText);
        assertTrue(result.startsWith("Not delivered from Network Programming: You have left or switched rooms"), result);
        assertEquals(0, inbox.size(), "nothing was sent with the new room's binding");
        assertEquals("written while in netprog", onEdt(() -> rig.panel.textArea().getText()));

        rig.sync(); // the timer ticks: the panel moves to revision, nothing is submitted automatically
        assertTrue(onEdt(rig.panel::headerText).endsWith("Room: Exam Revision"));
        Thread.sleep(200);
        assertEquals(0, inbox.size());

        rig.clickSendAndWait(); // an explicit click under the new header
        assertTrue(onEdt(rig.panel::resultText).startsWith("Delivered to the host from Exam Revision"));
        assertEquals(1, inbox.size("revision"));
        assertEquals(0, inbox.size("netprog"));
    }

    @Test
    void untrustedHostCertificateIsReportedAndTheNoteIsKeptForRetry() throws Exception {
        // The student trusts only the rogue certificate; the real host presents its own.
        Rig rig = rig(configTrusting(rogue), rogue.trustEnv());
        rig.roomClient.connect("127.0.0.1", roomsServer.boundPort(), "Dilani");
        rig.roomClient.join("workshop");
        rig.sync();
        rig.type("should never leave this computer");
        rig.clickSendAndWait();

        String result = onEdt(rig.panel::resultText);
        assertTrue(result.startsWith("Not delivered from Project Workshop: "), result);
        assertEquals(PrivateNotePanel.RETRY_LABEL, onEdt(() -> rig.panel.sendButton().getText()));
        assertNotNull(onEdt(rig.panel::keptNote));
        assertEquals(0, inbox.size());
    }

    @Test
    void unavailableNotesServiceIsReportedGracefully() throws Exception {
        Rig rig = rig(config, host.trustEnv());
        rig.roomClient.connect("127.0.0.1", roomsServer.boundPort(), "Ruwan");
        rig.roomClient.join("netprog");
        rig.sync();
        notesServer.close(); // HELLO still advertises the port, but nothing listens there

        rig.type("is anyone there?");
        rig.clickSendAndWait();
        String result = onEdt(rig.panel::resultText);
        assertTrue(result.startsWith("Not delivered from Network Programming: Private notes are not available"), result);
        assertEquals(PrivateNotePanel.RETRY_LABEL, onEdt(() -> rig.panel.sendButton().getText()));
        assertTrue(onEdt(() -> rig.panel.sendButton().isEnabled()));
    }

    @Test
    void missingTruststorePasswordMakesNotesUnavailableWithoutPlaintext() throws Exception {
        Rig rig = rig(config, name -> null);
        rig.roomClient.connect("127.0.0.1", roomsServer.boundPort(), "Sachini");
        rig.roomClient.join("revision");
        rig.sync();
        rig.type("needs a truststore");
        rig.clickSendAndWait();

        String result = onEdt(rig.panel::resultText);
        assertTrue(result.startsWith("Not delivered from Exam Revision: "), result);
        assertTrue(result.contains("STUDYLINK_TRUSTSTORE_PASSWORD"), result);
        assertEquals(PrivateNotePanel.RETRY_LABEL, onEdt(() -> rig.panel.sendButton().getText()));
        assertEquals(0, inbox.size());
    }

    @Test
    void disposeStopsThePanelAndDisablesTheButton() throws Exception {
        Rig rig = rig(config, host.trustEnv());
        rig.roomClient.connect("127.0.0.1", roomsServer.boundPort(), "Tharindu");
        rig.roomClient.join("netprog");
        rig.sync();
        onEdt(() -> {
            rig.bar.dispose();
            rig.bar.dispose(); // idempotent
            rig.bar.sync();    // no effect after dispose
            rig.bar.openDialog();
            return null;
        });
        assertTrue(onEdt(rig.panel::isDisposed));
        assertFalse(onEdt(() -> rig.bar.openButton().isEnabled()));
        assertNull(onEdt(rig.bar::dialog), "no dialog is created after dispose");
    }

    // ---------------------------------------------------------------------------------------------
    // The real window (needs a display)
    // ---------------------------------------------------------------------------------------------

    @Test
    void starterFrameShowsTheButtonOpensOneModelessDialogAndKeepsNotesOutOfChat() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "StarterFrame and JDialog need a display (as in RoomLifecyclePanelTest)");
        RoomClient roomClient = new RoomClient(config, 3_000, false);
        StarterFrame frame = onEdt(() -> new StarterFrame(config, "m4-test", roomClient));
        try {
            PrivateNoteBar bar = frame.privateNoteBar();
            assertNotNull(bar);
            assertSame(frame, onEdt(() -> SwingUtilities.getWindowAncestor(bar)), "the strip is part of the main window");
            assertFalse(onEdt(() -> bar.openButton().isEnabled()));

            RoomLifecyclePanel roomPanel = frame.roomLifecyclePanel();
            onEdt(() -> {
                roomPanel.hostField().setText("127.0.0.1");
                roomPanel.portField().setText(Integer.toString(roomsServer.boundPort()));
                roomPanel.displayNameField().setText("Frame Student");
                return null;
            });
            roomPanel.connectAsync().get(10, TimeUnit.SECONDS).orElseThrow();
            roomPanel.joinRoomAsync("revision").get(10, TimeUnit.SECONDS).orElseThrow();
            waitUntil(() -> safely(() -> onEdt(() -> bar.openButton().isEnabled())), "the existing 250 ms timer enables it");
            assertTrue(onEdt(bar.panel()::headerText).endsWith("Room: Exam Revision"));

            onEdt(() -> {
                bar.openButton().doClick();
                return null;
            });
            PrivateNoteDialog dialog = onEdt(bar::dialog);
            assertNotNull(dialog);
            assertTrue(onEdt(dialog::isVisible));
            assertEquals(Dialog.ModalityType.MODELESS, onEdt(dialog::getModalityType), "the main window stays usable");
            assertSame(frame, onEdt(dialog::getOwner));

            // Close hides it and keeps the draft; reopening reuses the same dialog.
            onEdt(() -> {
                bar.panel().textArea().setText("private draft " + MARKER);
                dialog.setVisible(false);
                bar.openButton().doClick();
                return null;
            });
            assertSame(dialog, onEdt(bar::dialog));
            assertTrue(onEdt(dialog::isVisible));
            assertEquals("private draft " + MARKER, onEdt(() -> bar.panel().textArea().getText()));

            // A send attempt (the frame reads the real environment, so it may fail) never reaches the chat.
            onEdt(() -> {
                bar.panel().sendButton().doClick();
                return null;
            });
            waitUntil(() -> safely(() -> !onEdt(bar.panel()::isInFlight)
                    && !onEdt(bar.panel()::resultText).isEmpty()), "the attempt finishes");
            assertFalse(onEdt(() -> frame.chatPanel().transcriptText()).contains(MARKER), "never in the public chat");
            assertFalse(onEdt(bar.panel()::resultText).contains(MARKER));
            assertFalse(onEdt(frame::getTitle).contains(MARKER));

            roomPanel.leaveRoomAsync().get(10, TimeUnit.SECONDS);
            waitUntil(() -> safely(() -> !onEdt(() -> bar.openButton().isEnabled())), "leaving disables it");
            assertFalse(onEdt(bar.panel()::isAttached));

            SwingUtilities.invokeAndWait(frame::dispose);
            assertTrue(onEdt(bar.panel()::isDisposed), "closing the window disposes the panel");
            assertFalse(onEdt(dialog::isDisplayable), "and the dialog");
        } finally {
            SwingUtilities.invokeAndWait(frame::dispose);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private StudyLinkConfig configTrusting(ClientTestTlsMaterial.Identity identity) throws Exception {
        return ClientTestTlsMaterial.config(Map.of(
                "port.notes", Integer.toString(notesServer.boundPort()),
                "tls.clientTrustStore", identity.trustStore().toAbsolutePath().toString()));
    }

    /** A real room client and the strip, wired as StarterFrame wires them (binding shown while connected). */
    private Rig rig(StudyLinkConfig clientConfig, Function<String, String> env) throws Exception {
        RoomClient roomClient = new RoomClient(clientConfig, 3_000, false);
        PrivateNotePanel panel = onEdt(() -> new PrivateNotePanel(clientConfig.maxNoteTextBytes()));
        PrivateNoteBar bar = onEdt(() -> new PrivateNoteBar(roomClient, clientConfig,
                () -> roomClient.isConnected() ? roomClient.currentBinding() : Optional.empty(),
                clientConfig::rooms, env, panel));
        Rig rig = new Rig(roomClient, bar, panel);
        cleanups.add(() -> {
            try {
                SwingUtilities.invokeAndWait(bar::dispose);
            } catch (Exception ignored) {
                // best effort
            }
            roomClient.close();
        });
        return rig;
    }

    private record Rig(RoomClient roomClient, PrivateNoteBar bar, PrivateNotePanel panel) {
        void sync() throws Exception {
            onEdt(() -> {
                bar.sync();
                return null;
            });
        }

        void type(String text) throws Exception {
            onEdt(() -> {
                panel.textArea().setText(text);
                return null;
            });
        }

        void clickSendAndWait() throws Exception {
            onEdt(() -> {
                panel.sendButton().doClick();
                return null;
            });
            waitUntil(() -> safely(() -> !onEdt(panel::isInFlight)), "the submission finishes");
        }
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
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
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
}
