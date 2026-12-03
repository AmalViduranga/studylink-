package lk.studylink.client.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.event.KeyEvent;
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
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
import lk.studylink.client.notes.ClientTlsContexts;
import lk.studylink.client.notes.PrivateNoteException;
import lk.studylink.client.rooms.AdvertisedServicePorts;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.Endpoint;
import lk.studylink.shared.model.FeatureServiceSpec;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.SessionInfo;

/**
 * Main Swing desktop window for the StudyLink student client rendered with
 * FlatLaf Light on the
 * Swing Event Dispatch Thread (SRS Section 2, F02–F04, F06–F07, F13, T02, T04).
 *
 * <p>
 * Hosts both Member 1's interactive {@link RoomLifecyclePanel} (TCP room
 * control and session
 * lifecycle) and Member 5's {@link ChatPanel} (Java NIO live room chat).
 * Connecting and joining
 * or switching a room automatically connects {@link ChatPanel} to the active
 * room-control host and
 * the {@code chatNioTcp} port returned by {@code HELLO}, while leaving,
 * disconnecting, losing
 * connection, or closing the window cleanly unsubscribes and disposes both
 * services off the EDT.
 */
public final class StarterFrame extends JFrame {

    private static final String UI_RESOURCE_PATH = "/studylink-ui.properties";
    private static final int FEATURE_OWNER_MODEL_COLUMN = 0;
    private static final int FEATURE_STATUS_MODEL_COLUMN = 5;
    static final String PRIVATE_NOTES_CHECKING_STATUS = "Implemented (checking local TLS 1.3 truststore; host listener checked on send)";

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
                privateNotesStatusSupplier(config, System::getenv));
    }

    public StarterFrame(StudyLinkConfig config, String configSource, RoomClient roomClient) {
        this(
                config,
                configSource,
                roomClient,
                new ChatPanel(Objects.requireNonNull(config, "config must not be null")),
                privateNotesStatusSupplier(config, System::getenv));
    }

    public StarterFrame(
            StudyLinkConfig config,
            String configSource,
            RoomClient roomClient,
            ChatPanel chatPanel) {
        this(config, configSource, roomClient, chatPanel, privateNotesStatusSupplier(config, System::getenv));
    }

    StarterFrame(
            StudyLinkConfig config,
            String configSource,
            RoomClient roomClient,
            ChatPanel chatPanel,
            Function<String, String> env) {
        this(
                config,
                configSource,
                roomClient,
                chatPanel,
                privateNotesStatusSupplier(config, env));
    }

    private static Supplier<String> privateNotesStatusSupplier(
            StudyLinkConfig config,
            Function<String, String> env) {
        Objects.requireNonNull(config, "config must not be null");
        Objects.requireNonNull(env, "env must not be null");
        return () -> describePrivateNotesStatus(config, env);
    }

    StarterFrame(
            StudyLinkConfig config,
            String configSource,
            RoomClient roomClient,
            ChatPanel chatPanel,
            Supplier<String> privateNotesStatusSupplier) {
        Objects.requireNonNull(config, "config must not be null");
        Objects.requireNonNull(configSource, "configSource must not be null");
        Objects.requireNonNull(roomClient, "roomClient must not be null");
        Objects.requireNonNull(chatPanel, "chatPanel must not be null");
        Objects.requireNonNull(privateNotesStatusSupplier, "privateNotesStatusSupplier must not be null");

        Properties uiProps = loadUiProperties();
        String title = uiProps.getProperty("app.title", "StudyLink Desktop Client");
        int width = parseDimension(uiProps.getProperty("window.width"), 980);
        int height = parseDimension(uiProps.getProperty("window.height"), 740);

        setTitle(title);
        setIconImages(UiTheme.appWindowIcons());
        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        Rectangle available = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        setPreferredSize(new Dimension(Math.min(width, available.width), Math.min(height, available.height)));

        this.chatPanel = chatPanel;
        this.roomLifecyclePanel = new RoomLifecyclePanel(config, roomClient, chatPanel);
        this.tabs = new JTabbedPane();
        this.presenceRosterPanel = new PresenceRosterPanel(config);
        this.discoveryConnectionPanel = new DiscoveryConnectionPanel(config, endpoint -> {
            roomLifecyclePanel.hostField().setText(endpoint.host());
            roomLifecyclePanel.portField().setText(Integer.toString(endpoint.port()));
            tabs.setSelectedIndex(0);
            roomLifecyclePanel.displayNameField().requestFocusInWindow();
        });
        // M3 S13: one Shared Files panel for the window's lifetime, kept in step with
        // the joined room by
        // the same 250 ms room-sync timer as presence (no extra timer).
        this.sharedFilesPanel = new SharedFilesPanel();
        this.sharedFilesSync = new SharedFilesRoomSync(
                sharedFilesPanel,
                roomClient,
                config,
                () -> roomLifecyclePanel.isConnectedInUi() ? roomLifecyclePanel.currentBinding()
                        : java.util.Optional.empty(),
                roomLifecyclePanel::listedRooms);
        // M4: the "Private note to host…" strip follows the joined room through the
        // same timer (no extra timer).
        this.privateNoteBar = new PrivateNoteBar(
                roomClient,
                config,
                () -> roomLifecyclePanel.isConnectedInUi() ? roomLifecyclePanel.currentBinding()
                        : java.util.Optional.empty(),
                roomLifecyclePanel::listedRooms);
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

        JPanel root = new JPanel(new BorderLayout(0, 0));
        root.setBackground(UiTheme.WORKSPACE_BG);

        // Light-blue top application header with icon, title, and live connection/room
        // status pill
        JPanel header = new JPanel(new BorderLayout(16, 0));
        header.setBackground(UiTheme.HEADER_LIGHT_BLUE);
        header.setOpaque(true);
        header.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, UiTheme.HEADER_BORDER),
                BorderFactory.createEmptyBorder(11, 18, 11, 18)));

        JPanel brandPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        brandPanel.setOpaque(false);
        JLabel iconLabel = new JLabel(UiTheme.appIcon(30));
        JPanel titleStack = new JPanel();
        titleStack.setOpaque(false);
        titleStack.setLayout(new BoxLayout(titleStack, BoxLayout.Y_AXIS));
        JLabel titleLabel = new JLabel(title);
        titleLabel.setFont(titleLabel.getFont().deriveFont(Font.BOLD, 20f));
        titleLabel.setForeground(UiTheme.TEXT_PRIMARY);
        JLabel subtitleLabel = new JLabel("Classroom LAN Study Collaboration");
        subtitleLabel.setFont(subtitleLabel.getFont().deriveFont(Font.PLAIN, 12f));
        subtitleLabel.setForeground(UiTheme.TEXT_SECONDARY);
        subtitleLabel.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 8));
        titleStack.add(titleLabel);
        titleStack.add(subtitleLabel);
        brandPanel.add(iconLabel);
        brandPanel.add(titleStack);
        header.add(brandPanel, BorderLayout.WEST);

        JLabel session = roomLifecyclePanel.sessionHeading();
        session.getAccessibleContext().setAccessibleName("Current student and study room");
        session.setHorizontalAlignment(SwingConstants.RIGHT);
        JPanel statusPill = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        statusPill.setBackground(UiTheme.SURFACE_WHITE);
        statusPill.setOpaque(true);
        statusPill.setBorder(BorderFactory.createCompoundBorder(
                new UiTheme.RoundedLineBorder(UiTheme.HEADER_BORDER, 16),
                BorderFactory.createEmptyBorder(5, 12, 5, 14)));
        statusPill.add(session);
        JPanel statusWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 2));
        statusWrap.setOpaque(false);
        statusWrap.add(statusPill);
        header.add(statusWrap, BorderLayout.EAST);
        root.add(header, BorderLayout.NORTH);

        // Main workspace body
        JPanel body = new JPanel(new BorderLayout(0, 10));
        body.setBackground(UiTheme.WORKSPACE_BG);
        body.setBorder(BorderFactory.createEmptyBorder(10, 14, 12, 14));

        JPanel conversation = new JPanel(new BorderLayout(0, 10));
        conversation.setOpaque(false);
        conversation.add(chatPanel, BorderLayout.CENTER);
        conversation.add(privateNoteBar, BorderLayout.SOUTH);

        JPanel workspace = new JPanel(new BorderLayout(12, 0));
        workspace.setBackground(UiTheme.WORKSPACE_BG);
        workspace.setBorder(BorderFactory.createEmptyBorder(10, 4, 4, 4));
        roomLifecyclePanel.setPreferredSize(new Dimension(276, 440));
        presenceRosterPanel.setPreferredSize(new Dimension(214, 440));
        workspace.add(roomLifecyclePanel, BorderLayout.WEST);
        workspace.add(conversation, BorderLayout.CENTER);
        workspace.add(presenceRosterPanel, BorderLayout.EAST);
        workspace.setPreferredSize(new Dimension(960, 460));
        JScrollPane workspaceScroll = new JScrollPane(workspace);
        workspaceScroll.setBorder(BorderFactory.createEmptyBorder());
        workspaceScroll.getViewport().setBackground(UiTheme.WORKSPACE_BG);
        workspaceScroll.getHorizontalScrollBar().setUnitIncrement(24);
        workspaceScroll.getVerticalScrollBar().setUnitIncrement(24);

        DefaultTableModel featureTableModel = buildFeatureTableModel(config);
        this.featureTable = buildFeatureTable(featureTableModel);

        JScrollPane findServerScroll = new JScrollPane(discoveryConnectionPanel);
        findServerScroll.setBorder(BorderFactory.createEmptyBorder());
        findServerScroll.getViewport().setBackground(UiTheme.WORKSPACE_BG);
        findServerScroll.getVerticalScrollBar().setUnitIncrement(20);

        JPanel overview = buildOverviewTab(config, configSource, featureTable, roomLifecyclePanel.sessionDetails());
        JScrollPane overviewScroll = new JScrollPane(overview);
        overviewScroll.setBorder(BorderFactory.createEmptyBorder());
        overviewScroll.getViewport().setBackground(UiTheme.WORKSPACE_BG);
        overviewScroll.getVerticalScrollBar().setUnitIncrement(20);
        overviewScroll.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);

        tabs.setBackground(UiTheme.WORKSPACE_BG);
        tabs.setForeground(UiTheme.TEXT_PRIMARY);
        tabs.setFont(tabs.getFont().deriveFont(Font.BOLD, 13f));
        tabs.addTab("Study Room", UiTheme.studyRoomTabIcon(UiTheme.PRIMARY_BLUE), workspaceScroll);
        tabs.addTab("Find Server", UiTheme.findServerTabIcon(UiTheme.TEXT_SECONDARY), findServerScroll);
        tabs.addTab("Shared Files", UiTheme.sharedFilesTabIcon(UiTheme.TEXT_SECONDARY), sharedFilesPanel);
        tabs.addTab("Overview", UiTheme.overviewTabIcon(UiTheme.TEXT_SECONDARY), overviewScroll);
        for (int index = 0; index < tabs.getTabCount(); index++) {
            tabs.setMnemonicAt(index, KeyEvent.VK_1 + index);
        }
        tabs.addChangeListener(e -> updateTabIcons(tabs));
        body.add(tabs, BorderLayout.CENTER);

        JPanel footerPanel = new JPanel(new BorderLayout(12, 0));
        footerPanel.setOpaque(false);
        footerPanel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, UiTheme.BORDER_LIGHT),
                BorderFactory.createEmptyBorder(8, 2, 0, 2)));
        footerPanel.add(roomLifecyclePanel.roomFeedback(), BorderLayout.CENTER);
        JPanel buttonBar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        buttonBar.setOpaque(false);
        JButton closeButton = new JButton("Close Window");
        UiTheme.styleNeutralButton(closeButton);
        closeButton.addActionListener(e -> dispose());
        buttonBar.add(closeButton);
        footerPanel.add(buttonBar, BorderLayout.EAST);

        body.add(footerPanel, BorderLayout.SOUTH);
        root.add(body, BorderLayout.CENTER);

        setContentPane(root);
        pack();
        setLocationRelativeTo(null);
        this.privateNotesStatusCheck = startPrivateNotesStatusCheck(
                featureTableModel,
                findFeatureRow(featureTableModel, "M4"),
                privateNotesStatusSupplier);
    }

    /**
     * Returns the embedded {@link RoomLifecyclePanel} managing room connection and
     * membership state.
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

    /**
     * Package-private: the room-to-files synchronizer driven by the room-sync
     * timer.
     */
    SharedFilesRoomSync sharedFilesSync() {
        return sharedFilesSync;
    }

    /** Package-private: Member 4's "Private note to host…" strip. */
    PrivateNoteBar privateNoteBar() {
        return privateNoteBar;
    }

    /** Package-private: feature overview table shown in the Overview tab. */
    JTable featureTable() {
        return featureTable;
    }

    /**
     * Package-private: completes after the background M4 local TLS readiness check
     * and its EDT update finish.
     */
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
        String localName = roomLifecyclePanel.isConnectedInUi()
                ? roomLifecyclePanel.currentSession().map(SessionInfo::displayName).orElse(null)
                : null;
        presenceRosterPanel.setLocalDisplayName(localName);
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

    private static void updateTabIcons(JTabbedPane tabs) {
        int selected = tabs.getSelectedIndex();
        tabs.setIconAt(0, UiTheme.studyRoomTabIcon(selected == 0 ? UiTheme.PRIMARY_BLUE : UiTheme.TEXT_SECONDARY));
        tabs.setIconAt(1, UiTheme.findServerTabIcon(selected == 1 ? UiTheme.PRIMARY_BLUE : UiTheme.TEXT_SECONDARY));
        tabs.setIconAt(2, UiTheme.sharedFilesTabIcon(selected == 2 ? UiTheme.PRIMARY_BLUE : UiTheme.TEXT_SECONDARY));
        tabs.setIconAt(3, UiTheme.overviewTabIcon(selected == 3 ? UiTheme.PRIMARY_BLUE : UiTheme.TEXT_SECONDARY));
    }

    private static JPanel buildOverviewTab(
            StudyLinkConfig config,
            String configSource,
            JTable featureTable,
            JPanel sessionDetailsPanel) {
        JPanel centerPanel = new JPanel(new BorderLayout(10, 10));
        centerPanel.setBackground(UiTheme.WORKSPACE_BG);
        centerPanel.setBorder(BorderFactory.createEmptyBorder(10, 8, 10, 8));

        JPanel topCards = new JPanel();
        topCards.setOpaque(false);
        topCards.setLayout(new BoxLayout(topCards, BoxLayout.Y_AXIS));
        JPanel summaryPanel = buildSummaryPanel(config, configSource);
        summaryPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
        sessionDetailsPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
        topCards.add(sessionDetailsPanel);
        topCards.add(Box.createVerticalStrut(8));
        topCards.add(summaryPanel);
        centerPanel.add(topCards, BorderLayout.NORTH);

        JPanel servicesCard = UiTheme.createCardPanel(new BorderLayout(6, 6), 10, 14);
        servicesCard.add(UiTheme.sectionTitle("Network Services & Readiness"), BorderLayout.NORTH);
        JScrollPane tableScroll = new JScrollPane(featureTable);
        UiTheme.styleScrollPane(tableScroll);
        tableScroll.setPreferredSize(new Dimension(760, 185));
        servicesCard.add(tableScroll, BorderLayout.CENTER);
        centerPanel.add(servicesCard, BorderLayout.CENTER);
        return centerPanel;
    }

    private static JPanel buildSummaryPanel(StudyLinkConfig config, String configSource) {
        JPanel card = UiTheme.createCardPanel(new BorderLayout(6, 6), 10, 14);
        card.add(UiTheme.sectionTitle("Effective Non-Secret Configuration"), BorderLayout.NORTH);

        JPanel grid = new JPanel(new GridBagLayout());
        grid.setOpaque(false);

        String roomsText = config.rooms().stream()
                .map(r -> r.displayName() + " (" + r.id() + ")")
                .collect(Collectors.joining(", "));

        addSummaryRow(grid, 0, "Configuration Source:", configSource);
        addSummaryRow(grid, 1, "Target Host & Server ID:", config.serverHost() + " [" + config.serverId() + "]");
        addSummaryRow(grid, 2, "Discovery Interface:", config.networkInterface());
        addSummaryRow(grid, 3, "Predefined Study Rooms:", roomsText);
        addSummaryRow(grid, 4, "Client TLS TrustStore:",
                config.tlsClientTrustStore() + " (" + config.tlsProtocol() + ")");
        addSummaryRow(grid, 5, "Host File Data Directory:",
                config.dataDir() + " (max file: " + (config.maxFileSizeBytes() / (1024 * 1024)) + " MiB)");

        card.add(grid, BorderLayout.CENTER);
        return card;
    }

    private static void addSummaryRow(JPanel panel, int row, String labelText, String valueText) {
        GridBagConstraints keyGbc = new GridBagConstraints();
        keyGbc.gridx = 0;
        keyGbc.gridy = row;
        keyGbc.anchor = GridBagConstraints.WEST;
        keyGbc.insets = new Insets(2, 0, 2, 14);
        JLabel keyLabel = new JLabel(labelText);
        keyLabel.setForeground(UiTheme.TEXT_SECONDARY);
        keyLabel.setFont(keyLabel.getFont().deriveFont(Font.BOLD, 12f));
        keyLabel.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 4));
        panel.add(keyLabel, keyGbc);

        GridBagConstraints valGbc = new GridBagConstraints();
        valGbc.gridx = 1;
        valGbc.gridy = row;
        valGbc.weightx = 1.0;
        valGbc.fill = GridBagConstraints.HORIZONTAL;
        valGbc.anchor = GridBagConstraints.WEST;
        valGbc.insets = new Insets(2, 0, 2, 0);
        JLabel valLabel = new JLabel(valueText);
        valLabel.setForeground(UiTheme.TEXT_PRIMARY);
        valLabel.setToolTipText(valueText);
        valLabel.setMinimumSize(new Dimension(0, valLabel.getPreferredSize().height));
        panel.add(valLabel, valGbc);
    }

    private CompletableFuture<Void> startPrivateNotesStatusCheck(
            DefaultTableModel model,
            int privateNotesRow,
            Supplier<String> statusSupplier) {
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
                            model.setValueAt(resolvedStatus, privateNotesRow, FEATURE_STATUS_MODEL_COLUMN);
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
        String[] columns = { "Owner", "Package", "Port", "Transport / API", "Responsibility", "Status" };
        List<FeatureServiceSpec> services = FeatureServiceSpec.plannedServices(config);
        DefaultTableModel model = new DefaultTableModel(columns, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };

        for (FeatureServiceSpec spec : services) {
            model.addRow(new Object[] {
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
        table.setRowHeight(29);
        table.setFillsViewportHeight(true);
        table.setShowVerticalLines(false);
        table.setShowHorizontalLines(true);
        table.setGridColor(UiTheme.BORDER_LIGHT);
        table.setIntercellSpacing(new Dimension(0, 1));
        table.setSelectionBackground(UiTheme.SELECTED_BLUE);
        table.setSelectionForeground(UiTheme.TEXT_PRIMARY);
        table.getTableHeader().setReorderingAllowed(false);
        table.getTableHeader().setFont(table.getTableHeader().getFont().deriveFont(Font.BOLD, 12f));
        table.getColumnModel().getColumn(1).setPreferredWidth(85);
        table.getColumnModel().getColumn(2).setPreferredWidth(62);
        table.getColumnModel().getColumn(3).setPreferredWidth(210);
        table.getColumnModel().getColumn(4).setPreferredWidth(280);
        table.getColumnModel().getColumn(5).setPreferredWidth(310);
        int ownerViewColumn = table.convertColumnIndexToView(FEATURE_OWNER_MODEL_COLUMN);
        if (ownerViewColumn >= 0) {
            table.removeColumn(table.getColumnModel().getColumn(ownerViewColumn));
        }
        DefaultTableCellRenderer cellRenderer = new DefaultTableCellRenderer() {
            @Override
            public Component getTableCellRendererComponent(
                    JTable tbl, Object value, boolean isSelected, boolean hasFocus, int row, int column) {
                JLabel cell = (JLabel) super.getTableCellRendererComponent(
                        tbl, value, isSelected, hasFocus, row, column);
                String text = value == null ? "" : String.valueOf(value);
                cell.setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 8));
                cell.setToolTipText(text);
                if (!isSelected) {
                    cell.setBackground(row % 2 == 0 ? UiTheme.SURFACE_WHITE : UiTheme.SURFACE_SUBTLE);
                    cell.setForeground(UiTheme.TEXT_PRIMARY);
                }
                int modelCol = tbl.convertColumnIndexToModel(column);
                if (modelCol == 1) {
                    cell.setFont(cell.getFont().deriveFont(Font.BOLD));
                    cell.setHorizontalAlignment(SwingConstants.LEFT);
                } else if (modelCol == 2) {
                    cell.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
                    cell.setHorizontalAlignment(SwingConstants.CENTER);
                } else if (modelCol == FEATURE_STATUS_MODEL_COLUMN) {
                    cell.setHorizontalAlignment(SwingConstants.LEFT);
                    if (!isSelected) {
                        if (text.contains("missing") || text.contains("unset") || text.contains("invalid")) {
                            cell.setForeground(UiTheme.WARNING_AMBER);
                        } else if (text.contains("checking")) {
                            cell.setForeground(UiTheme.TEXT_MUTED);
                        } else {
                            cell.setForeground(UiTheme.SUCCESS_GREEN);
                        }
                    }
                } else {
                    cell.setHorizontalAlignment(SwingConstants.LEFT);
                }
                return cell;
            }
        };
        for (int c = 0; c < table.getColumnCount(); c++) {
            table.getColumnModel().getColumn(c).setCellRenderer(cellRenderer);
        }
        return table;
    }

    private static int findFeatureRow(DefaultTableModel model, String ownerCode) {
        for (int row = 0; row < model.getRowCount(); row++) {
            if (ownerCode.equals(model.getValueAt(row, FEATURE_OWNER_MODEL_COLUMN))) {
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
            Function<String, String> env) {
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
