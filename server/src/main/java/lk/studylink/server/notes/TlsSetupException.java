package lk.studylink.server.notes;

/**
 * The host's TLS material for private notes is missing, unreadable or invalid (SRS §5.4).
 *
 * <p>The message is shown in the server banner and logs. It contains only a fixed description and,
 * where useful, the store path or certificate dates: never a password, key material or the message of
 * an underlying exception.
 */
public final class TlsSetupException extends Exception {

    private static final long serialVersionUID = 1L;

    public TlsSetupException(String message) {
        super(message);
    }
}
