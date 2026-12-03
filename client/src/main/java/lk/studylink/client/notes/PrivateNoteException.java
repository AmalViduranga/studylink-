package lk.studylink.client.notes;

import java.util.Objects;
import java.util.Optional;
import lk.studylink.shared.protocol.NoteProtocol;

/**
 * A private note was not (or not verifiably) accepted by the host (protocol.md §3.5; SRS §5.4, F11).
 *
 * <p>{@link #getMessage()} is a fixed, client-facing sentence that can be shown to the student as is.
 * It never contains the note text. The cause, if any, is the underlying network or TLS exception, whose
 * message describes the connection or certificate, never the note.
 *
 * <h2>Retrying</h2>
 * <ul>
 *   <li>{@link #canRetrySameNote()}: submitting the <em>same</em> {@link PendingNote} again is safe
 *       and meaningful (the host is idempotent on its request ID).</li>
 *   <li>{@link #requiresNewNote()}: the student has left or switched rooms; the text must be sent as a
 *       new {@link PendingNote} from the current room.</li>
 *   <li>{@link #isOutcomeUncertain()}: request data may have reached the host but no valid answer came
 *       back, so the note may or may not have been stored. Retrying the same {@link PendingNote} returns
 *       the original receipt if it was stored, and stores it once if it was not.</li>
 * </ul>
 */
public final class PrivateNoteException extends Exception {

    private static final long serialVersionUID = 1L;

    /** What went wrong, from the student's point of view. */
    public enum Kind {
        /** The text is empty, blank, invalid or too long. Nothing was sent. */
        INVALID_NOTE,
        /** The student is not in the note's room any more. Nothing was sent. */
        BINDING_CHANGED,
        /** The local truststore is missing, unreadable or unsuitable. Nothing was sent. */
        TRUST_STORE_UNAVAILABLE,
        /** The private-note service could not be reached (refused, unreachable, timed out, dropped
         *  during the handshake). Nothing was sent. */
        SERVICE_UNAVAILABLE,
        /** The host's certificate, identity or TLS version could not be verified. Nothing was sent. */
        HOST_NOT_VERIFIED,
        /** The request was (possibly) sent but no answer arrived. The outcome is uncertain. */
        NO_RESPONSE,
        /** The host's answer was malformed or did not match the request. The outcome is uncertain. */
        PROTOCOL_VIOLATION,
        /** The host answered with an error code ({@link #errorCode()}). The note was not stored. */
        SERVER_REJECTED
    }

    private final Kind kind;
    private final String errorCode;
    private final boolean outcomeUncertain;

    /**
     * @param kind             the failure kind
     * @param errorCode        the protocol error code, or {@code null}
     * @param message          a fixed client-facing message that never contains the note text
     * @param cause            the underlying exception, or {@code null}
     * @param outcomeUncertain {@code true} if request data may have reached the host
     */
    public PrivateNoteException(Kind kind, String errorCode, String message, Throwable cause, boolean outcomeUncertain) {
        super(Objects.requireNonNull(message, "message must not be null"), cause);
        this.kind = Objects.requireNonNull(kind, "kind must not be null");
        this.errorCode = (errorCode == null || errorCode.isBlank()) ? null : errorCode;
        this.outcomeUncertain = outcomeUncertain;
    }

    /** The failure kind. */
    public Kind kind() {
        return kind;
    }

    /** The protocol error code (server rejection, or the local text rule that failed). */
    public Optional<String> errorCode() {
        return Optional.ofNullable(errorCode);
    }

    /** {@code true} if {@link #errorCode()} is {@code code}. */
    public boolean hasErrorCode(String code) {
        return errorCode != null && errorCode.equals(code);
    }

    /** {@code true} if request data may have reached the host without a valid answer. */
    public boolean isOutcomeUncertain() {
        return outcomeUncertain;
    }

    /** The client-facing message (same as {@link #getMessage()}). */
    public String userMessage() {
        return getMessage();
    }

    /**
     * {@code true} if submitting the same {@link PendingNote} again is meaningful: the failure was in
     * reaching or verifying the host, in local TLS setup, or the outcome is uncertain.
     */
    public boolean canRetrySameNote() {
        return switch (kind) {
            case TRUST_STORE_UNAVAILABLE, SERVICE_UNAVAILABLE, HOST_NOT_VERIFIED, NO_RESPONSE, PROTOCOL_VIOLATION -> true;
            case INVALID_NOTE, BINDING_CHANGED, SERVER_REJECTED -> false;
        };
    }

    /** {@code true} if the student left or switched rooms; the text must be sent as a new note. */
    public boolean requiresNewNote() {
        return kind == Kind.BINDING_CHANGED
                || (kind == Kind.SERVER_REJECTED && hasErrorCode(NoteProtocol.ERR_STALE_BINDING));
    }
}
