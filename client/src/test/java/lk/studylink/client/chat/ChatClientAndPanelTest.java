package lk.studylink.client.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;
import lk.studylink.client.ui.ChatPanel;
import lk.studylink.shared.model.ChatEvent;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.RoomDefinition;
import lk.studylink.shared.protocol.ChatProtocol;
import lk.studylink.shared.protocol.FrameCodec;
import lk.studylink.shared.protocol.ProtocolConstants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Headless tests for {@link ChatClient} and {@link ChatPanel} against a lightweight mock NIO/TCP
 * peer server (keeping client module decoupled from server module).
 */
class ChatClientAndPanelTest {

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void chatClientSubscribesSendsReceivesAndSwitchesRoomsDiscardingOldEvents() throws Exception {
        try (MockChatServer mockServer = MockChatServer.start()) {
            try (ChatClient client = new ChatClient("127.0.0.1", mockServer.port())) {
                BlockingQueue<ChatEvent> room1Events = new LinkedBlockingQueue<>();
                RoomBinding binding1 = new RoomBinding("s-1", "netprog", 1L);

                client.subscribe(binding1, room1Events::add);
                assertTrue(client.isConnected());
                assertEquals(binding1, client.currentBinding());

                String msgId = client.send("Hello from ChatClient");
                assertEquals("m-mock-1", msgId);

                ChatEvent received = room1Events.poll(2, TimeUnit.SECONDS);
                assertNotNull(received);
                assertEquals("netprog", received.roomId());
                assertEquals("Hello from ChatClient", received.text());

                // Client-side validation rejects empty and > 2,048 UTF-8 byte messages before network send
                ChatException emptyEx = assertThrows(ChatException.class, () -> client.send("   "));
                assertEquals(ChatProtocol.ERR_BAD_REQUEST, emptyEx.errorCode());

                String over2048 = "z".repeat(ProtocolConstants.MAX_TEXT_MESSAGE_BYTES + 1);
                ChatException tooBigEx = assertThrows(ChatException.class, () -> client.send(over2048));
                assertEquals(ChatProtocol.ERR_TOO_LARGE, tooBigEx.errorCode());

                // Switch room -> old subscription is closed and any event from old room is discarded
                BlockingQueue<ChatEvent> room2Events = new LinkedBlockingQueue<>();
                RoomBinding binding2 = new RoomBinding("s-1", "revision", 2L);
                client.subscribe(binding2, room2Events::add);
                assertEquals(binding2, client.currentBinding());

                // Server pushes a stale 'netprog' event on the new socket -> ChatClient must discard it
                mockServer.pushEventToLatestClient(new ChatEvent(
                        "m-stale",
                        "netprog",
                        "s-other",
                        "Other",
                        "Leaked from old room",
                        System.currentTimeMillis(),
                        "12:00:00"
                ));
                mockServer.pushEventToLatestClient(new ChatEvent(
                        "m-valid",
                        "revision",
                        "s-other",
                        "Other",
                        "Valid in revision",
                        System.currentTimeMillis(),
                        "12:00:01"
                ));

                ChatEvent onlyValid = room2Events.poll(2, TimeUnit.SECONDS);
                assertNotNull(onlyValid);
                assertEquals("revision", onlyValid.roomId());
                assertEquals("Valid in revision", onlyValid.text());
                assertTrue(room1Events.isEmpty(), "Old room listener must not receive events after switch");
            }
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void chatClientReportsConnectionFailureAndDisconnectCleanly() throws Exception {
        int unusedPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            unusedPort = probe.getLocalPort();
        }

        try (ChatClient failingClient = new ChatClient("127.0.0.1", unusedPort)) {
            ChatException ex = assertThrows(ChatException.class,
                    () -> failingClient.subscribe(new RoomBinding("s-1", "netprog", 1L), ev -> {}));
            assertEquals("CONNECTION_FAILED", ex.errorCode());
            assertFalse(failingClient.isConnected());
        }

        try (MockChatServer mockServer = MockChatServer.start();
             ChatClient client = new ChatClient("127.0.0.1", mockServer.port())) {
            CountDownLatch disconnectedLatch = new CountDownLatch(1);
            client.subscribe(new RoomBinding("s-2", "workshop", 1L), new ChatListener() {
                @Override
                public void onChatEvent(ChatEvent event) {
                }

                @Override
                public void onDisconnected(String reason) {
                    disconnectedLatch.countDown();
                }
            });

            mockServer.dropLatestClient();
            assertTrue(disconnectedLatch.await(3, TimeUnit.SECONDS));
            assertFalse(client.isConnected());
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void chatPanelUpdatesTranscriptAndStatusHeadlesslyOnSwingEdt() throws Exception {
        try (MockChatServer mockServer = MockChatServer.start()) {
            ChatClient client = new ChatClient("127.0.0.1", mockServer.port());
            ChatPanel[] holder = new ChatPanel[1];
            SwingUtilities.invokeAndWait(() -> holder[0] = new ChatPanel(client, 2048));
            ChatPanel panel = holder[0];

            try {
                RoomDefinition netprog = new RoomDefinition("netprog", "Network Programming");
                RoomBinding binding = new RoomBinding("s-ui", "netprog", 1L);
                panel.joinRoomChat(netprog, binding);

                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (!client.isConnected() && System.nanoTime() < deadline) {
                    Thread.sleep(15);
                }
                assertTrue(client.isConnected());

                // Simulate receiving a server chat event and verify transcript renders on EDT
                mockServer.pushEventToLatestClient(new ChatEvent(
                        "m-ui-1",
                        "netprog",
                        "s-peer",
                        "Nimali",
                        "See lecture 07 selector notes",
                        System.currentTimeMillis(),
                        "10:15:00"
                ));

                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                String[] transcript = new String[1];
                while (System.nanoTime() < deadline) {
                    SwingUtilities.invokeAndWait(() -> transcript[0] = panel.transcriptText());
                    if (transcript[0].contains("Nimali: See lecture 07 selector notes")) {
                        break;
                    }
                    Thread.sleep(15);
                }
                assertTrue(transcript[0].contains("[10:15:00] Nimali: See lecture 07 selector notes"));

                // Leaving room clears transcript and disconnects cleanly
                panel.leaveRoomChat();
                SwingUtilities.invokeAndWait(() -> transcript[0] = panel.transcriptText());
                assertEquals("", transcript[0]);
            } finally {
                SwingUtilities.invokeAndWait(panel::dispose);
            }
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void obsoleteFirstLookupFinishedAfterSecondRoomSubscribedCannotReplaceLatestSubscriptionOrUiState()
            throws Exception {
        try (MockChatServer mockServer = MockChatServer.start()) {
            ChatClient client = new ChatClient("127.0.0.1", mockServer.port());
            CountDownLatch firstLookupEntered = new CountDownLatch(1);
            CountDownLatch releaseFirstLookup = new CountDownLatch(1);
            CountDownLatch firstLookupExited = new CountDownLatch(1);
            AtomicBoolean isFirstCall = new AtomicBoolean(true);

            client.setHostResolver(host -> {
                if (isFirstCall.compareAndSet(true, false)) {
                    firstLookupEntered.countDown();
                    while (true) {
                        try {
                            if (!releaseFirstLookup.await(5, TimeUnit.SECONDS)) {
                                throw new UnknownHostException("Timed out waiting for first lookup release");
                            }
                            break;
                        } catch (InterruptedException ignored) {
                        }
                    }
                    InetAddress addr = InetAddress.getByName("127.0.0.1");
                    firstLookupExited.countDown();
                    return addr;
                }
                return InetAddress.getByName("127.0.0.1");
            });

            ChatPanel[] holder = new ChatPanel[1];
            SwingUtilities.invokeAndWait(() -> holder[0] = new ChatPanel(client, 2048));
            ChatPanel panel = holder[0];

            try {
                RoomDefinition netprog = new RoomDefinition("netprog", "Network Programming");
                RoomDefinition revision = new RoomDefinition("revision", "Exam Revision");
                RoomBinding binding1 = new RoomBinding("s-ui", "netprog", 1L);
                RoomBinding binding2 = new RoomBinding("s-ui", "revision", 2L);

                // Start first room join ("netprog") and hold its DNS lookup
                panel.joinRoomChat(netprog, binding1);
                assertTrue(firstLookupEntered.await(3, TimeUnit.SECONDS));

                // Switch to "revision" on EDT while first lookup is still held
                CountDownLatch followUpEdtRan = new CountDownLatch(1);
                SwingUtilities.invokeLater(() -> {
                    panel.setChatEndpoint("127.0.0.1", mockServer.port());
                    panel.joinRoomChat(revision, binding2);
                });
                SwingUtilities.invokeLater(followUpEdtRan::countDown);
                assertTrue(
                        followUpEdtRan.await(300, TimeUnit.MILLISECONDS),
                        "setChatEndpoint and joinRoomChat on EDT must not stall on held DNS lookup"
                );

                // Second subscription ("revision") can complete even before first lookup is released
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (!panel.isSubscribed() && System.nanoTime() < deadline) {
                    Thread.sleep(15);
                }
                assertTrue(panel.isSubscribed());
                assertEquals(binding2, client.currentBinding());

                // Release the obsolete first lookup and verify it cannot replace binding2 or restore netprog UI state
                releaseFirstLookup.countDown();
                assertTrue(firstLookupExited.await(3, TimeUnit.SECONDS));
                Thread.sleep(100);

                assertEquals(binding2, client.currentBinding());
                assertEquals(binding2, panel.activeBinding());
                SwingUtilities.invokeAndWait(() -> {
                    assertEquals("Exam Revision (revision)", panel.roomTitleText());
                    assertEquals("Connected to Exam Revision", panel.statusText());
                    assertTrue(panel.messageField().isEnabled());
                });
            } finally {
                releaseFirstLookup.countDown();
                SwingUtilities.invokeAndWait(panel::dispose);
            }
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void subscribeReplyAndFirstEventInSingleTcpWriteReachListenerExactlyOnceInOrderAndRejectedOrSupersededAreIsolated()
            throws Exception {
        RoomBinding netprogBinding = new RoomBinding("s-coalesced", "netprog", 1L);
        ChatEvent firstCoalescedEvent = new ChatEvent(
                "m-coalesced-1",
                "netprog",
                "s-peer-1",
                "Priya",
                "First event coalesced with SUBSCRIBE reply",
                1_700_000_001_000L,
                "10:00:01"
        );
        ChatEvent secondLaterEvent = new ChatEvent(
                "m-later-2",
                "netprog",
                "s-peer-2",
                "Kasun",
                "Second event sent after activeSubscription published",
                1_700_000_002_000L,
                "10:00:02"
        );

        CountDownLatch firstEventBufferedBeforePublish = new CountDownLatch(1);
        CountDownLatch allowServerToSendSecondEvent = new CountDownLatch(1);
        AtomicReference<Throwable> serverError = new AtomicReference<>();

        // 1. Accepted SUBSCRIBE + first CHAT_EVENT sent in one TCP write, with deterministic pre-publish ordering
        try (ServerSocket serverSocket = new ServerSocket()) {
            serverSocket.bind(new InetSocketAddress("127.0.0.1", 0));
            Thread serverThread = new Thread(() -> {
                try (Socket peer = serverSocket.accept();
                        InputStream in = peer.getInputStream();
                        OutputStream out = peer.getOutputStream()) {
                    peer.setTcpNoDelay(true);
                    JsonObject subReq = FrameCodec.readFrame(in);
                    assertNotNull(subReq);
                    assertEquals(ChatProtocol.OP_SUBSCRIBE, subReq.get("op").getAsString());
                    String reqId = subReq.get("id").getAsString();

                    JsonObject okData = new JsonObject();
                    okData.addProperty("subscribed", true);
                    JsonObject subOkFrame = ChatProtocol.buildSuccessResponse(reqId, okData);
                    JsonObject firstEventFrame = ChatProtocol.buildChatEventFrame(firstCoalescedEvent);

                    // Concatenate SUBSCRIBE success reply and first CHAT_EVENT into a single byte[] for one TCP write
                    ByteArrayOutputStream combined = new ByteArrayOutputStream();
                    combined.write(FrameCodec.encodeFrameBytes(subOkFrame));
                    combined.write(FrameCodec.encodeFrameBytes(firstEventFrame));
                    out.write(combined.toByteArray());
                    out.flush();

                    assertTrue(allowServerToSendSecondEvent.await(5, TimeUnit.SECONDS));
                    FrameCodec.writeFrame(out, ChatProtocol.buildChatEventFrame(secondLaterEvent));
                    out.flush();
                } catch (Throwable t) {
                    serverError.set(t);
                }
            }, "coalesced-subscribe-event-peer");
            serverThread.setDaemon(true);
            serverThread.start();

            try (ChatClient client = new ChatClient("127.0.0.1", serverSocket.getLocalPort())) {
                BlockingQueue<ChatEvent> receivedEvents = new LinkedBlockingQueue<>();

                client.setOnPrePublishEventBufferedTestHook(event -> {
                    if ("m-coalesced-1".equals(event.messageId())) {
                        firstEventBufferedBeforePublish.countDown();
                    }
                });
                client.setBeforePublishSubscriptionTestHook(() -> {
                    // Deterministically hold publication until the I/O thread has already processed the coalesced event
                    assertNull(
                            client.currentBinding(),
                            "activeSubscription must still be unpublished when beforePublishSubscriptionTestHook runs"
                    );
                    try {
                        assertTrue(
                                firstEventBufferedBeforePublish.await(3, TimeUnit.SECONDS),
                                "I/O thread must process and buffer the coalesced CHAT_EVENT before publication"
                        );
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted waiting for coalesced event buffer", e);
                    }
                });

                client.subscribe(netprogBinding, receivedEvents::add);
                assertTrue(client.isConnected());
                assertEquals(netprogBinding, client.currentBinding());

                // Release the second event from the server after subscribe() has published and returned
                allowServerToSendSecondEvent.countDown();

                ChatEvent firstReceived = receivedEvents.poll(3, TimeUnit.SECONDS);
                ChatEvent secondReceived = receivedEvents.poll(3, TimeUnit.SECONDS);
                assertNotNull(firstReceived, "Coalesced first CHAT_EVENT must not be dropped");
                assertNotNull(secondReceived, "Subsequent second CHAT_EVENT must arrive after first event");
                assertEquals(firstCoalescedEvent, firstReceived);
                assertEquals(secondLaterEvent, secondReceived);
                assertNull(
                        receivedEvents.poll(150, TimeUnit.MILLISECONDS),
                        "Each CHAT_EVENT must be delivered at most once"
                );
                assertNull(serverError.get(), () -> "Peer server failed: " + serverError.get());

                List<String> orderSummary = List.of(
                        firstReceived.messageId() + ":" + firstReceived.senderName() + ":" + firstReceived.text(),
                        secondReceived.messageId() + ":" + secondReceived.senderName() + ":" + secondReceived.text()
                );
                System.out.println("[M1+M5 Reply-Plus-Event Observation] receivedOrder=" + orderSummary);
            }
            serverThread.join(2_000);
        }

        // 2. Rejected SUBSCRIBE + coalesced CHAT_EVENT in one TCP write must deliver zero events
        try (ServerSocket rejectedServer = new ServerSocket()) {
            rejectedServer.bind(new InetSocketAddress("127.0.0.1", 0));
            Thread rejectedPeer = new Thread(() -> {
                try (Socket peer = rejectedServer.accept();
                        InputStream in = peer.getInputStream();
                        OutputStream out = peer.getOutputStream()) {
                    peer.setTcpNoDelay(true);
                    JsonObject subReq = FrameCodec.readFrame(in);
                    assertNotNull(subReq);
                    String reqId = subReq.get("id").getAsString();
                    JsonObject errResp = ChatProtocol.buildErrorResponse(
                            reqId,
                            ChatProtocol.ERR_STALE_BINDING,
                            "Stale room binding"
                    );
                    ByteArrayOutputStream combined = new ByteArrayOutputStream();
                    combined.write(FrameCodec.encodeFrameBytes(errResp));
                    combined.write(FrameCodec.encodeFrameBytes(ChatProtocol.buildChatEventFrame(firstCoalescedEvent)));
                    out.write(combined.toByteArray());
                    out.flush();
                } catch (Exception ignored) {
                }
            }, "rejected-coalesced-peer");
            rejectedPeer.setDaemon(true);
            rejectedPeer.start();

            try (ChatClient client = new ChatClient("127.0.0.1", rejectedServer.getLocalPort())) {
                List<ChatEvent> leakedEvents = new ArrayList<>();
                ChatException ex = assertThrows(
                        ChatException.class,
                        () -> client.subscribe(netprogBinding, leakedEvents::add)
                );
                assertEquals(ChatProtocol.ERR_STALE_BINDING, ex.errorCode());
                assertTrue(leakedEvents.isEmpty(), "Rejected subscription must never deliver coalesced events");
            }
            rejectedPeer.join(2_000);
        }

        // 3. Superseded SUBSCRIBE + coalesced CHAT_EVENT in one TCP write must deliver zero events
        try (ServerSocket supersededServer = new ServerSocket()) {
            supersededServer.bind(new InetSocketAddress("127.0.0.1", 0));
            CountDownLatch supersededBuffered = new CountDownLatch(1);
            Thread supersededPeer = new Thread(() -> {
                try (Socket peer = supersededServer.accept();
                        InputStream in = peer.getInputStream();
                        OutputStream out = peer.getOutputStream()) {
                    peer.setTcpNoDelay(true);
                    JsonObject subReq = FrameCodec.readFrame(in);
                    assertNotNull(subReq);
                    String reqId = subReq.get("id").getAsString();
                    JsonObject okData = new JsonObject();
                    okData.addProperty("subscribed", true);
                    ByteArrayOutputStream combined = new ByteArrayOutputStream();
                    combined.write(FrameCodec.encodeFrameBytes(ChatProtocol.buildSuccessResponse(reqId, okData)));
                    combined.write(FrameCodec.encodeFrameBytes(ChatProtocol.buildChatEventFrame(firstCoalescedEvent)));
                    out.write(combined.toByteArray());
                    out.flush();
                } catch (Exception ignored) {
                }
            }, "superseded-coalesced-peer");
            supersededPeer.setDaemon(true);
            supersededPeer.start();

            try (ChatClient client = new ChatClient("127.0.0.1", supersededServer.getLocalPort())) {
                List<ChatEvent> leakedEvents = new ArrayList<>();
                client.setOnPrePublishEventBufferedTestHook(ev -> supersededBuffered.countDown());
                client.setBeforePublishSubscriptionTestHook(() -> {
                    try {
                        assertTrue(supersededBuffered.await(3, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    // Supersede this attempt right before it tries to publish activeSubscription
                    client.reserveSubscriptionGeneration();
                });

                ChatException ex = assertThrows(
                        ChatException.class,
                        () -> client.subscribe(netprogBinding, leakedEvents::add)
                );
                assertEquals("SUPERSEDED", ex.errorCode());
                assertTrue(leakedEvents.isEmpty(), "Superseded subscription must discard buffered pre-publish events");
                assertNull(client.currentBinding());
            }
            supersededPeer.join(2_000);
        }
    }

    /**
     * Simple loopback TCP mock server speaking StudyLink's 4-byte framed chat protocol.
     */
    private static final class MockChatServer implements AutoCloseable {

        private final ServerSocket serverSocket;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final List<java.net.Socket> acceptedSockets = new CopyOnWriteArrayList<>();
        private final Thread acceptThread;
        private volatile java.net.Socket latestSocket;
        private volatile RoomBinding latestBinding;
        private int msgSeq = 0;

        private MockChatServer(ServerSocket serverSocket) {
            this.serverSocket = serverSocket;
            this.acceptThread = new Thread(this::acceptLoop, "mock-chat-accept");
            this.acceptThread.setDaemon(true);
            this.acceptThread.start();
        }

        static MockChatServer start() throws Exception {
            ServerSocket ss = new ServerSocket();
            ss.bind(new InetSocketAddress("127.0.0.1", 0));
            return new MockChatServer(ss);
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        void pushEventToLatestClient(ChatEvent event) throws Exception {
            java.net.Socket s = latestSocket;
            assertNotNull(s);
            synchronized (s) {
                FrameCodec.writeFrame(s.getOutputStream(), ChatProtocol.buildChatEventFrame(event));
            }
        }

        void dropLatestClient() throws Exception {
            java.net.Socket s = latestSocket;
            if (s != null) {
                s.close();
            }
        }

        private void acceptLoop() {
            while (!closed.get() && !serverSocket.isClosed()) {
                try {
                    java.net.Socket client = serverSocket.accept();
                    acceptedSockets.add(client);
                    latestSocket = client;
                    Thread handler = new Thread(() -> handleClient(client), "mock-chat-handler");
                    handler.setDaemon(true);
                    handler.start();
                } catch (Exception e) {
                    if (closed.get()) {
                        break;
                    }
                }
            }
        }

        private void handleClient(java.net.Socket client) {
            try (client) {
                var in = client.getInputStream();
                while (!closed.get() && !client.isClosed()) {
                    var req = FrameCodec.readFrame(in);
                    if (req == null) {
                        break;
                    }
                    String reqId = req.get("id").getAsString();
                    String op = req.get("op").getAsString();
                    var data = req.getAsJsonObject("data");
                    if (ChatProtocol.OP_SUBSCRIBE.equals(op)) {
                        latestBinding = new RoomBinding(
                                data.get("sessionId").getAsString(),
                                data.get("roomId").getAsString(),
                                data.get("revision").getAsLong()
                        );
                        var okData = new com.google.gson.JsonObject();
                        okData.addProperty("subscribed", true);
                        synchronized (client) {
                            FrameCodec.writeFrame(client.getOutputStream(),
                                    ChatProtocol.buildSuccessResponse(reqId, okData));
                        }
                    } else if (ChatProtocol.OP_CHAT_SEND.equals(op)) {
                        String id = "m-mock-" + (++msgSeq);
                        long now = System.currentTimeMillis();
                        var okData = new com.google.gson.JsonObject();
                        okData.addProperty("messageId", id);
                        synchronized (client) {
                            FrameCodec.writeFrame(client.getOutputStream(),
                                    ChatProtocol.buildSuccessResponse(reqId, okData));
                            RoomBinding b = Optional.ofNullable(latestBinding)
                                    .orElse(new RoomBinding("s-1", "netprog", 1L));
                            ChatEvent ev = new ChatEvent(
                                    id,
                                    b.roomId(),
                                    b.sessionId(),
                                    "Student",
                                    data.get("text").getAsString(),
                                    now,
                                    ChatEvent.formatDisplayTime(now)
                            );
                            FrameCodec.writeFrame(client.getOutputStream(),
                                    ChatProtocol.buildChatEventFrame(ev));
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        @Override
        public void close() {
            closed.set(true);
            try {
                serverSocket.close();
            } catch (Exception ignored) {
            }
            for (var s : acceptedSockets) {
                try {
                    s.close();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
