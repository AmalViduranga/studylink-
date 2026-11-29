package lk.studylink.client.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.FlowLayout;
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

    private static final Color SUBTLE_COLOR = new Color(85, 95, 110);
    private static final Color OK_COLOR = new Color(22, 115, 58);
    private static final Color ERROR_COLOR = new Color(180, 38, 38);

    private final DiscoveryClient discoveryClient;
    private final Consumer<Endpoint> onEndpointSelected;
    private final ExecutorService workerExecutor;
    private final AtomicLong searchGeneration = new AtomicLong(0L);
    private final AtomicBoolean disposed = new AtomicBoolean(false);

    private final JComboBox<InterfaceOption> interfaceCombo = new JComboBox<>();
    private final JButton findServerButton = new JButton("Find Server");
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
        Objects.requireNonNull(config, "config must not be null");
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
        populateNetworkInterfaces();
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

    private void initializeLayout() {
        setLayout(new BorderLayout(8, 8));
        setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder("Server Discovery & Manual Fallback (UDP 45400 — M2)"),
                BorderFactory.createEmptyBorder(6, 8, 6, 8)
        ));

        JPanel topRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        JLabel ifaceLabel = new JLabel("Interface:");
        ifaceLabel.setDisplayedMnemonic(KeyEvent.VK_I);
        ifaceLabel.setLabelFor(interfaceCombo);
        interfaceCombo.getAccessibleContext().setAccessibleName("Network interface selector");

        findServerButton.setMnemonic(KeyEvent.VK_F);
        findServerButton.getAccessibleContext().setAccessibleName("Find StudyLink servers on LAN");

        useSelectedButton.setMnemonic(KeyEvent.VK_U);
        useSelectedButton.setEnabled(false);
        useSelectedButton.getAccessibleContext().setAccessibleName("Use selected discovered server");

        topRow.add(ifaceLabel);
        topRow.add(interfaceCombo);
        topRow.add(findServerButton);
        topRow.add(useSelectedButton);
        add(topRow, BorderLayout.NORTH);

        discoveredList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        discoveredList.setVisibleRowCount(2);
        discoveredList.getAccessibleContext().setAccessibleName("Discovered StudyLink servers");
        JScrollPane listScroll = new JScrollPane(discoveredList);
        add(listScroll, BorderLayout.CENTER);

        JPanel bottomPanel = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 4, 2, 4);
        gbc.anchor = GridBagConstraints.WEST;

        JLabel hostLabel = new JLabel("Manual Host:");
        hostLabel.setDisplayedMnemonic(KeyEvent.VK_H);
        hostLabel.setLabelFor(manualHostField);
        manualHostField.getAccessibleContext().setAccessibleName("Manual server host or IPv4 address");

        JLabel portLabel = new JLabel("Port:");
        portLabel.setDisplayedMnemonic(KeyEvent.VK_O);
        portLabel.setLabelFor(manualPortField);
        manualPortField.getAccessibleContext().setAccessibleName("Manual server TCP control port");

        useManualButton.setMnemonic(KeyEvent.VK_M);
        useManualButton.getAccessibleContext().setAccessibleName("Apply manual host and port");

        gbc.gridx = 0;
        gbc.gridy = 0;
        bottomPanel.add(hostLabel, gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 0.6;
        bottomPanel.add(manualHostField, gbc);

        gbc.gridx = 2;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        bottomPanel.add(portLabel, gbc);

        gbc.gridx = 3;
        bottomPanel.add(manualPortField, gbc);

        gbc.gridx = 4;
        bottomPanel.add(useManualButton, gbc);

        gbc.gridx = 0;
        gbc.gridy = 1;
        gbc.gridwidth = 5;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        statusLabel.setForeground(SUBTLE_COLOR);
        bottomPanel.add(statusLabel, gbc);

        add(bottomPanel, BorderLayout.SOUTH);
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

    private void populateNetworkInterfaces() {
        DefaultComboBoxModel<InterfaceOption> model = new DefaultComboBoxModel<>();
        model.addElement(new InterfaceOption("All / Default Broadcast (255.255.255.255)", null));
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
                    model.addElement(new InterfaceOption(
                            nif.getDisplayName() + " (" + String.join(", ", ipv4s) + ")",
                            nif
                    ));
                }
            }
        } catch (SocketException ignored) {
            // Keep default broadcast option available
        }
        interfaceCombo.setModel(model);
    }

    private static void runOnEdt(Runnable action) {
        if (SwingUtilities.isEventDispatchThread()) {
            action.run();
        } else {
            SwingUtilities.invokeLater(action);
        }
    }

    private record InterfaceOption(String label, NetworkInterface networkInterface) {
        @Override
        public String toString() {
            return label;
        }
    }
}
