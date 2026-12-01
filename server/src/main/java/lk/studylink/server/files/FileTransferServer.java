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
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.MembershipView;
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
 *   <li>Dispatch: {@code FILE_LIST} is implemented; {@code FILE_PUT} and {@code FILE_GET} answer
 *       {@code UNSUPPORTED_OP} until stages S07 and S08.</li>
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

    // Package-private tuning used by tests (set before start()).
    private volatile int ioTimeoutMs = DEFAULT_IO_TIMEOUT_MS;
    private volatile int busyReadTimeoutMs = DEFAULT_BUSY_READ_TIMEOUT_MS;
    private volatile int busyDrainMs = DEFAULT_BUSY_DRAIN_MS;
    private volatile CountDownLatch busyResponderGate;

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

            switch (request) {
                case FileProtocol.ListRequest list -> handleList(out, list);
                case FileProtocol.PutRequest put -> send(out, FileProtocol.buildErrorResponse(put.requestId(),
                        FileProtocol.ERR_UNSUPPORTED_OP, "FILE_PUT is not available on this server yet"));
                case FileProtocol.GetRequest get -> send(out, FileProtocol.buildErrorResponse(get.requestId(),
                        FileProtocol.ERR_UNSUPPORTED_OP, "FILE_GET is not available on this server yet"));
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

    int activeWorkerCount() {
        ThreadPoolExecutor pool = workers;
        return pool == null ? 0 : pool.getActiveCount();
    }

    int queuedConnectionCount() {
        ThreadPoolExecutor pool = workers;
        return pool == null ? 0 : pool.getQueue().size();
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
                && (responder == null || !responder.isAlive());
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
