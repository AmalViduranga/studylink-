package lk.studylink.client.ui;

import java.awt.BorderLayout;
import java.awt.Color;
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

    private static final Color SUBTLE_COLOR = new Color(85, 95, 110);
    private static final Color OK_COLOR = new Color(22, 115, 58);
    private static final Color WARN_COLOR = new Color(165, 95, 10);

    private final PresenceClient presenceClient;
    private final ExecutorService lifecycleExecutor;
    private final AtomicLong generation = new AtomicLong(0L);
    private final AtomicBoolean disposed = new AtomicBoolean(false);

    private final DefaultListModel<PresenceEntry> memberModel = new DefaultListModel<>();
    private final JList<PresenceEntry> memberList = new JList<>(memberModel);
    private final JLabel statusLabel = new JLabel("Outside all rooms");
    private final JButton pauseResumeButton = new JButton("Pause Presence");

    private volatile Endpoint activeEndpoint;
    private volatile RoomBinding activeBinding;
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
                statusLabel.setText("Presence paused (demo)");
                statusLabel.setForeground(WARN_COLOR);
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
            pauseResumeButton.setText("Pause Presence");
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
            }
            pauseResumeButton.setText("Pause Presence");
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

    private void initializeLayout() {
        setLayout(new BorderLayout(6, 6));
        setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder("Online Room Members (UDP Presence — M2)"),
                BorderFactory.createEmptyBorder(6, 8, 6, 8)
        ));

        memberList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        memberList.getAccessibleContext().setAccessibleName("Online room members list");
        add(new JScrollPane(memberList), BorderLayout.CENTER);

        pauseResumeButton.setMnemonic(KeyEvent.VK_P);
        pauseResumeButton.setEnabled(false);
        pauseResumeButton.getAccessibleContext().setAccessibleName("Pause or resume UDP presence heartbeats");
        pauseResumeButton.addActionListener(e -> togglePauseResume());

        JPanel footer = new JPanel(new BorderLayout(6, 4));
        statusLabel.setForeground(SUBTLE_COLOR);
        footer.add(statusLabel, BorderLayout.CENTER);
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
