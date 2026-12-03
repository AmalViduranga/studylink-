package lk.studylink.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.SwingUtilities;
import lk.studylink.client.chat.ChatClient;
import lk.studylink.shared.model.ChatEvent;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.RoomDefinition;
import lk.studylink.shared.protocol.ChatProtocol;
import lk.studylink.shared.protocol.FrameCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Headless UI regression tests for {@link ChatPanel}'s message-bubble presentation and
 * {@link UiTheme} helpers: verifies authoritative own-vs-peer alignment, literal rendering of
 * HTML-like and Unicode payloads, copyability, zero fabricated/duplicate messages on send, and
 * clean room-switch transcript reset.
 */
@Timeout(value = 15, unit = TimeUnit.SECONDS)
class ChatPanelBubbleUiTest {

    @Test
    void bubblesAlignByAuthoritativeSessionIdRenderLiteralHtmlAndUnicodeAndNeverFabricateOnSend() throws Exception {
        try (EchoMockServer server = EchoMockServer.start()) {
            ChatClient client = new ChatClient("127.0.0.1", server.port());
            AtomicReference<ChatPanel> panelRef = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> panelRef.set(new ChatPanel(client, 2048)));
            ChatPanel panel = panelRef.get();

            try {
                RoomDefinition netprog = new RoomDefinition("netprog", "Network Programming");
                RoomBinding amalBinding = new RoomBinding("s-amal", "netprog", 1L);
                panel.joinRoomChat(netprog, amalBinding);

                awaitTrue(() -> panel.isSubscribed(), "chat subscription");

                // 1. Send an own message containing HTML tags and Unicode text
                String ownPayload = "<b>Hello</b> & <script>alert(1)</script> — ආයුබෝවන්";
                SwingUtilities.invokeAndWait(() -> {
                    panel.messageField().setText(ownPayload);
                    panel.sendCurrentInput();
                });

                // Wait for the server echo; exactly 1 bubble must appear (never fabricated + echoed twice)
                awaitTrue(() -> onEdt(() -> panel.renderedBubbleCount() == 1), "own echoed bubble");
                // Push a peer message with a different sessionId
                server.pushEvent(new ChatEvent(
                        "m-peer-1",
                        "netprog",
                        "s-kasun",
                        "Kasun",
                        "Received safely <tag> & ready!",
                        System.currentTimeMillis(),
                        "11:22:33"
                ));
                // Push a stale cross-room event that must never be rendered in netprog
                server.pushEvent(new ChatEvent(
                        "m-wrong-room",
                        "revision",
                        "s-priya",
                        "Priya",
                        "Should not appear in netprog",
                        System.currentTimeMillis(),
                        "11:22:34"
                ));

                awaitTrue(() -> onEdt(() -> panel.renderedBubbleCount() == 2), "peer bubble");

                SwingUtilities.invokeAndWait(() -> {
                    assertEquals(2, panel.renderedBubbleCount(), "Exactly two valid bubbles (no duplicate/fabricated/cross-room)");
                    assertTrue(panel.isBubbleOwn(0), "Own echoed event must align right as outgoing");
                    assertEquals("Amal", panel.bubbleSenderName(0));
                    assertEquals(ownPayload, panel.bubbleBodyText(0), "HTML/Unicode payload must render literally");
                    assertTrue(panel.isBubbleBodyCopyable(0), "Bubble text must remain selectable/copyable");

                    assertFalse(panel.isBubbleOwn(1), "Peer event must align left as incoming");
                    assertEquals("Kasun", panel.bubbleSenderName(1));
                    assertEquals("11:22:33", panel.bubbleDisplayTime(1));
                    assertEquals("Received safely <tag> & ready!", panel.bubbleBodyText(1));
                    assertTrue(panel.isBubbleBodyCopyable(1));

                    String transcript = panel.transcriptText();
                    assertTrue(transcript.contains(ownPayload));
                    assertTrue(transcript.contains("[11:22:33] Kasun: Received safely <tag> & ready!"));
                    assertFalse(transcript.contains("Should not appear in netprog"));
                });

                // 2. Switching rooms clears bubbles and transcript
                panel.joinRoomChat(
                        new RoomDefinition("revision", "Exam Revision"),
                        new RoomBinding("s-amal", "revision", 2L)
                );
                awaitTrue(() -> onEdt(() -> panel.renderedBubbleCount() == 0 && panel.transcriptText().isEmpty()),
                        "clear on switch");
            } finally {
                SwingUtilities.invokeAndWait(panel::dispose);
            }
        }
    }

    @Test
    void avatarInitialsAndIconsHandleSingleMultiAndBlankNames() {
        assertEquals("A", UiTheme.initialsOf("Amal"));
        assertEquals("AP", UiTheme.initialsOf("Amal Perera"));
        assertEquals("?", UiTheme.initialsOf("   "));
        assertEquals(26, UiTheme.avatarIcon("Kasun", 26).getIconWidth());
        assertEquals(30, UiTheme.fileBadgeIcon("slides.pdf").getIconWidth());
        assertEquals(30, UiTheme.fileBadgeIcon("notes.txt").getIconWidth());
    }

    private static boolean onEdt(java.util.function.BooleanSupplier supplier) {
        AtomicBoolean result = new AtomicBoolean(false);
        try {
            SwingUtilities.invokeAndWait(() -> result.set(supplier.getAsBoolean()));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        return result.get();
    }

    private static void awaitTrue(java.util.function.BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(15);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    private static final class EchoMockServer implements AutoCloseable {
        private final ServerSocket ss;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final CopyOnWriteArrayList<Socket> sockets = new CopyOnWriteArrayList<>();
        private volatile Socket latestSocket;
        private volatile RoomBinding latestBinding;
        private int seq = 0;

        private EchoMockServer(ServerSocket ss) {
            this.ss = ss;
            Thread accept = new Thread(() -> {
                while (!closed.get() && !ss.isClosed()) {
                    try {
                        Socket s = ss.accept();
                        sockets.add(s);
                        latestSocket = s;
                        Thread handler = new Thread(() -> handle(s), "chat-bubble-test-peer");
                        handler.setDaemon(true);
                        handler.start();
                    } catch (Exception e) {
                        if (closed.get()) {
                            break;
                        }
                    }
                }
            }, "chat-bubble-test-accept");
            accept.setDaemon(true);
            accept.start();
        }

        static EchoMockServer start() throws Exception {
            ServerSocket ss = new ServerSocket();
            ss.bind(new InetSocketAddress("127.0.0.1", 0));
            return new EchoMockServer(ss);
        }

        int port() {
            return ss.getLocalPort();
        }

        void pushEvent(ChatEvent event) throws Exception {
            Socket s = latestSocket;
            synchronized (s) {
                FrameCodec.writeFrame(s.getOutputStream(), ChatProtocol.buildChatEventFrame(event));
            }
        }

        private void handle(Socket s) {
            try (s) {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                while (!closed.get() && !s.isClosed()) {
                    JsonObject req = FrameCodec.readFrame(in);
                    if (req == null) {
                        break;
                    }
                    String reqId = req.get("id").getAsString();
                    String op = req.get("op").getAsString();
                    JsonObject data = req.getAsJsonObject("data");
                    if (ChatProtocol.OP_SUBSCRIBE.equals(op)) {
                        latestBinding = new RoomBinding(
                                data.get("sessionId").getAsString(),
                                data.get("roomId").getAsString(),
                                data.get("revision").getAsLong()
                        );
                        JsonObject ok = new JsonObject();
                        ok.addProperty("subscribed", true);
                        synchronized (s) {
                            FrameCodec.writeFrame(out, ChatProtocol.buildSuccessResponse(reqId, ok));
                        }
                    } else if (ChatProtocol.OP_CHAT_SEND.equals(op)) {
                        String id = "m-echo-" + (++seq);
                        long now = System.currentTimeMillis();
                        JsonObject ok = new JsonObject();
                        ok.addProperty("messageId", id);
                        RoomBinding b = latestBinding;
                        ChatEvent echo = new ChatEvent(
                                id,
                                b.roomId(),
                                b.sessionId(),
                                "Amal",
                                data.get("text").getAsString(),
                                now,
                                ChatEvent.formatDisplayTime(now)
                        );
                        synchronized (s) {
                            FrameCodec.writeFrame(out, ChatProtocol.buildSuccessResponse(reqId, ok));
                            FrameCodec.writeFrame(out, ChatProtocol.buildChatEventFrame(echo));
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
                ss.close();
            } catch (Exception ignored) {
            }
            for (Socket s : sockets) {
                try {
                    s.close();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
