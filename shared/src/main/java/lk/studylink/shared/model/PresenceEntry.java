package lk.studylink.shared.model;

import java.util.Objects;

/**
 * Immutable online presence entry for a student currently active in a study room
 * (SRS Section 5.2, F05). Carries only the member's display name and never note or file data.
 *
 * @param displayName validated display name of the online room member
 */
public record PresenceEntry(String displayName) {

    public PresenceEntry {
        Objects.requireNonNull(displayName, "displayName must not be null");
        displayName = displayName.trim();
        if (displayName.isEmpty()) {
            throw new IllegalArgumentException("displayName must not be blank");
        }
    }

    @Override
    public String toString() {
        return displayName;
    }
}
