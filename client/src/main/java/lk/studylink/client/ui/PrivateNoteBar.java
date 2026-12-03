package lk.studylink.client.ui;

import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Window;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import lk.studylink.client.notes.PrivateNoteClient;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.RoomDefinition;

/**
 * Member 4's "Private note to host…" strip in the room workspace of {@link StarterFrame}.
 *
 * <p>The button is enabled only while the student is in a room. {@link #sync()} is driven by the
 * frame's existing 250 ms room-sync timer on the EDT, in the same way as {@code SharedFilesRoomSync}:
 * <ul>
 *   <li>a visible binding that differs from the last one attaches the {@link PrivateNotePanel} with
 *       {@code PrivateNoteClient.forRoomClient(roomClient, config)} and the room's display name;</li>
 *   <li>no binding (left the room, disconnected or session lost) detaches it and disables the button;</li>
 *   <li>an unchanged binding does nothing.</li>
 * </ul>
 * The {@link PrivateNoteDialog} is created on the first click and reused; {@link #dispose()} disposes the
 * panel (stopping its background thread) and the dialog when the main window closes.
 */
final class PrivateNoteBar extends JPanel {

    static final String BUTTON_LABEL = "Private note to host…";

    private final RoomClient roomClient;
    private final StudyLinkConfig config;
    private final Supplier<Optional<RoomBinding>> visibleBinding;
    private final Supplier<List<RoomDefinition>> listedRooms;
    private final Function<String, String> env;
    private final PrivateNotePanel panel;
    private final JButton openButton = new JButton(BUTTON_LABEL);

    // EDT-confined.
    private PrivateNoteDialog dialog;
    private RoomBinding lastBinding;
    private int attachCount;
    private int detachCount;
    private PrivateNoteClient lastClient;
    private boolean disposed;

    /**
     * @param visibleBinding the binding the room panel currently shows, empty when not in a room or not connected
     * @param listedRooms    the rooms the room panel has listed (for display names)
     */
    PrivateNoteBar(
            RoomClient roomClient,
            StudyLinkConfig config,
            Supplier<Optional<RoomBinding>> visibleBinding,
            Supplier<List<RoomDefinition>> listedRooms
    ) {
        this(roomClient, config, visibleBinding, listedRooms, System::getenv,
                new PrivateNotePanel(Objects.requireNonNull(config, "config must not be null").maxNoteTextBytes()));
    }

    /** Test constructor: explicit environment lookup (truststore password) and panel. */
    PrivateNoteBar(
            RoomClient roomClient,
            StudyLinkConfig config,
            Supplier<Optional<RoomBinding>> visibleBinding,
            Supplier<List<RoomDefinition>> listedRooms,
            Function<String, String> env,
            PrivateNotePanel panel
    ) {
        super(new BorderLayout(10, 0));
        this.roomClient = Objects.requireNonNull(roomClient, "roomClient must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.visibleBinding = Objects.requireNonNull(visibleBinding, "visibleBinding must not be null");
        this.listedRooms = Objects.requireNonNull(listedRooms, "listedRooms must not be null");
        this.env = Objects.requireNonNull(env, "env must not be null");
        this.panel = Objects.requireNonNull(panel, "panel must not be null");

        UiTheme.styleCard(this, 8, 12);
        openButton.setIcon(UiTheme.lockIcon(14, UiTheme.PRIMARY_BLUE_HOVER));
        openButton.setIconTextGap(7);
        openButton.getAccessibleContext().setAccessibleName("Write a private note to the host");
        openButton.setEnabled(false);
        UiTheme.styleSoftPrimaryButton(openButton);
        openButton.addActionListener(e -> openDialog());

        JLabel hint = new JLabel("Only the host can read this note.");
        hint.setForeground(UiTheme.TEXT_SECONDARY);
        hint.setFont(hint.getFont().deriveFont(Font.PLAIN, 12f));

        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        row.setOpaque(false);
        row.add(openButton);
        row.add(hint);
        add(row, BorderLayout.CENTER);
    }

    /** Applies the current room state if it changed. Call on the EDT. */
    void sync() {
        if (disposed) {
            return;
        }
        RoomBinding current = visibleBinding.get().orElse(null);
        if (Objects.equals(lastBinding, current)) {
            return;
        }
        if (current == null) {
            detach();
            return;
        }
        PrivateNoteClient client;
        try {
            client = PrivateNoteClient.forRoomClient(roomClient, config, env);
        } catch (IllegalStateException connectionAlreadyGone) {
            // The UI still shows a binding but the control connection just closed: treat it as no room.
            if (lastBinding != null) {
                detach();
            }
            return;
        }
        lastBinding = current;
        lastClient = client;
        panel.attachRoom(client, current, displayNameOf(current.roomId()));
        openButton.setEnabled(true);
        attachCount++;
    }

    /** Opens (or brings to the front) the single private-note dialog. Call on the EDT. */
    void openDialog() {
        if (disposed || !openButton.isEnabled()) {
            return;
        }
        if (dialog == null) {
            Window owner = SwingUtilities.getWindowAncestor(this);
            dialog = new PrivateNoteDialog(owner, panel);
        }
        dialog.setVisible(true);
        dialog.toFront();
        panel.focusText();
    }

    /** Disposes the panel (stopping its background thread) and the dialog. Idempotent; call on the EDT. */
    void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        openButton.setEnabled(false);
        try {
            panel.dispose();
        } finally {
            if (dialog != null) {
                dialog.dispose();
            }
        }
    }

    private void detach() {
        lastBinding = null;
        lastClient = null;
        panel.detachRoom();
        openButton.setEnabled(false);
        detachCount++;
    }

    private String displayNameOf(String roomId) {
        for (RoomDefinition room : listedRooms.get()) {
            if (room.id().equals(roomId)) {
                return room.displayName();
            }
        }
        return roomId;
    }

    // ---------------------------------------------------------------------------------------------
    // Test support (package-private, read on the EDT)
    // ---------------------------------------------------------------------------------------------

    JButton openButton() {
        return openButton;
    }

    PrivateNotePanel panel() {
        return panel;
    }

    PrivateNoteDialog dialog() {
        return dialog;
    }

    PrivateNoteClient lastClient() {
        return lastClient;
    }

    RoomBinding lastBinding() {
        return lastBinding;
    }

    int attachCount() {
        return attachCount;
    }

    int detachCount() {
        return detachCount;
    }
}
