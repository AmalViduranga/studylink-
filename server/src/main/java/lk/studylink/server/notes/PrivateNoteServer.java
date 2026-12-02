package lk.studylink.server.notes;

import com.google.gson.JsonObject;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.MembershipView;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.FrameCodec;
import lk.studylink.shared.protocol.FrameFormatException;
import lk.studylink.shared.protocol.NoteProtocol;
import lk.studylink.shared.protocol.NoteProtocolException;

/**
 * Member 4's TLS 1.3 private-note listener on {@code port.notes} (protocol.md §3.5, SRS §5.4, F11, F12).
 *
 * <h2>Transport</h2>
 * The only listener is an {@link SSLServerSocket} from the given {@link SSLContext}, with exactly
 * {@code TLSv1.3} enabled and no client authentication. There is no plaintext listener: a client that
 * does not complete a TLS 1.3 handshake is disconnected before any byte of its data is parsed.
 *
 * <h2>Threads</h2>
 * One acceptor ({@code studylink-notes-acceptor-<port>}) hands each connection to a
 * {@link ThreadPoolExecutor} of {@value #WORKER_THREADS} workers with a queue of {@value #QUEUE_CAPACITY}.
 * When both are full the connection is closed at once (there is no {@code BUSY} for notes, §3.5.2).
 * The handshake runs on the worker, under the per-read timeout, so a slow peer cannot stall the acceptor.
 *
 * <h2>One request per connection</h2>
 * <ol>
 *   <li>Read timeout, then {@code startHandshake()}; the negotiated protocol must be {@code TLSv1.3}.</li>
 *   <li>Read one frame and parse it with {@link NoteProtocol#parseRequest}. No valid {@code id}: close
 *       without a response. Other protocol errors: an error response.</li>
 *   <li>{@link MembershipView#isCurrent} → {@code STALE_BINDING}.</li>
 *   <li>{@link MembershipView#executeIfCurrent} runs {@link HostInbox#accept} (duplicate lookup, capacity,
 *       note ID, insert) as one atomic action under the membership guard. Empty → {@code STALE_BINDING}.</li>
 *   <li>Write exactly one response frame, then close.</li>
 * </ol>
 *
 * <h2>Logging (SRS Q05)</h2>
 * Metadata only: note ID, the validated request ID, the current room, byte counts, error codes and the
 * peer IP. Never note text, frames, request objects, envelope IDs or exception messages; exceptions are
 * logged by class name only.
 */
public final class PrivateNoteServer implements AutoCloseable {

    /** Per-read inactivity timeout, covering the handshake and the request (protocol.md §3.5.8). */
    public static final int DEFAULT_IO_TIMEOUT_MS = 15_000;

    /** Worker threads serving connections. */
    public static final int WORKER_THREADS = 4;

    /** Connections that may wait for a worker before new ones are closed. */
    public static final int QUEUE_CAPACITY = 16;

    static final String STALE_BINDING_MESSAGE = "Room binding is no longer current";
    static final String INBOX_FULL_MESSAGE = "The host's private-note inbox for this room is full";

    private static final String[] TLS_ONLY = {ServerTlsContexts.TLS_PROTOCOL};
    private static final int BACKLOG = 50;
    private static final int SHUTDOWN_WAIT_MILLIS = 3_000;

    private static final System.Logger LOGGER = System.getLogger(PrivateNoteServer.class.getName());

    private final String bindHost;
    private final int requestedPort;
    private final StudyLinkConfig config;
    private final MembershipView membership;
    private final HostInbox inbox;
    private final SSLContext sslContext;

    private final ReentrantLock stateLock = new ReentrantLock();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final CountDownLatch shutdownComplete = new CountDownLatch(1);
    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();

    private volatile SSLServerSocket serverSocket;
    private volatile InetSocketAddress boundAddress;
    private volatile ThreadPoolExecutor workers;
    private volatile Thread acceptorThread;

    // Package-private tuning used by tests (set before start()).
    private volatile int ioTimeoutMs = DEFAULT_IO_TIMEOUT_MS;

    /** Creates the service on the configured host and notes port ({@code server.host}, {@code port.notes}). */
    public PrivateNoteServer(StudyLinkConfig config, MembershipView membership, HostInbox inbox, SSLContext sslContext) {
        this(Objects.requireNonNull(config, "config must not be null").serverHost(), config.notesPort(),
                config, membership, inbox, sslContext);
    }

    /**
     * Creates the service on an explicit host and port. Port {@code 0} binds an ephemeral port, for tests.
     *
     * @param sslContext a TLS 1.3 server context, normally from {@link ServerTlsContexts}
     */
    public PrivateNoteServer(
            String bindHost,
            int requestedPort,
            StudyLinkConfig config,
            MembershipView membership,
            HostInbox inbox,
            SSLContext sslContext
    ) {
        Objects.requireNonNull(bindHost, "bindHost must not be null");
        if (bindHost.isBlank()) {
            throw new IllegalArgumentException("bindHost must not be blank");
        }
        if (requestedPort < 0 || requestedPort > 65_535) {
            throw new IllegalArgumentException("requestedPort must be 0..65535, but was " + requestedPort);
        }
        this.bindHost = bindHost;
        this.requestedPort = requestedPort;
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.membership = Objects.requireNonNull(membership, "membership must not be null");
        this.inbox = Objects.requireNonNull(inbox, "inbox must not be null");
        this.sslContext = Objects.requireNonNull(sslContext, "sslContext must not be null");
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------------

    /**
     * Creates the TLS listener (TLS 1.3 only), binds it and starts the acceptor and workers.
     *
     * @throws IOException           if binding fails (nothing is left open)
     * @throws IllegalStateException if already started or closed, or if the listener cannot be
     *                               restricted to TLS 1.3 (nothing is left open)
     */
    public void start() throws IOException {
        stateLock.lock();
        try {
            if (closed.get()) {
                throw new IllegalStateException("PrivateNoteServer has already been closed");
            }
            if (started.get()) {
                throw new IllegalStateException("PrivateNoteServer is already started");
            }

            SSLServerSocket socket = (SSLServerSocket) sslContext.getServerSocketFactory().createServerSocket();
            try {
                socket.setEnabledProtocols(TLS_ONLY.clone());
                if (!Arrays.equals(TLS_ONLY, socket.getEnabledProtocols())) {
                    throw new IllegalStateException("The TLS listener could not be restricted to TLSv1.3");
                }
                socket.setNeedClientAuth(false);
                socket.setWantClientAuth(false);
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(InetAddress.getByName(bindHost), requestedPort), BACKLOG);
            } catch (IOException | RuntimeException e) {
                closeQuietly(socket);
                throw e;
            }
            this.serverSocket = socket;
            this.boundAddress = (InetSocketAddress) socket.getLocalSocketAddress();
            int port = socket.getLocalPort();

            AtomicInteger counter = new AtomicInteger(1);
            ThreadFactory workerFactory = runnable -> daemon(runnable,
                    "studylink-notes-worker-" + port + "-" + counter.getAndIncrement());
            this.workers = new ThreadPoolExecutor(
                    WORKER_THREADS,
                    WORKER_THREADS,
                    0L,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                    workerFactory,
                    new ThreadPoolExecutor.AbortPolicy()
            );
            this.acceptorThread = daemon(this::acceptLoop, "studylink-notes-acceptor-" + port);
            started.set(true);
            acceptorThread.start();
        } finally {
            stateLock.unlock();
        }
    }

    /** {@code true} after a successful {@link #start()} and before {@link #close()}. */
    public boolean isRunning() {
        SSLServerSocket socket = this.serverSocket;
        return started.get() && !closed.get() && socket != null && !socket.isClosed();
    }

    /**
     * The actual bound port, which resolves port {@code 0}.
     *
     * @throws IllegalStateException before {@link #start()}
     */
    public int boundPort() {
        return boundAddress().getPort();
    }

    /**
     * The actual bound address.
     *
     * @throws IllegalStateException before {@link #start()}
     */
    public InetSocketAddress boundAddress() {
        InetSocketAddress addr = this.boundAddress;
        if (addr == null) {
            throw new IllegalStateException("PrivateNoteServer has not been started");
        }
        return addr;
    }

    /**
     * Stops the service. Idempotent; later callers wait boundedly for the first close. Closes the
     * listener, discards queued connections, closes every open connection (unblocking workers), then
     * waits for the workers and the acceptor.
     */
    @Override
    public void close() {
        final boolean first;
        final ThreadPoolExecutor pool;
        final Thread acceptor;
        stateLock.lock();
        try {
            first = closed.compareAndSet(false, true);
            pool = this.workers;
            acceptor = this.acceptorThread;
            closeQuietly(this.serverSocket);
        } finally {
            stateLock.unlock();
        }
        if (!first) {
            awaitQuietly(shutdownComplete);
            return;
        }
        try {
            if (pool != null) {
                List<Runnable> neverStarted = pool.shutdownNow();
                for (Runnable task : neverStarted) {
                    if (task instanceof ConnectionTask connection) {
                        closeAndForget(connection.socket);
                    }
                }
            }
            for (Socket socket : openSockets) {
                closeAndForget(socket);
            }
            if (pool != null) {
                try {
                    pool.awaitTermination(SHUTDOWN_WAIT_MILLIS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            joinQuietly(acceptor);
        } finally {
            shutdownComplete.countDown();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Test hooks
    // ---------------------------------------------------------------------------------------------

    /** Overrides the per-read timeout; call before {@link #start()}. */
    void setIoTimeoutMillis(int millis) {
        if (millis < 1) {
            throw new IllegalArgumentException("Timeout must be >= 1 ms, but was " + millis);
        }
        this.ioTimeoutMs = millis;
    }

    /** The listener's enabled protocols (a copy). */
    String[] enabledProtocols() {
        SSLServerSocket socket = this.serverSocket;
        return socket == null ? new String[0] : socket.getEnabledProtocols();
    }

    /** Accepted connections not yet closed. */
    int openConnectionCount() {
        return openSockets.size();
    }

    // ---------------------------------------------------------------------------------------------
    // Acceptor and workers
    // ---------------------------------------------------------------------------------------------

    private void acceptLoop() {
        SSLServerSocket listener = this.serverSocket;
        while (!closed.get()) {
            Socket socket;
            try {
                socket = listener.accept();
            } catch (IOException e) {
                if (closed.get() || listener.isClosed()) {
                    break;
                }
                LOGGER.log(System.Logger.Level.WARNING,
                        "Private-note accept failed (" + e.getClass().getSimpleName() + ")");
                try {
                    Thread.sleep(50); // back off so a persistent error cannot spin
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
                continue;
            }
            openSockets.add(socket);
            if (closed.get()) { // close() may have swept openSockets before this socket was added
                closeAndForget(socket);
                break;
            }
            try {
                workers.execute(new ConnectionTask((SSLSocket) socket));
            } catch (RejectedExecutionException rejected) {
                if (!closed.get()) {
                    LOGGER.log(System.Logger.Level.WARNING,
                            "Private-note service saturated; closing connection from " + peer(socket));
                }
                closeAndForget(socket);
            }
        }
    }

    private final class ConnectionTask implements Runnable {
        private final SSLSocket socket;

        ConnectionTask(SSLSocket socket) {
            this.socket = socket;
        }

        @Override
        public void run() {
            try {
                handleConnection(socket);
            } catch (RuntimeException e) {
                LOGGER.log(System.Logger.Level.WARNING,
                        "Unexpected error in private-note worker (" + e.getClass().getName() + ")");
            } finally {
                closeAndForget(socket);
            }
        }
    }

    private void handleConnection(SSLSocket socket) {
        if (closed.get()) {
            return;
        }
        String peer = peer(socket);
        try {
            socket.setSoTimeout(ioTimeoutMs);
            try {
                socket.startHandshake();
            } catch (IOException e) {
                LOGGER.log(System.Logger.Level.DEBUG,
                        "TLS handshake with " + peer + " failed (" + e.getClass().getSimpleName() + ")");
                return;
            }
            String protocol = socket.getSession().getProtocol();
            if (!ServerTlsContexts.TLS_PROTOCOL.equals(protocol)) {
                LOGGER.log(System.Logger.Level.WARNING,
                        "Closing private-note connection from " + peer + ": negotiated " + protocol);
                return;
            }

            InputStream in = socket.getInputStream();
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            JsonObject frame;
            try {
                frame = FrameCodec.readFrame(in);
            } catch (FrameFormatException | EOFException | SocketTimeoutException e) {
                LOGGER.log(System.Logger.Level.DEBUG, "Closing private-note connection from " + peer
                        + " without a readable request (" + e.getClass().getSimpleName() + ")");
                return;
            }
            if (frame == null) {
                return; // clean EOF before any request
            }
            JsonObject response = process(frame, peer);
            if (response != null) {
                FrameCodec.writeFrame(out, response);
                out.flush();
            }
        } catch (IOException e) {
            LOGGER.log(System.Logger.Level.DEBUG,
                    "Private-note connection from " + peer + " ended (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** Validates and commits one request; returns the response, or {@code null} to close without one. */
    private JsonObject process(JsonObject frame, String peer) {
        NoteProtocol.PrivateNoteRequest request;
        try {
            request = NoteProtocol.parseRequest(frame, config.maxNoteTextBytes());
        } catch (FrameFormatException e) {
            LOGGER.log(System.Logger.Level.DEBUG,
                    "Private-note request from " + peer + " has no valid id; closing without a response");
            return null;
        } catch (NoteProtocolException e) {
            LOGGER.log(System.Logger.Level.INFO,
                    "Rejected private-note request from " + peer + ": " + e.errorCode());
            return NoteProtocol.buildErrorResponse(e);
        }

        RoomBinding binding = request.binding();
        String requestId = request.requestId();
        if (!membership.isCurrent(binding)) {
            return stale(request, peer);
        }
        // The duplicate lookup, capacity check, note-ID generation and insert are one atomic action
        // under the membership guard: no room change can happen between validation and insertion.
        Optional<HostInbox.Submission> committed =
                membership.executeIfCurrent(binding, () -> inbox.accept(binding, requestId, request.text()));
        if (committed.isEmpty()) {
            return stale(request, peer);
        }
        // Logging happens only after the guard has been released.
        return switch (committed.get()) {
            case HostInbox.Stored stored -> {
                LOGGER.log(System.Logger.Level.INFO, "Private note " + stored.receipt().noteId()
                        + " accepted for room " + stored.receipt().roomId() + " ("
                        + NoteProtocol.utf8ByteLength(request.text()) + " UTF-8 bytes, request " + requestId + ")");
                yield NoteProtocol.buildReceiptResponse(request.envelopeId(), stored.receipt());
            }
            case HostInbox.Duplicate duplicate -> {
                LOGGER.log(System.Logger.Level.INFO, "Duplicate private-note request " + requestId
                        + " answered with the original receipt " + duplicate.receipt().noteId());
                yield NoteProtocol.buildReceiptResponse(request.envelopeId(), duplicate.receipt());
            }
            case HostInbox.Full full -> {
                LOGGER.log(System.Logger.Level.WARNING, "Private-note inbox for room " + full.roomId()
                        + " is full (" + full.maxNotesPerRoom() + " notes); request " + requestId + " rejected");
                yield NoteProtocol.buildErrorResponse(request.envelopeId(), NoteProtocol.ERR_INBOX_FULL,
                        INBOX_FULL_MESSAGE);
            }
        };
    }

    private static JsonObject stale(NoteProtocol.PrivateNoteRequest request, String peer) {
        LOGGER.log(System.Logger.Level.INFO, "Private-note request " + request.requestId() + " from " + peer
                + " rejected: " + NoteProtocol.ERR_STALE_BINDING);
        return NoteProtocol.buildErrorResponse(request.envelopeId(), NoteProtocol.ERR_STALE_BINDING,
                STALE_BINDING_MESSAGE);
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private void closeAndForget(Socket socket) {
        openSockets.remove(socket);
        closeQuietly(socket);
    }

    /** The peer's IP address only (metadata). */
    private static String peer(Socket socket) {
        InetAddress address = socket.getInetAddress();
        return address == null ? "unknown peer" : address.getHostAddress();
    }

    private static Thread daemon(Runnable runnable, String name) {
        Thread t = new Thread(runnable, name);
        t.setDaemon(true);
        return t;
    }

    private static void joinQuietly(Thread thread) {
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(SHUTDOWN_WAIT_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(SHUTDOWN_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {
                // closing
            }
        }
    }
}
