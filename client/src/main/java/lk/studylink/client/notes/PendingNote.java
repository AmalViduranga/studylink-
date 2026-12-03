package lk.studylink.client.notes;

import java.util.Objects;
import java.util.Optional;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.NoteProtocol;

/**
 * One student submission of a private note, fixed at creation (protocol.md §3.5.6).
 *
 * <p>Immutable: the room binding, the client-generated request ID and the text never change. Retrying
 * a failed submission means submitting the <em>same</em> instance again, so the host sees the same
 * {@code (sessionId, requestId)} and answers a duplicate with the original receipt. An edited text or a
 * room switch needs a new instance, which gets a new request ID.
 *
 * <p>{@link #toString()} never contains the text.
 */
public final class PendingNote {

    private final RoomBinding binding;
    private final String requestId;
    private final String text;

    private PendingNote(RoomBinding binding, String requestId, String text) {
        this.binding = binding;
        this.requestId = requestId;
        this.text = text;
    }

    /**
     * Validates {@code text} and creates a submission with a new random request ID.
     *
     * @param binding          the student's current room binding
     * @param text             the note text, sent verbatim
     * @param maxNoteTextBytes {@code limits.maxNoteTextBytes}
     * @throws PrivateNoteException {@link PrivateNoteException.Kind#INVALID_NOTE} if the text is empty,
     *                              blank, contains forbidden characters or is too long
     */
    public static PendingNote create(RoomBinding binding, String text, int maxNoteTextBytes) throws PrivateNoteException {
        Objects.requireNonNull(binding, "binding must not be null");
        requireValidText(text, maxNoteTextBytes);
        return new PendingNote(binding, NoteProtocol.newRequestId(), text);
    }

    /**
     * Checks {@code text} against the note rules (non-blank, only tab/LF/CR as controls, paired
     * surrogates, at most {@code maxNoteTextBytes} UTF-8 bytes).
     *
     * @throws PrivateNoteException {@link PrivateNoteException.Kind#INVALID_NOTE} with error code
     *                              {@code BAD_REQUEST} or {@code TOO_LARGE}; the message never contains the text
     */
    public static void requireValidText(String text, int maxNoteTextBytes) throws PrivateNoteException {
        if (maxNoteTextBytes < 1) {
            throw new IllegalArgumentException("maxNoteTextBytes must be >= 1, but was " + maxNoteTextBytes);
        }
        Optional<String> error = NoteProtocol.validateNoteText(text, maxNoteTextBytes);
        if (error.isEmpty()) {
            return;
        }
        String code = error.get();
        String message;
        if (text == null || text.isBlank()) {
            message = "The note is empty. Write a message for the host.";
        } else if (NoteProtocol.ERR_TOO_LARGE.equals(code)) {
            message = "The note is " + NoteProtocol.utf8ByteLength(text) + " UTF-8 bytes; the limit is "
                    + maxNoteTextBytes + ". Shorten it and try again.";
        } else {
            message = "The note contains control characters or invalid Unicode that cannot be sent.";
        }
        throw new PrivateNoteException(PrivateNoteException.Kind.INVALID_NOTE, code, message, null, false);
    }

    /** The binding captured when the note was created. */
    public RoomBinding binding() {
        return binding;
    }

    /** The client-generated idempotency key, reused by every retry of this note. */
    public String requestId() {
        return requestId;
    }

    /** The note text. Never log it. */
    public String text() {
        return text;
    }

    /** The text's UTF-8 size in bytes. */
    public int textUtf8Bytes() {
        return NoteProtocol.utf8ByteLength(text);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PendingNote that
                && binding.equals(that.binding)
                && requestId.equals(that.requestId)
                && text.equals(that.text);
    }

    @Override
    public int hashCode() {
        return Objects.hash(binding, requestId);
    }

    /** Describes the note without its text. */
    @Override
    public String toString() {
        return "PendingNote[roomId=" + binding.roomId()
                + ", revision=" + binding.revision()
                + ", text=<redacted, " + textUtf8Bytes() + " UTF-8 bytes>]";
    }
}
