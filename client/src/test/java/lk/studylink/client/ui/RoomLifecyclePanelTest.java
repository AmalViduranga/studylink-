package lk.studylink.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.server.chat.ChatServer;
import lk.studylink.server.rooms.RoomControlServer;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.RoomDefinition;
import lk.studylink.shared.model.SessionInfo;
import lk.studylink.shared.protocol.FrameCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Headless and real-socket loopback tests for {@link RoomLifecyclePanel} and {@link StarterFrame}
 * (Issue M1-06: Swing room lifecycle, EDT thread discipline, duplicate display name handling,
 * disconnect/reconnect, and window close cleanup).
 */
class RoomLifecyclePanelTest {

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void connectListRoomsJoinSwitchRejectedSwitchLeaveDisconnectAndReconnectLifecycle() throws Exception {
        StudyLinkConfig config = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry registry = new RoomSessionRegistry(config);

        try (RoomControlServer server = new RoomControlServer("127.0.0.1", 0, config, registry)) {
            server.start();
            RoomLifecyclePanel panel = createPanelOnEdt(config);

            try {
                // 1. Configure endpoint & display name on EDT, then connect
                SwingUtilities.invokeAndWait(() -> {
                    assertFalse(panel.isConnectedInUi());
                    assertEquals("Disconnected", panel.connectionStateText());
                    assertEquals("None", panel.sessionSummaryText());
                    assertEquals("None (outside all rooms)", panel.activeRoomText());
                    panel.hostField().setText("127.0.0.1");
                    panel.portField().setText(Integer.toString(server.boundPort()));
                    panel.displayNameField().setText("  Amal  ");
                });

                SessionInfo session1 = panel.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                assertEquals("Amal", session1.displayName());
                assertTrue(session1.sessionId().startsWith("s-"));
                assertTrue(panel.lastNetworkIoRanOffEdt(), "Socket I/O must run off the Swing EDT");
                assertTrue(panel.lastUiUpdateRanOnEdt(), "Swing UI state updates must run on the Swing EDT");

                SwingUtilities.invokeAndWait(() -> {
                    assertTrue(panel.isConnectedInUi());
                    assertEquals(Optional.of(session1), panel.currentSession());
                    assertEquals(Optional.empty(), panel.currentBinding());
                    assertEquals(config.rooms(), panel.listedRooms());
                    assertEquals("Connected (127.0.0.1:" + server.boundPort() + ")", panel.connectionStateText());
                    assertEquals("Amal [" + session1.sessionId() + "]", panel.sessionSummaryText());
                    assertEquals("None (outside all rooms)", panel.activeRoomText());
                    assertFalse(panel.connectButton().isEnabled());
                    assertTrue(panel.disconnectButton().isEnabled());
                    assertTrue(panel.joinSwitchButton().isEnabled());
                    assertFalse(panel.leaveButton().isEnabled());
                });

                // 2. Select "netprog" in JList and join
                SwingUtilities.invokeAndWait(() -> panel.roomList().setSelectedIndex(0));
                RoomBinding binding1 = panel.joinSelectedRoomAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                assertEquals(new RoomBinding(session1.sessionId(), "netprog", 1L), binding1);
                assertTrue(registry.isCurrent(binding1));
                assertTrue(panel.lastNetworkIoRanOffEdt());
                assertTrue(panel.lastUiUpdateRanOnEdt());

                SwingUtilities.invokeAndWait(() -> {
                    assertEquals(Optional.of(binding1), panel.currentBinding());
                    assertEquals("Network Programming (netprog) - Revision 1", panel.activeRoomText());
                    assertTrue(panel.leaveButton().isEnabled());
                });

                // 3. Switch to "revision" -> revision 2
                RoomBinding binding2 = panel.joinRoomAsync("revision").get(5, TimeUnit.SECONDS).orElseThrow();
                assertEquals(new RoomBinding(session1.sessionId(), "revision", 2L), binding2);
                assertFalse(registry.isCurrent(binding1));
                assertTrue(registry.isCurrent(binding2));

                SwingUtilities.invokeAndWait(() -> {
                    assertEquals(Optional.of(binding2), panel.currentBinding());
                    assertEquals("Exam Revision (revision) - Revision 2", panel.activeRoomText());
                    assertTrue(panel.leaveButton().isEnabled());
                });

                // 4. Rejected switch to unknown room preserves previous RoomBinding in UI
                Optional<RoomBinding> afterRejected =
                        panel.joinRoomAsync("unknown-room").get(5, TimeUnit.SECONDS);
                assertEquals(Optional.of(binding2), afterRejected);
                assertTrue(registry.isCurrent(binding2));

                SwingUtilities.invokeAndWait(() -> {
                    assertTrue(panel.isConnectedInUi());
                    assertEquals(Optional.of(binding2), panel.currentBinding());
                    assertEquals("Exam Revision (revision) - Revision 2", panel.activeRoomText());
                    assertTrue(panel.statusBannerText().contains("UNKNOWN_ROOM"));
                });

                // 5. Leave room -> session remains active, room binding cleared
                Optional<String> leftRoomId = panel.leaveRoomAsync().get(5, TimeUnit.SECONDS);
                assertEquals(Optional.of("revision"), leftRoomId);
                assertFalse(registry.isCurrent(binding2));

                SwingUtilities.invokeAndWait(() -> {
                    assertTrue(panel.isConnectedInUi());
                    assertEquals(Optional.of(session1), panel.currentSession());
                    assertEquals(Optional.empty(), panel.currentBinding());
                    assertEquals("None (outside all rooms)", panel.activeRoomText());
                    assertFalse(panel.leaveButton().isEnabled());
                });

                // 6. Disconnect -> releases session and display name, resets UI for reconnect
                panel.disconnectAsync().get(5, TimeUnit.SECONDS);
                assertTrue(server.awaitSessionClosed(session1.sessionId(), 2, TimeUnit.SECONDS));

                SwingUtilities.invokeAndWait(() -> {
                    assertFalse(panel.isConnectedInUi());
                    assertEquals(Optional.empty(), panel.currentSession());
                    assertEquals(Optional.empty(), panel.currentBinding());
                    assertEquals(List.of(), panel.listedRooms());
                    assertEquals("Disconnected", panel.connectionStateText());
                    assertEquals("None", panel.sessionSummaryText());
                    assertEquals("None (outside all rooms)", panel.activeRoomText());
                    assertTrue(panel.connectButton().isEnabled());
                    assertFalse(panel.disconnectButton().isEnabled());
                });

                // 7. Reconnect on the same panel with the same display name -> fresh sessionId
                SessionInfo session2 = panel.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                assertNotEquals(session1.sessionId(), session2.sessionId());
                assertEquals("Amal", session2.displayName());
                assertTrue(panel.isConnectedInUi());
            } finally {
                panel.dispose();
            }
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void duplicateCaseEquivalentNameRejectedAndRetrySucceedsAfterFirstClientDisconnects() throws Exception {
        StudyLinkConfig config = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry registry = new RoomSessionRegistry(config);

        try (RoomControlServer server = new RoomControlServer("127.0.0.1", 0, config, registry)) {
            server.start();
            RoomLifecyclePanel client1Panel = createPanelOnEdt(config);
            RoomLifecyclePanel client2Panel = createPanelOnEdt(config);

            try {
                SwingUtilities.invokeAndWait(() -> {
                    client1Panel.hostField().setText("127.0.0.1");
                    client1Panel.portField().setText(Integer.toString(server.boundPort()));
                    client1Panel.displayNameField().setText("Amal");

                    client2Panel.hostField().setText("127.0.0.1");
                    client2Panel.portField().setText(Integer.toString(server.boundPort()));
                    client2Panel.displayNameField().setText("amal");
                });

                // Client 1 connects as "Amal" and joins "netprog"
                SessionInfo session1 = client1Panel.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                RoomBinding binding1 = client1Panel.joinRoomAsync("netprog").get(5, TimeUnit.SECONDS).orElseThrow();
                assertEquals("netprog", binding1.roomId());

                // Client 2 attempts case-equivalent duplicate name "amal" -> rejected with NAME_IN_USE
                Optional<SessionInfo> duplicateResult = client2Panel.connectAsync().get(5, TimeUnit.SECONDS);
                assertEquals(Optional.empty(), duplicateResult);

                SwingUtilities.invokeAndWait(() -> {
                    assertFalse(client2Panel.isConnectedInUi());
                    assertEquals(Optional.empty(), client2Panel.currentSession());
                    assertEquals("Disconnected", client2Panel.connectionStateText());
                    assertTrue(
                            client2Panel.statusBannerText().contains("NAME_IN_USE"),
                            "Expected NAME_IN_USE in status banner, got: " + client2Panel.statusBannerText()
                    );
                    assertTrue(client2Panel.connectButton().isEnabled(), "Connect button must stay enabled for retry");
                    assertTrue(client2Panel.displayNameField().isEnabled());
                });

                // Client 1 disconnects, releasing "Amal"
                client1Panel.disconnectAsync().get(5, TimeUnit.SECONDS);
                assertTrue(server.awaitSessionClosed(session1.sessionId(), 2, TimeUnit.SECONDS));

                // Client 2 retries connecting as "amal" without changing fields -> succeeds!
                SessionInfo session2 = client2Panel.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                assertNotEquals(session1.sessionId(), session2.sessionId());
                assertEquals("amal", session2.displayName());

                RoomBinding binding2 = client2Panel.joinRoomAsync("workshop").get(5, TimeUnit.SECONDS).orElseThrow();
                assertEquals(new RoomBinding(session2.sessionId(), "workshop", 1L), binding2);

                SwingUtilities.invokeAndWait(() -> {
                    assertTrue(client2Panel.isConnectedInUi());
                    assertEquals("Project Workshop (workshop) - Revision 1", client2Panel.activeRoomText());
                });
            } finally {
                client1Panel.dispose();
                client2Panel.dispose();
            }
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void invalidInputsUnreachableServerAndUnexpectedDisconnectAreHandledCleanlyOnEdt() throws Exception {
        StudyLinkConfig config = StudyLinkConfig.srsDefaults();
        RoomLifecyclePanel panel = createPanelOnEdt(config);

        try {
            // 1. Invalid port text
            SwingUtilities.invokeAndWait(() -> {
                panel.hostField().setText("127.0.0.1");
                panel.portField().setText("99999");
                panel.displayNameField().setText("Amal");
            });
            assertEquals(Optional.empty(), panel.connectAsync().get(3, TimeUnit.SECONDS));
            SwingUtilities.invokeAndWait(() -> {
                assertFalse(panel.isConnectedInUi());
                assertTrue(panel.statusBannerText().contains("between 1 and 65535"));
                assertTrue(panel.connectButton().isEnabled());
            });

            // 2. Unreachable server port
            int unusedPort;
            try (ServerSocket probe = new ServerSocket(0)) {
                unusedPort = probe.getLocalPort();
            }
            int targetUnusedPort = unusedPort;
            SwingUtilities.invokeAndWait(() -> panel.portField().setText(Integer.toString(targetUnusedPort)));
            assertEquals(Optional.empty(), panel.connectAsync().get(5, TimeUnit.SECONDS));
            SwingUtilities.invokeAndWait(() -> {
                assertFalse(panel.isConnectedInUi());
                assertTrue(panel.statusBannerText().contains("Connection failed"));
                assertTrue(panel.connectButton().isEnabled());
            });

            // 3. Connect to real server, then close server and verify panel transitions to disconnected state
            RoomSessionRegistry registry = new RoomSessionRegistry(config);
            SessionInfo session;
            try (RoomControlServer server = new RoomControlServer("127.0.0.1", 0, config, registry)) {
                server.start();
                SwingUtilities.invokeAndWait(
                        () -> panel.portField().setText(Integer.toString(server.boundPort()))
                );
                session = panel.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                panel.joinRoomAsync("netprog").get(5, TimeUnit.SECONDS);
                assertTrue(panel.isConnectedInUi());
                assertNotEquals("", session.sessionId());
            }

            // Next room operation against closed server transitions UI cleanly back to disconnected state
            List<RoomDefinition> afterServerClose = panel.refreshRoomsAsync().get(5, TimeUnit.SECONDS);
            assertEquals(List.of(), afterServerClose);
            SwingUtilities.invokeAndWait(() -> {
                assertFalse(panel.isConnectedInUi());
                assertEquals(Optional.empty(), panel.currentSession());
                assertEquals(Optional.empty(), panel.currentBinding());
                assertEquals("Disconnected", panel.connectionStateText());
                assertTrue(panel.connectButton().isEnabled());
            });
        } finally {
            panel.dispose();
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void windowCloseOrPanelDisposeReleasesActiveServerSession() throws Exception {
        StudyLinkConfig config = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry registry = new RoomSessionRegistry(config);

        try (RoomControlServer server = new RoomControlServer("127.0.0.1", 0, config, registry)) {
            server.start();

            if (!GraphicsEnvironment.isHeadless()) {
                AtomicReference<StarterFrame> frameRef = new AtomicReference<>();
                SwingUtilities.invokeAndWait(
                        () -> frameRef.set(new StarterFrame(config, "unit-test"))
                );
                StarterFrame frame = frameRef.get();
                try {
                    RoomLifecyclePanel panel = frame.roomLifecyclePanel();
                    SwingUtilities.invokeAndWait(() -> {
                        panel.hostField().setText("127.0.0.1");
                        panel.portField().setText(Integer.toString(server.boundPort()));
                        panel.displayNameField().setText("WindowStudent");
                    });
                    SessionInfo session = panel.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                    panel.joinRoomAsync("netprog").get(5, TimeUnit.SECONDS);
                    assertTrue(registry.findSession(session.sessionId()).isPresent());

                    // Disposing the window must close RoomClient and release the session on the server
                    SwingUtilities.invokeAndWait(frame::dispose);
                    assertTrue(
                            server.awaitSessionClosed(session.sessionId(), 2, TimeUnit.SECONDS),
                            "Closing StarterFrame must release the active session on the server"
                    );
                } finally {
                    SwingUtilities.invokeAndWait(frame::dispose);
                }
            } else {
                RoomLifecyclePanel panel = createPanelOnEdt(config);
                SwingUtilities.invokeAndWait(() -> {
                    panel.hostField().setText("127.0.0.1");
                    panel.portField().setText(Integer.toString(server.boundPort()));
                    panel.displayNameField().setText("HeadlessStudent");
                });
                SessionInfo session = panel.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                panel.dispose();
                assertTrue(server.awaitSessionClosed(session.sessionId(), 2, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void disposingWindowDuringPendingHelloReturnsPromptlyOnEdtClosesPeerSocketAndCompletesPendingConnect()
            throws Exception {
        StudyLinkConfig config = StudyLinkConfig.srsDefaults();
        CountDownLatch helloReceivedByPeer = new CountDownLatch(1);
        CountDownLatch peerObservedSocketClosure = new CountDownLatch(1);
        CountDownLatch releasePeerHold = new CountDownLatch(1);

        try (ServerSocket delayedPeer = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))) {
            Thread peerThread = Thread.ofVirtual().start(() -> {
                try (Socket accepted = delayedPeer.accept();
                        InputStream in = accepted.getInputStream()) {
                    JsonObject helloReq = FrameCodec.readFrame(in);
                    assertNotNull(helloReq);
                    helloReceivedByPeer.countDown();

                    // Hold the HELLO reply and wait until the client closes the socket during disposal
                    try {
                        JsonObject next = FrameCodec.readFrame(in);
                        if (next == null) {
                            peerObservedSocketClosure.countDown();
                        }
                    } catch (IOException expectedOnSocketClose) {
                        peerObservedSocketClosure.countDown();
                    }
                    releasePeerHold.await(5, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            });

            AtomicReference<StarterFrame> frameRef = new AtomicReference<>();
            AtomicReference<RoomLifecyclePanel> panelRef = new AtomicReference<>();
            boolean hasDisplay = !GraphicsEnvironment.isHeadless();

            SwingUtilities.invokeAndWait(() -> {
                if (hasDisplay) {
                    StarterFrame frame = new StarterFrame(config, "pending-hello-dispose-test");
                    frameRef.set(frame);
                    panelRef.set(frame.roomLifecyclePanel());
                } else {
                    panelRef.set(new RoomLifecyclePanel(config));
                }
                RoomLifecyclePanel panel = panelRef.get();
                panel.hostField().setText("127.0.0.1");
                panel.portField().setText(Integer.toString(delayedPeer.getLocalPort()));
                panel.displayNameField().setText("Amal");
            });

            RoomLifecyclePanel panel = panelRef.get();
            try {
                CompletableFuture<Optional<SessionInfo>> pendingConnect = panel.connectAsync();
                assertTrue(helloReceivedByPeer.await(3, TimeUnit.SECONDS), "Peer must receive HELLO frame");

                CountDownLatch followUpEdtRan = new CountDownLatch(1);
                AtomicLong edtDisposeElapsedMs = new AtomicLong(-1L);
                long startNanos = System.nanoTime();

                // Queue disposal on the EDT followed immediately by a second EDT event while HELLO reply is still held
                SwingUtilities.invokeLater(() -> {
                    long t0 = System.nanoTime();
                    if (hasDisplay) {
                        frameRef.get().dispose();
                        frameRef.get().dispose(); // verify idempotence
                    } else {
                        panel.dispose();
                        panel.dispose(); // verify idempotence
                    }
                    edtDisposeElapsedMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0));
                });
                SwingUtilities.invokeLater(followUpEdtRan::countDown);

                boolean edtUnblocked = followUpEdtRan.await(2_500, TimeUnit.MILLISECONDS);
                long totalEdtTurnaroundMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                System.out.printf(
                        "[M1-06 Pending-HELLO Dispose Observation] edtDisposeElapsedMs=%d, totalEdtTurnaroundMs=%d%n",
                        edtDisposeElapsedMs.get(),
                        totalEdtTurnaroundMs
                );

                assertTrue(
                        edtUnblocked && edtDisposeElapsedMs.get() >= 0L && totalEdtTurnaroundMs < 300L,
                        "Disposing window/panel on EDT during pending HELLO blocked EDT for "
                                + edtDisposeElapsedMs.get() + " ms (turnaround " + totalEdtTurnaroundMs + " ms)"
                );

                // Peer must observe socket closure while HELLO reply is still held
                assertTrue(
                        peerObservedSocketClosure.await(2, TimeUnit.SECONDS),
                        "Peer must observe socket closure triggered off the EDT"
                );

                // Pending connect operation must finish cleanly with Optional.empty()
                assertEquals(Optional.empty(), pendingConnect.get(2, TimeUnit.SECONDS));
                assertTrue(panel.lastNetworkIoRanOffEdt(), "RoomClient.close() must not run on the Swing EDT");

                SwingUtilities.invokeAndWait(() -> {
                    assertFalse(panel.isConnectedInUi(), "Late callbacks must not restore connected UI state");
                    assertEquals(Optional.empty(), panel.currentSession());
                    assertEquals(Optional.empty(), panel.currentBinding());
                    assertFalse(panel.connectButton().isEnabled(), "Disposed panel controls must remain disabled");
                });
            } finally {
                releasePeerHold.countDown();
                if (hasDisplay && frameRef.get() != null) {
                    SwingUtilities.invokeAndWait(frameRef.get()::dispose);
                } else {
                    panel.dispose();
                }
                peerThread.join(2_000);
            }
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void disposingWindowDuringHostnameResolutionReturnsPromptlyOnEdtEstablishesNoSessionAndAllowsImmediateSameNameConnect()
            throws Exception {
        StudyLinkConfig config = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry registry = new RoomSessionRegistry(config);
        CountDownLatch resolutionStarted = new CountDownLatch(1);
        CountDownLatch releaseResolution = new CountDownLatch(1);

        try (RoomControlServer server = new RoomControlServer("127.0.0.1", 0, config, registry)) {
            server.start();

            RoomClient delayedResolverClient = new RoomClient(config);
            delayedResolverClient.setHostResolver(host -> {
                resolutionStarted.countDown();
                while (true) {
                    try {
                        if (!releaseResolution.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("Timed out waiting for hostname resolution release");
                        }
                        break;
                    } catch (InterruptedException e) {
                        // Wait deterministically until the test explicitly releases hostname resolution
                    }
                }
                return InetAddress.getByName("127.0.0.1");
            });

            AtomicReference<StarterFrame> frameRef = new AtomicReference<>();
            AtomicReference<RoomLifecyclePanel> panelRef = new AtomicReference<>();
            boolean hasDisplay = !GraphicsEnvironment.isHeadless();

            SwingUtilities.invokeAndWait(() -> {
                if (hasDisplay) {
                    StarterFrame frame = new StarterFrame(
                            config,
                            "delayed-dns-dispose-test",
                            delayedResolverClient
                    );
                    frameRef.set(frame);
                    panelRef.set(frame.roomLifecyclePanel());
                } else {
                    panelRef.set(new RoomLifecyclePanel(config, delayedResolverClient));
                }
                RoomLifecyclePanel panel = panelRef.get();
                panel.hostField().setText("studylink-host.local");
                panel.portField().setText(Integer.toString(server.boundPort()));
                panel.displayNameField().setText("Amal");
            });

            RoomLifecyclePanel disposedPanel = panelRef.get();
            RoomLifecyclePanel freshPanel = createPanelOnEdt(config);

            try {
                CompletableFuture<Optional<SessionInfo>> pendingConnect = disposedPanel.connectAsync();
                assertTrue(
                        resolutionStarted.await(3, TimeUnit.SECONDS),
                        "Background worker must enter hostname resolution"
                );

                // Dispose on the EDT while hostname resolution is still held, and verify a follow-up EDT event runs
                CountDownLatch followUpEdtRan = new CountDownLatch(1);
                AtomicLong edtDisposeElapsedMs = new AtomicLong(-1L);
                long startNanos = System.nanoTime();

                SwingUtilities.invokeLater(() -> {
                    long t0 = System.nanoTime();
                    if (hasDisplay) {
                        frameRef.get().dispose();
                    } else {
                        disposedPanel.dispose();
                    }
                    edtDisposeElapsedMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0));
                });
                SwingUtilities.invokeLater(followUpEdtRan::countDown);

                assertTrue(
                        followUpEdtRan.await(300, TimeUnit.MILLISECONDS),
                        "Follow-up EDT event must run promptly while hostname resolution is held"
                );
                long turnaroundMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                assertTrue(
                        edtDisposeElapsedMs.get() >= 0L && turnaroundMs < 300L,
                        "EDT disposal took too long: " + edtDisposeElapsedMs.get() + " ms"
                );

                // Now release hostname resolution after disposal has completed
                releaseResolution.countDown();

                // Pending future must finish with Optional.empty() without establishing a server session
                assertEquals(Optional.empty(), pendingConnect.get(3, TimeUnit.SECONDS));
                assertFalse(
                        delayedResolverClient.isConnected(),
                        "Disposed RoomClient must not hold an open socket or heartbeat"
                );
                assertEquals(
                        0,
                        server.activeConnectionCount(),
                        "Server must have zero active connections from the disposed client"
                );

                // A fresh client must immediately succeed in connecting with the same display name "Amal"
                SwingUtilities.invokeAndWait(() -> {
                    freshPanel.hostField().setText("127.0.0.1");
                    freshPanel.portField().setText(Integer.toString(server.boundPort()));
                    freshPanel.displayNameField().setText("Amal");
                });
                SessionInfo freshSession = freshPanel.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                assertEquals("Amal", freshSession.displayName());
                assertTrue(freshSession.sessionId().startsWith("s-"));
                assertTrue(freshPanel.isConnectedInUi());
            } finally {
                releaseResolution.countDown();
                freshPanel.dispose();
                if (hasDisplay && frameRef.get() != null) {
                    SwingUtilities.invokeAndWait(frameRef.get()::dispose);
                } else {
                    disposedPanel.dispose();
                }
            }
        }
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void roomAndChatPanelsCoordinateHelloPortHandoffJoinSwitchRejectedSwitchLeaveDisconnectReconnectAndDispose()
            throws Exception {
        StudyLinkConfig clientInitialConfig = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry registry = new RoomSessionRegistry(clientInitialConfig);

        try (ChatServer chatServer = new ChatServer("127.0.0.1", 0, clientInitialConfig, registry)) {
            chatServer.start();
            int actualChatPort = chatServer.boundPort();
            assertNotEquals(
                    clientInitialConfig.chatPort(),
                    actualChatPort,
                    "Ephemeral ChatServer port must differ from default 45402 so HELLO port handoff is exercised"
            );

            StudyLinkConfig serverConfig = configWithChatPort(clientInitialConfig, actualChatPort);
            try (RoomControlServer roomServer = new RoomControlServer("127.0.0.1", 0, serverConfig, registry)) {
                roomServer.start();

                AtomicReference<ChatPanel> amalChatRef = new AtomicReference<>();
                AtomicReference<RoomLifecyclePanel> amalRoomRef = new AtomicReference<>();
                AtomicReference<ChatPanel> kasunChatRef = new AtomicReference<>();
                AtomicReference<RoomLifecyclePanel> kasunRoomRef = new AtomicReference<>();

                SwingUtilities.invokeAndWait(() -> {
                    ChatPanel amalChat = new ChatPanel(clientInitialConfig);
                    RoomLifecyclePanel amalRoom = new RoomLifecyclePanel(
                            clientInitialConfig,
                            new RoomClient(clientInitialConfig),
                            amalChat
                    );
                    amalRoom.hostField().setText("127.0.0.1");
                    amalRoom.portField().setText(Integer.toString(roomServer.boundPort()));
                    amalRoom.displayNameField().setText("Amal");
                    amalChatRef.set(amalChat);
                    amalRoomRef.set(amalRoom);

                    ChatPanel kasunChat = new ChatPanel(clientInitialConfig);
                    RoomLifecyclePanel kasunRoom = new RoomLifecyclePanel(
                            clientInitialConfig,
                            new RoomClient(clientInitialConfig),
                            kasunChat
                    );
                    kasunRoom.hostField().setText("127.0.0.1");
                    kasunRoom.portField().setText(Integer.toString(roomServer.boundPort()));
                    kasunRoom.displayNameField().setText("Kasun");
                    kasunChatRef.set(kasunChat);
                    kasunRoomRef.set(kasunRoom);
                });

                ChatPanel amalChat = amalChatRef.get();
                RoomLifecyclePanel amalRoom = amalRoomRef.get();
                ChatPanel kasunChat = kasunChatRef.get();
                RoomLifecyclePanel kasunRoom = kasunRoomRef.get();

                try {
                    // 1. Connect both panels: HELLO must update each ChatClient's endpoint to actualChatPort
                    SessionInfo amalSession1 = amalRoom.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                    SessionInfo kasunSession1 = kasunRoom.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                    assertEquals(actualChatPort, amalChat.chatClient().port());
                    assertEquals(actualChatPort, kasunChat.chatClient().port());
                    assertFalse(amalChat.isSubscribed());
                    assertFalse(kasunChat.isSubscribed());

                    // 2. Both join "netprog" (rev 1) -> ChatPanels automatically subscribe and receive messages
                    RoomBinding amalNetprog =
                            amalRoom.joinRoomAsync("netprog").get(5, TimeUnit.SECONDS).orElseThrow();
                    RoomBinding kasunNetprog =
                            kasunRoom.joinRoomAsync("netprog").get(5, TimeUnit.SECONDS).orElseThrow();
                    assertEquals(new RoomBinding(amalSession1.sessionId(), "netprog", 1L), amalNetprog);
                    assertEquals(new RoomBinding(kasunSession1.sessionId(), "netprog", 1L), kasunNetprog);
                    assertTrue(awaitCondition(amalChat::isSubscribed, 3_000));
                    assertTrue(awaitCondition(kasunChat::isSubscribed, 3_000));

                    sendChatOnEdt(amalChat, "msg1-before-rejected-switch");
                    assertTrue(awaitTranscriptContains(amalChat, "Amal: msg1-before-rejected-switch", 3_000));
                    assertTrue(awaitTranscriptContains(kasunChat, "Amal: msg1-before-rejected-switch", 3_000));

                    // 3. Rejected switch to "unknown-room" must leave Amal's existing "netprog" chat subscription usable
                    Optional<RoomBinding> afterRejected =
                            amalRoom.joinRoomAsync("unknown-room").get(5, TimeUnit.SECONDS);
                    assertEquals(Optional.of(amalNetprog), afterRejected);
                    assertTrue(amalChat.isSubscribed(), "Rejected room switch must not unsubscribe active room chat");
                    assertEquals(amalNetprog, amalChat.activeBinding());

                    sendChatOnEdt(amalChat, "msg2-after-rejected-switch");
                    assertTrue(awaitTranscriptContains(amalChat, "Amal: msg2-after-rejected-switch", 3_000));
                    assertTrue(awaitTranscriptContains(kasunChat, "Amal: msg2-after-rejected-switch", 3_000));

                    // 4. Kasun switches to "revision" (rev 2) -> clears netprog transcript and isolates rooms
                    RoomBinding kasunRevision =
                            kasunRoom.joinRoomAsync("revision").get(5, TimeUnit.SECONDS).orElseThrow();
                    assertEquals(new RoomBinding(kasunSession1.sessionId(), "revision", 2L), kasunRevision);
                    assertTrue(awaitCondition(
                            () -> kasunChat.isSubscribed()
                                    && kasunRevision.equals(kasunChat.activeBinding()),
                            3_000
                    ));
                    SwingUtilities.invokeAndWait(
                            () -> assertEquals("", kasunChat.transcriptText(), "Room switch must clear prior transcript")
                    );

                    sendChatOnEdt(amalChat, "msg3-only-netprog");
                    assertTrue(awaitTranscriptContains(amalChat, "Amal: msg3-only-netprog", 3_000));
                    sendChatOnEdt(kasunChat, "msg4-only-revision");
                    assertTrue(awaitTranscriptContains(kasunChat, "Kasun: msg4-only-revision", 3_000));

                    SwingUtilities.invokeAndWait(() -> {
                        assertFalse(
                                kasunChat.transcriptText().contains("msg3-only-netprog"),
                                "Kasun in revision must not receive netprog messages after switch"
                        );
                        assertFalse(
                                amalChat.transcriptText().contains("msg4-only-revision"),
                                "Amal in netprog must not receive revision messages"
                        );
                    });

                    // 5. Amal leaves room -> ChatPanel unsubscribes and disables controls
                    assertEquals(
                            Optional.of("netprog"),
                            amalRoom.leaveRoomAsync().get(5, TimeUnit.SECONDS)
                    );
                    assertTrue(awaitCondition(() -> !amalChat.isSubscribed(), 3_000));
                    SwingUtilities.invokeAndWait(() -> {
                        assertEquals(null, amalChat.activeBinding());
                        assertFalse(amalChat.sendButton().isEnabled());
                    });

                    // 6. Amal disconnects, reconnects, and joins "revision" -> ChatPanel re-subscribes and chats with Kasun
                    amalRoom.disconnectAsync().get(5, TimeUnit.SECONDS);
                    assertFalse(amalChat.isSubscribed());

                    SessionInfo amalSession2 = amalRoom.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                    assertNotEquals(amalSession1.sessionId(), amalSession2.sessionId());
                    RoomBinding amalRevision =
                            amalRoom.joinRoomAsync("revision").get(5, TimeUnit.SECONDS).orElseThrow();
                    assertTrue(awaitCondition(
                            () -> amalChat.isSubscribed()
                                    && amalRevision.equals(amalChat.activeBinding()),
                            3_000
                    ));

                    sendChatOnEdt(amalChat, "msg5-reconnected-in-revision");
                    assertTrue(awaitTranscriptContains(amalChat, "Amal: msg5-reconnected-in-revision", 3_000));
                    assertTrue(awaitTranscriptContains(kasunChat, "Amal: msg5-reconnected-in-revision", 3_000));
                } finally {
                    amalRoom.dispose();
                    kasunRoom.dispose();
                    assertTrue(awaitCondition(() -> !amalChat.isSubscribed() && !kasunChat.isSubscribed(), 3_000));
                }
            }
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void switchingRoomsDuringPendingChatHostnameLookupDoesNotStallEdtAndSubscribesLatestRoom()
            throws Exception {
        StudyLinkConfig baseConfig = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry registry = new RoomSessionRegistry(baseConfig);

        try (ChatServer chatServer = new ChatServer("127.0.0.1", 0, baseConfig, registry)) {
            chatServer.start();
            StudyLinkConfig serverConfig = configWithChatPort(baseConfig, chatServer.boundPort());

            try (RoomControlServer roomServer = new RoomControlServer("127.0.0.1", 0, serverConfig, registry)) {
                roomServer.start();

                CountDownLatch firstLookupStarted = new CountDownLatch(1);
                CountDownLatch releaseFirstLookup = new CountDownLatch(1);
                CountDownLatch firstLookupReturned = new CountDownLatch(1);
                AtomicLong lookupCallCount = new AtomicLong(0L);

                AtomicReference<ChatPanel> chatPanelRef = new AtomicReference<>();
                AtomicReference<RoomLifecyclePanel> roomPanelRef = new AtomicReference<>();

                SwingUtilities.invokeAndWait(() -> {
                    ChatPanel chatPanel = new ChatPanel(serverConfig);
                    RoomLifecyclePanel roomPanel = new RoomLifecyclePanel(
                            serverConfig,
                            new RoomClient(serverConfig),
                            chatPanel
                    );
                    roomPanel.hostField().setText("127.0.0.1");
                    roomPanel.portField().setText(Integer.toString(roomServer.boundPort()));
                    roomPanel.displayNameField().setText("Amal");
                    chatPanelRef.set(chatPanel);
                    roomPanelRef.set(roomPanel);
                });

                ChatPanel chatPanel = chatPanelRef.get();
                RoomLifecyclePanel roomPanel = roomPanelRef.get();

                chatPanel.chatClient().setHostResolver(host -> {
                    long callIndex = lookupCallCount.incrementAndGet();
                    if (callIndex == 1L) {
                        firstLookupStarted.countDown();
                        while (true) {
                            try {
                                if (!releaseFirstLookup.await(5, TimeUnit.SECONDS)) {
                                    throw new IOException("Timed out waiting to release first chat hostname lookup");
                                }
                                break;
                            } catch (InterruptedException ignored) {
                                // Wait deterministically until test releases first lookup
                            }
                        }
                        InetAddress resolved = InetAddress.getByName("127.0.0.1");
                        firstLookupReturned.countDown();
                        return resolved;
                    }
                    // Hold subsequent lookup on the same latch so both are pending while we verify EDT responsiveness
                    while (true) {
                        try {
                            if (!releaseFirstLookup.await(5, TimeUnit.SECONDS)) {
                                throw new IOException("Timed out waiting to release chat hostname lookup");
                            }
                            break;
                        } catch (InterruptedException ignored) {
                        }
                    }
                    return InetAddress.getByName("127.0.0.1");
                });

                try {
                    SessionInfo session = roomPanel.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();

                    // 1. Join "netprog" (rev 1): chat subscription attempt 1 enters hostResolver and blocks
                    RoomBinding netprogBinding =
                            roomPanel.joinRoomAsync("netprog").get(5, TimeUnit.SECONDS).orElseThrow();
                    assertEquals(new RoomBinding(session.sessionId(), "netprog", 1L), netprogBinding);
                    assertTrue(
                            firstLookupStarted.await(3, TimeUnit.SECONDS),
                            "First chat subscription must enter hostname resolution"
                    );

                    // 2. While the first chat hostname lookup is still held, switch to "revision" (rev 2)
                    long switchStartNanos = System.nanoTime();
                    RoomBinding revisionBinding =
                            roomPanel.joinRoomAsync("revision").get(3, TimeUnit.SECONDS).orElseThrow();
                    assertEquals(new RoomBinding(session.sessionId(), "revision", 2L), revisionBinding);

                    // Prove a follow-up Swing EDT event runs promptly BEFORE releasing the held chat lookup
                    CountDownLatch followUpEdtRan = new CountDownLatch(1);
                    AtomicLong edtProbeElapsedMs = new AtomicLong(-1L);
                    long probeStartNanos = System.nanoTime();
                    SwingUtilities.invokeLater(() -> {
                        edtProbeElapsedMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - probeStartNanos));
                        followUpEdtRan.countDown();
                    });

                    assertTrue(
                            followUpEdtRan.await(300, TimeUnit.MILLISECONDS),
                            "Follow-up EDT event must run promptly while first chat hostname lookup is held"
                    );
                    long totalSwitchAndEdtMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - switchStartNanos);
                    assertEquals(
                            1L,
                            releaseFirstLookup.getCount(),
                            "First chat hostname lookup must still be held when follow-up EDT event runs"
                    );
                    System.out.printf(
                            "[M1+M5 Chat DNS-Hold EDT Observation] edtProbeElapsedMs=%d, totalSwitchAndEdtMs=%d%n",
                            edtProbeElapsedMs.get(),
                            totalSwitchAndEdtMs
                    );

                    // 3. Now release the held chat lookup and verify "revision" (rev 2) gets the active subscription
                    releaseFirstLookup.countDown();
                    assertTrue(firstLookupReturned.await(3, TimeUnit.SECONDS));

                    assertTrue(
                            awaitCondition(
                                    () -> chatPanel.isSubscribed()
                                            && revisionBinding.equals(chatPanel.activeBinding())
                                            && revisionBinding.equals(chatPanel.chatClient().currentBinding()),
                                    3_000
                            ),
                            "Latest room ('revision', rev 2) must own the chat subscription after lookup release"
                    );

                    SwingUtilities.invokeAndWait(() -> {
                        assertEquals("Exam Revision (revision)", chatPanel.roomTitleText());
                        assertEquals("Connected to Exam Revision", chatPanel.statusText());
                        assertTrue(chatPanel.messageField().isEnabled());
                    });

                    sendChatOnEdt(chatPanel, "latest-room-revision-message");
                    assertTrue(awaitTranscriptContains(chatPanel, "Amal: latest-room-revision-message", 3_000));
                } finally {
                    releaseFirstLookup.countDown();
                    roomPanel.dispose();
                }
            }
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void chatHostnameResolutionFailureClosesAttemptResourcesShowsReadableErrorKeepsRoomControlUsableAndAllowsRecovery()
            throws Exception {
        StudyLinkConfig baseConfig = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry registry = new RoomSessionRegistry(baseConfig);

        try (ChatServer chatServer = new ChatServer("127.0.0.1", 0, baseConfig, registry)) {
            chatServer.start();
            StudyLinkConfig serverConfig = configWithChatPort(baseConfig, chatServer.boundPort());

            try (RoomControlServer roomServer = new RoomControlServer("127.0.0.1", 0, serverConfig, registry)) {
                roomServer.start();

                AtomicReference<ChatPanel> chatPanelRef = new AtomicReference<>();
                AtomicReference<RoomLifecyclePanel> roomPanelRef = new AtomicReference<>();

                SwingUtilities.invokeAndWait(() -> {
                    ChatPanel chatPanel = new ChatPanel(serverConfig);
                    RoomLifecyclePanel roomPanel = new RoomLifecyclePanel(
                            serverConfig,
                            new RoomClient(serverConfig),
                            chatPanel
                    );
                    roomPanel.hostField().setText("127.0.0.1");
                    roomPanel.portField().setText(Integer.toString(roomServer.boundPort()));
                    roomPanel.displayNameField().setText("Amal");
                    chatPanelRef.set(chatPanel);
                    roomPanelRef.set(roomPanel);
                });

                ChatPanel chatPanel = chatPanelRef.get();
                RoomLifecyclePanel roomPanel = roomPanelRef.get();

                // Fail chat hostname lookup by returning null (produces an unresolved InetSocketAddress for SocketChannel.connect)
                AtomicBoolean failChatLookup = new AtomicBoolean(true);
                chatPanel.chatClient().setHostResolver(host -> {
                    if (failChatLookup.get()) {
                        return null;
                    }
                    return InetAddress.getByName("127.0.0.1");
                });

                try {
                    SessionInfo session = roomPanel.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();

                    // 1. Join "netprog" while chat hostname lookup fails
                    RoomBinding netprogBinding =
                            roomPanel.joinRoomAsync("netprog").get(5, TimeUnit.SECONDS).orElseThrow();
                    assertEquals(new RoomBinding(session.sessionId(), "netprog", 1L), netprogBinding);

                    // Wait for ChatPanel to transition from "Connecting..." to readable error state
                    assertTrue(
                            awaitCondition(
                                    () -> {
                                        AtomicReference<String> status = new AtomicReference<>("");
                                        try {
                                            SwingUtilities.invokeAndWait(() -> status.set(chatPanel.statusText()));
                                        } catch (Exception ignored) {
                                        }
                                        return status.get().startsWith("Failed to subscribe (CONNECTION_FAILED):");
                                    },
                                    3_000
                            ),
                            "ChatPanel must report a readable CONNECTION_FAILED status instead of staying at Connecting"
                    );

                    assertTrue(
                            chatPanel.chatClient().lastFailedAttemptResourcesClosed(),
                            "SocketChannel and Selector opened for the failed attempt must be closed"
                    );
                    assertEquals(0, chatPanel.chatClient().pendingAttemptCount());
                    assertFalse(chatPanel.isSubscribed());
                    assertFalse(chatPanel.chatClient().isConnected());

                    SwingUtilities.invokeAndWait(() -> {
                        assertTrue(
                                chatPanel.statusText().contains("Unable to resolve chat host"),
                                "Expected readable hostname resolution error, got: " + chatPanel.statusText()
                        );
                        chatPanel.messageField().setText("attempt-while-unsubscribed");
                        assertFalse(chatPanel.sendButton().isEnabled(), "Send button must remain disabled on failure");
                        assertFalse(chatPanel.messageField().isEnabled(), "Message field must remain disabled on failure");
                    });

                    // 2. Room-control session must remain connected and usable after chat lookup failure
                    List<RoomDefinition> refreshedRooms =
                            roomPanel.refreshRoomsAsync().get(5, TimeUnit.SECONDS);
                    assertEquals(3, refreshedRooms.size());
                    assertTrue(roomPanel.isConnectedInUi());

                    // 3. Restore valid chat hostname resolution and verify a subsequent subscription succeeds
                    failChatLookup.set(false);
                    RoomBinding revisionBinding =
                            roomPanel.joinRoomAsync("revision").get(5, TimeUnit.SECONDS).orElseThrow();
                    assertEquals(new RoomBinding(session.sessionId(), "revision", 2L), revisionBinding);

                    assertTrue(
                            awaitCondition(
                                    () -> chatPanel.isSubscribed()
                                            && revisionBinding.equals(chatPanel.activeBinding()),
                                    3_000
                            ),
                            "Subsequent valid chat subscription must succeed after earlier DNS failure"
                    );

                    SwingUtilities.invokeAndWait(() -> {
                        assertEquals("Exam Revision (revision)", chatPanel.roomTitleText());
                        assertEquals("Connected to Exam Revision", chatPanel.statusText());
                        assertTrue(chatPanel.messageField().isEnabled());
                        chatPanel.messageField().setText("ready-to-send");
                        assertTrue(chatPanel.sendButton().isEnabled());
                    });

                    sendChatOnEdt(chatPanel, "recovered-chat-after-dns-failure");
                    assertTrue(awaitTranscriptContains(chatPanel, "Amal: recovered-chat-after-dns-failure", 3_000));
                } finally {
                    roomPanel.dispose();
                }
            }
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void clickingSendInNetprogPausedBeforeTransportSelectAndReleasedAfterSwitchToRevisionNeverLeaksToRevision()
            throws Exception {
        StudyLinkConfig baseConfig = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry registry = new RoomSessionRegistry(baseConfig);

        try (ChatServer chatServer = new ChatServer("127.0.0.1", 0, baseConfig, registry)) {
            chatServer.start();
            StudyLinkConfig serverConfig = configWithChatPort(baseConfig, chatServer.boundPort());

            try (RoomControlServer roomServer = new RoomControlServer("127.0.0.1", 0, serverConfig, registry)) {
                roomServer.start();

                AtomicReference<ChatPanel> amalChatRef = new AtomicReference<>();
                AtomicReference<RoomLifecyclePanel> amalRoomRef = new AtomicReference<>();
                AtomicReference<ChatPanel> priyaChatRef = new AtomicReference<>();
                AtomicReference<RoomLifecyclePanel> priyaRoomRef = new AtomicReference<>();

                SwingUtilities.invokeAndWait(() -> {
                    ChatPanel amalChat = new ChatPanel(serverConfig);
                    RoomLifecyclePanel amalRoom = new RoomLifecyclePanel(
                            serverConfig,
                            new RoomClient(serverConfig),
                            amalChat
                    );
                    amalRoom.hostField().setText("127.0.0.1");
                    amalRoom.portField().setText(Integer.toString(roomServer.boundPort()));
                    amalRoom.displayNameField().setText("Amal");
                    amalChatRef.set(amalChat);
                    amalRoomRef.set(amalRoom);

                    ChatPanel priyaChat = new ChatPanel(serverConfig);
                    RoomLifecyclePanel priyaRoom = new RoomLifecyclePanel(
                            serverConfig,
                            new RoomClient(serverConfig),
                            priyaChat
                    );
                    priyaRoom.hostField().setText("127.0.0.1");
                    priyaRoom.portField().setText(Integer.toString(roomServer.boundPort()));
                    priyaRoom.displayNameField().setText("Priya");
                    priyaChatRef.set(priyaChat);
                    priyaRoomRef.set(priyaRoom);
                });

                ChatPanel amalChat = amalChatRef.get();
                RoomLifecyclePanel amalRoom = amalRoomRef.get();
                ChatPanel priyaChat = priyaChatRef.get();
                RoomLifecyclePanel priyaRoom = priyaRoomRef.get();

                CountDownLatch sendWorkerPausedBeforeTransport = new CountDownLatch(1);
                CountDownLatch releasePausedSendWorker = new CountDownLatch(1);
                CountDownLatch pausedSendWorkerResumed = new CountDownLatch(1);

                try {
                    SessionInfo amalSession = amalRoom.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                    SessionInfo priyaSession = priyaRoom.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();

                    // 1. Amal joins "netprog" (rev 1); Priya joins "revision" (rev 1) as the revision observer
                    RoomBinding amalNetprog =
                            amalRoom.joinRoomAsync("netprog").get(5, TimeUnit.SECONDS).orElseThrow();
                    RoomBinding priyaRevision =
                            priyaRoom.joinRoomAsync("revision").get(5, TimeUnit.SECONDS).orElseThrow();
                    assertEquals(new RoomBinding(amalSession.sessionId(), "netprog", 1L), amalNetprog);
                    assertEquals(new RoomBinding(priyaSession.sessionId(), "revision", 1L), priyaRevision);
                    assertTrue(awaitCondition(amalChat::isSubscribed, 3_000));
                    assertTrue(awaitCondition(priyaChat::isSubscribed, 3_000));

                    // 2. Install deterministic hook pausing Amal's send worker right before it selects the transport
                    AtomicBoolean pauseFirstSend = new AtomicBoolean(true);
                    amalChat.chatClient().setBeforeSelectSendTransportTestHook(() -> {
                        if (pauseFirstSend.compareAndSet(true, false)) {
                            sendWorkerPausedBeforeTransport.countDown();
                            while (true) {
                                try {
                                    if (!releasePausedSendWorker.await(5, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException("Timed out waiting to release paused send worker");
                                    }
                                    break;
                                } catch (InterruptedException ignored) {
                                }
                            }
                            pausedSendWorkerResumed.countDown();
                        }
                    });

                    // Click Send in "netprog" and wait until the send worker is paused before transport selection
                    String staleNetprogText = "stale-netprog-text-must-not-leak-to-revision";
                    sendChatOnEdt(amalChat, staleNetprogText);
                    assertTrue(
                            sendWorkerPausedBeforeTransport.await(3, TimeUnit.SECONDS),
                            "Send worker must pause before selecting transport"
                    );

                    // 3. Switch Amal from "netprog" (rev 1) to "revision" (rev 2) and wait for new subscription
                    RoomBinding amalRevision =
                            amalRoom.joinRoomAsync("revision").get(5, TimeUnit.SECONDS).orElseThrow();
                    assertEquals(new RoomBinding(amalSession.sessionId(), "revision", 2L), amalRevision);
                    assertTrue(
                            awaitCondition(
                                    () -> amalChat.isSubscribed()
                                            && amalRevision.equals(amalChat.activeBinding())
                                            && amalRevision.equals(amalChat.chatClient().currentBinding()),
                                    3_000
                            ),
                            "Amal must be subscribed to 'revision' (rev 2) before releasing the paused netprog send"
                    );

                    // 4. Release the paused netprog send worker, then send a fresh revision message
                    amalChat.chatClient().setBeforeSelectSendTransportTestHook(null);
                    releasePausedSendWorker.countDown();
                    assertTrue(pausedSendWorkerResumed.await(3, TimeUnit.SECONDS));

                    String freshRevisionText = "fresh-revision-message-after-switch";
                    sendChatOnEdt(amalChat, freshRevisionText);

                    assertTrue(
                            awaitTranscriptContains(priyaChat, "Amal: " + freshRevisionText, 3_000),
                            "Revision observer Priya must receive the fresh revision message"
                    );
                    assertTrue(
                            awaitTranscriptContains(amalChat, "Amal: " + freshRevisionText, 3_000),
                            "Amal in revision must receive her fresh revision message echo"
                    );

                    AtomicReference<String> priyaTranscriptRef = new AtomicReference<>("");
                    AtomicReference<String> amalTranscriptRef = new AtomicReference<>("");
                    SwingUtilities.invokeAndWait(() -> {
                        priyaTranscriptRef.set(priyaChat.transcriptText().trim());
                        amalTranscriptRef.set(amalChat.transcriptText().trim());
                    });

                    System.out.printf(
                            "[M1+M5 Switch-During-Send Observation] priyaRevisionTranscript=\"%s\" | amalRevisionTranscript=\"%s\"%n",
                            priyaTranscriptRef.get().replace("\n", " || "),
                            amalTranscriptRef.get().replace("\n", " || ")
                    );

                    assertFalse(
                            priyaTranscriptRef.get().contains(staleNetprogText),
                            "Revision observer Priya must never receive the superseded netprog text, got: "
                                    + priyaTranscriptRef.get()
                    );
                    assertFalse(
                            amalTranscriptRef.get().contains(staleNetprogText),
                            "Amal's revision transcript must never receive the superseded netprog text, got: "
                                    + amalTranscriptRef.get()
                    );
                } finally {
                    releasePausedSendWorker.countDown();
                    amalRoom.dispose();
                    priyaRoom.dispose();
                }
            }
        }
    }

    private static void sendChatOnEdt(ChatPanel chatPanel, String text) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            chatPanel.messageField().setText(text);
            chatPanel.sendButton().doClick();
        });
    }

    private static boolean awaitTranscriptContains(ChatPanel chatPanel, String expectedToken, long timeoutMs)
            throws Exception {
        return awaitCondition(() -> {
            AtomicReference<String> transcript = new AtomicReference<>("");
            try {
                SwingUtilities.invokeAndWait(() -> transcript.set(chatPanel.transcriptText()));
            } catch (Exception ignored) {
            }
            return transcript.get().contains(expectedToken);
        }, timeoutMs);
    }

    private static boolean awaitCondition(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20L);
        }
        return condition.getAsBoolean();
    }

    private static StudyLinkConfig configWithChatPort(StudyLinkConfig base, int chatPort) {
        return new StudyLinkConfig(
                base.serverId(),
                base.serverHost(),
                base.networkInterface(),
                base.discoveryPort(),
                base.roomsPort(),
                chatPort,
                base.filesPort(),
                base.notesPort(),
                base.dataDir(),
                base.tlsProtocol(),
                base.tlsServerStore(),
                base.tlsClientTrustStore(),
                base.rooms(),
                base.maxFrameBytes(),
                base.maxUdpBytes(),
                base.maxChatTextBytes(),
                base.maxNoteTextBytes(),
                base.maxFileSizeBytes(),
                base.fileWorkerThreads(),
                base.fileQueueCapacity(),
                base.maxSlowClientQueueBytes(),
                base.maxInboxNotesPerRoom(),
                base.maxFilesPerRoom(),
                base.discoveryTimeoutMs(),
                base.heartbeatIntervalMs(),
                base.presenceExpiryMs(),
                base.presenceHideMs(),
                base.controlPingIntervalMs(),
                base.controlSessionExpiryMs()
        );
    }

    private static RoomLifecyclePanel createPanelOnEdt(StudyLinkConfig config) throws Exception {
        AtomicReference<RoomLifecyclePanel> ref = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> ref.set(new RoomLifecyclePanel(config)));
        return ref.get();
    }
}
