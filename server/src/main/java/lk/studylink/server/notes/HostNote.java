package lk.studylink.server.notes;

import java.util.Objects;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.protocol.NoteProtocol;

/**
 * One private note held in the host's in-memory inbox (SRS data model "Host note": note ID, session
 * and request IDs, room, text, time). Notes are never serialized or written to disk (SRS Q05, F14).
 *
 * <p>{@link #toString()} never includes the text, so a note can appear in a log or an assertion message
 * without revealing its body. Only the host operator reads {@link #text()}, through the local console.
 *
 * @param noteId            server-generated ID matching {@link NoteProtocol#NOTE_ID_PATTERN}
 * @param roomId            room of the binding the note was accepted for
 * @param sessionId         sender's session ID (part of the idempotency key)
 * @param requestId         sender's idempotency key
 * @param text              the note body, verbatim
 * @param acceptedAtEpochMs host wall-clock acceptance time in ms since the Unix epoch
 */
public record HostNote(
        String noteId,
        String roomId,
        String sessionId,
        String requestId,
        String text,
        long acceptedAtEpochMs
) {

    public HostNote {
        Objects.requireNonNull(noteId, "noteId must not be null");
        Objects.requireNonNull(roomId, "roomId must not be null");
        Objects.requireNonNull(sessionId, "sessionId must not be null");
        Objects.requireNonNull(requestId, "requestId must not be null");
        Objects.requireNonNull(text, "text must not be null");
    }

    /** The receipt for this note; it never contains the text (validates the ID formats). */
    public NoteReceipt receipt() {
        return new NoteReceipt(noteId, requestId, roomId, acceptedAtEpochMs);
    }

    /** The text's UTF-8 size in bytes, safe to display or log. */
    public int textUtf8Bytes() {
        return NoteProtocol.utf8ByteLength(text);
    }

    /** Describes the note without its text, so it is safe to log. */
    @Override
    public String toString() {
        return "HostNote[noteId=" + noteId
                + ", roomId=" + roomId
                + ", requestId=" + requestId
                + ", acceptedAtEpochMs=" + acceptedAtEpochMs
                + ", text=<redacted, " + textUtf8Bytes() + " UTF-8 bytes>]";
    }
}
