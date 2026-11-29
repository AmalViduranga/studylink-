package lk.studylink.client.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import lk.studylink.server.discovery.DiscoveryServer;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.Endpoint;
import lk.studylink.shared.model.PresenceEntry;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.SessionInfo;
import lk.studylink.shared.protocol.DiscoveryProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class PresenceClientTest {

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void t03NormalHeartbeatReceivesRosterWithRealRoomRegistry() throws Exception {
        StudyLinkConfig config = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry roomRegistry = new RoomSessionRegistry(config);
        SessionInfo amal = roomRegistry.registerSession("Amal");
        RoomBinding binding = roomRegistry.joinRoom(amal.sessionId(), "netprog");

        try (DiscoveryServer server = new DiscoveryServer(0, "srv-test", 45401, roomRegistry, roomRegistry::findSession, 10_000L);
             PresenceClient client = new PresenceClient(new Endpoint("127.0.0.1", 1), 100L, 2_000L, System::nanoTime)) {
            server.start();
            Endpoint actualTarget = new Endpoint("127.0.0.1", server.boundPort());

            CountDownLatch rosterLatch = new CountDownLatch(1);
            AtomicReference<List<PresenceEntry>> latestRoster = new AtomicReference<>(List.of());

            client.start(actualTarget, binding, new PresenceListener() {
                @Override
                public void onRosterUpdated(RoomBinding b, List<PresenceEntry> members) {
                    latestRoster.set(members);
                    rosterLatch.countDown();
                }

                @Override
                public void onPresenceUnavailable(RoomBinding b, String reason) {
                }
            });

            assertTrue(rosterLatch.await(3, TimeUnit.SECONDS));
            assertEquals(List.of(new PresenceEntry("Amal")), latestRoster.get());
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void t03IgnoresStaleSequenceRosterAndHandlesRestartLifecycle() throws Exception {
        try (DatagramSocket mockServer = new DatagramSocket(0, InetAddress.getLoopbackAddress());
             PresenceClient client = new PresenceClient(80L, 2_000L)) {

            RoomBinding binding = new RoomBinding("s-1", "netprog", 1L);
            List<List<PresenceEntry>> updates = new CopyOnWriteArrayList<>();
            CountDownLatch firstUpdate = new CountDownLatch(1);

            Thread serverThread = new Thread(() -> {
                byte[] buf = new byte[1201];
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                try {
                    mockServer.receive(pkt);
                    // Send seq=5 first
                    byte[] seq5 = DiscoveryProtocol.encodeRoster(
                            5L, "netprog", 1L, List.of(new PresenceEntry("NewerMember"))
                    );
                    mockServer.send(new DatagramPacket(seq5, seq5.length, pkt.getAddress(), pkt.getPort()));
                    // Then inject older seq=3 -> must be ignored!
                    byte[] seq3 = DiscoveryProtocol.encodeRoster(
                            3L, "netprog", 1L, List.of(new PresenceEntry("StaleMember"))
                    );
                    mockServer.send(new DatagramPacket(seq3, seq3.length, pkt.getAddress(), pkt.getPort()));
                } catch (Exception ignored) {
                }
            }, "test-stale-roster-server");
            serverThread.setDaemon(true);
            serverThread.start();

            PresenceListener listener = new PresenceListener() {
                @Override
                public void onRosterUpdated(RoomBinding b, List<PresenceEntry> members) {
                    updates.add(members);
                    firstUpdate.countDown();
                }

                @Override
                public void onPresenceUnavailable(RoomBinding b, String reason) {
                }
            };

            Endpoint target = new Endpoint("127.0.0.1", mockServer.getLocalPort());
            // Start twice to verify lifecycle replaces cleanly without leaving duplicate tasks
            client.start(target, binding, listener);
            client.start(target, binding, listener);
            assertTrue(client.isRunning());

            assertTrue(firstUpdate.await(3, TimeUnit.SECONDS));
            Thread.sleep(150);
            assertEquals(1, updates.size());
            assertEquals(List.of(new PresenceEntry("NewerMember")), updates.get(0));

            client.stop();
            assertFalse(client.isRunning());
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void t03ReportsUnavailableWhenNoRosterArrives() throws Exception {
        try (DatagramSocket silentServer = new DatagramSocket(0, InetAddress.getLoopbackAddress());
             PresenceClient client = new PresenceClient(50L, 180L)) {
            CountDownLatch unavailableLatch = new CountDownLatch(1);
            RoomBinding binding = new RoomBinding("s-1", "netprog", 1L);

            client.start(
                    new Endpoint("127.0.0.1", silentServer.getLocalPort()),
                    binding,
                    new PresenceListener() {
                        @Override
                        public void onRosterUpdated(RoomBinding b, List<PresenceEntry> members) {
                        }

                        @Override
                        public void onPresenceUnavailable(RoomBinding b, String reason) {
                            unavailableLatch.countDown();
                        }
                    }
            );

            assertTrue(unavailableLatch.await(3, TimeUnit.SECONDS));
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void pauseThenResumeUsesFreshIncreasingSequenceAndLeavesOneTask() throws Exception {
        StudyLinkConfig config = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry roomRegistry = new RoomSessionRegistry(config);
        SessionInfo amal = roomRegistry.registerSession("Amal");
        RoomBinding binding = roomRegistry.joinRoom(amal.sessionId(), "netprog");

        try (DiscoveryServer server = new DiscoveryServer(0, "srv-pause", 45401, roomRegistry, roomRegistry::findSession, 10_000L);
             PresenceClient client = new PresenceClient(60L, 2_000L)) {
            server.start();
            Endpoint target = new Endpoint("127.0.0.1", server.boundPort());

            CountDownLatch firstRoster = new CountDownLatch(1);
            client.start(target, binding, new PresenceListener() {
                @Override
                public void onRosterUpdated(RoomBinding b, List<PresenceEntry> members) {
                    firstRoster.countDown();
                }

                @Override
                public void onPresenceUnavailable(RoomBinding b, String reason) {
                }
            });
            assertTrue(firstRoster.await(3, TimeUnit.SECONDS));

            // Pause (stop only UDP heartbeats)
            client.stop();
            assertFalse(client.isRunning());

            // Resume with the same binding: must use strictly higher seq so server accepts immediately
            CountDownLatch resumedRoster = new CountDownLatch(1);
            AtomicReference<List<PresenceEntry>> afterResume = new AtomicReference<>(List.of());
            client.start(target, binding, new PresenceListener() {
                @Override
                public void onRosterUpdated(RoomBinding b, List<PresenceEntry> members) {
                    afterResume.set(members);
                    resumedRoster.countDown();
                }

                @Override
                public void onPresenceUnavailable(RoomBinding b, String reason) {
                }
            });
            assertTrue(client.isRunning());
            assertTrue(resumedRoster.await(3, TimeUnit.SECONDS));
            assertEquals(List.of(new PresenceEntry("Amal")), afterResume.get());
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void twoArgStartUsesConfiguredDefaultEndpoint() throws Exception {
        StudyLinkConfig config = StudyLinkConfig.srsDefaults();
        RoomSessionRegistry roomRegistry = new RoomSessionRegistry(config);
        SessionInfo amal = roomRegistry.registerSession("Amal");
        RoomBinding binding = roomRegistry.joinRoom(amal.sessionId(), "netprog");

        try (DiscoveryServer server = new DiscoveryServer(0, "srv-2arg", 45401, roomRegistry, roomRegistry::findSession, 10_000L);
             PresenceClient client = new PresenceClient(
                     new Endpoint("127.0.0.1", serverBoundPort(server)),
                     60L,
                     2_000L,
                     System::nanoTime
             )) {
            CountDownLatch rosterLatch = new CountDownLatch(1);
            client.start(binding, new PresenceListener() {
                @Override
                public void onRosterUpdated(RoomBinding b, List<PresenceEntry> members) {
                    rosterLatch.countDown();
                }

                @Override
                public void onPresenceUnavailable(RoomBinding b, String reason) {
                }
            });
            assertTrue(rosterLatch.await(3, TimeUnit.SECONDS));
        }
    }

    private static int serverBoundPort(DiscoveryServer server) throws Exception {
        server.start();
        return server.boundPort();
    }
}
