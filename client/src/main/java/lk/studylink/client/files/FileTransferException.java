package lk.studylink.client.files;

import java.util.Objects;
import java.util.Optional;
import lk.studylink.shared.protocol.FileProtocol;

/**
 * A file-transfer operation did not succeed. {@link #kind()} says what went wrong;
 * {@link #errorCode()} carries the protocol error code (protocol.md §3.4.8) when there is one.
 *
 * <p>A failed download has no server-side effect, so download failures are never outcome-uncertain.
 *
 * <p>{@link #isOutcomeUncertain()} is {@code true} only for uploads that may have been committed even
 * though no {@code COMMITTED} receipt arrived, for example when the connection dropped after every byte
 * was sent. The caller must then refresh the file list before retrying (protocol.md §3.4.6, SRS §6.4);
 * {@link FileClient} never retries by itself.
 *
 * <p>Messages are short and user-presentable. They never contain local absolute paths.
 */
public final class FileTransferException extends Exception {

    /** What kind of failure occurred. */
    public enum Kind {
        /** The local file or arguments were rejected before any connection was made. */
        LOCAL_VALIDATION,
        /** The server answered with a protocol error ({@link #errorCode()} is present). */
        SERVER_REJECTED,
        /** The server's response was malformed or did not match the request. */
        PROTOCOL_VIOLATION,
        /** Connecting, reading or writing failed, or the server closed the connection. */
        CONNECTION_FAILED,
        /** The caller's room binding changed, so the result no longer belongs to the current room. */
        BINDING_CHANGED,
        /** The local source file changed (shrank or became unreadable) while it was being uploaded. */
        SOURCE_CHANGED,
        /** Writing or publishing the downloaded file on the local disk failed (S11). */
        LOCAL_STORAGE_FAILED,
        /** The caller cancelled the transfer. */
        CANCELLED
    }

    private final Kind kind;
    private final String errorCode;
    private final boolean outcomeUncertain;

    public FileTransferException(Kind kind, String errorCode, String message, Throwable cause, boolean outcomeUncertain) {
        super(Objects.requireNonNull(message, "message must not be null"), cause);
        this.kind = Objects.requireNonNull(kind, "kind must not be null");
        this.errorCode = (errorCode == null || errorCode.isBlank()) ? null : errorCode;
        this.outcomeUncertain = outcomeUncertain;
    }

    public Kind kind() {
        return kind;
    }

    /** The protocol error code, from the server or from local validation (for example {@code TOO_LARGE}). */
    public Optional<String> errorCode() {
        return Optional.ofNullable(errorCode);
    }

    public boolean hasErrorCode(String code) {
        return errorCode != null && errorCode.equals(code);
    }

    /** {@code true} if the server reported {@code BUSY}; the operation may be retried after a short wait. */
    public boolean isBusy() {
        return hasErrorCode(FileProtocol.ERR_BUSY);
    }

    /** {@code true} if an upload may have been committed anyway; refresh the file list before retrying. */
    public boolean isOutcomeUncertain() {
        return outcomeUncertain;
    }
}
