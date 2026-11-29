package lk.studylink.client.discovery;

import java.util.List;
import lk.studylink.shared.model.PresenceEntry;
import lk.studylink.shared.model.RoomBinding;

/**
 * Callback interface invoked off the Swing EDT by {@link PresenceClient} when a valid
 * {@code ROSTER} arrives or when UDP presence becomes unavailable (SRS Section 5.2, F05).
 */
public interface PresenceListener {

    /**
     * Called when a newer valid {@code ROSTER} is received for {@code binding}.
     */
    void onRosterUpdated(RoomBinding binding, List<PresenceEntry> members);

    /**
     * Called when no valid {@code ROSTER} arrives within the availability threshold or a UDP
     * socket error occurs. Never affects the TCP room-control session.
     */
    void onPresenceUnavailable(RoomBinding binding, String reason);
}
