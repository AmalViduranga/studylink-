package lk.studylink.shared.protocol;

import java.util.Objects;

/**
 * A file-transfer operation failed with a stable protocol error code (protocol.md §3.4.8).
 *
 * <p>Used in both directions:
 * <ul>
 *   <li><b>Server:</b> {@link FileProtocol#parseRequest} throws it when a request with a valid
 *       {@code id} is rejected. The server replies with
 *       {@code FileProtocol.buildErrorResponse(requestId(), errorCode(), getMessage())}.</li>
 *   <li><b>Client:</b> the response parsers throw it when the server answered {@code ok:false}.</li>
 * </ul>
 * A request without a valid {@code id}, or a malformed response, is not a {@code FileProtocolException}:
 * it is reported as {@link FrameFormatException}, and the connection is closed without a response.
 */
public final class FileProtocolException extends Exception {

    private final String errorCode;
    private final String requestId;

    /**
     * @param errorCode stable error code such as {@code "STALE_BINDING"} (non-blank)
     * @param requestId request ID to echo, or {@code null} (only for a {@code BUSY} response without an ID)
     * @param message   human-readable message (non-null)
     */
    public FileProtocolException(String errorCode, String requestId, String message) {
        super(Objects.requireNonNull(message, "message must not be null"));
        Objects.requireNonNull(errorCode, "errorCode must not be null");
        if (errorCode.isBlank()) {
            throw new IllegalArgumentException("errorCode must not be blank");
        }
        this.errorCode = errorCode;
        this.requestId = requestId;
    }

    /** Stable protocol error code (for example {@code "INVALID_FILE"}). */
    public String errorCode() {
        return errorCode;
    }

    /** Request ID the error correlates to; {@code null} only for a {@code BUSY} response sent with {@code "id":null}. */
    public String requestId() {
        return requestId;
    }
}
