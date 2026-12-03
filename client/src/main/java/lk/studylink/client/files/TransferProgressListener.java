package lk.studylink.client.files;

/**
 * Receives transfer progress. Called on the thread that runs the transfer, never on the Swing event
 * dispatch thread; UI code must marshal updates with {@code SwingUtilities.invokeLater}.
 */
@FunctionalInterface
public interface TransferProgressListener {

    /** A listener that ignores progress. */
    TransferProgressListener NONE = (transferred, total) -> { };

    /**
     * @param transferred bytes transferred so far ({@code 0..total}, non-decreasing)
     * @param total       total bytes of the transfer
     */
    void onProgress(long transferred, long total);
}
