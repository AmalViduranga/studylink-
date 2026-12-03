package lk.studylink.shared.protocol;

import java.util.Objects;

/**
 * A private-note request failed with a stable protocol error code (protocol.md §3.5.7).
 *
 * <p>Used in both directions:
 * <ul>
 *   <li><b>Server:</b> {@link NoteProtocol#parseRequest} throws it when a request with a valid envelope
 *       {@code id} is rejected. The server replies with {@link NoteProtocol#buildErrorResponse(NoteProtocolException)}.</li>
 *   <li><b>Client:</b> {@link NoteProtocol#parseReceiptResponse} throws it when the host answered {@code ok:false}.</li>
 * </ul>
 * A request without a valid envelope {@code id}, or a malformed response, is not a
 * {@code NoteProtocolException}: it is reported as {@link FrameFormatException}, and the connection is
 * closed without a response.
 *
 * <p><b>Privacy (SRS Q05).</b> The message is sent back to the student and may be logged, so it must
 * never contain note text. Every message created by {@link NoteProtocol} is a fixed description.
 */
public final class NoteProtocolException extends Exception {

    private static final long serialVersionUID = 1L;

    private final String errorCode;
    private final String envelopeId;

    /**
     * @param errorCode  stable error code such as {@code "INBOX_FULL"} (non-blank)
     * @param envelopeId the request frame's envelope {@code id}, echoed verbatim (non-blank)
     * @param message    human-readable message without note text (non-null)
     */
    public NoteProtocolException(String errorCode, String envelopeId, String message) {
        super(Objects.requireNonNull(message, "message must not be null"));
        Objects.requireNonNull(errorCode, "errorCode must not be null");
        Objects.requireNonNull(envelopeId, "envelopeId must not be null");
        if (errorCode.isBlank()) {
            throw new IllegalArgumentException("errorCode must not be blank");
        }
        if (envelopeId.isBlank()) {
            throw new IllegalArgumentException("envelopeId must not be blank");
        }
        this.errorCode = errorCode;
        this.envelopeId = envelopeId;
    }

    /** Stable protocol error code (for example {@code "STALE_BINDING"}). */
    public String errorCode() {
        return errorCode;
    }

    /** The envelope {@code id} of the request this error answers, exactly as received. */
    public String envelopeId() {
        return envelopeId;
    }
}
