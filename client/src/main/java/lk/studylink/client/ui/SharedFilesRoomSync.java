package lk.studylink.client.ui;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import lk.studylink.client.files.FileClient;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.RoomDefinition;

/**
 * Keeps the {@link SharedFilesPanel} in step with the room the student is in (M3 S13). It is driven by
 * {@link StarterFrame}'s existing 250 ms room-sync timer on the EDT; no extra timer or listener is used.
 *
 * <ul>
 *   <li>A visible binding that differs from the last one seen attaches the panel with
 *       {@code FileClient.forRoomClient(roomClient, config)} and the room's display name. A room switch
 *       is just a different binding, so the panel cancels the old room's work itself.</li>
 *   <li>No binding (left the room, disconnected, or the session was lost) detaches the panel.</li>
 *   <li>An unchanged binding does nothing, so periodic syncs cause no attach or detach churn.</li>
 * </ul>
 * The panel is never disposed here; {@link StarterFrame} disposes it once, when the window closes.
 */
final class SharedFilesRoomSync {

    private final SharedFilesPanel panel;
    private final RoomClient roomClient;
    private final StudyLinkConfig config;
    private final Supplier<Optional<RoomBinding>> visibleBinding;
    private final Supplier<List<RoomDefinition>> listedRooms;

    // EDT-confined.
    private RoomBinding lastBinding;
    private int attachCount;
    private int detachCount;

    /**
     * @param visibleBinding the binding the room panel currently shows, empty when not in a room or not connected
     * @param listedRooms    the rooms the room panel has listed (for display names)
     */
    SharedFilesRoomSync(
            SharedFilesPanel panel,
            RoomClient roomClient,
            StudyLinkConfig config,
            Supplier<Optional<RoomBinding>> visibleBinding,
            Supplier<List<RoomDefinition>> listedRooms
    ) {
        this.panel = Objects.requireNonNull(panel, "panel must not be null");
        this.roomClient = Objects.requireNonNull(roomClient, "roomClient must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.visibleBinding = Objects.requireNonNull(visibleBinding, "visibleBinding must not be null");
        this.listedRooms = Objects.requireNonNull(listedRooms, "listedRooms must not be null");
    }

    /** Applies the current room state to the panel if it changed. Call on the EDT. */
    void sync() {
        RoomBinding current = visibleBinding.get().orElse(null);
        if (Objects.equals(lastBinding, current)) {
            return;
        }
        if (current == null) {
            lastBinding = null;
            panel.detachRoom();
            detachCount++;
            return;
        }
        FileClient fileClient;
        try {
            fileClient = FileClient.forRoomClient(roomClient, config);
        } catch (IllegalStateException connectionAlreadyGone) {
            // The UI still shows a binding but the control connection just closed: treat it as no room.
            // The next sync retries once the room panel has caught up.
            if (lastBinding != null) {
                lastBinding = null;
                panel.detachRoom();
                detachCount++;
            }
            return;
        }
        lastBinding = current;
        panel.attachRoom(fileClient, current, displayNameOf(current.roomId()));
        attachCount++;
    }

    private String displayNameOf(String roomId) {
        for (RoomDefinition room : listedRooms.get()) {
            if (room.id().equals(roomId)) {
                return room.displayName();
            }
        }
        return roomId;
    }

    int attachCount() {
        return attachCount;
    }

    int detachCount() {
        return detachCount;
    }

    RoomBinding lastBinding() {
        return lastBinding;
    }
}
