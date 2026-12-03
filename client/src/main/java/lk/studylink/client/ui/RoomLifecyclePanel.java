package lk.studylink.client.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.GridLayout;
import java.awt.Insets;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import lk.studylink.client.rooms.AdvertisedServicePorts;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.client.rooms.RoomClientException;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.RoomDefinition;
import lk.studylink.shared.model.SessionInfo;

/**
 * Swing room-control and membership lifecycle panel for Member 1 (SRS Sections 2, 5.1, 6.3, F02–F04, F13, T02).
 *
 * <h2>EDT &amp; Networking Discipline</h2>
 * <ul>
 *   <li>All TCP room-control operations ({@code HELLO}, {@code LIST_ROOMS}, {@code JOIN}, {@code LEAVE},
 *       {@code QUIT}) execute off the Swing Event Dispatch Thread on a single-thread background
 *       worker using {@link RoomClient} and its automatic {@code PING} heartbeat.</li>
 *   <li>Every Swing widget and model mutation runs strictly on the Swing EDT via
 *       {@link SwingUtilities#invokeLater(Runnable)}.</li>
 *   <li>Visible session, room catalogue, and active {@link RoomBinding} states are derived strictly
 *       from successful server responses. Failed room switches preserve the previous valid binding,
 *       duplicate display names ({@code NAME_IN_USE}) or unreachable servers are reported clearly
 *       while keeping inputs ready for retry, and disconnecting or closing the window releases the
 *       session cleanly.</li>
 * </ul>
 */
public final class RoomLifecyclePanel extends JPanel {

    private static final Color SUBTLE_COLOR = UiTheme.TEXT_SECONDARY;
    private static final Color CONNECTED_COLOR = UiTheme.SUCCESS_GREEN;
    private static final Color ERROR_COLOR = UiTheme.ERROR_RED;
    private static final int LIVENESS_POLL_MS = 400;

    private final StudyLinkConfig config;
    private final RoomClient roomClient;
    private final ExecutorService workerExecutor;
    private final AtomicLong uiGeneration = new AtomicLong(1L);
    private final AtomicBoolean disposed = new AtomicBoolean(false);
    private final AtomicBoolean lastNetworkIoOffEdt = new AtomicBoolean(true);
    private final AtomicBoolean lastUiUpdateOnEdt = new AtomicBoolean(true);

    private final JTextField hostField = new JTextField(16);
    private final JTextField portField = new JTextField(6);
    private final JTextField displayNameField = new JTextField(16);
    private final JButton connectButton = new JButton("Connect");
    private final JButton disconnectButton = new JButton("Disconnect");

    private final DefaultListModel<RoomDefinition> roomListModel = new DefaultListModel<>();
    private final JList<RoomDefinition> roomList = new JList<>(roomListModel);
    private final JButton joinSwitchButton = new JButton("Join / switch");
    private final JButton leaveButton = new JButton("Leave");
    private final JButton refreshRoomsButton = new JButton("Refresh");

    private final JLabel sessionHeading = new JLabel("Disconnected");
    private final JLabel connectionStateLabel = new JLabel("Disconnected");
    private final JLabel sessionSummaryLabel = new JLabel("None");
    private final JLabel activeRoomLabel = new JLabel("None (outside all rooms)");
    private final JLabel servicePortsLabel = new JLabel("Not advertised");
    private final JLabel statusBannerLabel =
            new JLabel("Enter server host, control port, and display name, then click Connect.");

    private final Timer livenessTimer;

    private volatile ChatPanel chatPanel;
    private String activeControlHost;
    private boolean connectedInUi = false;
    private boolean operationInFlight = false;
    private SessionInfo visibleSession = null;
    private AdvertisedServicePorts visiblePorts = null;
    private RoomBinding visibleBinding = null;
    private List<RoomDefinition> visibleRooms = List.of();

    /**
     * Creates a room lifecycle panel backed by a new {@link RoomClient} configured from {@code config}.
     */
    public RoomLifecyclePanel(StudyLinkConfig config) {
        this(
                Objects.requireNonNull(config, "config must not be null"),
                new RoomClient(config),
                null
        );
    }

    /**
     * Creates a room lifecycle panel with an explicit {@link StudyLinkConfig} and {@link RoomClient}.
     */
    public RoomLifecyclePanel(StudyLinkConfig config, RoomClient roomClient) {
        this(config, roomClient, null);
    }

    /**
     * Creates a room lifecycle panel wired to a companion {@link ChatPanel}.
     */
    public RoomLifecyclePanel(StudyLinkConfig config, RoomClient roomClient, ChatPanel chatPanel) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.roomClient = Objects.requireNonNull(roomClient, "roomClient must not be null");
        this.chatPanel = chatPanel;
        this.activeControlHost = config.serverHost();
        this.workerExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread t = new Thread(runnable, "studylink-rooms-ui-worker");
            t.setDaemon(true);
            return t;
        });

        initializeLayout();
        bindActions();
        updateControlStatesOnEdt();

        this.livenessTimer = new Timer(LIVENESS_POLL_MS, e -> pollConnectionLivenessOnEdt());
        this.livenessTimer.start();
    }

    /**
     * Attaches or replaces the companion {@link ChatPanel} notified on room join, switch, leave,
     * disconnect, connection loss, and window disposal.
     */
    public void bindChatPanel(ChatPanel chatPanel) {
        this.chatPanel = chatPanel;
    }

    /**
     * Initiates an asynchronous {@code HELLO} + {@code LIST_ROOMS} connection using the current
     * host, port, and display-name fields. Network I/O runs off the EDT and all UI state updates
     * run on the EDT before the returned future completes.
     */
    public CompletableFuture<Optional<SessionInfo>> connectAsync() {
        CompletableFuture<Optional<SessionInfo>> result = new CompletableFuture<>();
        runOnEdt(() -> {
            recordUiUpdateThread();
            if (disposed.get()) {
                result.complete(Optional.empty());
                return;
            }
            if (operationInFlight) {
                setStatusBannerOnEdt("Another room-control operation is already in progress.", ERROR_COLOR);
                result.complete(Optional.ofNullable(visibleSession));
                return;
            }

            String host = hostField.getText() == null ? "" : hostField.getText().trim();
            String portText = portField.getText() == null ? "" : portField.getText().trim();
            String displayName = displayNameField.getText() == null ? "" : displayNameField.getText();

            if (host.isEmpty()) {
                setStatusBannerOnEdt("Enter a non-blank server hostname or IPv4 address.", ERROR_COLOR);
                result.complete(Optional.empty());
                return;
            }

            final int port;
            try {
                port = Integer.parseInt(portText);
                if (port < 1 || port > 65_535) {
                    throw new NumberFormatException("Port out of range");
                }
            } catch (NumberFormatException ex) {
                setStatusBannerOnEdt("Control port must be an integer between 1 and 65535.", ERROR_COLOR);
                result.complete(Optional.empty());
                return;
            }

            long gen = uiGeneration.incrementAndGet();
            operationInFlight = true;
            connectionStateLabel.setText("Connecting to " + host + ":" + port + "...");
            connectionStateLabel.setForeground(SUBTLE_COLOR);
            setStatusBannerOnEdt(
                    "Connecting to " + host + ":" + port + " as '" + displayName.trim() + "'...",
                    SUBTLE_COLOR
            );
            updateControlStatesOnEdt();

            workerExecutor.execute(() -> {
                recordNetworkThread();
                if (disposed.get() || uiGeneration.get() != gen) {
                    runOnEdt(() -> result.complete(Optional.empty()));
                    return;
                }
                try {
                    SessionInfo session = roomClient.connect(
                            host,
                            port,
                            displayName,
                            () -> disposed.get() || uiGeneration.get() != gen
                    );
                    if (disposed.get() || uiGeneration.get() != gen) {
                        roomClient.close();
                        runOnEdt(() -> result.complete(Optional.empty()));
                        return;
                    }
                    List<RoomDefinition> rooms;
                    try {
                        rooms = roomClient.listRooms();
                    } catch (IOException listEx) {
                        roomClient.close();
                        throw listEx;
                    }
                    if (disposed.get() || uiGeneration.get() != gen) {
                        roomClient.close();
                        runOnEdt(() -> result.complete(Optional.empty()));
                        return;
                    }
                    AdvertisedServicePorts ports = roomClient.advertisedPorts().orElse(null);

                    runOnEdt(() -> {
                        recordUiUpdateThread();
                        if (disposed.get() || uiGeneration.get() != gen) {
                            result.complete(Optional.empty());
                            return;
                        }
                        operationInFlight = false;
                        applyConnectedStateOnEdt(host, port, session, ports, rooms);
                        result.complete(Optional.of(session));
                    });
                } catch (IOException ex) {
                    if (disposed.get()) {
                        roomClient.close();
                    }
                    runOnEdt(() -> {
                        recordUiUpdateThread();
                        if (disposed.get() || uiGeneration.get() != gen) {
                            result.complete(Optional.empty());
                            return;
                        }
                        operationInFlight = false;
                        applyDisconnectedStateOnEdt(formatErrorBanner("Connection failed", ex), true);
                        result.complete(Optional.empty());
                    });
                }
            });
        });
        return result;
    }

    /**
     * Refreshes the configured room catalogue from the server via {@code LIST_ROOMS} off the EDT.
     */
    public CompletableFuture<List<RoomDefinition>> refreshRoomsAsync() {
        CompletableFuture<List<RoomDefinition>> result = new CompletableFuture<>();
        runOnEdt(() -> {
            recordUiUpdateThread();
            if (disposed.get() || !connectedInUi || operationInFlight) {
                result.complete(visibleRooms);
                return;
            }
            long gen = uiGeneration.get();
            operationInFlight = true;
            setStatusBannerOnEdt("Refreshing room catalogue from server...", SUBTLE_COLOR);
            updateControlStatesOnEdt();

            workerExecutor.execute(() -> {
                recordNetworkThread();
                try {
                    List<RoomDefinition> rooms = roomClient.listRooms();
                    runOnEdt(() -> {
                        recordUiUpdateThread();
                        if (disposed.get() || uiGeneration.get() != gen) {
                            result.complete(List.of());
                            return;
                        }
                        operationInFlight = false;
                        updateRoomListModelOnEdt(rooms);
                        setStatusBannerOnEdt(
                                "Loaded " + rooms.size() + " study rooms from server.",
                                CONNECTED_COLOR
                        );
                        updateControlStatesOnEdt();
                        result.complete(rooms);
                    });
                } catch (IOException ex) {
                    runOnEdt(() -> {
                        recordUiUpdateThread();
                        if (disposed.get() || uiGeneration.get() != gen) {
                            result.complete(List.of());
                            return;
                        }
                        operationInFlight = false;
                        handlePostConnectFailureOnEdt("Failed to refresh rooms", ex);
                        result.complete(visibleRooms);
                    });
                }
            });
        });
        return result;
    }

    /**
     * Joins or switches to the currently selected room in {@link #roomList()}.
     */
    public CompletableFuture<Optional<RoomBinding>> joinSelectedRoomAsync() {
        CompletableFuture<Optional<RoomBinding>> result = new CompletableFuture<>();
        runOnEdt(() -> {
            recordUiUpdateThread();
            RoomDefinition selected = roomList.getSelectedValue();
            if (selected == null) {
                setStatusBannerOnEdt("Select a room, then choose Join / switch.", ERROR_COLOR);
                result.complete(Optional.ofNullable(visibleBinding));
                return;
            }
            joinRoomAsync(selected.id()).whenComplete((binding, err) -> {
                if (err != null) {
                    result.completeExceptionally(err);
                } else {
                    result.complete(binding);
                }
            });
        });
        return result;
    }

    /**
     * Joins or switches to {@code roomId} via {@code JOIN} off the EDT and updates visible
     * room binding state on the EDT from the server's response.
     */
    public CompletableFuture<Optional<RoomBinding>> joinRoomAsync(String roomId) {
        Objects.requireNonNull(roomId, "roomId must not be null");
        CompletableFuture<Optional<RoomBinding>> result = new CompletableFuture<>();
        runOnEdt(() -> {
            recordUiUpdateThread();
            if (disposed.get() || !connectedInUi) {
                setStatusBannerOnEdt("Connect to a server before joining a room.", ERROR_COLOR);
                result.complete(Optional.empty());
                return;
            }
            if (operationInFlight) {
                setStatusBannerOnEdt("Another room-control operation is already in progress.", ERROR_COLOR);
                result.complete(Optional.ofNullable(visibleBinding));
                return;
            }

            long gen = uiGeneration.get();
            operationInFlight = true;
            setStatusBannerOnEdt("Joining room '" + roomId.trim() + "'...", SUBTLE_COLOR);
            updateControlStatesOnEdt();

            workerExecutor.execute(() -> {
                recordNetworkThread();
                try {
                    RoomBinding newBinding = roomClient.joinRoom(roomId);
                    runOnEdt(() -> {
                        recordUiUpdateThread();
                        if (disposed.get() || uiGeneration.get() != gen) {
                            result.complete(Optional.empty());
                            return;
                        }
                        operationInFlight = false;
                        visibleBinding = newBinding;
                        selectRoomInListOnEdt(newBinding.roomId());
                        activeRoomLabel.setText(formatActiveRoomText(newBinding));
                        activeRoomLabel.setForeground(CONNECTED_COLOR);
                        setStatusBannerOnEdt(
                                "Joined room " + formatActiveRoomText(newBinding) + ".",
                                CONNECTED_COLOR
                        );
                        updateControlStatesOnEdt();
                        notifyChatJoinedOnEdt(newBinding);
                        result.complete(Optional.of(newBinding));
                    });
                } catch (IOException ex) {
                    runOnEdt(() -> {
                        recordUiUpdateThread();
                        if (disposed.get() || uiGeneration.get() != gen) {
                            result.complete(Optional.empty());
                            return;
                        }
                        operationInFlight = false;
                        handlePostConnectFailureOnEdt("Room join rejected", ex);
                        result.complete(Optional.ofNullable(visibleBinding));
                    });
                }
            });
        });
        return result;
    }

    /**
     * Leaves the currently active room via {@code LEAVE} off the EDT while keeping the session
     * connected.
     */
    public CompletableFuture<Optional<String>> leaveRoomAsync() {
        CompletableFuture<Optional<String>> result = new CompletableFuture<>();
        runOnEdt(() -> {
            recordUiUpdateThread();
            if (disposed.get() || !connectedInUi) {
                setStatusBannerOnEdt("Not connected to a server.", ERROR_COLOR);
                result.complete(Optional.empty());
                return;
            }
            if (operationInFlight) {
                setStatusBannerOnEdt("Another room-control operation is already in progress.", ERROR_COLOR);
                result.complete(Optional.empty());
                return;
            }

            long gen = uiGeneration.get();
            operationInFlight = true;
            setStatusBannerOnEdt("Leaving current room...", SUBTLE_COLOR);
            updateControlStatesOnEdt();

            workerExecutor.execute(() -> {
                recordNetworkThread();
                try {
                    Optional<String> leftRoomId = roomClient.leaveRoom();
                    runOnEdt(() -> {
                        recordUiUpdateThread();
                        if (disposed.get() || uiGeneration.get() != gen) {
                            result.complete(Optional.empty());
                            return;
                        }
                        operationInFlight = false;
                        visibleBinding = roomClient.currentBinding().orElse(null);
                        activeRoomLabel.setText(formatActiveRoomText(visibleBinding));
                        activeRoomLabel.setForeground(SUBTLE_COLOR);
                        String leftDesc = leftRoomId.map(id -> "'" + id + "'").orElse("active room");
                        setStatusBannerOnEdt(
                                "Left " + leftDesc + ". Session remains connected.",
                                CONNECTED_COLOR
                        );
                        updateControlStatesOnEdt();
                        notifyChatLeftOnEdt();
                        result.complete(leftRoomId);
                    });
                } catch (IOException ex) {
                    runOnEdt(() -> {
                        recordUiUpdateThread();
                        if (disposed.get() || uiGeneration.get() != gen) {
                            result.complete(Optional.empty());
                            return;
                        }
                        operationInFlight = false;
                        handlePostConnectFailureOnEdt("Leave room failed", ex);
                        result.complete(Optional.empty());
                    });
                }
            });
        });
        return result;
    }

    /**
     * Disconnects the active session via {@link RoomClient#close()} off the EDT, releasing the
     * student's display name on the server and resetting the UI for reconnect.
     */
    public CompletableFuture<Void> disconnectAsync() {
        CompletableFuture<Void> result = new CompletableFuture<>();
        runOnEdt(() -> {
            recordUiUpdateThread();
            if (disposed.get()) {
                result.complete(null);
                return;
            }
            long gen = uiGeneration.incrementAndGet();
            operationInFlight = true;
            setStatusBannerOnEdt("Disconnecting from server...", SUBTLE_COLOR);
            updateControlStatesOnEdt();

            workerExecutor.execute(() -> {
                recordNetworkThread();
                roomClient.close();
                runOnEdt(() -> {
                    recordUiUpdateThread();
                    if (!disposed.get() && uiGeneration.get() == gen) {
                        operationInFlight = false;
                        applyDisconnectedStateOnEdt(
                                "Disconnected from server. Display name released; ready to reconnect.",
                                false
                        );
                    }
                    result.complete(null);
                });
            });
        });
        return result;
    }

    /**
     * Stops the UI liveness timer, immediately marks the panel disposed on the EDT, and closes
     * the underlying {@link RoomClient} and worker executor off the EDT on an independent
     * non-daemon cleanup thread so pending or active network operations are cancelled without
     * blocking the Swing EDT. Safe and idempotent to call multiple times across
     * {@code windowClosing}, {@code windowClosed}, and {@code dispose()}.
     */
    public void dispose() {
        if (!disposed.compareAndSet(false, true)) {
            return;
        }
        uiGeneration.incrementAndGet();
        livenessTimer.stop();
        ChatPanel panelToDispose = this.chatPanel;
        if (panelToDispose != null) {
            panelToDispose.dispose();
        }
        runOnEdt(() -> {
            recordUiUpdateThread();
            operationInFlight = false;
            applyDisconnectedStateOnEdt(
                    "Disconnected from server. Display name released.",
                    false
            );
        });

        Thread cleanupThread = new Thread(() -> {
            try {
                recordNetworkThread();
                roomClient.close();
            } finally {
                workerExecutor.shutdown();
            }
        }, "studylink-rooms-ui-cleanup");
        cleanupThread.setDaemon(false);
        cleanupThread.start();
    }

    // --- Component & state accessors for UI composition and tests ---

    public JTextField hostField() {
        return hostField;
    }

    public JTextField portField() {
        return portField;
    }

    public JTextField displayNameField() {
        return displayNameField;
    }

    public JButton connectButton() {
        return connectButton;
    }

    public JButton disconnectButton() {
        return disconnectButton;
    }

    public JList<RoomDefinition> roomList() {
        return roomList;
    }

    public JButton joinSwitchButton() {
        return joinSwitchButton;
    }

    public JButton leaveButton() {
        return leaveButton;
    }

    public JButton refreshRoomsButton() {
        return refreshRoomsButton;
    }

    public String connectionStateText() {
        return connectionStateLabel.getText();
    }

    public String sessionSummaryText() {
        return sessionSummaryLabel.getText();
    }

    public String activeRoomText() {
        return activeRoomLabel.getText();
    }

    public String servicePortsText() {
        return servicePortsLabel.getText();
    }

    public String statusBannerText() {
        return statusBannerLabel.getText();
    }

    public boolean isConnectedInUi() {
        return connectedInUi;
    }

    public Optional<SessionInfo> currentSession() {
        return Optional.ofNullable(visibleSession);
    }

    public Optional<RoomBinding> currentBinding() {
        return Optional.ofNullable(visibleBinding);
    }

    public List<RoomDefinition> listedRooms() {
        return visibleRooms;
    }

    public boolean lastNetworkIoRanOffEdt() {
        return lastNetworkIoOffEdt.get();
    }

    public boolean lastUiUpdateRanOnEdt() {
        return lastUiUpdateOnEdt.get();
    }

    private void initializeLayout() {
        setLayout(new BorderLayout(0, 12));
        setOpaque(false);
        setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 0));

        // Connection card
        JPanel connectionCard = UiTheme.createCardPanel(new BorderLayout(0, 8), 12, 12);
        connectionCard.add(UiTheme.sectionTitle("Connection"), BorderLayout.NORTH);

        JPanel connectionPanel = new JPanel(new GridBagLayout());
        connectionPanel.setOpaque(false);

        hostField.setText(config.serverHost());
        hostField.getAccessibleContext().setAccessibleName("Server host or IPv4 address");
        UiTheme.styleTextField(hostField, 32);

        portField.setText(Integer.toString(config.roomsPort()));
        portField.getAccessibleContext().setAccessibleName("Server TCP control port");
        UiTheme.styleTextField(portField, 32);

        displayNameField.putClientProperty(
                "JTextField.placeholderText",
                "2–24 chars (letters, digits, spaces)"
        );
        displayNameField.getAccessibleContext().setAccessibleName("Student display name");
        UiTheme.styleTextField(displayNameField, 32);

        connectButton.setMnemonic(java.awt.event.KeyEvent.VK_C);
        connectButton.getAccessibleContext().setAccessibleName("Connect to server");
        UiTheme.styleSuccessButton(connectButton);
        disconnectButton.getAccessibleContext().setAccessibleName("Disconnect from server");
        UiTheme.styleDangerButton(disconnectButton);

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 2, 2, 2);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.anchor = GridBagConstraints.LINE_START;
        gbc.gridx = 0;
        gbc.gridy = 0;
        gbc.weightx = 1;
        connectionPanel.add(fieldLabel("Server host", hostField), gbc);
        gbc.gridx = 1;
        gbc.weightx = 0;
        connectionPanel.add(fieldLabel("Port", portField), gbc);
        gbc.gridy++;
        gbc.gridx = 0;
        gbc.weightx = 1;
        gbc.insets = new Insets(0, 2, 6, 4);
        hostField.setColumns(10);
        connectionPanel.add(hostField, gbc);
        gbc.gridx = 1;
        gbc.weightx = 0;
        gbc.insets = new Insets(0, 2, 6, 2);
        portField.setColumns(6);
        portField.setMinimumSize(portField.getPreferredSize());
        connectionPanel.add(portField, gbc);
        gbc.gridx = 0;
        gbc.gridwidth = 2;
        gbc.weightx = 1;
        gbc.gridy++;
        gbc.insets = new Insets(2, 2, 2, 2);
        connectionPanel.add(fieldLabel("Display name", displayNameField), gbc);
        gbc.gridy++;
        gbc.insets = new Insets(0, 2, 8, 2);
        connectionPanel.add(displayNameField, gbc);
        gbc.gridy++;
        gbc.insets = new Insets(2, 2, 0, 2);
        JPanel sessionButtons = new JPanel(new GridLayout(1, 2, 8, 0));
        sessionButtons.setOpaque(false);
        sessionButtons.add(connectButton);
        sessionButtons.add(disconnectButton);
        connectionPanel.add(sessionButtons, gbc);
        connectionCard.add(connectionPanel, BorderLayout.CENTER);
        add(connectionCard, BorderLayout.NORTH);

        // Study rooms card
        JPanel roomsPanel = UiTheme.createCardPanel(new BorderLayout(0, 8), 12, 12);
        roomsPanel.add(UiTheme.sectionTitle("Study rooms"), BorderLayout.NORTH);

        roomList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        roomList.setVisibleRowCount(5);
        roomList.setBackground(UiTheme.SURFACE_WHITE);
        roomList.setFixedCellHeight(52);
        roomList.getAccessibleContext().setAccessibleName("Available study rooms");
        roomList.setCellRenderer((list, room, index, isSelected, cellHasFocus) -> {
            JPanel row = new JPanel(new BorderLayout(8, 0));
            row.setOpaque(true);
            boolean active = visibleBinding != null && room != null && room.id().equals(visibleBinding.roomId());
            row.setBackground(isSelected ? UiTheme.SELECTED_BLUE : UiTheme.SURFACE_WHITE);
            row.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, isSelected ? 3 : 0, 1, 0,
                            isSelected ? UiTheme.PRIMARY_BLUE : UiTheme.BORDER_LIGHT),
                    BorderFactory.createEmptyBorder(6, isSelected ? 7 : 10, 6, 10)
            ));

            JPanel textStack = new JPanel(new GridLayout(2, 1, 0, 1));
            textStack.setOpaque(false);
            JLabel nameLabel = new JLabel(room == null ? "" : room.displayName());
            nameLabel.setFont(nameLabel.getFont().deriveFont(active || isSelected ? Font.BOLD : Font.PLAIN, 13f));
            nameLabel.setForeground(UiTheme.TEXT_PRIMARY);
            JLabel idLabel = new JLabel(room == null ? "" : room.id());
            idLabel.setFont(idLabel.getFont().deriveFont(Font.PLAIN, 11f));
            idLabel.setForeground(UiTheme.TEXT_MUTED);
            textStack.add(nameLabel);
            textStack.add(idLabel);
            row.add(textStack, BorderLayout.CENTER);

            if (active) {
                JLabel badge = UiTheme.createBadgeLabel("Active", UiTheme.SUCCESS_GREEN_SOFT, UiTheme.SUCCESS_GREEN);
                badge.setIcon(UiTheme.statusDotIcon(7, UiTheme.SUCCESS_GREEN));
                badge.setIconTextGap(5);
                JPanel badgeWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 6));
                badgeWrap.setOpaque(false);
                badgeWrap.add(badge);
                row.add(badgeWrap, BorderLayout.EAST);
            }
            return row;
        });

        JScrollPane roomScroll = new JScrollPane(roomList);
        UiTheme.styleScrollPane(roomScroll);
        roomScroll.setPreferredSize(new Dimension(240, 140));
        roomsPanel.add(roomScroll, BorderLayout.CENTER);

        JPanel roomButtons = new JPanel(new GridLayout(0, 1, 0, 6));
        roomButtons.setOpaque(false);
        joinSwitchButton.setMnemonic(java.awt.event.KeyEvent.VK_J);
        joinSwitchButton.getAccessibleContext().setAccessibleName("Join or switch to selected study room");
        UiTheme.stylePrimaryButton(joinSwitchButton);
        leaveButton.getAccessibleContext().setAccessibleName("Leave current study room");
        UiTheme.styleSoftDangerButton(leaveButton);
        refreshRoomsButton.getAccessibleContext().setAccessibleName("Refresh study room list");
        UiTheme.styleNeutralButton(refreshRoomsButton);
        roomButtons.add(joinSwitchButton);
        roomButtons.add(leaveButton);
        roomButtons.add(refreshRoomsButton);
        roomsPanel.add(roomButtons, BorderLayout.SOUTH);

        add(roomsPanel, BorderLayout.CENTER);

        sessionHeading.setFont(sessionHeading.getFont().deriveFont(Font.BOLD, 12f));
        sessionHeading.setForeground(UiTheme.TEXT_SECONDARY);
        sessionHeading.setIcon(UiTheme.statusDotIcon(9, UiTheme.TEXT_MUTED));
        sessionHeading.setIconTextGap(7);
        sessionHeading.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 4));
        statusBannerLabel.setFont(statusBannerLabel.getFont().deriveFont(Font.PLAIN, 12f));
    }

    private static JLabel fieldLabel(String text, JTextField field) {
        return UiTheme.fieldCaption(text, field);
    }

    JLabel sessionHeading() {
        return sessionHeading;
    }

    JLabel roomFeedback() {
        return statusBannerLabel;
    }

    JPanel sessionDetails() {
        JPanel card = UiTheme.createCardPanel(new BorderLayout(6, 6), 10, 14);
        card.add(UiTheme.sectionTitle("Session details"), BorderLayout.NORTH);

        JPanel statePanel = new JPanel(new GridBagLayout());
        statePanel.setOpaque(false);

        connectionStateLabel.setFont(connectionStateLabel.getFont().deriveFont(Font.BOLD));
        connectionStateLabel.setForeground(SUBTLE_COLOR);
        activeRoomLabel.setFont(activeRoomLabel.getFont().deriveFont(Font.BOLD));
        activeRoomLabel.setForeground(SUBTLE_COLOR);
        sessionSummaryLabel.setForeground(UiTheme.TEXT_PRIMARY);
        servicePortsLabel.setForeground(UiTheme.TEXT_PRIMARY);

        addStateRow(statePanel, 0, "Connection Status:", connectionStateLabel);
        addStateRow(statePanel, 1, "Registered Session:", sessionSummaryLabel);
        addStateRow(statePanel, 2, "Active Study Room:", activeRoomLabel);
        addStateRow(statePanel, 3, "Advertised Ports:", servicePortsLabel);

        card.add(statePanel, BorderLayout.CENTER);
        return card;
    }

    private static void addStateRow(JPanel panel, int row, String title, JLabel valueLabel) {
        GridBagConstraints labelGbc = new GridBagConstraints();
        labelGbc.gridx = 0;
        labelGbc.gridy = row;
        labelGbc.anchor = GridBagConstraints.WEST;
        labelGbc.insets = new Insets(3, 0, 3, 14);
        JLabel keyLabel = new JLabel(title);
        keyLabel.setForeground(UiTheme.TEXT_SECONDARY);
        keyLabel.setFont(keyLabel.getFont().deriveFont(Font.BOLD, 12f));
        keyLabel.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 4));
        panel.add(keyLabel, labelGbc);

        GridBagConstraints valGbc = new GridBagConstraints();
        valGbc.gridx = 1;
        valGbc.gridy = row;
        valGbc.weightx = 1.0;
        valGbc.fill = GridBagConstraints.HORIZONTAL;
        valGbc.anchor = GridBagConstraints.WEST;
        valGbc.insets = new Insets(3, 0, 3, 0);
        valueLabel.setMinimumSize(new Dimension(0, valueLabel.getPreferredSize().height));
        panel.add(valueLabel, valGbc);
    }

    private void bindActions() {
        connectButton.addActionListener(e -> connectAsync());
        displayNameField.addActionListener(e -> {
            if (connectButton.isEnabled()) {
                connectAsync();
            }
        });
        disconnectButton.addActionListener(e -> disconnectAsync());
        joinSwitchButton.addActionListener(e -> joinSelectedRoomAsync());
        leaveButton.addActionListener(e -> leaveRoomAsync());
        refreshRoomsButton.addActionListener(e -> refreshRoomsAsync());
        roomList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                updateControlStatesOnEdt();
            }
        });
    }

    private void applyConnectedStateOnEdt(
            String host,
            int port,
            SessionInfo session,
            AdvertisedServicePorts ports,
            List<RoomDefinition> rooms
    ) {
        this.connectedInUi = true;
        this.activeControlHost = host;
        this.visibleSession = session;
        this.visiblePorts = ports;
        this.visibleBinding = roomClient.currentBinding().orElse(null);

        ChatPanel attachedChat = this.chatPanel;
        if (attachedChat != null && !disposed.get()) {
            int chatPort = (ports != null) ? ports.chatNioTcp() : config.chatPort();
            attachedChat.setChatEndpoint(host, chatPort);
            attachedChat.leaveRoomChat();
        }

        connectionStateLabel.setText("Connected (" + host + ":" + port + ")");
        connectionStateLabel.setForeground(CONNECTED_COLOR);

        sessionSummaryLabel.setText(session.displayName() + " [" + session.sessionId() + "]");
        activeRoomLabel.setText(formatActiveRoomText(visibleBinding));
        activeRoomLabel.setForeground(visibleBinding != null ? CONNECTED_COLOR : SUBTLE_COLOR);

        if (ports != null) {
            servicePortsLabel.setText(
                    "UDP " + ports.discoveryUdp()
                            + " | Rooms " + ports.roomsTcp()
                            + " | Chat " + ports.chatNioTcp()
                            + " | Files " + ports.filesTcp()
                            + " | Notes " + ports.notesTlsTcp()
            );
        } else {
            servicePortsLabel.setText("Not advertised");
        }

        updateRoomListModelOnEdt(rooms);
        setStatusBannerOnEdt(
                "Connected as '" + session.displayName() + "' (" + session.sessionId()
                        + "). Loaded " + rooms.size() + " study rooms.",
                CONNECTED_COLOR
        );
        updateControlStatesOnEdt();
    }

    private void applyDisconnectedStateOnEdt(String bannerMessage, boolean isError) {
        this.connectedInUi = false;
        this.visibleSession = null;
        this.visiblePorts = null;
        this.visibleBinding = null;
        this.visibleRooms = List.of();

        roomListModel.clear();
        connectionStateLabel.setText("Disconnected");
        connectionStateLabel.setForeground(isError ? ERROR_COLOR : SUBTLE_COLOR);
        sessionSummaryLabel.setText("None");
        activeRoomLabel.setText("None (outside all rooms)");
        activeRoomLabel.setForeground(SUBTLE_COLOR);
        servicePortsLabel.setText("Not advertised");

        setStatusBannerOnEdt(bannerMessage, isError ? ERROR_COLOR : SUBTLE_COLOR);
        updateControlStatesOnEdt();
        notifyChatLeftOnEdt();
    }

    private void notifyChatJoinedOnEdt(RoomBinding binding) {
        ChatPanel attachedChat = this.chatPanel;
        if (attachedChat == null || disposed.get() || binding == null) {
            return;
        }
        String host = (activeControlHost != null && !activeControlHost.isBlank())
                ? activeControlHost
                : config.serverHost();
        int chatPort = (visiblePorts != null) ? visiblePorts.chatNioTcp() : config.chatPort();
        attachedChat.setChatEndpoint(host, chatPort);
        RoomDefinition confirmedRoom = resolveRoomDefinition(binding.roomId());
        attachedChat.joinRoomChat(confirmedRoom, binding);
    }

    private void notifyChatLeftOnEdt() {
        ChatPanel attachedChat = this.chatPanel;
        if (attachedChat != null && !disposed.get()) {
            attachedChat.leaveRoomChat();
        }
    }

    private RoomDefinition resolveRoomDefinition(String roomId) {
        for (RoomDefinition room : visibleRooms) {
            if (room.id().equals(roomId)) {
                return room;
            }
        }
        for (RoomDefinition room : config.rooms()) {
            if (room.id().equals(roomId)) {
                return room;
            }
        }
        return new RoomDefinition(roomId, roomId);
    }

    private void handlePostConnectFailureOnEdt(String prefix, IOException ex) {
        if (!roomClient.isConnected()
                || (ex instanceof RoomClientException rce && rce.isConnectionInvalidated())) {
            applyDisconnectedStateOnEdt(
                    formatErrorBanner(prefix + " (connection lost)", ex),
                    true
            );
            return;
        }
        // Correlated server error (e.g. UNKNOWN_ROOM): preserve connection and previous RoomBinding
        this.visibleBinding = roomClient.currentBinding().orElse(null);
        activeRoomLabel.setText(formatActiveRoomText(visibleBinding));
        activeRoomLabel.setForeground(visibleBinding != null ? CONNECTED_COLOR : SUBTLE_COLOR);
        if (visibleBinding != null) {
            selectRoomInListOnEdt(visibleBinding.roomId());
        }
        setStatusBannerOnEdt(formatErrorBanner(prefix, ex), ERROR_COLOR);
        updateControlStatesOnEdt();
    }

    private void pollConnectionLivenessOnEdt() {
        if (disposed.get() || operationInFlight) {
            return;
        }
        if (connectedInUi && !roomClient.isConnected()) {
            uiGeneration.incrementAndGet();
            applyDisconnectedStateOnEdt(
                    "Disconnected from server (connection closed or session expired). You may reconnect.",
                    true
            );
        }
    }

    private void updateRoomListModelOnEdt(List<RoomDefinition> rooms) {
        String previousSelectionId = Optional.ofNullable(roomList.getSelectedValue())
                .map(RoomDefinition::id)
                .orElseGet(() -> visibleBinding != null ? visibleBinding.roomId() : null);

        this.visibleRooms = List.copyOf(rooms);
        roomListModel.clear();
        for (RoomDefinition room : visibleRooms) {
            roomListModel.addElement(room);
        }

        if (previousSelectionId != null) {
            selectRoomInListOnEdt(previousSelectionId);
        } else if (!visibleRooms.isEmpty()) {
            roomList.setSelectedIndex(0);
        }
    }

    private void selectRoomInListOnEdt(String roomId) {
        for (int i = 0; i < roomListModel.size(); i++) {
            if (roomListModel.get(i).id().equals(roomId)) {
                roomList.setSelectedIndex(i);
                return;
            }
        }
    }

    private void updateControlStatesOnEdt() {
        if (connectedInUi && visibleSession != null) {
            String room = visibleBinding == null ? "Choose a room" : resolveRoomDefinition(visibleBinding.roomId()).displayName();
            sessionHeading.setText("Connected as " + visibleSession.displayName() + "  ·  " + room);
            sessionHeading.setForeground(UiTheme.TEXT_PRIMARY);
            sessionHeading.setIcon(UiTheme.statusDotIcon(9, UiTheme.SUCCESS_GREEN));
        } else {
            sessionHeading.setText(connectionStateLabel.getText());
            sessionHeading.setForeground(UiTheme.TEXT_SECONDARY);
            sessionHeading.setIcon(UiTheme.statusDotIcon(9, UiTheme.TEXT_MUTED));
        }
        roomList.repaint();
        boolean idle = !operationInFlight && !disposed.get();
        hostField.setEnabled(idle && !connectedInUi);
        portField.setEnabled(idle && !connectedInUi);
        displayNameField.setEnabled(idle && !connectedInUi);
        connectButton.setEnabled(idle && !connectedInUi);

        disconnectButton.setEnabled(idle && connectedInUi);
        roomList.setEnabled(idle && connectedInUi);
        joinSwitchButton.setEnabled(idle && connectedInUi && roomList.getSelectedValue() != null);
        leaveButton.setEnabled(idle && connectedInUi && visibleBinding != null);
        refreshRoomsButton.setEnabled(idle && connectedInUi);
    }

    private String formatActiveRoomText(RoomBinding binding) {
        if (binding == null) {
            return "None (outside all rooms)";
        }
        String displayName = visibleRooms.stream()
                .filter(r -> r.id().equals(binding.roomId()))
                .map(RoomDefinition::displayName)
                .findFirst()
                .orElse(binding.roomId());
        return displayName + " (" + binding.roomId() + ") - Revision " + binding.revision();
    }

    private static String formatErrorBanner(String prefix, IOException ex) {
        if (ex instanceof RoomClientException rce && rce.errorCode().isPresent()) {
            return prefix + " [" + rce.errorCode().get() + "]: " + rce.getMessage();
        }
        String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        return prefix + ": " + msg;
    }

    private void setStatusBannerOnEdt(String text, Color color) {
        statusBannerLabel.setText(text);
        statusBannerLabel.setToolTipText(text);
        statusBannerLabel.setForeground(color);
    }

    private void recordNetworkThread() {
        lastNetworkIoOffEdt.set(!SwingUtilities.isEventDispatchThread());
    }

    private void recordUiUpdateThread() {
        lastUiUpdateOnEdt.set(SwingUtilities.isEventDispatchThread());
    }

    private static void runOnEdt(Runnable action) {
        if (SwingUtilities.isEventDispatchThread()) {
            action.run();
        } else {
            SwingUtilities.invokeLater(action);
        }
    }
}
