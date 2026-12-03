package lk.studylink.client.notes;

import com.google.gson.JsonObject;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.security.cert.Certificate;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import lk.studylink.client.notes.PrivateNoteException.Kind;
import lk.studylink.client.rooms.AdvertisedServicePorts;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.FrameCodec;
import lk.studylink.shared.protocol.FrameFormatException;
import lk.studylink.shared.protocol.NoteProtocol;
import lk.studylink.shared.protocol.NoteProtocolException;

/**
 * Member 4's student-side client for private notes over TLS 1.3 (protocol.md §3.5; SRS §5.4, F11, F12).
 *
 * <h2>One submission</h2>
 * <ol>
 *   <li>Local checks, before any connection: the text rules and (with a binding source) that the
 *       student is still in the note's room.</li>
 *   <li>Build the TLS context from the configured truststore only ({@link ClientTlsContexts}).</li>
 *   <li>Connect TCP to the host, then start TLS on that socket for the <b>exact host string</b> used
 *       for the room connection, with only {@code TLSv1.3} enabled and endpoint identification
 *       {@code "HTTPS"} (the certificate's SAN must contain that hostname or IP).</li>
 *   <li>Complete the handshake, then require the negotiated protocol to be TLS 1.3 and the host
 *       certificate to be within its validity period. Only now is the first application byte written.</li>
 *   <li>Write one {@code PRIVATE_NOTE} frame and read one response.</li>
 * </ol>
 * There is no plaintext path: every failure before step 5 ends the submission with nothing sent.
 *
 * <h2>Retrying</h2>
 * Submit the same {@link PendingNote} again. It carries the same request ID, so the host stores the
 * note at most once and answers a retry with the original receipt (see {@link PrivateNoteException}).
 *
 * <h2>Threads and logging</h2>
 * {@link #submit} blocks (up to the connect timeout plus the handshake/response timeout) and must not
 * run on the Swing EDT. Logs contain only metadata (note ID, room, result kind, error code and exception
 * class), never the note text or its request ID.
 */
public final class PrivateNoteClient {

    /** Connect timeout, matching {@link RoomClient} (protocol.md §3.5.8). */
    public static final int DEFAULT_CONNECT_TIMEOUT_MS = RoomClient.DEFAULT_CONNECT_TIMEOUT_MS;

    /** Per-read timeout covering the TLS handshake and the response (protocol.md §3.5.8). */
    public static final int DEFAULT_IO_TIMEOUT_MS = 10_000;

    private static final String ENDPOINT_IDENTIFICATION = "HTTPS";
    private static final String[] TLS_ONLY = {ClientTlsContexts.TLS_PROTOCOL};

    private static final System.Logger LOGGER = System.getLogger(PrivateNoteClient.class.getName());

    /** Supplies the TLS context for one submission. */
    @FunctionalInterface
    interface TlsContextSource {
        SSLContext get() throws PrivateNoteException;
    }

    private final String host;
    private final int port;
    private final int maxNoteTextBytes;
    private final int connectTimeoutMs;
    private final int ioTimeoutMs;
    private final TlsContextSource tls;
    private final Supplier<Optional<RoomBinding>> currentBinding;

    /**
     * Creates a client for {@code host:port}; the truststore password is read from the process environment.
     *
     * @param host           the exact host string used for the room connection (verified against the SAN)
     * @param currentBinding the student's current binding (for example {@code roomClient::currentBinding}),
     *                       or {@code null} to skip the local room check
     */
    public PrivateNoteClient(String host, int port, StudyLinkConfig config, Supplier<Optional<RoomBinding>> currentBinding) {
        this(host, port, config, currentBinding, System::getenv);
    }

    /**
     * As {@link #PrivateNoteClient(String, int, StudyLinkConfig, Supplier)}, with an explicit environment
     * lookup for {@value ClientTlsContexts#TRUSTSTORE_PASSWORD_ENV} (normally {@code System::getenv}).
     */
    public PrivateNoteClient(
            String host,
            int port,
            StudyLinkConfig config,
            Supplier<Optional<RoomBinding>> currentBinding,
            Function<String, String> env
    ) {
        this(host, port, Objects.requireNonNull(config, "config must not be null").maxNoteTextBytes(),
                DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_IO_TIMEOUT_MS, trustFrom(config, env), currentBinding);
    }

    /** Full constructor (package-private; tests use short timeouts or a prepared context). */
    PrivateNoteClient(
            String host,
            int port,
            int maxNoteTextBytes,
            int connectTimeoutMs,
            int ioTimeoutMs,
            TlsContextSource tls,
            Supplier<Optional<RoomBinding>> currentBinding
    ) {
        Objects.requireNonNull(host, "host must not be null");
        if (host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("port must be 1..65535, but was " + port);
        }
        if (maxNoteTextBytes < 1 || connectTimeoutMs < 1 || ioTimeoutMs < 1) {
            throw new IllegalArgumentException("limits and timeouts must be positive");
        }
        this.host = host.trim();
        this.port = port;
        this.maxNoteTextBytes = maxNoteTextBytes;
        this.connectTimeoutMs = connectTimeoutMs;
        this.ioTimeoutMs = ioTimeoutMs;
        this.tls = Objects.requireNonNull(tls, "tls must not be null");
        this.currentBinding = currentBinding;
    }

    /**
     * Creates a client for the host that {@code roomClient} is connected to: the control connection's
     * exact host string ({@code remoteEndpoint().getHostString()}), the {@code notesTlsTcp} port
     * advertised in {@code HELLO} (falling back to {@code config.notesPort()}), and
     * {@code roomClient::currentBinding}. The truststore password is read from the process environment.
     *
     * @throws IllegalStateException if {@code roomClient} is not connected
     */
    public static PrivateNoteClient forRoomClient(RoomClient roomClient, StudyLinkConfig config) {
        return forRoomClient(roomClient, config, System::getenv);
    }

    /** As {@link #forRoomClient(RoomClient, StudyLinkConfig)}, with an explicit environment lookup. */
    public static PrivateNoteClient forRoomClient(RoomClient roomClient, StudyLinkConfig config, Function<String, String> env) {
        Objects.requireNonNull(roomClient, "roomClient must not be null");
        Objects.requireNonNull(config, "config must not be null");
        InetSocketAddress control = roomClient.remoteEndpoint()
                .orElseThrow(() -> new IllegalStateException("RoomClient is not connected"));
        int notesPort = roomClient.advertisedPorts().map(AdvertisedServicePorts::notesTlsTcp).orElse(config.notesPort());
        return new PrivateNoteClient(control.getHostString(), notesPort, config, roomClient::currentBinding, env);
    }

    /** The host string that the certificate is verified against. */
    public String host() {
        return host;
    }

    /** The private-note TLS port. */
    public int port() {
        return port;
    }

    /** The note size limit in UTF-8 bytes. */
    public int maxNoteTextBytes() {
        return maxNoteTextBytes;
    }

    /**
     * Creates a new submission for the student's current room.
     *
     * @throws PrivateNoteException {@link Kind#BINDING_CHANGED} if the student is not in a room, or
     *                              {@link Kind#INVALID_NOTE} if the text is not acceptable
     * @throws IllegalStateException if this client has no binding source
     */
    public PendingNote prepare(String text) throws PrivateNoteException {
        if (currentBinding == null) {
            throw new IllegalStateException("This client has no binding source; use prepare(binding, text)");
        }
        RoomBinding binding = currentBinding.get().orElseThrow(() -> new PrivateNoteException(Kind.BINDING_CHANGED,
                null, "You are not in a room. Join a room to send a private note to the host.", null, false));
        return prepare(binding, text);
    }

    /**
     * Creates a new submission for {@code binding} (with a new request ID).
     *
     * @throws PrivateNoteException {@link Kind#INVALID_NOTE} if the text is not acceptable
     */
    public PendingNote prepare(RoomBinding binding, String text) throws PrivateNoteException {
        return PendingNote.create(binding, text, maxNoteTextBytes);
    }

    /**
     * Sends {@code note} to the host over a verified TLS 1.3 connection and returns the host's receipt.
     * Retry a failure by passing the same {@code note} again.
     *
     * @return the receipt (the original one if the host had already stored this note)
     * @throws PrivateNoteException if the note was not, or not verifiably, accepted; nothing was sent
     *                              unless {@link PrivateNoteException#isOutcomeUncertain()} is {@code true}
     */
    public NoteReceipt submit(PendingNote note) throws PrivateNoteException {
        Objects.requireNonNull(note, "note must not be null");
        try {
            NoteReceipt receipt = doSubmit(note);
            LOGGER.log(System.Logger.Level.DEBUG, "Private note accepted by the host as " + receipt.noteId()
                    + " for room " + receipt.roomId());
            return receipt;
        } catch (PrivateNoteException e) {
            LOGGER.log(System.Logger.Level.DEBUG, "Private note for room " + note.binding().roomId()
                    + " not accepted: " + e.kind()
                    + e.errorCode().map(code -> " " + code).orElse("")
                    + (e.isOutcomeUncertain() ? " (outcome uncertain)" : "")
                    + (e.getCause() == null ? "" : " (" + e.getCause().getClass().getSimpleName() + ")"));
            throw e;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Submission steps
    // ---------------------------------------------------------------------------------------------

    private NoteReceipt doSubmit(PendingNote note) throws PrivateNoteException {
        // 1. Local checks: nothing leaves this machine if they fail.
        PendingNote.requireValidText(note.text(), maxNoteTextBytes);
        if (currentBinding != null) {
            Optional<RoomBinding> current = currentBinding.get();
            if (current.isEmpty() || !current.get().equals(note.binding())) {
                throw new PrivateNoteException(Kind.BINDING_CHANGED, null,
                        "You have left or switched rooms, so the note was not sent. "
                                + "Send it again from your current room.", null, false);
            }
        }
        JsonObject request;
        try {
            request = NoteProtocol.buildPrivateNoteRequest(note.binding(), note.requestId(), note.text(), maxNoteTextBytes);
        } catch (IllegalArgumentException e) {
            throw new PrivateNoteException(Kind.INVALID_NOTE, NoteProtocol.ERR_BAD_REQUEST,
                    "The note cannot be sent in its current form.", null, false);
        }

        // 2. TLS context from the configured truststore only.
        SSLContext context = tls.get();

        // 3-4. Connect, handshake, verify. No application byte has been written yet.
        SSLSocket socket = openVerifiedSocket(context);
        try {
            return exchange(socket, note, request);
        } finally {
            closeQuietly(socket);
        }
    }

    private SSLSocket openVerifiedSocket(SSLContext context) throws PrivateNoteException {
        Socket plain = new Socket();
        try {
            plain.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            plain.setSoTimeout(ioTimeoutMs);
            plain.setTcpNoDelay(true);
        } catch (IOException e) {
            closeQuietly(plain);
            throw serviceUnavailable("Private notes are not available on the host right now "
                    + "(the connection was refused or could not be made). The note was not sent.", e);
        }

        SSLSocket socket;
        try {
            // The host string, not a resolved address, so the certificate is checked against what the student used.
            socket = (SSLSocket) context.getSocketFactory().createSocket(plain, host, port, true);
        } catch (IOException e) {
            closeQuietly(plain);
            throw serviceUnavailable("A secure connection to the host could not be started. The note was not sent.", e);
        }

        try {
            socket.setUseClientMode(true);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setProtocols(TLS_ONLY.clone());
            parameters.setEndpointIdentificationAlgorithm(ENDPOINT_IDENTIFICATION);
            socket.setSSLParameters(parameters);
            if (!Arrays.equals(TLS_ONLY, socket.getEnabledProtocols())
                    || !ENDPOINT_IDENTIFICATION.equals(socket.getSSLParameters().getEndpointIdentificationAlgorithm())) {
                throw hostNotVerified("TLS 1.3 with host verification could not be configured. The note was not sent.", null);
            }
            socket.setSoTimeout(ioTimeoutMs);

            socket.startHandshake(); // verifies the trust chain and the hostname/IP against the SAN

            SSLSession session = socket.getSession();
            if (!ClientTlsContexts.TLS_PROTOCOL.equals(session.getProtocol())) {
                throw hostNotVerified("The host did not use TLS 1.3. The note was not sent.", null);
            }
            requireCurrentlyValid(session.getPeerCertificates());
            return socket;
        } catch (PrivateNoteException e) {
            closeQuietly(socket);
            throw e;
        } catch (SSLException e) {
            closeQuietly(socket);
            if (isConnectionDrop(e)) {
                throw serviceUnavailable("The host closed the connection before a secure connection was set up. "
                        + "The note was not sent.", e);
            }
            throw hostNotVerified("The host's identity could not be verified over TLS 1.3 (untrusted or "
                    + "mismatched certificate, or an unsupported TLS version). The note was not sent.", e);
        } catch (IOException | RuntimeException e) {
            closeQuietly(socket);
            throw serviceUnavailable("The secure connection to the host could not be completed. "
                    + "The note was not sent.", e);
        }
    }

    /** Sends the request and reads the answer. Any failure here may follow transmitted request data. */
    private NoteReceipt exchange(SSLSocket socket, PendingNote note, JsonObject request) throws PrivateNoteException {
        try {
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            FrameCodec.writeFrame(out, request);
            out.flush();
        } catch (IOException e) {
            throw uncertain(Kind.NO_RESPONSE, "The connection failed while the note was being sent. It may or may "
                    + "not have reached the host; retrying is safe.", e);
        }

        JsonObject response;
        try {
            response = FrameCodec.readFrame(socket.getInputStream());
        } catch (FrameFormatException e) {
            throw uncertain(Kind.PROTOCOL_VIOLATION, "The host sent an unreadable answer. The note may or may not "
                    + "have been received; retrying is safe.", e);
        } catch (SocketTimeoutException e) {
            throw uncertain(Kind.NO_RESPONSE, "The host did not answer in time. The note may or may not have been "
                    + "received; retrying is safe.", e);
        } catch (IOException e) {
            throw uncertain(Kind.NO_RESPONSE, "The connection to the host was lost before it answered. The note may "
                    + "or may not have been received; retrying is safe.", e);
        }
        if (response == null) {
            throw uncertain(Kind.NO_RESPONSE, "The host closed the connection without answering. The note may or "
                    + "may not have been received; retrying is safe.", null);
        }

        NoteReceipt receipt;
        try {
            receipt = NoteProtocol.parseReceiptResponse(response, note.requestId());
        } catch (NoteProtocolException e) {
            throw new PrivateNoteException(Kind.SERVER_REJECTED, e.errorCode(), rejectionMessage(e.errorCode()), null, false);
        } catch (FrameFormatException e) {
            throw uncertain(Kind.PROTOCOL_VIOLATION, "The host's answer did not match the note. The note may or may "
                    + "not have been received; retrying is safe.", e);
        }
        if (!receipt.roomId().equals(note.binding().roomId())) {
            throw uncertain(Kind.PROTOCOL_VIOLATION, "The host's receipt names a different room. The note may or may "
                    + "not have been received; retrying is safe.", null);
        }
        return receipt;
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    /**
     * A self-signed certificate that is itself in the truststore is accepted by the JDK's PKIX trust
     * manager without a validity check, so the validity period is checked here, before any data is sent.
     */
    private static void requireCurrentlyValid(Certificate[] peerCertificates) throws PrivateNoteException {
        if (peerCertificates == null || peerCertificates.length == 0
                || !(peerCertificates[0] instanceof X509Certificate hostCertificate)) {
            throw hostNotVerified("The host presented no X.509 certificate. The note was not sent.", null);
        }
        try {
            hostCertificate.checkValidity();
        } catch (CertificateExpiredException e) {
            throw hostNotVerified("The host's certificate has expired. The note was not sent.", e);
        } catch (CertificateNotYetValidException e) {
            throw hostNotVerified("The host's certificate is not valid yet. The note was not sent.", e);
        }
    }

    /** {@code true} if the handshake failed because the connection was closed or reset, not because of verification. */
    private static boolean isConnectionDrop(SSLException e) {
        for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
            if (t instanceof java.security.cert.CertificateException) {
                return false;
            }
            if (t instanceof EOFException || t instanceof SocketException) {
                return true;
            }
        }
        return false;
    }

    private static String rejectionMessage(String code) {
        return switch (code) {
            case NoteProtocol.ERR_STALE_BINDING ->
                    "You are no longer in this room, so the host did not accept the note. "
                            + "Send it again from your current room.";
            case NoteProtocol.ERR_INBOX_FULL -> "The host's private-note inbox for this room is full.";
            case NoteProtocol.ERR_TOO_LARGE -> "The note is longer than the host allows.";
            case NoteProtocol.ERR_BAD_REQUEST -> "The host rejected the note as invalid.";
            case NoteProtocol.ERR_UNSUPPORTED_VERSION, NoteProtocol.ERR_UNSUPPORTED_OP ->
                    "The host does not support this version of private notes.";
            default -> "The host rejected the note.";
        };
    }

    private static TlsContextSource trustFrom(StudyLinkConfig config, Function<String, String> env) {
        Objects.requireNonNull(env, "env must not be null");
        return () -> ClientTlsContexts.fromConfig(config, env);
    }

    private static PrivateNoteException serviceUnavailable(String message, Throwable cause) {
        return new PrivateNoteException(Kind.SERVICE_UNAVAILABLE, null, message, cause, false);
    }

    private static PrivateNoteException hostNotVerified(String message, Throwable cause) {
        return new PrivateNoteException(Kind.HOST_NOT_VERIFIED, null, message, cause, false);
    }

    private static PrivateNoteException uncertain(Kind kind, String message, Throwable cause) {
        return new PrivateNoteException(kind, null, message, cause, true);
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // closing
            }
        }
    }
}
