package lk.studylink.server.files;

import com.google.gson.JsonObject;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.UnaryOperator;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.BindingInvalidationListener;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.MembershipView;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.RoomDefinition;
import lk.studylink.shared.protocol.ChatProtocol;
import lk.studylink.shared.protocol.FileProtocol;
import lk.studylink.shared.protocol.FileProtocolException;
import lk.studylink.shared.protocol.FrameCodec;
import lk.studylink.shared.protocol.FrameFormatException;

/**
 * Member 3's blocking TCP file-transfer service (port {@code 45403}, protocol.md §3.4; plan D3, D8).
 *
 * <h2>Threads</h2>
 * <ul>
 *   <li><b>Acceptor</b> ({@code studylink-files-acceptor-<port>}): only accepts sockets and hands them
 *       on. It never reads or writes a socket, so a slow client cannot stall it.</li>
 *   <li><b>Workers</b> ({@code studylink-files-worker-<port>-n}): a {@link ThreadPoolExecutor} with
 *       {@code limits.fileWorkerThreads} threads (4) and an {@link ArrayBlockingQueue} of
 *       {@code limits.fileQueueCapacity} (8), using {@link ThreadPoolExecutor.AbortPolicy}. Each
 *       accepted socket is one operation, processed end-to-end by one worker.</li>
 *   <li><b>BUSY responder</b> ({@code studylink-files-busy-<port>}): one thread with a bounded queue of
 *       {@value #BUSY_QUEUE_CAPACITY}. It answers sockets the pool rejected: it reads the request
 *       frame (about 1 s timeout) to echo its {@code id}, otherwise replies with {@code "id":null};
 *       it then shuts down output, drains briefly and closes. If its queue is full, the acceptor
 *       closes the socket immediately.</li>
 * </ul>
 * All threads are daemon threads. Nothing here ever runs on the M5 chat selector thread.
 *
 * <h2>Per-connection processing</h2>
 * <ol>
 *   <li>{@code SO_TIMEOUT} of {@value #DEFAULT_IO_TIMEOUT_MS} ms (inactivity, per read).</li>
 *   <li>One frame is read with {@link FrameCodec#readFrame}. An unreadable frame, EOF or timeout
 *       closes the connection without a response.</li>
 *   <li>{@link FileProtocol#parseRequest} applies the envelope and field checks in the §3.4 / C4
 *       order. A request without a valid {@code id} is closed silently; other rejections get an
 *       error frame.</li>
 *   <li>{@link MembershipView#isCurrent} is checked, giving {@code STALE_BINDING}. The registry lock
 *       is held only inside that call, never across network or file I/O.</li>
 *   <li>Dispatch: {@code FILE_LIST}, {@code FILE_PUT} ({@code handlePut}) and {@code FILE_GET}
 *       ({@code handleGet}). PUT and GET sockets are registered by binding and closed by a
 *       {@link BindingInvalidationListener} when that binding is invalidated (D6). Downloads are guarded
 *       by a single watchdog thread ({@code studylink-files-watchdog-<port>}) that closes a socket whose
 *       writes made no progress for the I/O timeout.</li>
 *   <li>The socket is always closed in {@code finally}.</li>
 * </ol>
 */
public final class FileTransferServer implements AutoCloseable {

    /** Default per-read inactivity timeout for worker connections (protocol.md §3.4.9). */
    public static final int DEFAULT_IO_TIMEOUT_MS = 15_000;

    /** Capacity of the BUSY responder's queue (plan D3). */
    public static final int BUSY_QUEUE_CAPACITY = 16;

    /** Default time the BUSY responder waits for a rejected client's request frame. */
    static final int DEFAULT_BUSY_READ_TIMEOUT_MS = 1_000;

    /** Default time the BUSY responder drains a rejected client after shutting down output. */
    static final int DEFAULT_BUSY_DRAIN_MS = 500;

    /** Chunk size for copying upload bytes from the socket to staging; the file is never held in memory. */
    static final int COPY_BUFFER_BYTES = 64 * 1024;

    /** The single message for every {@code FILE_NOT_FOUND}, so responses never differ between cases. */
    static final String FILE_NOT_FOUND_MESSAGE = "No such file in this room";

    private static final int SHUTDOWN_WAIT_MILLIS = 3_000;
    private static final int MAX_BUSY_DRAIN_BYTES = 64 * 1024;

    private static final System.Logger LOGGER = System.getLogger(FileTransferServer.class.getName());

    private final String bindHost;
    private final int requestedPort;
    private final StudyLinkConfig config;
    private final MembershipView membership;
    private final RoomFileStore store;

    private final ReentrantLock stateLock = new ReentrantLock();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final CountDownLatch shutdownComplete = new CountDownLatch(1);

    /** Every socket this server has accepted and not yet closed (active, queued and BUSY-queued). */
    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();
    private final BlockingQueue<Socket> busyQueue = new ArrayBlockingQueue<>(BUSY_QUEUE_CAPACITY);

    private volatile ServerSocket serverSocket;
    private volatile InetSocketAddress boundAddress;
    private volatile ThreadPoolExecutor workers;
    private volatile Thread acceptorThread;
    private volatile Thread busyResponderThread;
    private volatile ScheduledExecutorService watchdog;

    /** Active FILE_PUT / FILE_GET sockets by their exact binding, for cancellation on invalidation (D6). */
    private final Map<RoomBinding, Set<Socket>> activeTransfers = new ConcurrentHashMap<>();
    /** Active downloads mapped to the System.nanoTime() of their last successful write. */
    private final Map<Socket, AtomicLong> downloadProgress = new ConcurrentHashMap<>();
    private final BindingInvalidationListener invalidationListener = this::onBindingInvalidated;
    private final AtomicBoolean listenerRegistered = new AtomicBoolean(false);
    private final AtomicInteger cancelledTransfers = new AtomicInteger();
    private final AtomicInteger watchdogClosures = new AtomicInteger();

    // Package-private tuning used by tests (set before start()).
    private volatile int ioTimeoutMs = DEFAULT_IO_TIMEOUT_MS;
    private volatile int busyReadTimeoutMs = DEFAULT_BUSY_READ_TIMEOUT_MS;
    private volatile int busyDrainMs = DEFAULT_BUSY_DRAIN_MS;
    private volatile CountDownLatch busyResponderGate;
    private volatile UnaryOperator<OutputStream> stagedOutputDecorator = UnaryOperator.identity();
    private volatile UnaryOperator<OutputStream> downloadOutputDecorator = UnaryOperator.identity();

    /**
     * Creates the service on the configured host and file port ({@code server.host}, {@code port.files}).
     */
    public FileTransferServer(StudyLinkConfig config, MembershipView membership, RoomFileStore store) {
        this(Objects.requireNonNull(config, "config must not be null").serverHost(), config.filesPort(),
                config, membership, store);
    }

    /**
     * Creates the service on an explicit host and port. Port {@code 0} binds an ephemeral port, for tests.
     *
     * @param bindHost      host or IP literal to bind (non-blank)
     * @param requestedPort {@code 0..65535}
     * @param config        server configuration (pool sizes, upload limit, rooms)
     * @param membership    Member 1's membership view ({@code RoomSessionRegistry})
     * @param store         the room file store; it must know every configured room
     * @throws IllegalArgumentException if a configured room is missing from {@code store}
     */
    public FileTransferServer(
            String bindHost,
            int requestedPort,
            StudyLinkConfig config,
            MembershipView membership,
            RoomFileStore store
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
        this.store = Objects.requireNonNull(store, "store must not be null");
        List<String> storeRooms = store.roomIds();
        for (RoomDefinition room : config.rooms()) {
            if (!storeRooms.contains(room.id())) {
                throw new IllegalArgumentException("RoomFileStore does not manage configured room '" + room.id() + "'");
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------------

    /**
     * Binds the listener and starts the acceptor, the worker pool and the BUSY responder.
     * Coordinated with {@link #close()} through {@code stateLock}, like {@code RoomControlServer}.
     *
     * @throws IOException           if binding fails (nothing is left open)
     * @throws IllegalStateException if already started or already closed
     */
    public void start() throws IOException {
        stateLock.lock();
        try {
            if (closed.get()) {
                throw new IllegalStateException("FileTransferServer has already been closed");
            }
            if (started.get()) {
                throw new IllegalStateException("FileTransferServer is already started");
            }

            ServerSocket socket = new ServerSocket();
            try {
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(InetAddress.getByName(bindHost), requestedPort));
            } catch (IOException | RuntimeException e) {
                closeQuietly(socket);
                throw e;
            }
            this.serverSocket = socket;
            this.boundAddress = (InetSocketAddress) socket.getLocalSocketAddress();
            int port = socket.getLocalPort();

            int threads = config.fileWorkerThreads();
            AtomicInteger counter = new AtomicInteger(1);
            ThreadFactory workerFactory = runnable -> daemon(runnable,
                    "studylink-files-worker-" + port + "-" + counter.getAndIncrement());
            this.workers = new ThreadPoolExecutor(
                    threads,
                    threads,
                    0L,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(config.fileQueueCapacity()),
                    workerFactory,
                    new ThreadPoolExecutor.AbortPolicy()
            );

            this.busyResponderThread = daemon(this::busyResponderLoop, "studylink-files-busy-" + port);
            this.acceptorThread = daemon(this::acceptLoop, "studylink-files-acceptor-" + port);
            ScheduledExecutorService dog = Executors.newSingleThreadScheduledExecutor(
                    runnable -> daemon(runnable, "studylink-files-watchdog-" + port));
            long sweepMillis = Math.max(10L, Math.min(1_000L, ioTimeoutMs / 4L));
            dog.scheduleWithFixedDelay(this::sweepStalledDownloadsSafely, sweepMillis, sweepMillis, TimeUnit.MILLISECONDS);
            this.watchdog = dog;
            if (listenerRegistered.compareAndSet(false, true)) {
                membership.addInvalidationListener(invalidationListener);
            }

            started.set(true);
            busyResponderThread.start();
            acceptorThread.start();
        } finally {
            stateLock.unlock();
        }
    }

    /** {@code true} after a successful {@link #start()} and before {@link #close()}. */
    public boolean isRunning() {
        ServerSocket socket = this.serverSocket;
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
            throw new IllegalStateException("FileTransferServer has not been started");
        }
        return addr;
    }

    /** Number of accepted sockets not yet closed: being processed, queued or awaiting a BUSY reply. */
    public int openConnectionCount() {
        return openSockets.size();
    }

    /** Number of worker threads currently executing a file-transfer connection. */
    public int activeWorkerCount() {
        ThreadPoolExecutor pool = workers;
        return pool == null ? 0 : pool.getActiveCount();
    }

    /** Number of accepted connections currently waiting in the bounded worker queue. */
    public int queuedConnectionCount() {
        ThreadPoolExecutor pool = workers;
        return pool == null ? 0 : pool.getQueue().size();
    }

    /**
     * Stops the service (plan D8). Idempotent; later callers wait boundedly for the first close.
     * <ol>
     *   <li>Marks the server closed and closes the listener, so no new connections are accepted.</li>
     *   <li>Calls {@code shutdownNow()} on the pool and closes the socket of every queued task.</li>
     *   <li>Stops the BUSY responder and closes its queued sockets.</li>
     *   <li>Closes every remaining tracked socket, which unblocks workers stuck in a read.</li>
     *   <li>Waits up to {@value #SHUTDOWN_WAIT_MILLIS} ms for workers, then joins the responder and acceptor.</li>
     * </ol>
     */
    @Override
    public void close() {
        final boolean first;
        final ServerSocket listener;
        final ThreadPoolExecutor pool;
        final Thread acceptor;
        final Thread responder;
        stateLock.lock();
        try {
            first = closed.compareAndSet(false, true);
            listener = this.serverSocket;
            pool = this.workers;
            acceptor = this.acceptorThread;
            responder = this.busyResponderThread;
            closeQuietly(listener);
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
            if (listenerRegistered.compareAndSet(true, false)) {
                membership.removeInvalidationListener(invalidationListener);
            }
            ScheduledExecutorService dog = this.watchdog;
            if (dog != null) {
                dog.shutdownNow();
            }
            if (responder != null) {
                responder.interrupt();
            }
            Socket pending;
            while ((pending = busyQueue.poll()) != null) {
                closeAndForget(pending);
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
            if (dog != null) {
                try {
                    dog.awaitTermination(SHUTDOWN_WAIT_MILLIS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            joinQuietly(responder);
            joinQuietly(acceptor);
        } finally {
            shutdownComplete.countDown();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Acceptor and BUSY responder
    // ---------------------------------------------------------------------------------------------

    private void acceptLoop() {
        ServerSocket listener = this.serverSocket;
        while (!closed.get()) {
            Socket socket;
            try {
                socket = listener.accept();
            } catch (IOException e) {
                if (closed.get() || listener.isClosed()) {
                    break;
                }
                LOGGER.log(System.Logger.Level.WARNING, "File transfer accept failed: " + e.getMessage());
                try {
                    Thread.sleep(50); // back off so a persistent error (for example EMFILE) cannot spin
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
                workers.execute(new ConnectionTask(socket));
            } catch (RejectedExecutionException rejected) {
                if (closed.get() || workers.isShutdown()) {
                    closeAndForget(socket);
                } else if (!busyQueue.offer(socket)) {
                    LOGGER.log(System.Logger.Level.WARNING,
                            "File transfer service saturated and BUSY queue full; closing connection");
                    closeAndForget(socket);
                }
            }
        }
    }

    private void busyResponderLoop() {
        try {
            while (!closed.get()) {
                CountDownLatch gate = busyResponderGate;
                if (gate != null) {
                    gate.await();
                }
                Socket socket = busyQueue.take();
                respondBusy(socket);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void respondBusy(Socket socket) {
        try {
            String requestId = null;
            try {
                socket.setSoTimeout(busyReadTimeoutMs);
                JsonObject request = FrameCodec.readFrame(socket.getInputStream());
                if (request != null) {
                    String id = ChatProtocol.extractStrictString(request, "id");
                    requestId = (id == null || id.isBlank()) ? null : id;
                }
            } catch (IOException ignored) {
                // No readable request in time: reply with "id": null (protocol.md §3.4.2).
            }
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            FrameCodec.writeFrame(out, FileProtocol.buildErrorResponse(requestId, FileProtocol.ERR_BUSY,
                    "File transfer service is busy (" + config.fileWorkerThreads() + " active, "
                            + config.fileQueueCapacity() + " queued); retry shortly"));
            out.flush();
            socket.shutdownOutput();
            drainBriefly(socket);
        } catch (IOException e) {
            LOGGER.log(System.Logger.Level.DEBUG, "Could not deliver BUSY response: " + e.getMessage());
        } finally {
            closeAndForget(socket);
        }
    }

    /** Reads and discards what the peer still sends, so that closing does not reset the connection on Windows. */
    private void drainBriefly(Socket socket) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(busyDrainMs);
        byte[] sink = new byte[4096];
        int total = 0;
        try {
            InputStream in = socket.getInputStream();
            while (total < MAX_BUSY_DRAIN_BYTES) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    return;
                }
                socket.setSoTimeout((int) Math.max(1, remainingMs));
                int n = in.read(sink);
                if (n < 0) {
                    return;
                }
                total += n;
            }
        } catch (IOException ignored) {
            // Timeout or reset: the response was already flushed.
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Worker processing
    // ---------------------------------------------------------------------------------------------

    /** One accepted connection waiting for, or running on, a worker. */
    private final class ConnectionTask implements Runnable {
        private final Socket socket;

        ConnectionTask(Socket socket) {
            this.socket = socket;
        }

        @Override
        public void run() {
            try {
                handleConnection(socket);
            } catch (RuntimeException e) {
                LOGGER.log(System.Logger.Level.WARNING, "Unexpected error in file transfer worker", e);
            } finally {
                closeAndForget(socket);
            }
        }
    }

    private void handleConnection(Socket socket) {
        if (closed.get()) {
            return;
        }
        try {
            socket.setSoTimeout(ioTimeoutMs);
            InputStream in = socket.getInputStream();
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());

            JsonObject frame;
            try {
                frame = FrameCodec.readFrame(in);
            } catch (FrameFormatException | EOFException | SocketTimeoutException e) {
                LOGGER.log(System.Logger.Level.DEBUG, "Closing file connection without a readable request: " + e.getMessage());
                return;
            }
            if (frame == null) {
                return; // clean EOF before any request
            }

            FileProtocol.FileRequest request;
            try {
                request = FileProtocol.parseRequest(frame, config.maxFileSizeBytes());
            } catch (FrameFormatException e) {
                return; // no valid request id: close without a response (C1)
            } catch (FileProtocolException e) {
                send(out, FileProtocol.buildErrorResponse(e));
                return;
            }

            if (!membership.isCurrent(request.binding())) {
                send(out, FileProtocol.buildErrorResponse(request.requestId(), FileProtocol.ERR_STALE_BINDING,
                        "Room binding is no longer current"));
                return;
            }

            if (request instanceof FileProtocol.ListRequest list) {
                handleList(out, list); // not a transfer: never tracked or cancelled
                return;
            }

            // PUT and GET are transfers: register for cancellation on invalidation (D6), then re-check.
            // Registration happens-before the re-check, and the registry changes state under its lock
            // before notifying listeners outside it. So either the re-check sees the binding as stale, or
            // the invalidation listener runs after registration and finds this socket.
            RoomBinding binding = request.binding();
            registerTransfer(binding, socket);
            try {
                if (!membership.isCurrent(binding)) {
                    trySend(out, FileProtocol.buildErrorResponse(request.requestId(), FileProtocol.ERR_STALE_BINDING,
                            "Room binding is no longer current"));
                    return;
                }
                switch (request) {
                    case FileProtocol.PutRequest put -> handlePut(in, out, put);
                    case FileProtocol.GetRequest get -> handleGet(socket, out, get);
                    case FileProtocol.ListRequest list -> throw new IllegalStateException("handled above");
                }
            } finally {
                unregisterTransfer(binding, socket);
            }
        } catch (IOException e) {
            LOGGER.log(System.Logger.Level.DEBUG, "File connection ended: " + e.getMessage());
        }
    }

    private void handleList(OutputStream out, FileProtocol.ListRequest request) throws IOException {
        String roomId = request.binding().roomId();
        List<FileRecord> files;
        try {
            files = store.list(roomId);
        } catch (IllegalArgumentException unknownRoom) {
            // The binding is current but the store does not manage its room: a host misconfiguration,
            // not a client error. The constructor makes this unreachable when both come from one config.
            LOGGER.log(System.Logger.Level.WARNING, "Current binding names a room unknown to the file store: " + roomId);
            send(out, FileProtocol.buildErrorResponse(request.requestId(), FileProtocol.ERR_STORAGE_ERROR,
                    "File storage is not available for this room"));
            return;
        }
        send(out, FileProtocol.buildListResponse(request.requestId(), roomId, files));
    }

    /**
     * {@code FILE_PUT} (protocol.md §3.4.6). The envelope, name, size, digest format and the first
     * {@code isCurrent} check have already passed.
     * <ol>
     *   <li>Soft room-limit check, then {@code beginUpload}. Any failure is answered instead of {@code READY}.</li>
     *   <li>Send and flush {@code READY}.</li>
     *   <li>Copy exactly {@code size} raw bytes from the <em>unbuffered</em> socket stream to the staged file
     *       in {@value #COPY_BUFFER_BYTES}-byte chunks. Network failures and disk failures are told apart.</li>
     *   <li>{@code verify()} runs outside every lock (byte count, SHA-256 re-read, {@code bundle.json}).</li>
     *   <li>{@code executeIfCurrent(binding, () -> store.commit(upload))}: the binding is re-checked under the
     *       membership guard and the commit is atomic. An empty result means {@code STALE_BINDING}.</li>
     *   <li>Send {@code COMMITTED}.</li>
     * </ol>
     * {@link RoomFileStore.StagedUpload#discard()} always runs in {@code finally}; after a commit it does nothing.
     */
    private void handlePut(InputStream in, OutputStream out, FileProtocol.PutRequest put) throws IOException {
        String requestId = put.requestId();
        String roomId = put.binding().roomId();

        RoomFileStore.StagedUpload upload;
        try {
            if (store.committedCount(roomId) >= store.maxFilesPerRoom()) {
                send(out, FileProtocol.buildErrorResponse(requestId, FileProtocol.ERR_ROOM_FILE_LIMIT,
                        "Room already holds the maximum of " + store.maxFilesPerRoom() + " files"));
                return;
            }
            upload = store.beginUpload(roomId, put.name(), put.size(), put.sha256());
        } catch (IllegalArgumentException unknownRoom) {
            LOGGER.log(System.Logger.Level.WARNING, "Current binding names a room unknown to the file store: " + roomId);
            send(out, FileProtocol.buildErrorResponse(requestId, FileProtocol.ERR_STORAGE_ERROR,
                    "File storage is not available for this room"));
            return;
        } catch (FileStoreException e) {
            send(out, storeError(requestId, e));
            return;
        }

        try {
            send(out, FileProtocol.buildReadyResponse(requestId));
            TransferOutcome outcome = receiveRawBytes(in, upload, put.size());
            if (outcome.failure() != null) {
                if (outcome.failure().responseCode() != null) {
                    trySend(out, FileProtocol.buildErrorResponse(requestId, outcome.failure().responseCode(),
                            outcome.failure().message()));
                }
                LOGGER.log(System.Logger.Level.DEBUG, "Upload " + requestId + " failed: " + outcome.failure().message());
                return;
            }

            try {
                upload.verify();
            } catch (FileStoreException e) {
                trySend(out, storeError(requestId, e));
                return;
            }

            Optional<FileRecord> committed;
            try {
                committed = membership.executeIfCurrent(put.binding(), () -> store.commit(upload));
            } catch (FileStoreException e) {
                trySend(out, storeError(requestId, e));
                return;
            }
            if (committed.isEmpty()) {
                trySend(out, FileProtocol.buildErrorResponse(requestId, FileProtocol.ERR_STALE_BINDING,
                        "Room binding changed before the upload could be published"));
                return;
            }
            trySend(out, FileProtocol.buildCommittedResponse(requestId, committed.get()));
        } finally {
            upload.discard();
        }
    }

    /**
     * {@code FILE_GET} (protocol.md §3.4.7). Syntax and the binding check have already passed, and the
     * socket is registered for cancellation.
     * <ol>
     *   <li>A malformed, unknown or other-room {@code fileId} gets one identical {@code FILE_NOT_FOUND}
     *       response, so the existence of a file in another room is never revealed.</li>
     *   <li>The content is opened <em>before</em> {@code SENDING}; failure gives a generic {@code STORAGE_ERROR}.</li>
     *   <li>{@code SENDING} is flushed, then exactly {@code size} bytes are streamed in
     *       {@value #COPY_BUFFER_BYTES}-byte chunks under the stalled-reader watchdog.</li>
     *   <li>After {@code SENDING} no error frame is possible. A read or write failure, an early EOF of the
     *       stored file, a watchdog timeout or a cancellation simply ends with the connection closed.</li>
     * </ol>
     */
    private void handleGet(Socket socket, OutputStream out, FileProtocol.GetRequest get) throws IOException {
        String requestId = get.requestId();
        String roomId = get.binding().roomId();
        Optional<RoomFileStore.StoredFile> found;
        try {
            found = get.hasWellFormedFileId() ? store.find(roomId, get.fileId()) : Optional.empty();
        } catch (IllegalArgumentException unknownRoom) {
            LOGGER.log(System.Logger.Level.WARNING, "Current binding names a room unknown to the file store: " + roomId);
            send(out, FileProtocol.buildErrorResponse(requestId, FileProtocol.ERR_STORAGE_ERROR,
                    "File storage is not available for this room"));
            return;
        }
        if (found.isEmpty()) {
            send(out, FileProtocol.buildErrorResponse(requestId, FileProtocol.ERR_FILE_NOT_FOUND, FILE_NOT_FOUND_MESSAGE));
            return;
        }
        RoomFileStore.StoredFile stored = found.get();

        InputStream content;
        try {
            content = Files.newInputStream(stored.contentPath());
        } catch (IOException e) {
            LOGGER.log(System.Logger.Level.WARNING, "Cannot open stored file " + stored.record().fileId() + ": " + e.getMessage());
            send(out, FileProtocol.buildErrorResponse(requestId, FileProtocol.ERR_STORAGE_ERROR,
                    "The host could not read the file; try again later"));
            return;
        }

        long size = stored.record().size();
        AtomicLong progress = watchdogTrack(socket);
        try (content) {
            send(out, FileProtocol.buildSendingResponse(requestId, stored.record()));
            progress.set(System.nanoTime());
            OutputStream raw = downloadOutputDecorator.apply(socket.getOutputStream());
            byte[] buffer = new byte[COPY_BUFFER_BYTES];
            long sent = 0L;
            while (sent < size) {
                int n = content.read(buffer, 0, (int) Math.min(buffer.length, size - sent));
                if (n < 0) {
                    LOGGER.log(System.Logger.Level.WARNING, "Stored file " + stored.record().fileId()
                            + " ended after " + sent + " of " + size + " bytes; closing the download");
                    return;
                }
                raw.write(buffer, 0, n);
                sent += n;
                progress.set(System.nanoTime());
            }
            raw.flush();
        } catch (IOException e) {
            // Socket closed (cancellation, watchdog, shutdown, peer gone) or a disk read error after SENDING.
            LOGGER.log(System.Logger.Level.DEBUG, "Download " + requestId + " ended early: " + e.getMessage());
        } finally {
            watchdogUntrack(socket);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Active transfers and invalidation (D6)
    // ---------------------------------------------------------------------------------------------

    private void registerTransfer(RoomBinding binding, Socket socket) {
        activeTransfers.compute(binding, (key, sockets) -> {
            Set<Socket> set = (sockets != null) ? sockets : ConcurrentHashMap.newKeySet();
            set.add(socket);
            return set;
        });
    }

    private void unregisterTransfer(RoomBinding binding, Socket socket) {
        // computeIfPresent is atomic per key, so an empty set is never removed while another
        // connection is adding to it.
        activeTransfers.computeIfPresent(binding, (key, sockets) -> {
            sockets.remove(socket);
            return sockets.isEmpty() ? null : sockets;
        });
    }

    /**
     * Invalidation listener. It runs on the thread that changed membership, outside the registry lock.
     * It only closes the sockets registered under exactly {@code invalidated}, including its revision.
     * Workers notice the closed socket, abort, and clean up in their own {@code finally} blocks.
     */
    private void onBindingInvalidated(RoomBinding invalidated) {
        Set<Socket> sockets = activeTransfers.get(invalidated);
        if (sockets == null) {
            return;
        }
        for (Socket socket : sockets) {
            try {
                socket.close();
                cancelledTransfers.incrementAndGet();
            } catch (IOException | RuntimeException e) {
                LOGGER.log(System.Logger.Level.DEBUG, "Closing a cancelled transfer failed: " + e.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Stalled-download watchdog
    // ---------------------------------------------------------------------------------------------

    private AtomicLong watchdogTrack(Socket socket) {
        AtomicLong progress = new AtomicLong(System.nanoTime());
        downloadProgress.put(socket, progress);
        return progress;
    }

    private void watchdogUntrack(Socket socket) {
        downloadProgress.remove(socket);
    }

    /**
     * Periodic sweep on the single watchdog thread. It closes any download whose last successful write
     * is older than the I/O timeout. A blocking socket write has no timeout of its own; closing the
     * socket unblocks it.
     */
    private void sweepStalledDownloads() {
        long limitNanos = TimeUnit.MILLISECONDS.toNanos(ioTimeoutMs);
        long now = System.nanoTime();
        for (Map.Entry<Socket, AtomicLong> entry : downloadProgress.entrySet()) {
            if (now - entry.getValue().get() > limitNanos && downloadProgress.remove(entry.getKey(), entry.getValue())) {
                LOGGER.log(System.Logger.Level.WARNING, "Closing a stalled download (no progress for " + ioTimeoutMs + " ms)");
                closeQuietly(entry.getKey());
                watchdogClosures.incrementAndGet();
            }
        }
    }

    /** Why a raw-byte transfer failed. {@code responseCode} is {@code null} when the connection is unusable. */
    private record TransferFailure(String responseCode, String message) {
    }

    private record TransferOutcome(long received, TransferFailure failure) {
    }

    /**
     * Copies exactly {@code size} bytes from the socket to the staged file, never reading past {@code size}.
     * <ul>
     *   <li>EOF before {@code size} bytes: {@code INVALID_FILE} ("Upload truncated after N of M bytes").</li>
     *   <li>Socket read timeout: {@code INVALID_FILE} ("Upload truncated or stalled after N of M bytes").</li>
     *   <li>Other socket read failure (reset or abort): the connection is unusable, so no response is sent.</li>
     *   <li>Failure creating, writing or closing the staged file: {@code STORAGE_ERROR}.</li>
     * </ul>
     */
    private TransferOutcome receiveRawBytes(InputStream in, RoomFileStore.StagedUpload upload, long size) {
        OutputStream disk;
        try {
            disk = stagedOutputDecorator.apply(upload.openOutputStream());
        } catch (FileStoreException e) {
            return new TransferOutcome(0L, new TransferFailure(e.errorCode(), e.getMessage()));
        }
        TransferFailure storageFailure = null;
        byte[] buffer = new byte[COPY_BUFFER_BYTES];
        long received = 0L;
        while (received < size) {
            int want = (int) Math.min(buffer.length, size - received);
            int n;
            try {
                n = in.read(buffer, 0, want);
            } catch (SocketTimeoutException e) {
                return new TransferOutcome(received, storageFailure != null ? storageFailure
                        : new TransferFailure(FileProtocol.ERR_INVALID_FILE,
                                "Upload truncated or stalled after " + received + " of " + size + " bytes"));
            } catch (IOException e) {
                return new TransferOutcome(received, new TransferFailure(null,
                        "Connection failed after " + received + " of " + size + " bytes: " + e.getMessage()));
            }
            if (n < 0) {
                return new TransferOutcome(received, storageFailure != null ? storageFailure
                        : new TransferFailure(FileProtocol.ERR_INVALID_FILE,
                                "Upload truncated after " + received + " of " + size + " bytes"));
            }
            if (storageFailure == null) {
                try {
                    disk.write(buffer, 0, n);
                } catch (IOException e) {
                    // Keep reading (and discarding) the rest of the declared bytes, bounded by size and the
                    // inactivity timeout, so that the error frame is not lost to a TCP reset caused by
                    // closing with unread data.
                    LOGGER.log(System.Logger.Level.WARNING, "Staging write failed: " + e.getMessage());
                    storageFailure = new TransferFailure(FileProtocol.ERR_STORAGE_ERROR,
                            "Could not write the upload to storage");
                }
            }
            received += n;
        }
        if (storageFailure != null) {
            return new TransferOutcome(received, storageFailure);
        }
        try {
            disk.close(); // flushes and fsyncs the staged content
        } catch (IOException e) {
            LOGGER.log(System.Logger.Level.WARNING, "Staging close failed: " + e.getMessage());
            return new TransferOutcome(received, new TransferFailure(FileProtocol.ERR_STORAGE_ERROR,
                    "Could not write the upload to storage"));
        }
        return new TransferOutcome(received, null);
    }

    /** Maps a store failure to its protocol error. {@code STORAGE_ERROR} messages may contain host paths and are replaced. */
    private static JsonObject storeError(String requestId, FileStoreException e) {
        if (FileProtocol.ERR_STORAGE_ERROR.equals(e.errorCode())) {
            LOGGER.log(System.Logger.Level.WARNING, "File storage failure: " + e.getMessage());
            return FileProtocol.buildErrorResponse(requestId, FileProtocol.ERR_STORAGE_ERROR,
                    "The host could not store the file; try again later");
        }
        return FileProtocol.buildErrorResponse(requestId, e.errorCode(), e.getMessage());
    }

    /** Best-effort send: after {@code READY} the peer may already be gone. */
    private static void trySend(OutputStream out, JsonObject response) {
        try {
            send(out, response);
        } catch (IOException e) {
            LOGGER.log(System.Logger.Level.DEBUG, "Could not deliver response: " + e.getMessage());
        }
    }

    private static void send(OutputStream out, JsonObject response) throws IOException {
        FrameCodec.writeFrame(out, response);
        out.flush();
    }

    // ---------------------------------------------------------------------------------------------
    // Test support (package-private)
    // ---------------------------------------------------------------------------------------------

    void setIoTimeoutMillis(int millis) {
        requireNotStarted();
        this.ioTimeoutMs = requirePositive(millis);
    }

    void setBusyTimeoutsMillis(int readTimeoutMillis, int drainMillis) {
        requireNotStarted();
        this.busyReadTimeoutMs = requirePositive(readTimeoutMillis);
        this.busyDrainMs = requirePositive(drainMillis);
    }

    /** While {@code gate} is open (count > 0), the BUSY responder does not take sockets from its queue. */
    void setBusyResponderGate(CountDownLatch gate) {
        requireNotStarted();
        this.busyResponderGate = gate;
    }

    /**
     * Wraps the staged-content stream of each upload, so tests can simulate a disk failure while
     * streaming. Production code always uses the identity.
     */
    void setStagedOutputDecorator(UnaryOperator<OutputStream> decorator) {
        requireNotStarted();
        this.stagedOutputDecorator = Objects.requireNonNull(decorator, "decorator must not be null");
    }

    /**
     * Wraps the socket stream used for download payload bytes, so tests can simulate a client that
     * stops reading (a write that blocks). Production code always uses the identity.
     */
    void setDownloadOutputDecorator(UnaryOperator<OutputStream> decorator) {
        requireNotStarted();
        this.downloadOutputDecorator = Objects.requireNonNull(decorator, "decorator must not be null");
    }

    /** Number of sockets currently registered as active transfers, across all bindings. */
    int activeTransferCount() {
        return activeTransfers.values().stream().mapToInt(Set::size).sum();
    }

    /** Number of distinct bindings with at least one registered transfer. */
    int trackedBindingCount() {
        return activeTransfers.size();
    }

    int activeDownloadCount() {
        return downloadProgress.size();
    }

    int cancelledTransferCount() {
        return cancelledTransfers.get();
    }

    int watchdogClosureCount() {
        return watchdogClosures.get();
    }

    private void sweepStalledDownloadsSafely() {
        try {
            sweepStalledDownloads();
        } catch (RuntimeException e) {
            // A failing sweep must never cancel the periodic task.
            LOGGER.log(System.Logger.Level.WARNING, "Download watchdog sweep failed", e);
        }
    }

    int busyQueueSize() {
        return busyQueue.size();
    }

    /** {@code true} once every thread of this server has terminated. */
    boolean threadsTerminated() {
        ThreadPoolExecutor pool = workers;
        Thread acceptor = acceptorThread;
        Thread responder = busyResponderThread;
        return (pool == null || pool.isTerminated())
                && (acceptor == null || !acceptor.isAlive())
                && (responder == null || !responder.isAlive())
                && (watchdog == null || watchdog.isTerminated());
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private void closeAndForget(Socket socket) {
        closeQuietly(socket);
        openSockets.remove(socket);
    }

    private void requireNotStarted() {
        if (started.get()) {
            throw new IllegalStateException("Must be configured before start()");
        }
    }

    private static int requirePositive(int millis) {
        if (millis < 1) {
            throw new IllegalArgumentException("Timeout must be >= 1 ms, but was " + millis);
        }
        return millis;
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

    private static void closeQuietly(ServerSocket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // closing
            }
        }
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
