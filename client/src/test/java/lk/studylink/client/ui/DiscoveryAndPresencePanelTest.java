package lk.studylink.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.awt.GraphicsEnvironment;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;
import lk.studylink.client.discovery.DiscoveryClient;
import lk.studylink.client.discovery.PresenceClient;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.server.discovery.DiscoveryServer;
import lk.studylink.server.rooms.RoomControlServer;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.ConfigLoader;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.Endpoint;
import lk.studylink.shared.model.PresenceEntry;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.SessionInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class DiscoveryAndPresencePanelTest {

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void manualFallbackValidationAndCallbackWorkOnEdt() throws Exception {
        StudyLinkConfig config = StudyLinkConfig.srsDefaults();
        AtomicReference<Endpoint> selected = new AtomicReference<>();
        DiscoveryConnectionPanel panel = new DiscoveryConnectionPanel(
                config,
                new DiscoveryClient(config.discoveryPort(), 200L),
                selected::set
        );

        try {
            SwingUtilities.invokeAndWait(() -> {
                panel.manualHostField().setText("");
                assertFalse(panel.applyManualEndpoint());
                assertTrue(panel.statusText().contains("Connection failed"));

                panel.manualHostField().setText("192.168.1.50");
                panel.manualPortField().setText("99999");
                assertFalse(panel.applyManualEndpoint());
                assertTrue(panel.statusText().contains("Connection failed"));

                panel.manualPortField().setText("45401");
                assertTrue(panel.applyManualEndpoint());
                assertEquals(new Endpoint("192.168.1.50", 45401), selected.get());
            });
        } finally {
            panel.dispose();
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void findServersTimeoutShowsNoneFoundAndKeepsManualEntryUsable() throws Exception {
        StudyLinkConfig config = StudyLinkConfig.srsDefaults();
        AtomicReference<Endpoint> selected = new AtomicReference<>();
        try (DatagramSocket silentSocket = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            DiscoveryConnectionPanel panel = new DiscoveryConnectionPanel(
                    config,
                    new DiscoveryClient(silentSocket.getLocalPort(), 120L),
                    selected::set
            );
            try {
                List<Endpoint> found = panel.findServersAsync().get(4, TimeUnit.SECONDS);
                assertTrue(found.isEmpty());
                SwingUtilities.invokeAndWait(() -> {
                    assertEquals("None found - enter address manually", panel.statusText());
                    assertTrue(panel.manualHostField().isEnabled());
                    assertTrue(panel.manualPortField().isEnabled());
                    assertTrue(panel.useManualButton().isEnabled());
                });
            } finally {
                panel.dispose();
            }
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void presenceRosterPanelAttachesAndDetachesCleanly() throws Exception {
        StudyLinkConfig config = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry roomRegistry = new RoomSessionRegistry(config);
        SessionInfo amal = roomRegistry.registerSession("Amal");
        RoomBinding binding = roomRegistry.joinRoom(amal.sessionId(), "netprog");

        try (DiscoveryServer server = new DiscoveryServer(0, "srv-ui", 45401, roomRegistry, roomRegistry::findSession, 10_000L)) {
            server.start();
            PresenceRosterPanel rosterPanel = new PresenceRosterPanel(new PresenceClient(80L, 2_000L));
            try {
                SwingUtilities.invokeAndWait(() ->
                        rosterPanel.attachRoom(new Endpoint("127.0.0.1", server.boundPort()), binding)
                );

                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                int count = 0;
                while (System.nanoTime() < deadline) {
                    int[] holder = new int[1];
                    SwingUtilities.invokeAndWait(() -> holder[0] = rosterPanel.memberList().getModel().getSize());
                    count = holder[0];
                    if (count == 1) {
                        break;
                    }
                    Thread.sleep(30);
                }
                assertEquals(1, count);

                SwingUtilities.invokeAndWait(() -> {
                    assertEquals(
                            new PresenceEntry("Amal"),
                            rosterPanel.memberList().getModel().getElementAt(0)
                    );
                    rosterPanel.detachRoom();
                    assertEquals(0, rosterPanel.memberList().getModel().getSize());
                    assertEquals("Outside all rooms", rosterPanel.statusText());
                    assertFalse(rosterPanel.pauseResumeButton().isEnabled());
                });
            } finally {
                rosterPanel.dispose();
            }
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void pauseResumeToggleUpdatesStatusAndRestartsHeartbeats() throws Exception {
        StudyLinkConfig config = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry roomRegistry = new RoomSessionRegistry(config);
        SessionInfo amal = roomRegistry.registerSession("Amal");
        RoomBinding binding = roomRegistry.joinRoom(amal.sessionId(), "netprog");

        try (DiscoveryServer server = new DiscoveryServer(0, "srv-toggle", 45401, roomRegistry, roomRegistry::findSession, 10_000L)) {
            server.start();
            PresenceClient presenceClient = new PresenceClient(60L, 2_000L);
            PresenceRosterPanel rosterPanel = new PresenceRosterPanel(presenceClient);
            try {
                SwingUtilities.invokeAndWait(() -> {
                    assertFalse(rosterPanel.pauseResumeButton().isEnabled());
                    rosterPanel.attachRoom(new Endpoint("127.0.0.1", server.boundPort()), binding);
                    assertTrue(rosterPanel.pauseResumeButton().isEnabled());
                    assertEquals("Pause Presence", rosterPanel.pauseResumeButton().getText());
                });

                // Wait until running
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (System.nanoTime() < deadline && !presenceClient.isRunning()) {
                    Thread.sleep(20);
                }
                assertTrue(presenceClient.isRunning());

                // Pause via button
                SwingUtilities.invokeAndWait(() -> rosterPanel.pauseResumeButton().doClick());
                SwingUtilities.invokeAndWait(() -> {
                    assertTrue(rosterPanel.isPaused());
                    assertEquals("Resume Presence", rosterPanel.pauseResumeButton().getText());
                    assertEquals("Presence paused (demo)", rosterPanel.statusText());
                });

                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (System.nanoTime() < deadline && presenceClient.isRunning()) {
                    Thread.sleep(20);
                }
                assertFalse(presenceClient.isRunning());

                // Resume via button
                SwingUtilities.invokeAndWait(() -> rosterPanel.pauseResumeButton().doClick());
                SwingUtilities.invokeAndWait(() -> {
                    assertFalse(rosterPanel.isPaused());
                    assertEquals("Pause Presence", rosterPanel.pauseResumeButton().getText());
                });

                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (System.nanoTime() < deadline && !presenceClient.isRunning()) {
                    Thread.sleep(20);
                }
                assertTrue(presenceClient.isRunning());
            } finally {
                rosterPanel.dispose();
            }
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void resolvePresenceEndpointUsesActiveRoomControlSessionAndAdvertisedUdpPort() throws Exception {
        StudyLinkConfig base = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry registry = new RoomSessionRegistry(base);
        try (DiscoveryServer discoveryServer = new DiscoveryServer(
                0, "srv-ep", 45401, registry, registry::findSession, 10_000L
        )) {
            discoveryServer.start();
            StudyLinkConfig serverConfig = configWithDiscoveryPort(discoveryServer.boundPort());
            try (RoomControlServer roomServer = new RoomControlServer("127.0.0.1", 0, serverConfig, registry);
                 RoomClient roomClient = new RoomClient(base, 3_000, false)) {
                roomServer.start();
                assertEquals(Optional.empty(), StarterFrame.resolvePresenceEndpoint(roomClient, base));

                roomClient.connect("127.0.0.1", roomServer.boundPort(), "Amal");
                assertEquals(
                        Optional.of(new Endpoint("127.0.0.1", discoveryServer.boundPort())),
                        StarterFrame.resolvePresenceEndpoint(roomClient, base)
                );

                roomClient.close();
                assertEquals(Optional.empty(), StarterFrame.resolvePresenceEndpoint(roomClient, base));
            }
        }
    }

    @Test
    @Timeout(value = 25, unit = TimeUnit.SECONDS)
    void applyingManualEndpointWhileConnectedKeepsPresenceOnActiveHostAndWorksAfterDisconnect() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "StarterFrame requires a desktop display");
        StudyLinkConfig base = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry registryA = new RoomSessionRegistry(base);
        RoomSessionRegistry registryB = new RoomSessionRegistry(base);

        try (DiscoveryServer discoveryA = new DiscoveryServer(0, "srv-a", 45401, registryA, registryA::findSession, 10_000L);
             DiscoveryServer discoveryB = new DiscoveryServer(0, "srv-b", 45401, registryB, registryB::findSession, 10_000L)) {
            discoveryA.start();
            discoveryB.start();

            StudyLinkConfig configA = configWithDiscoveryPort(discoveryA.boundPort());
            StudyLinkConfig configB = configWithDiscoveryPort(discoveryB.boundPort());

            try (RoomControlServer roomsA = new RoomControlServer("127.0.0.1", 0, configA, registryA);
                 RoomControlServer roomsB = new RoomControlServer("127.0.0.1", 0, configB, registryB)) {
                roomsA.start();
                roomsB.start();

                AtomicReference<StarterFrame> frameRef = new AtomicReference<>();
                SwingUtilities.invokeAndWait(() -> frameRef.set(new StarterFrame(base, "m1-m2-host-test")));
                StarterFrame frame = frameRef.get();
                try {
                    RoomLifecyclePanel roomPanel = frame.roomLifecyclePanel();
                    DiscoveryConnectionPanel discoveryPanel = frame.discoveryConnectionPanel();
                    PresenceRosterPanel rosterPanel = frame.presenceRosterPanel();

                    // 1. Connect to Host A, join netprog, and establish presence on Host A
                    SwingUtilities.invokeAndWait(() -> {
                        roomPanel.hostField().setText("127.0.0.1");
                        roomPanel.portField().setText(Integer.toString(roomsA.boundPort()));
                        roomPanel.displayNameField().setText("Amal");
                    });
                    SessionInfo sessionA = roomPanel.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                    RoomBinding netprogA = roomPanel.joinRoomAsync("netprog").get(5, TimeUnit.SECONDS).orElseThrow();
                    assertTrue(registryA.isCurrent(netprogA));

                    awaitRosterMember(rosterPanel, new PresenceEntry("Amal"), 5_000L);
                    assertEquals(new Endpoint("127.0.0.1", discoveryA.boundPort()), rosterPanel.activeEndpoint());
                    assertEquals(
                            List.of(new PresenceEntry("Amal")),
                            discoveryA.presenceRegistry().orElseThrow().listRoomPresence("netprog")
                    );

                    // 2. Use the normal Apply Manual action to select a different non-A endpoint while still connected to A
                    SwingUtilities.invokeAndWait(() -> {
                        discoveryPanel.manualHostField().setText("192.0.2.1");
                        discoveryPanel.manualPortField().setText(Integer.toString(roomsB.boundPort()));
                        discoveryPanel.useManualButton().doClick();
                    });
                    SwingUtilities.invokeAndWait(() -> {
                        assertEquals("192.0.2.1", roomPanel.hostField().getText());
                        assertEquals(Integer.toString(roomsB.boundPort()), roomPanel.portField().getText());
                    });

                    // 3. Switch rooms on Host A -> room control AND presence must stay on Host A (not 192.0.2.1)
                    RoomBinding revisionA = roomPanel.joinRoomAsync("revision").get(5, TimeUnit.SECONDS).orElseThrow();
                    assertEquals(sessionA.sessionId(), revisionA.sessionId());
                    assertTrue(registryA.isCurrent(revisionA));

                    awaitPresenceInRoom(discoveryA, "revision", List.of(new PresenceEntry("Amal")), 5_000L);
                    awaitRosterMember(rosterPanel, new PresenceEntry("Amal"), 5_000L);
                    assertEquals(new Endpoint("127.0.0.1", discoveryA.boundPort()), rosterPanel.activeEndpoint());
                    assertTrue(discoveryA.presenceRegistry().orElseThrow().listRoomPresence("netprog").isEmpty());

                    // 4. Select Host B via Apply Manual, disconnect from Host A, and connect to Host B
                    SwingUtilities.invokeAndWait(() -> {
                        discoveryPanel.manualHostField().setText("127.0.0.1");
                        discoveryPanel.manualPortField().setText(Integer.toString(roomsB.boundPort()));
                        discoveryPanel.useManualButton().doClick();
                    });
                    roomPanel.disconnectAsync().get(5, TimeUnit.SECONDS);
                    assertTrue(roomsA.awaitSessionClosed(sessionA.sessionId(), 3, TimeUnit.SECONDS));

                    SessionInfo sessionB = roomPanel.connectAsync().get(5, TimeUnit.SECONDS).orElseThrow();
                    assertTrue(registryB.findSession(sessionB.sessionId()).isPresent());
                    assertFalse(registryA.findSession(sessionB.sessionId()).isPresent());

                    RoomBinding workshopB = roomPanel.joinRoomAsync("workshop").get(5, TimeUnit.SECONDS).orElseThrow();
                    assertTrue(registryB.isCurrent(workshopB));
                    awaitPresenceInRoom(discoveryB, "workshop", List.of(new PresenceEntry("Amal")), 5_000L);
                    awaitRosterMember(rosterPanel, new PresenceEntry("Amal"), 5_000L);
                    assertEquals(new Endpoint("127.0.0.1", discoveryB.boundPort()), rosterPanel.activeEndpoint());
                } finally {
                    SwingUtilities.invokeAndWait(frame::dispose);
                }
            }
        }
    }

    @Test
    @Timeout(value = 15, unit = TimeUnit.SECONDS)
    void honorsConfiguredLoopbackInterfaceOnStartupAndDiscoversLoopbackServer() throws Exception {
        StudyLinkConfig base = StudyLinkConfig.srsDefaults(); // network.interface=loopback
        try (DiscoveryServer server = new DiscoveryServer(0, "srv-loopback-ui", 45401)) {
            server.start();
            AtomicReference<Endpoint> selected = new AtomicReference<>();
            DiscoveryConnectionPanel panel = new DiscoveryConnectionPanel(
                    base,
                    new DiscoveryClient(server.boundPort(), 400L),
                    selected::set
            );
            try {
                SwingUtilities.invokeAndWait(() -> {
                    NetworkInterface selectedNif = panel.selectedNetworkInterface();
                    assertTrue(selectedNif != null, "loopback interface must be resolved on startup");
                    try {
                        assertTrue(selectedNif.isLoopback(), "expected loopback interface, got: " + panel.selectedInterfaceLabel());
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                    assertFalse(panel.selectedInterfaceLabel().equals(DiscoveryConnectionPanel.DEFAULT_BROADCAST_LABEL));
                });

                List<Endpoint> found = panel.findServersAsync().get(4, TimeUnit.SECONDS);
                assertEquals(List.of(new Endpoint("127.0.0.1", 45401)), found);
            } finally {
                panel.dispose();
            }
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void honorsNamedAdapterAndShowsAccurateFallbackWhenConfiguredInterfaceIsUnavailable() throws Exception {
        List<DiscoveryConnectionPanel.InterfaceOption> syntheticOptions = List.of(
                new DiscoveryConnectionPanel.InterfaceOption(
                        "Loopback [lo0] (127.0.0.1)", null, "lo0", "Loopback", true, List.of("127.0.0.1")
                ),
                new DiscoveryConnectionPanel.InterfaceOption(
                        "Classroom LAN [lan0] (192.0.2.10)", null, "lan0", "Classroom LAN", false, List.of("192.0.2.10")
                )
        );

        // 1. Named LAN adapter matched by system name
        StudyLinkConfig byName = configWithNetworkInterface("lan0");
        DiscoveryConnectionPanel namePanel = new DiscoveryConnectionPanel(
                byName, new DiscoveryClient(45400, 120L), ep -> { }, syntheticOptions
        );
        try {
            SwingUtilities.invokeAndWait(() -> {
                assertEquals("Classroom LAN [lan0] (192.0.2.10)", namePanel.selectedInterfaceLabel());
                // Manual dropdown selection still works
                namePanel.interfaceCombo().setSelectedIndex(0);
                assertEquals(DiscoveryConnectionPanel.DEFAULT_BROADCAST_LABEL, namePanel.selectedInterfaceLabel());
            });
        } finally {
            namePanel.dispose();
        }

        // 2. Named LAN adapter matched by display name (case-insensitive)
        StudyLinkConfig byDisplay = configWithNetworkInterface("classroom lan");
        DiscoveryConnectionPanel displayPanel = new DiscoveryConnectionPanel(
                byDisplay, new DiscoveryClient(45400, 120L), ep -> { }, syntheticOptions
        );
        try {
            SwingUtilities.invokeAndWait(() ->
                    assertEquals("Classroom LAN [lan0] (192.0.2.10)", displayPanel.selectedInterfaceLabel())
            );
        } finally {
            displayPanel.dispose();
        }

        // 3. Unavailable adapter falls back accurately and keeps manual host/port entry usable
        StudyLinkConfig missingConfig = configWithNetworkInterface("unavailable-nic-9");
        AtomicReference<Endpoint> manualSelected = new AtomicReference<>();
        DiscoveryConnectionPanel fallbackPanel = new DiscoveryConnectionPanel(
                missingConfig, new DiscoveryClient(45400, 120L), manualSelected::set, syntheticOptions
        );
        try {
            SwingUtilities.invokeAndWait(() -> {
                assertEquals(DiscoveryConnectionPanel.DEFAULT_BROADCAST_LABEL, fallbackPanel.selectedInterfaceLabel());
                assertTrue(fallbackPanel.statusText().contains("unavailable-nic-9"), fallbackPanel.statusText());
                assertTrue(
                        fallbackPanel.statusText().contains(DiscoveryConnectionPanel.DEFAULT_BROADCAST_LABEL),
                        fallbackPanel.statusText()
                );
                fallbackPanel.manualHostField().setText("192.0.2.20");
                fallbackPanel.manualPortField().setText("45401");
                assertTrue(fallbackPanel.applyManualEndpoint());
                assertEquals(new Endpoint("192.0.2.20", 45401), manualSelected.get());
            });
        } finally {
            fallbackPanel.dispose();
        }
    }

    private static StudyLinkConfig configWithNetworkInterface(String networkInterface) throws Exception {
        Properties props = new Properties();
        props.setProperty("server.id", "test-srv");
        props.setProperty("server.host", "127.0.0.1");
        props.setProperty("network.interface", networkInterface);
        props.setProperty("port.discovery", "45400");
        props.setProperty("port.rooms", "45401");
        props.setProperty("port.chat", "45402");
        props.setProperty("port.files", "45403");
        props.setProperty("port.notes", "45404");
        props.setProperty("data.dir", "var/room-files");
        props.setProperty("tls.protocol", "TLSv1.3");
        props.setProperty("tls.serverStore", "local/host.p12");
        props.setProperty("tls.clientTrustStore", "local/host-trust.p12");
        return ConfigLoader.fromProperties(props, "discovery-interface-test");
    }

    private static StudyLinkConfig configWithDiscoveryPort(int discoveryPort) throws Exception {
        Properties props = new Properties();
        props.setProperty("server.id", "test-srv");
        props.setProperty("server.host", "127.0.0.1");
        props.setProperty("network.interface", "loopback");
        props.setProperty("port.discovery", Integer.toString(discoveryPort));
        props.setProperty("port.rooms", "45401");
        props.setProperty("port.chat", "45402");
        props.setProperty("port.files", "45403");
        props.setProperty("port.notes", "45404");
        props.setProperty("data.dir", "var/room-files");
        props.setProperty("tls.protocol", "TLSv1.3");
        props.setProperty("tls.serverStore", "local/host.p12");
        props.setProperty("tls.clientTrustStore", "local/host-trust.p12");
        return ConfigLoader.fromProperties(props, "discovery-host-test");
    }

    private static void awaitRosterMember(PresenceRosterPanel panel, PresenceEntry expected, long timeoutMs)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            boolean[] found = new boolean[1];
            SwingUtilities.invokeAndWait(() -> {
                for (int i = 0; i < panel.memberList().getModel().getSize(); i++) {
                    if (expected.equals(panel.memberList().getModel().getElementAt(i))) {
                        found[0] = true;
                        break;
                    }
                }
            });
            if (found[0]) {
                return;
            }
            Thread.sleep(30);
        }
        throw new AssertionError("Expected roster member " + expected + " within " + timeoutMs + " ms");
    }

    private static void awaitPresenceInRoom(
            DiscoveryServer server,
            String roomId,
            List<PresenceEntry> expected,
            long timeoutMs
    ) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (expected.equals(server.presenceRegistry().orElseThrow().listRoomPresence(roomId))) {
                return;
            }
            Thread.sleep(30);
        }
        throw new AssertionError("Expected server presence " + expected + " in " + roomId
                + ", got " + server.presenceRegistry().orElseThrow().listRoomPresence(roomId));
    }
}
