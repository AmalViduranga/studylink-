package lk.studylink.client.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.table.DefaultTableModel;
import lk.studylink.client.notes.ClientTlsContexts;
import lk.studylink.client.notes.PrivateNoteException;
import lk.studylink.client.rooms.AdvertisedServicePorts;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.Endpoint;
import lk.studylink.shared.model.FeatureServiceSpec;
import lk.studylink.shared.model.RoomBinding;

/**
 * Main Swing desktop window for the StudyLink student client rendered with FlatLaf Light on the
 * Swing Event Dispatch Thread (SRS Section 2, F02–F04, F06–F07, F13, T02, T04).
 *
 * <p>Hosts both Member 1's interactive {@link RoomLifecyclePanel} (TCP room control and session
 * lifecycle) and Member 5's {@link ChatPanel} (Java NIO live room chat). Connecting and joining
 * or switching a room automatically connects {@link ChatPanel} to the active room-control host and
 * the {@code chatNioTcp} port returned by {@code HELLO}, while leaving, disconnecting, losing
 * connection, or closing the window cleanly unsubscribes and disposes both services off the EDT.
 */
public final class StarterFrame extends JFrame {

    private static final String UI_RESOURCE_PATH = "/studylink-ui.properties";
    private static final int FEATURE_OWNER_COLUMN = 0;
    private static final int FEATURE_STATUS_COLUMN = 5;
    static final String PRIVATE_NOTES_CHECKING_STATUS =
            "Implemented (checking local TLS 1.3 truststore; host listener checked on send)";

    private final RoomLifecyclePanel roomLifecyclePanel;
    private final ChatPanel chatPanel;
    private final DiscoveryConnectionPanel discoveryConnectionPanel;
    private final PresenceRosterPanel presenceRosterPanel;
    private final SharedFilesPanel sharedFilesPanel;
    private final SharedFilesRoomSync sharedFilesSync;
    private final PrivateNoteBar privateNoteBar;
    private final JTable featureTable;
    private final CompletableFuture<Void> privateNotesStatusCheck;
    private final JTabbedPane tabs;
    private final Timer presenceSyncTimer;
    private final AtomicBoolean cleanedUp = new AtomicBoolean(false);
    private RoomBinding lastObservedBinding = null;

    public StarterFrame(StudyLinkConfig config, String configSource) {
        this(
                config,
                configSource,
                new RoomClient(Objects.requireNonNull(config, "config must not be null")),
                new ChatPanel(config),
                privateNotesStatusSupplier(config, System::getenv)
        );
    }

    public StarterFrame(StudyLinkConfig config, String configSource, RoomClient roomClient) {
        this(
                config,
                configSource,
                roomClient,
                new ChatPanel(Objects.requireNonNull(config, "config must not be null")),
                privateNotesStatusSupplier(config, System::getenv)
        );
    }

    public StarterFrame(
            StudyLinkConfig config,
            String configSource,
            RoomClient roomClient,
            ChatPanel chatPanel
    ) {
        this(config, configSource, roomClient, chatPanel, privateNotesStatusSupplier(config, System::getenv));
    }

    StarterFrame(
            StudyLinkConfig config,
            String configSource,
            RoomClient roomClient,
            ChatPanel chatPanel,
            Function<String, String> env
    ) {
        this(
                config,
                configSource,
                roomClient,
                chatPanel,
                privateNotesStatusSupplier(config, env)
        );
    }

    private static Supplier<String> privateNotesStatusSupplier(
            StudyLinkConfig config,
            Function<String, String> env
    ) {
        Objects.requireNonNull(config, "config must not be null");
        Objects.requireNonNull(env, "env must not be null");
        return () -> describePrivateNotesStatus(config, env);
    }

    StarterFrame(
            StudyLinkConfig config,
            String configSource,
            RoomClient roomClient,
            ChatPanel chatPanel,
            Supplier<String> privateNotesStatusSupplier
    ) {
        Objects.requireNonNull(config, "config must not be null");
        Objects.requireNonNull(configSource, "configSource must not be null");
        Objects.requireNonNull(roomClient, "roomClient must not be null");
        Objects.requireNonNull(chatPanel, "chatPanel must not be null");
        Objects.requireNonNull(privateNotesStatusSupplier, "privateNotesStatusSupplier must not be null");

        Properties uiProps = loadUiProperties();
        String title = uiProps.getProperty("app.title", "StudyLink Desktop Client");
        String subtitle = uiProps.getProperty(
                "app.subtitle",
                "Classroom LAN Study Collaboration — Rooms, Discovery, Chat, Shared Files & Private Notes (Java 21 + FlatLaf Light)"
        );
        String statusBanner = uiProps.getProperty(
                "app.status.banner",
                "StudyLink M1–M5 client features are integrated. Closing this window disconnects any active session."
        );
        int width = parseDimension(uiProps.getProperty("window.width"), 980);
        int height = parseDimension(uiProps.getProperty("window.height"), 740);

        setTitle(title);
        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        setPreferredSize(new Dimension(width, height));

        this.chatPanel = chatPanel;
        this.roomLifecyclePanel = new RoomLifecyclePanel(config, roomClient, chatPanel);
        this.presenceRosterPanel = new PresenceRosterPanel(config);
        this.discoveryConnectionPanel = new DiscoveryConnectionPanel(config, endpoint -> {
            roomLifecyclePanel.hostField().setText(endpoint.host());
            roomLifecyclePanel.portField().setText(Integer.toString(endpoint.port()));
            roomLifecyclePanel.displayNameField().requestFocusInWindow();
        });
        // M3 S13: one Shared Files panel for the window's lifetime, kept in step with the joined room by
        // the same 250 ms room-sync timer as presence (no extra timer).
        this.sharedFilesPanel = new SharedFilesPanel();
        this.sharedFilesSync = new SharedFilesRoomSync(
                sharedFilesPanel,
                roomClient,
                config,
                () -> roomLifecyclePanel.isConnectedInUi() ? roomLifecyclePanel.currentBinding() : java.util.Optional.empty(),
                roomLifecyclePanel::listedRooms
        );
        // M4: the "Private note to host…" strip follows the joined room through the same timer (no extra timer).
        this.privateNoteBar = new PrivateNoteBar(
                roomClient,
                config,
                () -> roomLifecyclePanel.isConnectedInUi() ? roomLifecyclePanel.currentBinding() : java.util.Optional.empty(),
                roomLifecyclePanel::listedRooms
        );
        this.presenceSyncTimer = new Timer(250, e -> {
            if (cleanedUp.get()) {
                return;
            }
            syncPresenceWithRoomState(config, roomClient);
            sharedFilesSync.sync();
            privateNoteBar.sync();
        });
        this.presenceSyncTimer.start();

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                cleanupRoomResources();
            }

            @Override
            public void windowClosed(WindowEvent e) {
                cleanupRoomResources();
            }
        });

        JPanel root = new JPanel(new BorderLayout(12, 12));
        root.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));

        // Header panel
        JPanel headerPanel = new JPanel(new BorderLayout(4, 4));
        JLabel titleLabel = new JLabel(title);
        titleLabel.setFont(titleLabel.getFont().deriveFont(Font.BOLD, 18f));
        JLabel subtitleLabel = new JLabel(subtitle);
        subtitleLabel.setForeground(new Color(80, 90, 105));
        headerPanel.add(titleLabel, BorderLayout.NORTH);
        headerPanel.add(subtitleLabel, BorderLayout.SOUTH);
        root.add(headerPanel, BorderLayout.NORTH);

        // Tab 1: Unified Discovery (M2) + Room Session (M1) + Live Chat & Roster (M5 + M2) workspace
        JPanel topWorkspace = new JPanel(new BorderLayout(8, 8));
        topWorkspace.add(discoveryConnectionPanel, BorderLayout.NORTH);
        topWorkspace.add(roomLifecyclePanel, BorderLayout.CENTER);
        topWorkspace.add(privateNoteBar, BorderLayout.SOUTH);

        JPanel chatContainer = new JPanel(new BorderLayout());
        chatContainer.setBorder(BorderFactory.createTitledBorder("4. Live Room Chat (Java NIO — M5)"));
        chatContainer.add(chatPanel, BorderLayout.CENTER);

        JSplitPane bottomSplit = new JSplitPane(
                JSplitPane.HORIZONTAL_SPLIT,
                chatContainer,
                presenceRosterPanel
        );
        bottomSplit.setResizeWeight(0.72);
        bottomSplit.setContinuousLayout(true);
        bottomSplit.setBorder(BorderFactory.createEmptyBorder());

        JSplitPane workspaceSplit = new JSplitPane(
                JSplitPane.VERTICAL_SPLIT,
                topWorkspace,
                bottomSplit
        );
        workspaceSplit.setResizeWeight(0.52);
        workspaceSplit.setContinuousLayout(true);
        workspaceSplit.setBorder(BorderFactory.createEmptyBorder());

        DefaultTableModel featureTableModel = buildFeatureTableModel(config);
        this.featureTable = buildFeatureTable(featureTableModel);
        this.tabs = new JTabbedPane();
        tabs.addTab("Room Session, Discovery & Live Chat (M1 + M2 + M5)", workspaceSplit);
        tabs.addTab("Shared Files", sharedFilesPanel);
        tabs.addTab("Configuration & Service Endpoints", buildOverviewTab(config, configSource, featureTable));
        root.add(tabs, BorderLayout.CENTER);

        // Footer panel with status and close button
        JPanel footerPanel = new JPanel(new BorderLayout(8, 8));
        JLabel statusLabel = new JLabel(statusBanner, SwingConstants.LEFT);
        statusLabel.setBorder(BorderFactory.createEmptyBorder(4, 4, 4, 4));
        footerPanel.add(statusLabel, BorderLayout.CENTER);

        JPanel buttonBar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        JButton closeButton = new JButton("Close Window");
        closeButton.addActionListener(e -> dispose());
        buttonBar.add(closeButton);
        footerPanel.add(buttonBar, BorderLayout.EAST);

        root.add(footerPanel, BorderLayout.SOUTH);

        setContentPane(root);
        pack();
        setLocationRelativeTo(null);
        this.privateNotesStatusCheck = startPrivateNotesStatusCheck(
                featureTableModel,
                findFeatureRow(featureTableModel, "M4"),
                privateNotesStatusSupplier
        );
    }

    /**
     * Returns the embedded {@link RoomLifecyclePanel} managing room connection and membership state.
     */
    public RoomLifecyclePanel roomLifecyclePanel() {
        return roomLifecyclePanel;
    }

    /**
     * Returns the embedded {@link ChatPanel} managing Java NIO live room chat.
     */
    public ChatPanel chatPanel() {
        return chatPanel;
    }

    public DiscoveryConnectionPanel discoveryConnectionPanel() {
        return discoveryConnectionPanel;
    }

    public PresenceRosterPanel presenceRosterPanel() {
        return presenceRosterPanel;
    }

    /**
     * Returns the embedded {@link SharedFilesPanel} (M3 Shared Files tab).
     */
    public SharedFilesPanel sharedFilesPanel() {
        return sharedFilesPanel;
    }

    /** Package-private: the room-to-files synchronizer driven by the room-sync timer. */
    SharedFilesRoomSync sharedFilesSync() {
        return sharedFilesSync;
    }

    /** Package-private: Member 4's "Private note to host…" strip. */
    PrivateNoteBar privateNoteBar() {
        return privateNoteBar;
    }

    /** Package-private: feature overview table shown in the Configuration & Service Endpoints tab. */
    JTable featureTable() {
        return featureTable;
    }

    /** Package-private: completes after the background M4 local TLS readiness check and its EDT update finish. */
    CompletableFuture<Void> privateNotesStatusCheck() {
        return privateNotesStatusCheck;
    }

    /** Package-private: titles of the window's tabs, in order. */
    java.util.List<String> tabTitles() {
        java.util.List<String> titles = new java.util.ArrayList<>();
        for (int i = 0; i < tabs.getTabCount(); i++) {
            titles.add(tabs.getTitleAt(i));
        }
        return titles;
    }

    @Override
    public void dispose() {
        cleanupRoomResources();
        super.dispose();
    }

    static Optional<Endpoint> resolvePresenceEndpoint(RoomClient roomClient, StudyLinkConfig config) {
        Objects.requireNonNull(roomClient, "roomClient must not be null");
        Objects.requireNonNull(config, "config must not be null");
        return roomClient.remoteEndpoint().map(control -> {
            int udpPort = roomClient.advertisedPorts()
                    .map(AdvertisedServicePorts::discoveryUdp)
                    .orElse(config.discoveryPort());
            return new Endpoint(control.getHostString(), udpPort);
        });
    }

    private void syncPresenceWithRoomState(StudyLinkConfig config, RoomClient roomClient) {
        if (cleanedUp.get()) {
            return;
        }
        RoomBinding current = roomLifecyclePanel.isConnectedInUi()
                ? roomLifecyclePanel.currentBinding().orElse(null)
                : null;
        if (Objects.equals(lastObservedBinding, current)) {
            return;
        }
        if (current == null) {
            lastObservedBinding = null;
            presenceRosterPanel.detachRoom();
            return;
        }
        Optional<Endpoint> presenceEndpoint = resolvePresenceEndpoint(roomClient, config);
        if (presenceEndpoint.isEmpty()) {
            if (lastObservedBinding != null) {
                lastObservedBinding = null;
                presenceRosterPanel.detachRoom();
            }
            return;
        }
        lastObservedBinding = current;
        presenceRosterPanel.attachRoom(presenceEndpoint.get(), current);
    }

    private void cleanupRoomResources() {
        if (cleanedUp.compareAndSet(false, true)) {
            presenceSyncTimer.stop();
            try {
                roomLifecyclePanel.dispose();
            } finally {
                try {
                    discoveryConnectionPanel.dispose();
                } finally {
                    try {
                        presenceRosterPanel.dispose();
                    } finally {
                        try {
                            chatPanel.dispose();
                        } finally {
                            try {
                                sharedFilesPanel.dispose(); // cancels transfers and listings, stops its threads
                            } finally {
                                privateNoteBar.dispose(); // M4: stops the note thread, disposes the dialog
                            }
                        }
                    }
                }
            }
        }
    }

    private static JPanel buildOverviewTab(StudyLinkConfig config, String configSource, JTable featureTable) {
        JPanel centerPanel = new JPanel(new BorderLayout(10, 10));
        centerPanel.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

        JPanel summaryPanel = buildSummaryPanel(config, configSource);
        centerPanel.add(summaryPanel, BorderLayout.NORTH);

        JScrollPane tableScroll = new JScrollPane(featureTable);
        tableScroll.setBorder(BorderFactory.createTitledBorder("Feature Modules & Server Endpoints (SRS Baseline)"));
        centerPanel.add(tableScroll, BorderLayout.CENTER);
        return centerPanel;
    }

    private static JPanel buildSummaryPanel(StudyLinkConfig config, String configSource) {
        JPanel panel = new JPanel(new GridLayout(0, 2, 12, 6));
        panel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder("Effective Non-Secret Configuration"),
                BorderFactory.createEmptyBorder(8, 8, 8, 8)
        ));

        String roomsText = config.rooms().stream()
                .map(r -> r.displayName() + " (" + r.id() + ")")
                .collect(Collectors.joining(", "));

        panel.add(new JLabel("Configuration Source:"));
        panel.add(new JLabel(configSource));

        panel.add(new JLabel("Target Host & Server ID:"));
        panel.add(new JLabel(config.serverHost() + " [" + config.serverId() + "]"));

        panel.add(new JLabel("Discovery Interface:"));
        panel.add(new JLabel(config.networkInterface()));

        panel.add(new JLabel("Predefined Study Rooms:"));
        panel.add(new JLabel(roomsText));

        panel.add(new JLabel("Client TLS TrustStore:"));
        panel.add(new JLabel(config.tlsClientTrustStore() + " (" + config.tlsProtocol() + ")"));

        panel.add(new JLabel("Host File Data Directory:"));
        panel.add(new JLabel(config.dataDir() + " (max file: " + (config.maxFileSizeBytes() / (1024 * 1024)) + " MiB)"));

        return panel;
    }

    private CompletableFuture<Void> startPrivateNotesStatusCheck(
            DefaultTableModel model,
            int privateNotesRow,
            Supplier<String> statusSupplier
    ) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        if (privateNotesRow < 0) {
            completion.complete(null);
            return completion;
        }
        Thread worker = new Thread(() -> {
            try {
                String resolvedStatus = statusSupplier.get();
                if (cleanedUp.get() || resolvedStatus == null) {
                    completion.complete(null);
                    return;
                }
                SwingUtilities.invokeLater(() -> {
                    try {
                        if (!cleanedUp.get() && isDisplayable()) {
                            model.setValueAt(resolvedStatus, privateNotesRow, FEATURE_STATUS_COLUMN);
                        }
                    } finally {
                        completion.complete(null);
                    }
                });
            } catch (Throwable t) {
                completion.completeExceptionally(t);
            }
        }, "studylink-overview-tls-check");
        worker.setDaemon(true);
        worker.start();
        return completion;
    }

    private static DefaultTableModel buildFeatureTableModel(StudyLinkConfig config) {
        String[] columns = {"Owner", "Package", "Port", "Transport / API", "Responsibility", "Status"};
        List<FeatureServiceSpec> services = FeatureServiceSpec.plannedServices(config);
        DefaultTableModel model = new DefaultTableModel(columns, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };

        for (FeatureServiceSpec spec : services) {
            model.addRow(new Object[]{
                    spec.ownerCode(),
                    spec.featureName(),
                    spec.port(),
                    spec.transport(),
                    spec.summary(),
                    initialFeatureStatusText(spec)
            });
        }
        return model;
    }

    private static JTable buildFeatureTable(DefaultTableModel model) {
        JTable table = new JTable(model);
        table.setRowHeight(26);
        table.getTableHeader().setReorderingAllowed(false);
        table.getColumnModel().getColumn(0).setPreferredWidth(55);
        table.getColumnModel().getColumn(1).setPreferredWidth(85);
        table.getColumnModel().getColumn(2).setPreferredWidth(65);
        table.getColumnModel().getColumn(3).setPreferredWidth(210);
        table.getColumnModel().getColumn(4).setPreferredWidth(260);
        table.getColumnModel().getColumn(5).setPreferredWidth(300);
        return table;
    }

    private static int findFeatureRow(DefaultTableModel model, String ownerCode) {
        for (int row = 0; row < model.getRowCount(); row++) {
            if (ownerCode.equals(model.getValueAt(row, FEATURE_OWNER_COLUMN))) {
                return row;
            }
        }
        return -1;
    }

    static String initialFeatureStatusText(FeatureServiceSpec spec) {
        return switch (spec.ownerCode()) {
            case "M1" -> "Implemented (RoomClient + Swing Room Workspace)";
            case "M2" -> "Implemented (DiscoveryClient + PresenceClient)";
            case "M3" -> "Implemented (FileClient + Shared Files tab)";
            case "M4" -> PRIVATE_NOTES_CHECKING_STATUS;
            case "M5" -> "Implemented (ChatClient + Swing Live Room Chat)";
            default -> spec.status();
        };
    }

    static String featureStatusText(
            FeatureServiceSpec spec,
            StudyLinkConfig config,
            Function<String, String> env
    ) {
        if ("M4".equals(spec.ownerCode())) {
            return describePrivateNotesStatus(config, env);
        }
        return initialFeatureStatusText(spec);
    }

    static String describePrivateNotesStatus(StudyLinkConfig config, Function<String, String> env) {
        Objects.requireNonNull(config, "config must not be null");
        Objects.requireNonNull(env, "env must not be null");
        Path trustStore = ClientTlsContexts.resolveStorePath(config.tlsClientTrustStore());
        if (!Files.isRegularFile(trustStore)) {
            return "Implemented (TLS 1.3 client truststore missing; host listener checked on send)";
        }
        String password = env.apply(ClientTlsContexts.TRUSTSTORE_PASSWORD_ENV);
        if (password == null || password.isBlank()) {
            return "Implemented (TLS 1.3 client password unset; host listener checked on send)";
        }
        try {
            ClientTlsContexts.fromConfig(config, env);
            return "Implemented (TLS 1.3 truststore ready; host listener verified on send)";
        } catch (PrivateNoteException e) {
            return "Implemented (TLS 1.3 client truststore invalid; host listener checked on send)";
        }
    }

    private static Properties loadUiProperties() {
        Properties props = new Properties();
        try (InputStream in = StarterFrame.class.getResourceAsStream(UI_RESOURCE_PATH)) {
            if (in != null) {
                try (InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                    props.load(reader);
                }
            }
        } catch (IOException ignored) {
            // Fall back to default window text and dimensions
        }
        return props;
    }

    private static int parseDimension(String value, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed >= 320 ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
