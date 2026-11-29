package lk.studylink.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;
import lk.studylink.client.discovery.DiscoveryClient;
import lk.studylink.client.discovery.PresenceClient;
import lk.studylink.server.discovery.DiscoveryServer;
import lk.studylink.server.rooms.RoomSessionRegistry;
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
}
