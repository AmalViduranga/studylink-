package lk.studylink.client.files;

import java.io.IOException;
import java.net.Socket;

/**
 * A cancellation handle for one transfer. {@link #cancel()} may be called from any thread (for
 * example a Swing "Cancel" button or a room switch). It closes the transfer's socket, which unblocks
 * any pending read or write. The server then discards the staged upload.
 */
public final class TransferCancellation {

    private volatile boolean cancelled;
    private Socket socket;

    /** Cancels the transfer. Idempotent. */
    public void cancel() {
        Socket toClose;
        synchronized (this) {
            cancelled = true;
            toClose = socket;
        }
        closeQuietly(toClose);
    }

    public boolean isCancelled() {
        return cancelled;
    }

    /** Binds the transfer's socket; if already cancelled, the socket is closed at once. */
    void attach(Socket transferSocket) {
        boolean closeNow;
        synchronized (this) {
            socket = transferSocket;
            closeNow = cancelled;
        }
        if (closeNow) {
            closeQuietly(transferSocket);
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // cancelling
            }
        }
    }
}
