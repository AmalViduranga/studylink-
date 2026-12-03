package lk.studylink.client.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.DefaultComboBoxModel;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import lk.studylink.client.discovery.DiscoveryClient;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.Endpoint;

/**
 * Swing connection and UDP server discovery panel for Member 2 (SRS Sections 2, 5.2, F01, F02,
 * Q07, Q09, T01).
 *
 * <p>All UDP discovery I/O runs off the Swing EDT via {@link DiscoveryClient}; all Swing state
 * updates run on the EDT via {@link SwingUtilities#invokeLater(Runnable)}. Selected or manually
 * entered endpoints are handed off to Member 1's shell via a single {@link Consumer} callback.
 */
public final class DiscoveryConnectionPanel extends JPanel {

    private static final Color SUBTLE_COLOR = UiTheme.TEXT_SECONDARY;
    private static final Color OK_COLOR = UiTheme.SUCCESS_GREEN;
    private static final Color WARN_COLOR = UiTheme.WARNING_AMBER;
    private static final Color ERROR_COLOR = UiTheme.ERROR_RED;
    static final String DEFAULT_BROADCAST_LABEL = "All / Default Broadcast (255.255.255.255)";

    private final DiscoveryClient discoveryClient;
    private final Consumer<Endpoint> onEndpointSelected;
    private final ExecutorService workerExecutor;
    private final AtomicLong searchGeneration = new AtomicLong(0L);
    private final AtomicBoolean disposed = new AtomicBoolean(false);

    private final JComboBox<InterfaceOption> interfaceCombo = new JComboBox<>();
    private final JButton findServerButton = new JButton("Find Server");
    private final JProgressBar searchProgressBar = new JProgressBar();
    private final DefaultListModel<Endpoint> discoveredModel = new DefaultListModel<>();
    private final JList<Endpoint> discoveredList = new JList<>(discoveredModel);
    private final JButton useSelectedButton = new JButton("Use Selected");

    private final JTextField manualHostField = new JTextField(14);
    private final JTextField manualPortField = new JTextField(6);
    private final JButton useManualButton = new JButton("Apply Manual");
    private final JLabel statusLabel =
            new JLabel("Click Find Server or enter host and control port manually.");

    public DiscoveryConnectionPanel(
            StudyLinkConfig config,
            Consumer<Endpoint> onEndpointSelected
    ) {
        this(
                config,
                new DiscoveryClient(Objects.requireNonNull(config, "config must not be null")),
                onEndpointSelected
        );
    }

    public DiscoveryConnectionPanel(
            StudyLinkConfig config,
            DiscoveryClient discoveryClient,
            Consumer<Endpoint> onEndpointSelected
    ) {
        this(config, discoveryClient, onEndpointSelected, discoverSystemInterfaces());
    }

    DiscoveryConnectionPanel(
            StudyLinkConfig config,
            DiscoveryClient discoveryClient,
            Consumer<Endpoint> onEndpointSelected,
            List<InterfaceOption> availableInterfaces
    ) {
        Objects.requireNonNull(config, "config must not be null");
        Objects.requireNonNull(availableInterfaces, "availableInterfaces must not be null");
        this.discoveryClient = Objects.requireNonNull(discoveryClient, "discoveryClient must not be null");
        this.onEndpointSelected = Objects.requireNonNull(onEndpointSelected, "onEndpointSelected must not be null");
        this.workerExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread t = new Thread(runnable, "studylink-discovery-ui-worker");
            t.setDaemon(true);
            return t;
        });

        manualHostField.setText(config.serverHost());
        manualPortField.setText(Integer.toString(config.roomsPort()));

        initializeLayout();
        populateNetworkInterfaces(config.networkInterface(), availableInterfaces);
        bindActions();
    }

    /**
     * Triggers an asynchronous UDP discovery probe on the currently selected network interface.
     */
    public CompletableFuture<List<Endpoint>> findServersAsync() {
        CompletableFuture<List<Endpoint>> result = new CompletableFuture<>();
        runOnEdt(() -> {
            if (disposed.get()) {
                result.complete(List.of());
                return;
            }
            InterfaceOption selected = (InterfaceOption) interfaceCombo.getSelectedItem();
            NetworkInterface nif = (selected != null) ? selected.networkInterface() : null;
            long gen = searchGeneration.incrementAndGet();

            findServerButton.setEnabled(false);
            searchProgressBar.setIndeterminate(true);
            searchProgressBar.setVisible(true);
            statusLabel.setText("Searching...");
            statusLabel.setForeground(SUBTLE_COLOR);

            workerExecutor.execute(() -> {
                if (disposed.get() || searchGeneration.get() != gen) {
                    runOnEdt(() -> result.complete(List.of()));
                    return;
                }
                try {
                    List<Endpoint> found = discoveryClient.findServers(nif);
                    runOnEdt(() -> {
                        if (disposed.get() || searchGeneration.get() != gen) {
                            result.complete(List.of());
                            return;
                        }
                        findServerButton.setEnabled(true);
                        searchProgressBar.setIndeterminate(false);
                        searchProgressBar.setVisible(false);
                        discoveredModel.clear();
                        for (Endpoint ep : found) {
                            discoveredModel.addElement(ep);
                        }
                        if (found.isEmpty()) {
                            statusLabel.setText("None found - enter address manually");
                            statusLabel.setForeground(SUBTLE_COLOR);
                        } else {
                            discoveredList.setSelectedIndex(0);
                            statusLabel.setText(
                                    "Found " + found.size() + " server(s). Press Use Selected or Enter."
                            );
                            statusLabel.setForeground(OK_COLOR);
                        }
                        useSelectedButton.setEnabled(!discoveredModel.isEmpty());
                        result.complete(found);
                    });
                } catch (IOException ex) {
                    runOnEdt(() -> {
                        if (disposed.get() || searchGeneration.get() != gen) {
                            result.complete(List.of());
                            return;
                        }
                        findServerButton.setEnabled(true);
                        searchProgressBar.setIndeterminate(false);
                        searchProgressBar.setVisible(false);
                        statusLabel.setText("Discovery failed: " + ex.getMessage() + " (enter address manually)");
                        statusLabel.setForeground(ERROR_COLOR);
                        result.complete(List.of());
                    });
                }
            });
        });
        return result;
    }

    /**
     * Validates the manual host and control port fields and invokes {@code onEndpointSelected}
     * if valid, or displays a readable error in {@link #statusText()}.
     */
    public boolean applyManualEndpoint() {
        String host = manualHostField.getText() == null ? "" : manualHostField.getText().trim();
        String portText = manualPortField.getText() == null ? "" : manualPortField.getText().trim();
        if (host.isEmpty()) {
            statusLabel.setText("Connection failed: server host must not be blank.");
            statusLabel.setForeground(ERROR_COLOR);
            return false;
        }
        final int port;
        try {
            port = Integer.parseInt(portText);
            if (port < 1 || port > 65_535) {
                throw new NumberFormatException("out of range");
            }
        } catch (NumberFormatException ex) {
            statusLabel.setText("Connection failed: port must be an integer between 1 and 65535.");
            statusLabel.setForeground(ERROR_COLOR);
            return false;
        }
        Endpoint endpoint = new Endpoint(host, port);
        statusLabel.setText("Selected manual endpoint " + endpoint + ".");
        statusLabel.setForeground(OK_COLOR);
        onEndpointSelected.accept(endpoint);
        return true;
    }

    public void dispose() {
        if (disposed.compareAndSet(false, true)) {
            searchGeneration.incrementAndGet();
            workerExecutor.shutdownNow();
        }
    }

    public JButton findServerButton() {
        return findServerButton;
    }

    public JList<Endpoint> discoveredList() {
        return discoveredList;
    }

    public JButton useSelectedButton() {
        return useSelectedButton;
    }

    public JTextField manualHostField() {
        return manualHostField;
    }

    public JTextField manualPortField() {
        return manualPortField;
    }

    public JButton useManualButton() {
        return useManualButton;
    }

    public String statusText() {
        return statusLabel.getText();
    }

    JComboBox<InterfaceOption> interfaceCombo() {
        return interfaceCombo;
    }

    String selectedInterfaceLabel() {
        InterfaceOption selected = (InterfaceOption) interfaceCombo.getSelectedItem();
        return selected != null ? selected.label() : "";
    }

    NetworkInterface selectedNetworkInterface() {
        InterfaceOption selected = (InterfaceOption) interfaceCombo.getSelectedItem();
        return selected != null ? selected.networkInterface() : null;
    }

    private void initializeLayout() {
        setLayout(new BorderLayout(0, 12));
        setBackground(UiTheme.WORKSPACE_BG);
        setBorder(BorderFactory.createEmptyBorder(12, 8, 12, 8));

        // Card 1: LAN Server Discovery
        JPanel discoveryCard = UiTheme.createCardPanel(new BorderLayout(0, 10), 14, 16);

        JPanel discoveryHeader = new JPanel(new BorderLayout(0, 8));
        discoveryHeader.setOpaque(false);
        JPanel titleBox = new JPanel(new BorderLayout(0, 2));
        titleBox.setOpaque(false);
        titleBox.add(UiTheme.sectionTitle("Find a classroom server"), BorderLayout.NORTH);
        JLabel hint = new JLabel("Search the classroom LAN over UDP, then pick a host or enter its address below.");
        hint.setForeground(UiTheme.TEXT_SECONDARY);
        hint.setFont(hint.getFont().deriveFont(Font.PLAIN, 12f));
        titleBox.add(hint, BorderLayout.SOUTH);
        discoveryHeader.add(titleBox, BorderLayout.NORTH);

        JPanel topRow = new JPanel(new GridBagLayout());
        topRow.setOpaque(false);
        JLabel ifaceLabel = UiTheme.fieldCaption("Interface:", interfaceCombo);
        ifaceLabel.setDisplayedMnemonic(KeyEvent.VK_I);
        interfaceCombo.getAccessibleContext().setAccessibleName("Network interface selector");
        Dimension comboPref = interfaceCombo.getPreferredSize();
        interfaceCombo.setPreferredSize(new Dimension(Math.max(320, comboPref.width), 32));

        findServerButton.setMnemonic(KeyEvent.VK_F);
        findServerButton.getAccessibleContext().setAccessibleName("Find StudyLink servers on LAN");
        UiTheme.stylePrimaryButton(findServerButton);

        useSelectedButton.setMnemonic(KeyEvent.VK_U);
        useSelectedButton.setEnabled(false);
        useSelectedButton.getAccessibleContext().setAccessibleName("Use selected discovered server");
        UiTheme.styleNeutralButton(useSelectedButton);

        GridBagConstraints topGbc = new GridBagConstraints();
        topGbc.insets = new Insets(0, 0, 0, 8);
        topGbc.anchor = GridBagConstraints.WEST;
        topGbc.gridx = 0;
        topRow.add(ifaceLabel, topGbc);
        topGbc.gridx = 1;
        topGbc.weightx = 1.0;
        topGbc.fill = GridBagConstraints.HORIZONTAL;
        topRow.add(interfaceCombo, topGbc);
        topGbc.gridx = 2;
        topGbc.weightx = 0.0;
        topGbc.fill = GridBagConstraints.NONE;
        topRow.add(findServerButton, topGbc);
        topGbc.gridx = 3;
        topGbc.insets = new Insets(0, 0, 0, 0);
        topRow.add(useSelectedButton, topGbc);

        JPanel controlsAndProgress = new JPanel(new BorderLayout(0, 6));
        controlsAndProgress.setOpaque(false);
        controlsAndProgress.add(topRow, BorderLayout.CENTER);
        searchProgressBar.setPreferredSize(new Dimension(100, 5));
        searchProgressBar.setVisible(false);
        controlsAndProgress.add(searchProgressBar, BorderLayout.SOUTH);
        discoveryHeader.add(controlsAndProgress, BorderLayout.SOUTH);
        discoveryCard.add(discoveryHeader, BorderLayout.NORTH);

        discoveredList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        discoveredList.setVisibleRowCount(4);
        discoveredList.setFixedCellHeight(46);
        discoveredList.setBackground(UiTheme.SURFACE_WHITE);
        discoveredList.getAccessibleContext().setAccessibleName("Discovered StudyLink servers");
        discoveredList.setCellRenderer((list, endpoint, index, isSelected, cellHasFocus) -> {
            JPanel row = new JPanel(new BorderLayout(10, 0));
            row.setOpaque(true);
            row.setBackground(isSelected ? UiTheme.SELECTED_BLUE : UiTheme.SURFACE_WHITE);
            row.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, isSelected ? 3 : 0, 1, 0,
                            isSelected ? UiTheme.PRIMARY_BLUE : UiTheme.BORDER_LIGHT),
                    BorderFactory.createEmptyBorder(8, isSelected ? 9 : 12, 8, 12)
            ));
            row.add(new JLabel(UiTheme.serverNodeIcon(18, isSelected ? UiTheme.PRIMARY_BLUE : UiTheme.TEXT_SECONDARY)),
                    BorderLayout.WEST);
            JLabel epLabel = new JLabel(endpoint == null ? "" : endpoint.toString());
            epLabel.setFont(epLabel.getFont().deriveFont(Font.BOLD, 13f));
            epLabel.setForeground(UiTheme.TEXT_PRIMARY);
            row.add(epLabel, BorderLayout.CENTER);
            JLabel badge = UiTheme.createBadgeLabel("LAN Host", UiTheme.SUCCESS_GREEN_SOFT, UiTheme.SUCCESS_GREEN);
            JPanel badgeWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 2));
            badgeWrap.setOpaque(false);
            badgeWrap.add(badge);
            row.add(badgeWrap, BorderLayout.EAST);
            return row;
        });
        JScrollPane listScroll = new JScrollPane(discoveredList);
        UiTheme.styleScrollPane(listScroll);
        discoveryCard.add(listScroll, BorderLayout.CENTER);
        add(discoveryCard, BorderLayout.CENTER);

        // Card 2: Manual Fallback & Status
        JPanel manualCard = UiTheme.createCardPanel(new BorderLayout(0, 10), 14, 16);
        manualCard.add(UiTheme.sectionTitle("Manual connection fallback"), BorderLayout.NORTH);

        JPanel bottomPanel = new JPanel(new GridBagLayout());
        bottomPanel.setOpaque(false);
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 0, 4, 8);
        gbc.anchor = GridBagConstraints.WEST;

        JLabel hostLabel = UiTheme.fieldCaption("Manual Host:", manualHostField);
        hostLabel.setDisplayedMnemonic(KeyEvent.VK_H);
        manualHostField.getAccessibleContext().setAccessibleName("Manual server host or IPv4 address");
        UiTheme.styleTextField(manualHostField, 32);

        JLabel portLabel = UiTheme.fieldCaption("Port:", manualPortField);
        portLabel.setDisplayedMnemonic(KeyEvent.VK_O);
        manualPortField.getAccessibleContext().setAccessibleName("Manual server TCP control port");
        UiTheme.styleTextField(manualPortField, 32);
        manualPortField.setMinimumSize(manualPortField.getPreferredSize());

        useManualButton.setMnemonic(KeyEvent.VK_M);
        useManualButton.getAccessibleContext().setAccessibleName("Apply manual host and port");
        UiTheme.styleNeutralButton(useManualButton);

        gbc.gridx = 0;
        gbc.gridy = 0;
        bottomPanel.add(hostLabel, gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        bottomPanel.add(manualHostField, gbc);

        gbc.gridx = 2;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        bottomPanel.add(portLabel, gbc);

        gbc.gridx = 3;
        bottomPanel.add(manualPortField, gbc);

        gbc.gridx = 4;
        gbc.insets = new Insets(2, 0, 4, 0);
        bottomPanel.add(useManualButton, gbc);

        gbc.gridx = 0;
        gbc.gridy = 1;
        gbc.gridwidth = 5;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.insets = new Insets(6, 0, 0, 0);
        statusLabel.setForeground(SUBTLE_COLOR);
        statusLabel.setFont(statusLabel.getFont().deriveFont(Font.PLAIN, 12f));
        bottomPanel.add(statusLabel, gbc);

        manualCard.add(bottomPanel, BorderLayout.CENTER);
        add(manualCard, BorderLayout.SOUTH);
    }

    private void bindActions() {
        findServerButton.addActionListener(e -> findServersAsync());
        useSelectedButton.addActionListener(e -> applySelectedEndpoint());
        useManualButton.addActionListener(e -> applyManualEndpoint());
        manualHostField.addActionListener(e -> applyManualEndpoint());
        manualPortField.addActionListener(e -> applyManualEndpoint());

        discoveredList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                useSelectedButton.setEnabled(discoveredList.getSelectedValue() != null);
            }
        });
        discoveredList.addKeyListener(new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_ENTER) {
                    applySelectedEndpoint();
                }
            }
        });
        discoveredList.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) {
                    applySelectedEndpoint();
                }
            }
        });
    }

    private void applySelectedEndpoint() {
        Endpoint selected = discoveredList.getSelectedValue();
        if (selected == null) {
            return;
        }
        manualHostField.setText(selected.host());
        manualPortField.setText(Integer.toString(selected.port()));
        statusLabel.setText("Selected discovered server " + selected + ".");
        statusLabel.setForeground(OK_COLOR);
        onEndpointSelected.accept(selected);
    }

    private void populateNetworkInterfaces(
            String configuredInterface,
            List<InterfaceOption> availableInterfaces
    ) {
        DefaultComboBoxModel<InterfaceOption> model = new DefaultComboBoxModel<>();
        InterfaceOption defaultOption = new InterfaceOption(
                DEFAULT_BROADCAST_LABEL,
                null,
                "default",
                DEFAULT_BROADCAST_LABEL,
                false,
                List.of()
        );
        model.addElement(defaultOption);
        for (InterfaceOption option : availableInterfaces) {
            model.addElement(option);
        }
        interfaceCombo.setModel(model);

        String requested = (configuredInterface == null) ? "" : configuredInterface.trim();
        String lower = requested.toLowerCase(Locale.ROOT);
        if (lower.isEmpty() || "all".equals(lower) || "default".equals(lower)
                || "any".equals(lower) || "*".equals(lower)) {
            interfaceCombo.setSelectedIndex(0);
            return;
        }

        InterfaceOption matched = findMatchingInterface(requested, lower, availableInterfaces);
        if (matched != null) {
            interfaceCombo.setSelectedItem(matched);
        } else {
            interfaceCombo.setSelectedIndex(0);
            statusLabel.setText(
                    "Configured interface '" + requested + "' unavailable; using " + DEFAULT_BROADCAST_LABEL + "."
            );
            statusLabel.setForeground(WARN_COLOR);
        }
    }

    private static InterfaceOption findMatchingInterface(
            String requested,
            String requestedLower,
            List<InterfaceOption> options
    ) {
        if ("loopback".equals(requestedLower)) {
            for (InterfaceOption option : options) {
                if (option.loopback()) {
                    return option;
                }
            }
            return null;
        }
        for (InterfaceOption option : options) {
            if (option.systemName() != null && option.systemName().equalsIgnoreCase(requested)) {
                return option;
            }
        }
        for (InterfaceOption option : options) {
            if (option.displayName() != null && option.displayName().equalsIgnoreCase(requested)) {
                return option;
            }
        }
        for (InterfaceOption option : options) {
            for (String ip : option.ipv4Addresses()) {
                if (ip.equalsIgnoreCase(requested)) {
                    return option;
                }
            }
        }
        return null;
    }

    static List<InterfaceOption> discoverSystemInterfaces() {
        List<InterfaceOption> result = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface nif = interfaces.nextElement();
                if (!nif.isUp()) {
                    continue;
                }
                List<String> ipv4s = new ArrayList<>();
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address) {
                        ipv4s.add(addr.getHostAddress());
                    }
                }
                if (!ipv4s.isEmpty()) {
                    String sysName = nif.getName();
                    String dispName = nif.getDisplayName();
                    String label = (sysName != null && !sysName.isBlank() && !sysName.equals(dispName))
                            ? dispName + " [" + sysName + "] (" + String.join(", ", ipv4s) + ")"
                            : dispName + " (" + String.join(", ", ipv4s) + ")";
                    result.add(new InterfaceOption(
                            label,
                            nif,
                            sysName,
                            dispName,
                            nif.isLoopback(),
                            List.copyOf(ipv4s)
                    ));
                }
            }
        } catch (SocketException ignored) {
            // Keep default broadcast option available
        }
        return List.copyOf(result);
    }

    private static void runOnEdt(Runnable action) {
        if (SwingUtilities.isEventDispatchThread()) {
            action.run();
        } else {
            SwingUtilities.invokeLater(action);
        }
    }

    record InterfaceOption(
            String label,
            NetworkInterface networkInterface,
            String systemName,
            String displayName,
            boolean loopback,
            List<String> ipv4Addresses
    ) {
        @Override
        public String toString() {
            return label;
        }
    }
}
