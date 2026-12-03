package lk.studylink.client.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.event.KeyEvent;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import lk.studylink.client.discovery.PresenceClient;
import lk.studylink.client.discovery.PresenceListener;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.Endpoint;
import lk.studylink.shared.model.PresenceEntry;
import lk.studylink.shared.model.RoomBinding;

/**
 * Swing online room roster panel for Member 2 (SRS Sections 2, 5.2, F05, Q07, Q09, T03).
 *
 * <p>Attaches to a joined {@link RoomBinding} via {@link #attachRoom(Endpoint, RoomBinding)} and
 * tears down cleanly on room switch, leave, disconnect, or disposal via {@link #detachRoom()}.
 * Includes a demo {@code Pause Presence} / {@code Resume Presence} toggle that stops or resumes
 * UDP heartbeats without touching the TCP room-control session or NIO chat.
 */
public final class PresenceRosterPanel extends JPanel {

    private static final Color SUBTLE_COLOR = UiTheme.TEXT_SECONDARY;
    private static final Color OK_COLOR = UiTheme.SUCCESS_GREEN;
    private static final Color WARN_COLOR = UiTheme.WARNING_AMBER;

    private final PresenceClient presenceClient;
    private final ExecutorService lifecycleExecutor;
    private final AtomicLong generation = new AtomicLong(0L);
    private final AtomicBoolean disposed = new AtomicBoolean(false);

    private final DefaultListModel<PresenceEntry> memberModel = new DefaultListModel<>();
    private final JList<PresenceEntry> memberList = new JList<>(memberModel);
    private final JLabel countBadge = UiTheme.createBadgeLabel("0", UiTheme.WORKSPACE_BG, UiTheme.TEXT_SECONDARY);
    private final JLabel statusLabel = new JLabel("Outside all rooms");
    private final JButton pauseResumeButton = new JButton("Pause Presence");

    private volatile Endpoint activeEndpoint;
    private volatile RoomBinding activeBinding;
    private volatile String localDisplayName;
    private boolean paused = false;

    public PresenceRosterPanel(StudyLinkConfig config) {
        this(new PresenceClient(Objects.requireNonNull(config, "config must not be null")));
    }

    public PresenceRosterPanel(PresenceClient presenceClient) {
        this.presenceClient = Objects.requireNonNull(presenceClient, "presenceClient must not be null");
        this.lifecycleExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread t = new Thread(runnable, "studylink-presence-ui-lifecycle");
            t.setDaemon(true);
            return t;
        });
        initializeLayout();
    }

    /**
     * Attaches UDP presence heartbeats and roster updates to {@code binding} on {@code udpEndpoint}.
     */
    public void attachRoom(Endpoint udpEndpoint, RoomBinding binding) {
        Objects.requireNonNull(udpEndpoint, "udpEndpoint must not be null");
        Objects.requireNonNull(binding, "binding must not be null");
        if (disposed.get()) {
            return;
        }
        this.activeEndpoint = udpEndpoint;
        this.activeBinding = binding;
        startPresenceForCurrentBinding(true);
    }

    /**
     * Toggles between pausing UDP heartbeats (leaving TCP/chat untouched) and resuming them with
     * the current {@link RoomBinding} and a fresh monotonic sequence number.
     */
    public void togglePauseResume() {
        runOnEdt(() -> {
            if (disposed.get() || activeBinding == null || activeEndpoint == null) {
                return;
            }
            if (!paused) {
                paused = true;
                generation.incrementAndGet();
                lifecycleExecutor.execute(presenceClient::stop);
                pauseResumeButton.setText("Resume Presence");
                UiTheme.styleWarningSoftButton(pauseResumeButton);
                statusLabel.setText("Presence paused (demo)");
                statusLabel.setForeground(WARN_COLOR);
                memberList.repaint();
            } else {
                startPresenceForCurrentBinding(false);
            }
        });
    }

    /**
     * Stops UDP presence heartbeats and clears the roster when leaving a room or disconnecting.
     */
    public void detachRoom() {
        generation.incrementAndGet();
        this.activeEndpoint = null;
        this.activeBinding = null;
        lifecycleExecutor.execute(presenceClient::stop);
        runOnEdt(() -> {
            paused = false;
            memberModel.clear();
            updateCountBadge(0, false);
            pauseResumeButton.setText("Pause Presence");
            UiTheme.styleNeutralButton(pauseResumeButton);
            pauseResumeButton.setEnabled(false);
            statusLabel.setText("Outside all rooms");
            statusLabel.setForeground(SUBTLE_COLOR);
        });
    }

    public void dispose() {
        if (disposed.compareAndSet(false, true)) {
            generation.incrementAndGet();
            this.activeEndpoint = null;
            this.activeBinding = null;
            presenceClient.close();
            lifecycleExecutor.shutdownNow();
        }
    }

    public JList<PresenceEntry> memberList() {
        return memberList;
    }

    public JButton pauseResumeButton() {
        return pauseResumeButton;
    }

    public String statusText() {
        return statusLabel.getText();
    }

    public boolean isPaused() {
        return paused;
    }

    /** Package-private: the UDP endpoint presence is currently attached to, or {@code null}. */
    Endpoint activeEndpoint() {
        return activeEndpoint;
    }

    /** Package-private: authoritative display name of the local student for "(you)" labelling. */
    void setLocalDisplayName(String displayName) {
        if (!Objects.equals(this.localDisplayName, displayName)) {
            this.localDisplayName = displayName;
            runOnEdt(memberList::repaint);
        }
    }

    private void startPresenceForCurrentBinding(boolean clearExistingMembers) {
        Endpoint endpoint = this.activeEndpoint;
        RoomBinding binding = this.activeBinding;
        if (endpoint == null || binding == null || disposed.get()) {
            return;
        }
        long gen = generation.incrementAndGet();

        runOnEdt(() -> {
            if (disposed.get() || generation.get() != gen) {
                return;
            }
            paused = false;
            if (clearExistingMembers) {
                memberModel.clear();
                updateCountBadge(0, false);
            }
            pauseResumeButton.setText("Pause Presence");
            UiTheme.styleNeutralButton(pauseResumeButton);
            pauseResumeButton.setEnabled(true);
            statusLabel.setText("Updating online roster...");
            statusLabel.setForeground(SUBTLE_COLOR);
        });

        lifecycleExecutor.execute(() -> {
            if (disposed.get() || generation.get() != gen) {
                return;
            }
            try {
                presenceClient.start(endpoint, binding, new PresenceListener() {
                    @Override
                    public void onRosterUpdated(RoomBinding b, List<PresenceEntry> members) {
                        runOnEdt(() -> {
                            if (disposed.get()
                                    || paused
                                    || generation.get() != gen
                                    || !Objects.equals(activeBinding, b)) {
                                return;
                            }
                            memberModel.clear();
                            for (PresenceEntry entry : members) {
                                memberModel.addElement(entry);
                            }
                            updateCountBadge(members.size(), true);
                            statusLabel.setText("Online members: " + members.size());
                            statusLabel.setForeground(OK_COLOR);
                        });
                    }

                    @Override
                    public void onPresenceUnavailable(RoomBinding b, String reason) {
                        runOnEdt(() -> {
                            if (disposed.get()
                                    || paused
                                    || generation.get() != gen
                                    || !Objects.equals(activeBinding, b)) {
                                return;
                            }
                            statusLabel.setText("Presence unavailable");
                            statusLabel.setForeground(WARN_COLOR);
                        });
                    }
                });
            } catch (IOException ex) {
                runOnEdt(() -> {
                    if (disposed.get() || generation.get() != gen) {
                        return;
                    }
                    statusLabel.setText("Presence unavailable");
                    statusLabel.setForeground(WARN_COLOR);
                });
            }
        });
    }

    private void updateCountBadge(int count, boolean active) {
        countBadge.setText(Integer.toString(count));
        if (active && count > 0) {
            countBadge.setBackground(UiTheme.SUCCESS_GREEN_SOFT);
            countBadge.setForeground(UiTheme.SUCCESS_GREEN);
        } else {
            countBadge.setBackground(UiTheme.WORKSPACE_BG);
            countBadge.setForeground(UiTheme.TEXT_SECONDARY);
        }
    }

    private void initializeLayout() {
        setLayout(new BorderLayout(0, 8));
        UiTheme.styleCard(this, 12, 12);

        JPanel header = new JPanel(new BorderLayout(8, 0));
        header.setOpaque(false);
        header.add(UiTheme.sectionTitle("Online members"), BorderLayout.WEST);
        JPanel badgeWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        badgeWrap.setOpaque(false);
        badgeWrap.add(countBadge);
        header.add(badgeWrap, BorderLayout.EAST);
        add(header, BorderLayout.NORTH);

        memberList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        memberList.setBackground(UiTheme.SURFACE_WHITE);
        memberList.setFixedCellHeight(42);
        memberList.getAccessibleContext().setAccessibleName("Online room members list");
        memberList.setCellRenderer((list, entry, index, isSelected, cellHasFocus) -> {
            JPanel row = new JPanel(new BorderLayout(8, 0));
            row.setOpaque(true);
            row.setBackground(isSelected ? UiTheme.SELECTED_BLUE : UiTheme.SURFACE_WHITE);
            row.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, UiTheme.BORDER_LIGHT),
                    BorderFactory.createEmptyBorder(6, 8, 6, 8)
            ));

            String name = entry == null ? "" : entry.displayName();
            boolean isSelf = localDisplayName != null && !localDisplayName.isBlank()
                    && localDisplayName.equalsIgnoreCase(name);

            JLabel avatar = new JLabel(UiTheme.avatarIcon(name, 26));
            row.add(avatar, BorderLayout.WEST);

            JPanel namePanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 4));
            namePanel.setOpaque(false);
            JLabel nameLabel = new JLabel(name);
            nameLabel.setFont(nameLabel.getFont().deriveFont(isSelf ? Font.BOLD : Font.PLAIN, 13f));
            nameLabel.setForeground(UiTheme.TEXT_PRIMARY);
            namePanel.add(nameLabel);
            if (isSelf) {
                JLabel youLabel = new JLabel("(you)");
                youLabel.setFont(youLabel.getFont().deriveFont(Font.PLAIN, 12f));
                youLabel.setForeground(UiTheme.PRIMARY_BLUE);
                youLabel.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 4));
                namePanel.add(youLabel);
            }
            row.add(namePanel, BorderLayout.CENTER);

            JLabel indicator = new JLabel(UiTheme.statusDotIcon(8, paused ? UiTheme.WARNING_AMBER : UiTheme.SUCCESS_GREEN));
            row.add(indicator, BorderLayout.EAST);
            return row;
        });
        JScrollPane scrollPane = new JScrollPane(memberList);
        UiTheme.styleScrollPane(scrollPane);
        add(scrollPane, BorderLayout.CENTER);

        pauseResumeButton.setMnemonic(KeyEvent.VK_P);
        pauseResumeButton.setEnabled(false);
        pauseResumeButton.getAccessibleContext().setAccessibleName("Pause or resume UDP presence heartbeats");
        UiTheme.styleNeutralButton(pauseResumeButton);
        pauseResumeButton.addActionListener(e -> togglePauseResume());

        JPanel footer = new JPanel(new BorderLayout(0, 6));
        footer.setOpaque(false);
        statusLabel.setForeground(SUBTLE_COLOR);
        statusLabel.setFont(statusLabel.getFont().deriveFont(Font.PLAIN, 12f));
        footer.add(statusLabel, BorderLayout.NORTH);
        footer.add(pauseResumeButton, BorderLayout.SOUTH);
        add(footer, BorderLayout.SOUTH);
    }

    private static void runOnEdt(Runnable action) {
        if (SwingUtilities.isEventDispatchThread()) {
            action.run();
        } else {
            SwingUtilities.invokeLater(action);
        }
    }
}
