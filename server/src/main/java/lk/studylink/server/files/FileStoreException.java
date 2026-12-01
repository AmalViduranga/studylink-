package lk.studylink.server.files;

import java.util.Objects;

/**
 * A {@link RoomFileStore} operation failed with a stable file-transfer protocol error code
 * (protocol.md §3.4.8), for example {@code INVALID_FILE}, {@code ROOM_FILE_LIMIT} or
 * {@code STORAGE_ERROR}. The network layer can send {@link #errorCode()} and {@link #getMessage()}
 * to the client unchanged.
 */
public final class FileStoreException extends Exception {

    private final String errorCode;

    public FileStoreException(String errorCode, String message) {
        this(errorCode, message, null);
    }

    public FileStoreException(String errorCode, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message must not be null"), cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
    }

    /** Stable protocol error code. */
    public String errorCode() {
        return errorCode;
    }
}
