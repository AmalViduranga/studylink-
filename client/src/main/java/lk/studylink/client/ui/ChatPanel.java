package lk.studylink.client.ui;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.Scrollable;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import lk.studylink.client.chat.ChatClient;
import lk.studylink.client.chat.ChatException;
import lk.studylink.client.chat.ChatListener;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.ChatEvent;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.RoomDefinition;

/**
 * Swing Chat tab panel for Member 5 integrated with Member 1's room lifecycle
 * (SRS Section 2 Figure 1, Section 5.5, F06, F07, Q02, Q03, Q09, T04).
 *
 * <p>All network operations run off the Swing Event Dispatch Thread via {@link ChatClient} on a
 * background executor, while every Swing model and widget update is marshaled onto the EDT with
 * {@link SwingUtilities#invokeLater(Runnable)}.
 */
public final class ChatPanel extends JPanel {

    private static final Color SUBTLE_TEXT_COLOR = UiTheme.TEXT_SECONDARY;
    private static final Color OK_STATUS_COLOR = UiTheme.SUCCESS_GREEN;
    private static final Color ERROR_STATUS_COLOR = UiTheme.ERROR_RED;
    private static final String CARD_EMPTY = "empty";
    private static final String CARD_MESSAGES = "messages";

    private final ChatClient chatClient;
    private final int maxChatTextBytes;
    private final ExecutorService subscriptionExecutor;
    private final ExecutorService sendExecutor;
    private final AtomicLong activeUiGeneration = new AtomicLong(0L);
    private final AtomicLong workerThreadSequence = new AtomicLong(0L);
    private final AtomicBoolean disposed = new AtomicBoolean(false);

    private final JLabel roomTitleLabel = new JLabel("No room joined");
    private final JLabel statusLabel = new JLabel("Disconnected");
    private final CardLayout feedCards = new CardLayout();
    private final JPanel feedArea = new JPanel(feedCards);
    private final JLabel emptyStateLabel = new JLabel("Join a study room to start chatting.", SwingConstants.CENTER);
    private final ScrollableMessageFeed messageFeed = new ScrollableMessageFeed();
    private final JScrollPane messageScrollPane = new JScrollPane(messageFeed);
    private final List<MessageBubbleRow> renderedBubbles = new ArrayList<>();
    private final StringBuilder transcriptLog = new StringBuilder();
    private final JTextField messageField = new JTextField();
    private final JLabel byteCounterLabel = new JLabel("0 / 2048 B");
    private final JButton sendButton = new JButton("Send");

    private volatile RoomBinding activeBinding;
    private volatile long activeAttemptId = 0L;
    private volatile boolean subscribed = false;

    /**
     * Creates a {@link ChatPanel} backed by a new {@link ChatClient} configured from {@code config}.
     */
    public ChatPanel(StudyLinkConfig config) {
        this(
                new ChatClient(Objects.requireNonNull(config, "config must not be null")),
                config.maxChatTextBytes()
        );
    }

    /**
     * Creates a {@link ChatPanel} with an injected {@link ChatClient} and UTF-8 message byte limit.
     */
    public ChatPanel(ChatClient chatClient, int maxChatTextBytes) {
        this.chatClient = Objects.requireNonNull(chatClient, "chatClient must not be null");
        if (maxChatTextBytes < 1) {
            throw new IllegalArgumentException("maxChatTextBytes must be >= 1");
        }
        this.maxChatTextBytes = maxChatTextBytes;
        this.subscriptionExecutor = Executors.newCachedThreadPool(runnable -> {
            Thread t = new Thread(
                    runnable,
                    "studylink-chat-ui-sub-" + workerThreadSequence.incrementAndGet()
            );
            t.setDaemon(true);
            return t;
        });
        this.sendExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread t = new Thread(runnable, "studylink-chat-ui-send");
            t.setDaemon(true);
            return t;
        });

        initializeLayout();
        bindInteractions();
        updateControlsEnabled(false);
    }

    /**
     * Updates the target chat server host and NIO port (from the active room-control connection
     * host and the {@code chatNioTcp} port advertised by {@code HELLO}).
     */
    public void setChatEndpoint(String host, int port) {
        chatClient.setEndpoint(host, port);
    }

    /**
     * Switches the Chat tab to {@code room} using {@code binding}, clearing any prior room
     * transcript and subscribing asynchronously off the EDT.
     */
    public void joinRoomChat(RoomDefinition room, RoomBinding binding) {
        Objects.requireNonNull(room, "room must not be null");
        Objects.requireNonNull(binding, "binding must not be null");
        if (disposed.get()) {
            return;
        }

        long generation = activeUiGeneration.incrementAndGet();
        long attemptId = chatClient.reserveSubscriptionGeneration();
        this.activeBinding = binding;
        this.activeAttemptId = attemptId;
        this.subscribed = false;

        runOnEdt(() -> {
            if (disposed.get() || activeUiGeneration.get() != generation) {
                return;
            }
            roomTitleLabel.setText(room.displayName() + " (" + room.id() + ")");
            clearTranscriptOnEdt("Connecting to " + room.displayName() + "…");
            setStatus("Connecting to " + room.displayName() + "...", SUBTLE_TEXT_COLOR);
            updateControlsEnabled(false);
        });

        try {
            subscriptionExecutor.execute(() -> {
                if (disposed.get() || activeUiGeneration.get() != generation) {
                    chatClient.unsubscribeIfAtMost(attemptId);
                    return;
                }
                try {
                    chatClient.subscribe(
                            attemptId,
                            binding,
                            new ChatListener() {
                                @Override
                                public void onChatEvent(ChatEvent event) {
                                    runOnEdt(() -> {
                                        if (!disposed.get()
                                                && activeUiGeneration.get() == generation
                                                && binding.equals(activeBinding)
                                                && binding.roomId().equals(event.roomId())) {
                                            appendChatEventOnEdt(event);
                                        }
                                    });
                                }

                                @Override
                                public void onDisconnected(String reason) {
                                    runOnEdt(() -> {
                                        if (!disposed.get()
                                                && activeUiGeneration.get() == generation
                                                && binding.equals(activeBinding)) {
                                            subscribed = false;
                                            updateControlsEnabled(false);
                                            setStatus("Disconnected: " + reason, ERROR_STATUS_COLOR);
                                        }
                                    });
                                }

                                @Override
                                public void onError(String errorCode, String message) {
                                    runOnEdt(() -> {
                                        if (!disposed.get()
                                                && activeUiGeneration.get() == generation
                                                && binding.equals(activeBinding)) {
                                            setStatus("Chat error (" + errorCode + "): " + message, ERROR_STATUS_COLOR);
                                        }
                                    });
                                }
                            },
                            () -> disposed.get()
                                    || activeUiGeneration.get() != generation
                                    || !binding.equals(activeBinding)
                    );

                    if (disposed.get() || activeUiGeneration.get() != generation) {
                        chatClient.unsubscribeIfAtMost(attemptId);
                        return;
                    }

                    runOnEdt(() -> {
                        if (!disposed.get()
                                && activeUiGeneration.get() == generation
                                && binding.equals(activeBinding)) {
                            subscribed = true;
                            if (renderedBubbles.isEmpty()) {
                                emptyStateLabel.setText("Connected to " + room.displayName()
                                        + " — no messages yet. Say hello to start the conversation.");
                            }
                            setStatus("Connected to " + room.displayName(), OK_STATUS_COLOR);
                            updateControlsEnabled(true);
                            messageField.requestFocusInWindow();
                        }
                    });
                } catch (ChatException e) {
                    if ("SUPERSEDED".equals(e.errorCode())) {
                        return;
                    }
                    runOnEdt(() -> {
                        if (!disposed.get()
                                && activeUiGeneration.get() == generation
                                && binding.equals(activeBinding)) {
                            subscribed = false;
                            updateControlsEnabled(false);
                            setStatus("Failed to subscribe (" + e.errorCode() + "): " + e.getMessage(),
                                    ERROR_STATUS_COLOR);
                        }
                    });
                } catch (RuntimeException e) {
                    runOnEdt(() -> {
                        if (!disposed.get()
                                && activeUiGeneration.get() == generation
                                && binding.equals(activeBinding)) {
                            subscribed = false;
                            updateControlsEnabled(false);
                            String detail = (e.getMessage() != null && !e.getMessage().isBlank())
                                    ? e.getMessage()
                                    : e.getClass().getSimpleName();
                            setStatus("Failed to subscribe (CONNECTION_FAILED): " + detail,
                                    ERROR_STATUS_COLOR);
                        }
                    });
                }
            });
        } catch (RuntimeException ignoredAfterShutdown) {
            // Worker executor already shut down during disposal
        }
    }

    /**
     * Leaves the current chat room, clears the transcript, and closes the active subscription.
     */
    public void leaveRoomChat() {
        long generation = activeUiGeneration.incrementAndGet();
        long attemptId = chatClient.reserveSubscriptionGeneration();
        this.activeBinding = null;
        this.activeAttemptId = 0L;
        this.subscribed = false;

        runOnEdt(() -> {
            if (activeUiGeneration.get() != generation) {
                return;
            }
            roomTitleLabel.setText("No room joined");
            clearTranscriptOnEdt("Join a study room to start chatting.");
            messageField.setText("");
            setStatus("Disconnected (outside room)", SUBTLE_TEXT_COLOR);
            updateControlsEnabled(false);
        });

        if (disposed.get()) {
            return;
        }
        try {
            subscriptionExecutor.execute(() -> {
                if (!disposed.get()) {
                    chatClient.unsubscribeIfAtMost(attemptId);
                }
            });
        } catch (RuntimeException ignoredAfterShutdown) {
            // Worker executor already shut down during disposal
        }
    }

    /**
     * Sends the text currently entered in the compose field on a background worker thread.
     */
    public void sendCurrentInput() {
        if (disposed.get()) {
            return;
        }
        String text = messageField.getText();
        if (text == null || text.isBlank()) {
            setStatus("Enter a non-empty message before sending.", ERROR_STATUS_COLOR);
            return;
        }
        int utf8Bytes = text.getBytes(StandardCharsets.UTF_8).length;
        if (utf8Bytes > maxChatTextBytes) {
            setStatus("Message is " + utf8Bytes + " UTF-8 bytes (limit is " + maxChatTextBytes + " bytes).",
                    ERROR_STATUS_COLOR);
            return;
        }

        RoomBinding current = this.activeBinding;
        long attemptId = this.activeAttemptId;
        long generation = activeUiGeneration.get();
        if (!subscribed || current == null || attemptId <= 0L) {
            setStatus("Join a room before sending chat messages.", ERROR_STATUS_COLOR);
            return;
        }

        sendButton.setEnabled(false);
        try {
            sendExecutor.execute(() -> {
                if (disposed.get()
                        || activeUiGeneration.get() != generation
                        || !current.equals(activeBinding)
                        || activeAttemptId != attemptId) {
                    return;
                }
                try {
                    chatClient.send(attemptId, current, text);
                    runOnEdt(() -> {
                        if (!disposed.get()
                                && activeUiGeneration.get() == generation
                                && current.equals(activeBinding)
                                && activeAttemptId == attemptId) {
                            messageField.setText("");
                            setStatus("Connected", OK_STATUS_COLOR);
                            updateControlsEnabled(subscribed);
                            messageField.requestFocusInWindow();
                        }
                    });
                } catch (ChatException e) {
                    if ("SUPERSEDED".equals(e.errorCode())) {
                        return;
                    }
                    runOnEdt(() -> {
                        if (!disposed.get()
                                && activeUiGeneration.get() == generation
                                && current.equals(activeBinding)
                                && activeAttemptId == attemptId) {
                            setStatus("Send failed (" + e.errorCode() + "): " + e.getMessage(),
                                    ERROR_STATUS_COLOR);
                            updateControlsEnabled(subscribed);
                        }
                    });
                }
            });
        } catch (RuntimeException ignoredAfterShutdown) {
            // Worker executor already shut down during disposal
        }
    }

    /**
     * Returns the current transcript text (for UI inspection and testing).
     */
    public String transcriptText() {
        return transcriptLog.toString();
    }

    /** Package-private: number of rendered server-delivered message bubbles currently shown. */
    int renderedBubbleCount() {
        return renderedBubbles.size();
    }

    /** Package-private: {@code true} if bubble {@code index} is styled/aligned as an outgoing own message. */
    boolean isBubbleOwn(int index) {
        return renderedBubbles.get(index).own;
    }

    /** Package-private: sender display name rendered in bubble {@code index}. */
    String bubbleSenderName(int index) {
        return renderedBubbles.get(index).senderLabel.getText();
    }

    /** Package-private: timestamp rendered in bubble {@code index}. */
    String bubbleDisplayTime(int index) {
        return renderedBubbles.get(index).timeLabel.getText();
    }

    /** Package-private: literal message body text rendered in bubble {@code index}. */
    String bubbleBodyText(int index) {
        return renderedBubbles.get(index).bodyArea.getText();
    }

    /** Package-private: verifies the message body component is read-only yet selectable for copying. */
    boolean isBubbleBodyCopyable(int index) {
        JTextArea area = renderedBubbles.get(index).bodyArea;
        return !area.isEditable() && area.isEnabled() && area.isFocusable();
    }

    /**
     * Returns the current status label text.
     */
    public String statusText() {
        return statusLabel.getText();
    }

    /**
     * Returns the current room title label text.
     */
    public String roomTitleText() {
        return roomTitleLabel.getText();
    }

    /**
     * Returns the current UTF-8 byte counter label text.
     */
    public String byteCounterText() {
        return byteCounterLabel.getText();
    }

    /**
     * Returns {@code true} if the panel currently holds an active room chat subscription.
     */
    public boolean isSubscribed() {
        return subscribed && !disposed.get() && chatClient.isConnected();
    }

    /**
     * Returns the active {@link RoomBinding} currently associated with this chat panel, or {@code null}.
     */
    public RoomBinding activeBinding() {
        return activeBinding;
    }

    /**
     * Returns the underlying {@link ChatClient}.
     */
    public ChatClient chatClient() {
        return chatClient;
    }

    /**
     * Returns the chat message compose text field.
     */
    public JTextField messageField() {
        return messageField;
    }

    /**
     * Returns the chat Send button.
     */
    public JButton sendButton() {
        return sendButton;
    }

    /**
     * Closes the underlying {@link ChatClient} and background worker executor off the Swing EDT.
     * Safe and idempotent to call multiple times.
     */
    public void dispose() {
        if (!disposed.compareAndSet(false, true)) {
            return;
        }
        activeUiGeneration.incrementAndGet();
        chatClient.reserveSubscriptionGeneration();
        subscribed = false;
        activeBinding = null;
        activeAttemptId = 0L;
        runOnEdt(() -> {
            roomTitleLabel.setText("No room joined");
            clearTranscriptOnEdt("Join a study room to start chatting.");
            messageField.setText("");
            setStatus("Disconnected", SUBTLE_TEXT_COLOR);
            updateControlsEnabled(false);
        });

        Thread cleanupThread = new Thread(() -> {
            try {
                chatClient.close();
            } finally {
                subscriptionExecutor.shutdown();
                sendExecutor.shutdown();
            }
        }, "studylink-chat-ui-cleanup");
        cleanupThread.setDaemon(false);
        cleanupThread.start();
    }

    private void initializeLayout() {
        setLayout(new BorderLayout(0, 10));
        UiTheme.styleCard(this, 12, 14);

        // Top header: room title + live connection status indicator
        JPanel headerPanel = new JPanel(new BorderLayout(8, 2));
        headerPanel.setOpaque(false);
        headerPanel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, UiTheme.BORDER_LIGHT),
                BorderFactory.createEmptyBorder(0, 0, 8, 0)
        ));
        roomTitleLabel.setFont(roomTitleLabel.getFont().deriveFont(Font.BOLD, 15f));
        roomTitleLabel.setForeground(UiTheme.TEXT_PRIMARY);
        statusLabel.setForeground(SUBTLE_TEXT_COLOR);
        statusLabel.setFont(statusLabel.getFont().deriveFont(Font.PLAIN, 12f));
        statusLabel.setIcon(UiTheme.statusDotIcon(8, UiTheme.TEXT_MUTED));
        statusLabel.setIconTextGap(6);
        headerPanel.add(roomTitleLabel, BorderLayout.NORTH);
        headerPanel.add(statusLabel, BorderLayout.SOUTH);
        add(headerPanel, BorderLayout.NORTH);

        // Center: WhatsApp-inspired scrollable bubble feed + clean empty state
        messageFeed.setLayout(new BoxLayout(messageFeed, BoxLayout.Y_AXIS));
        messageFeed.setBackground(UiTheme.SURFACE_SUBTLE);
        messageFeed.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        messageFeed.getAccessibleContext().setAccessibleName("Live room chat transcript");

        messageScrollPane.setBorder(new UiTheme.RoundedLineBorder(UiTheme.BORDER_LIGHT, 10));
        messageScrollPane.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        messageScrollPane.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED);
        messageScrollPane.getViewport().setBackground(UiTheme.SURFACE_SUBTLE);
        messageScrollPane.getVerticalScrollBar().setUnitIncrement(24);
        messageScrollPane.setPreferredSize(new Dimension(500, 280));
        messageScrollPane.getViewport().addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent e) {
                relayoutBubblesOnEdt();
            }
        });

        JPanel emptyPanel = new JPanel(new BorderLayout());
        emptyPanel.setBackground(UiTheme.SURFACE_SUBTLE);
        emptyPanel.setBorder(new UiTheme.RoundedLineBorder(UiTheme.BORDER_LIGHT, 10));
        emptyStateLabel.setForeground(UiTheme.TEXT_MUTED);
        emptyStateLabel.setFont(emptyStateLabel.getFont().deriveFont(Font.PLAIN, 13f));
        emptyPanel.add(emptyStateLabel, BorderLayout.CENTER);

        feedArea.setOpaque(false);
        feedArea.add(emptyPanel, CARD_EMPTY);
        feedArea.add(messageScrollPane, CARD_MESSAGES);
        feedCards.show(feedArea, CARD_EMPTY);
        add(feedArea, BorderLayout.CENTER);

        // Bottom: enlarged compose field, UTF-8 byte counter, and primary blue Send button
        JPanel composePanel = new JPanel(new BorderLayout(8, 0));
        composePanel.setOpaque(false);
        messageField.setFont(messageField.getFont().deriveFont(Font.PLAIN, 13f));
        messageField.getAccessibleContext().setAccessibleName("Chat message input");
        messageField.putClientProperty("JTextField.placeholderText", "Message this room (up to 2,048 UTF-8 bytes)");
        UiTheme.styleTextField(messageField, 38);
        composePanel.add(messageField, BorderLayout.CENTER);

        JPanel rightControls = new JPanel(new BorderLayout(8, 0));
        rightControls.setOpaque(false);
        byteCounterLabel.setText("0 / " + maxChatTextBytes + " B");
        byteCounterLabel.setForeground(SUBTLE_TEXT_COLOR);
        byteCounterLabel.setFont(byteCounterLabel.getFont().deriveFont(Font.PLAIN, 12f));
        byteCounterLabel.setBorder(BorderFactory.createEmptyBorder(0, 4, 0, 2));
        sendButton.getAccessibleContext().setAccessibleName("Send chat message");
        UiTheme.stylePrimaryButton(sendButton);
        Dimension sendPref = sendButton.getPreferredSize();
        sendButton.setPreferredSize(new Dimension(Math.max(82, sendPref.width), 38));
        rightControls.add(byteCounterLabel, BorderLayout.WEST);
        rightControls.add(sendButton, BorderLayout.EAST);
        composePanel.add(rightControls, BorderLayout.EAST);

        add(composePanel, BorderLayout.SOUTH);
    }

    private void bindInteractions() {
        sendButton.addActionListener(e -> sendCurrentInput());
        messageField.addActionListener(e -> sendCurrentInput());
        messageField.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                refreshByteCounter();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                refreshByteCounter();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                refreshByteCounter();
            }
        });
    }

    private void refreshByteCounter() {
        String text = messageField.getText();
        int bytes = (text == null) ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
        byteCounterLabel.setText(bytes + " / " + maxChatTextBytes + " B");
        byteCounterLabel.setForeground(bytes > maxChatTextBytes ? ERROR_STATUS_COLOR : SUBTLE_TEXT_COLOR);
        updateControlsEnabled(subscribed && !disposed.get());
    }

    private void updateControlsEnabled(boolean isSubscribed) {
        boolean canUse = isSubscribed && !disposed.get();
        String text = messageField.getText();
        int bytes = (text == null) ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
        boolean hasValidText = text != null && !text.isBlank() && bytes <= maxChatTextBytes;
        messageField.setEnabled(canUse);
        sendButton.setEnabled(canUse && hasValidText);
    }

    private void clearTranscriptOnEdt(String emptyHint) {
        transcriptLog.setLength(0);
        renderedBubbles.clear();
        messageFeed.removeAll();
        messageFeed.revalidate();
        messageFeed.repaint();
        emptyStateLabel.setText(emptyHint);
        feedCards.show(feedArea, CARD_EMPTY);
    }

    private void appendChatEventOnEdt(ChatEvent event) {
        String line = "[" + event.displayTime() + "] " + event.senderName() + ": " + event.text() + "\n";
        transcriptLog.append(line);

        RoomBinding current = this.activeBinding;
        boolean own = current != null && current.sessionId().equals(event.senderSessionId());
        int viewportWidth = effectiveViewportWidth();
        MessageBubbleRow bubble = new MessageBubbleRow(event, own, viewportWidth);
        if (!renderedBubbles.isEmpty()) {
            messageFeed.add(Box.createVerticalStrut(8));
        }
        renderedBubbles.add(bubble);
        messageFeed.add(bubble);
        feedCards.show(feedArea, CARD_MESSAGES);
        messageFeed.revalidate();
        messageFeed.repaint();

        SwingUtilities.invokeLater(() -> {
            if (!disposed.get()) {
                JScrollBar vertical = messageScrollPane.getVerticalScrollBar();
                vertical.setValue(vertical.getMaximum());
            }
        });
    }

    private void relayoutBubblesOnEdt() {
        if (renderedBubbles.isEmpty()) {
            return;
        }
        int viewportWidth = effectiveViewportWidth();
        for (MessageBubbleRow bubble : renderedBubbles) {
            bubble.updateMaxWidth(viewportWidth);
        }
        messageFeed.revalidate();
        messageFeed.repaint();
    }

    private int effectiveViewportWidth() {
        int width = messageScrollPane.getViewport().getWidth();
        return width > 120 ? width : 500;
    }

    private void setStatus(String text, Color color) {
        statusLabel.setText(text);
        statusLabel.setForeground(color);
        Color dotColor = (color == OK_STATUS_COLOR) ? UiTheme.SUCCESS_GREEN
                : (color == ERROR_STATUS_COLOR) ? UiTheme.ERROR_RED : UiTheme.TEXT_MUTED;
        statusLabel.setIcon(UiTheme.statusDotIcon(8, dotColor));
    }

    private static void runOnEdt(Runnable action) {
        if (SwingUtilities.isEventDispatchThread()) {
            action.run();
        } else {
            SwingUtilities.invokeLater(action);
        }
    }

    /** Scrollable vertical message canvas that tracks viewport width to prevent horizontal overflow. */
    private static final class ScrollableMessageFeed extends JPanel implements Scrollable {

        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(Rectangle visibleRect, int orientation, int direction) {
            return 24;
        }

        @Override
        public int getScrollableBlockIncrement(Rectangle visibleRect, int orientation, int direction) {
            return Math.max(48, visibleRect.height - 24);
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }

    /** Single WhatsApp-style aligned chat bubble rendering literal, selectable, wrappable text. */
    private static final class MessageBubbleRow extends JPanel {

        final boolean own;
        final JLabel senderLabel;
        final JLabel timeLabel;
        final JTextArea bodyArea;
        private final RoundedBubblePanel bubblePanel;

        MessageBubbleRow(ChatEvent event, boolean own, int viewportWidth) {
            super(new FlowLayout(own ? FlowLayout.RIGHT : FlowLayout.LEFT, 0, 0));
            this.own = own;
            setOpaque(false);
            setAlignmentX(LEFT_ALIGNMENT);

            Color fill = own ? UiTheme.SELECTED_BLUE : UiTheme.SURFACE_WHITE;
            Color stroke = own ? UiTheme.SELECTED_BLUE_BORDER : UiTheme.BORDER_LIGHT;
            this.bubblePanel = new RoundedBubblePanel(fill, stroke);
            bubblePanel.setLayout(new BorderLayout(0, 4));
            bubblePanel.setBorder(BorderFactory.createEmptyBorder(8, 12, 8, 12));

            JPanel metaRow = new JPanel(new BorderLayout(14, 0));
            metaRow.setOpaque(false);
            this.senderLabel = new JLabel(event.senderName());
            senderLabel.setFont(senderLabel.getFont().deriveFont(Font.BOLD, 12f));
            senderLabel.setForeground(own ? UiTheme.PRIMARY_BLUE_HOVER : UiTheme.PRIMARY_BLUE);
            this.timeLabel = new JLabel(event.displayTime());
            timeLabel.setFont(timeLabel.getFont().deriveFont(Font.PLAIN, 11f));
            timeLabel.setForeground(UiTheme.TEXT_MUTED);
            metaRow.add(senderLabel, BorderLayout.WEST);
            metaRow.add(timeLabel, BorderLayout.EAST);
            bubblePanel.add(metaRow, BorderLayout.NORTH);

            this.bodyArea = new JTextArea(event.text());
            bodyArea.setEditable(false);
            bodyArea.setLineWrap(true);
            bodyArea.setWrapStyleWord(true);
            bodyArea.setOpaque(false);
            bodyArea.setBorder(null);
            bodyArea.setFont(bodyArea.getFont().deriveFont(Font.PLAIN, 13f));
            bodyArea.setForeground(UiTheme.TEXT_PRIMARY);
            bodyArea.setSelectionColor(UiTheme.PRIMARY_BLUE);
            bodyArea.setSelectedTextColor(UiTheme.SURFACE_WHITE);
            bubblePanel.add(bodyArea, BorderLayout.CENTER);

            add(bubblePanel);
            updateMaxWidth(viewportWidth);
        }

        void updateMaxWidth(int viewportWidth) {
            int maxTextWidth = Math.max(160, Math.min(520, (int) (viewportWidth * 0.72) - 48));
            FontMetrics fm = bodyArea.getFontMetrics(bodyArea.getFont());
            int naturalMaxLine = 0;
            for (String line : bodyArea.getText().split("\n", -1)) {
                naturalMaxLine = Math.max(naturalMaxLine, fm.stringWidth(line));
            }
            int headerMin = senderLabel.getPreferredSize().width + timeLabel.getPreferredSize().width + 18;
            int targetTextWidth = Math.min(maxTextWidth, Math.max(headerMin, naturalMaxLine + 8));

            bodyArea.setSize(new Dimension(targetTextWidth, Short.MAX_VALUE));
            Dimension wrapped = bodyArea.getPreferredSize();
            bodyArea.setPreferredSize(new Dimension(targetTextWidth, Math.max(fm.getHeight(), wrapped.height)));
            bubblePanel.revalidate();
            Dimension rowPref = getPreferredSize();
            setMaximumSize(new Dimension(Integer.MAX_VALUE, rowPref.height));
        }
    }

    private static final class RoundedBubblePanel extends JPanel {
        private final Color fillColor;
        private final Color strokeColor;

        RoundedBubblePanel(Color fillColor, Color strokeColor) {
            this.fillColor = fillColor;
            this.strokeColor = strokeColor;
            setOpaque(false);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(fillColor);
                g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 14, 14);
                g2.setColor(strokeColor);
                g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 14, 14);
            } finally {
                g2.dispose();
            }
            super.paintComponent(g);
        }
    }
}
