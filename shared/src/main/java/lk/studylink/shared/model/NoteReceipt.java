package lk.studylink.shared.model;

import java.util.Objects;
import lk.studylink.shared.protocol.NoteProtocol;

/**
 * Immutable delivery receipt for one private note accepted into the host's in-memory inbox, exactly as
 * carried in the {@code data} object of a successful {@code PRIVATE_NOTE} response (protocol.md §3.5.5,
 * SRS F12).
 *
 * <p>A receipt deliberately has <b>no note text</b>, so it can be logged, displayed and compared without
 * revealing the note body (SRS Q05). A retry with the same {@code (sessionId, requestId)} returns an
 * identical receipt. Its component names are the JSON field names. Values are validated and never
 * trimmed; exception messages never echo the rejected value.
 *
 * @param noteId            server-generated random ID matching {@link NoteProtocol#NOTE_ID_PATTERN}
 * @param requestId         the client's idempotency key matching {@link NoteProtocol#REQUEST_ID_PATTERN}
 * @param roomId            room of the binding the note was accepted for (non-blank, no surrounding whitespace)
 * @param acceptedAtEpochMs host wall-clock time the note entered the inbox, in ms since the Unix epoch ({@code >= 0})
 */
public record NoteReceipt(String noteId, String requestId, String roomId, long acceptedAtEpochMs) {

    public NoteReceipt {
        Objects.requireNonNull(noteId, "noteId must not be null");
        Objects.requireNonNull(requestId, "requestId must not be null");
        Objects.requireNonNull(roomId, "roomId must not be null");
        if (!NoteProtocol.isValidNoteId(noteId)) {
            throw new IllegalArgumentException("noteId must be 'n-' followed by "
                    + NoteProtocol.NOTE_ID_HEX_LENGTH + " lowercase hexadecimal characters");
        }
        if (!NoteProtocol.isValidRequestId(requestId)) {
            throw new IllegalArgumentException("requestId does not match the private-note request ID format");
        }
        if (roomId.isBlank() || !roomId.equals(roomId.strip())) {
            throw new IllegalArgumentException("roomId must be non-blank without surrounding whitespace");
        }
        if (acceptedAtEpochMs < 0L) {
            throw new IllegalArgumentException("acceptedAtEpochMs must be >= 0, but was " + acceptedAtEpochMs);
        }
    }
}
