package lk.studylink.client.discovery;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.Endpoint;
import lk.studylink.shared.model.PresenceEntry;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.DiscoveryProtocol;
import lk.studylink.shared.protocol.ProtocolConstants;

/**
 * Unicast UDP presence heartbeat and roster receiver for Member 2 (SRS Sections 5.2, 6.2 Q06,
 * Q07, 6.3, F05, T03).
 *
 * <p>Sends unicast {@code HEARTBEAT} datagrams every {@code 3,000 ms} (configurable) for the
 * active {@link RoomBinding}, ignores out-of-order {@code ROSTER} replies with a lower sequence
 * number or mismatched binding, and reports {@code onPresenceUnavailable} if no valid roster
 * arrives within {@code 9,000 ms}. Calling {@link #start} cancels any previous session cleanly so
 * at most one heartbeat task runs at any time.
 */
public final class PresenceClient implements AutoCloseable {

    private static final int SOCKET_POLL_TIMEOUT_MS = 300;
    private static final long DEFAULT_UNAVAILABLE_THRESHOLD_MS = 9_000L;

    private final Endpoint defaultEndpoint;
    private final long heartbeatIntervalMs;
    private final long unavailableThresholdMs;
    private final LongSupplier nanoClock;
    private final AtomicLong generationSequence = new AtomicLong(1L);
    private final AtomicLong seqGenerator = new AtomicLong(1L);
    private final AtomicReference<ActiveSession> activeSession = new AtomicReference<>();

    public PresenceClient() {
        this(StudyLinkConfig.srsDefaults());
    }

    public PresenceClient(StudyLinkConfig config) {
        this(
                new Endpoint(
                        Objects.requireNonNull(config, "config must not be null").serverHost(),
                        config.discoveryPort()
                ),
                config.heartbeatIntervalMs(),
                DEFAULT_UNAVAILABLE_THRESHOLD_MS,
                System::nanoTime
        );
    }

    public PresenceClient(long heartbeatIntervalMs, long unavailableThresholdMs) {
        this(
                new Endpoint(StudyLinkConfig.srsDefaults().serverHost(), ProtocolConstants.DEFAULT_DISCOVERY_UDP_PORT),
                heartbeatIntervalMs,
                unavailableThresholdMs,
                System::nanoTime
        );
    }

    public PresenceClient(long heartbeatIntervalMs, long unavailableThresholdMs, LongSupplier nanoClock) {
        this(
                new Endpoint(StudyLinkConfig.srsDefaults().serverHost(), ProtocolConstants.DEFAULT_DISCOVERY_UDP_PORT),
                heartbeatIntervalMs,
                unavailableThresholdMs,
                nanoClock
        );
    }

    public PresenceClient(
            Endpoint defaultEndpoint,
            long heartbeatIntervalMs,
            long unavailableThresholdMs,
            LongSupplier nanoClock
    ) {
        this.defaultEndpoint = Objects.requireNonNull(defaultEndpoint, "defaultEndpoint must not be null");
        if (heartbeatIntervalMs < 10L) {
            throw new IllegalArgumentException("heartbeatIntervalMs must be >= 10, found " + heartbeatIntervalMs);
        }
        if (unavailableThresholdMs < 50L) {
            throw new IllegalArgumentException(
                    "unavailableThresholdMs must be >= 50, found " + unavailableThresholdMs
            );
        }
        this.heartbeatIntervalMs = heartbeatIntervalMs;
        this.unavailableThresholdMs = unavailableThresholdMs;
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock must not be null");
    }

    /**
     * Starts unicast {@code HEARTBEAT} transmission and {@code ROSTER} listening for {@code binding}
     * against the configured default UDP endpoint (SRS Section 5.2).
     */
    public synchronized void start(RoomBinding binding, PresenceListener listener) throws IOException {
        start(defaultEndpoint, binding, listener);
    }

    /**
     * Starts unicast {@code HEARTBEAT} transmission and {@code ROSTER} listening for {@code binding}
     * against {@code udpEndpoint}. Cancels any previous heartbeat task and clears prior roster state.
     */
    public synchronized void start(
            Endpoint udpEndpoint,
            RoomBinding binding,
            PresenceListener listener
    ) throws IOException {
        Objects.requireNonNull(udpEndpoint, "udpEndpoint must not be null");
        Objects.requireNonNull(binding, "binding must not be null");
        Objects.requireNonNull(listener, "listener must not be null");

        stop();

        InetAddress targetAddress = InetAddress.getByName(udpEndpoint.host());
        DatagramSocket socket = new DatagramSocket();
        socket.setSoTimeout(SOCKET_POLL_TIMEOUT_MS);

        long generation = generationSequence.getAndIncrement();
        ActiveSession session = new ActiveSession(
                generation,
                targetAddress,
                udpEndpoint.port(),
                binding,
                listener,
                socket,
                nanoClock.getAsLong()
        );
        activeSession.set(session);

        Thread receiver = new Thread(() -> receiveLoop(session), "studylink-presence-receiver-" + generation);
        receiver.setDaemon(true);
        session.receiverThread = receiver;
        receiver.start();

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread t = new Thread(runnable, "studylink-presence-heartbeat-" + generation);
            t.setDaemon(true);
            return t;
        });
        session.scheduler = scheduler;
        scheduler.scheduleAtFixedRate(
                () -> sendHeartbeat(session),
                0L,
                heartbeatIntervalMs,
                TimeUnit.MILLISECONDS
        );
    }

    /**
     * Cancels the active heartbeat task, closes the UDP socket, and clears local roster state.
     */
    public synchronized void stop() {
        ActiveSession previous = activeSession.getAndSet(null);
        if (previous != null) {
            previous.shutdown();
        }
    }

    public boolean isRunning() {
        ActiveSession session = activeSession.get();
        return session != null && session.running.get() && !session.socket.isClosed();
    }

    @Override
    public void close() {
        stop();
    }

    private void sendHeartbeat(ActiveSession session) {
        if (!isSessionActive(session)) {
            return;
        }
        long seq = seqGenerator.getAndIncrement();
        byte[] payload = DiscoveryProtocol.encodePacket(
                DiscoveryProtocol.buildHeartbeat(session.binding, seq)
        );
        DatagramPacket packet = new DatagramPacket(
                payload,
                payload.length,
                session.targetAddress,
                session.targetPort
        );
        try {
            session.socket.send(packet);
        } catch (IOException e) {
            if (isSessionActive(session)) {
                markUnavailableIfNeeded(session, "UDP heartbeat failed: " + e.getMessage());
            }
        }
    }

    private void receiveLoop(ActiveSession session) {
        byte[] buffer = new byte[ProtocolConstants.MAX_UDP_PAYLOAD_BYTES + 1];
        long unavailableNanos = TimeUnit.MILLISECONDS.toNanos(unavailableThresholdMs);

        while (isSessionActive(session)) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                session.socket.receive(packet);
                processRosterPacket(session, packet);
            } catch (SocketTimeoutException ignored) {
                long elapsed = nanoClock.getAsLong() - session.lastValidRosterNanos;
                if (elapsed > unavailableNanos) {
                    markUnavailableIfNeeded(session, "Presence unavailable (no UDP roster reply)");
                }
            } catch (IOException e) {
                if (isSessionActive(session)) {
                    markUnavailableIfNeeded(session, "Presence unavailable (" + e.getMessage() + ")");
                }
                break;
            }
        }
    }

    private void processRosterPacket(ActiveSession session, DatagramPacket packet) {
        if (!isSessionActive(session) || packet.getLength() > ProtocolConstants.MAX_UDP_PAYLOAD_BYTES) {
            return;
        }
        Optional<JsonObject> decoded = DiscoveryProtocol.decodePacket(
                packet.getData(),
                packet.getOffset(),
                packet.getLength()
        );
        if (decoded.isEmpty()) {
            return;
        }
        JsonObject msg = decoded.get();
        String op = DiscoveryProtocol.extractNonBlankString(msg, "op");
        if (!DiscoveryProtocol.OP_ROSTER.equals(op)) {
            return;
        }
        Long seq = DiscoveryProtocol.extractPositiveLong(msg, "seq");
        String roomId = DiscoveryProtocol.extractNonBlankString(msg, "roomId");
        Long revision = DiscoveryProtocol.extractPositiveLong(msg, "revision");
        if (seq == null || roomId == null || revision == null) {
            return;
        }
        if (!session.binding.roomId().equals(roomId) || session.binding.revision() != revision) {
            return;
        }

        synchronized (session.seqLock) {
            if (seq <= session.lastAppliedSeq) {
                return;
            }
            session.lastAppliedSeq = seq;
        }

        session.lastValidRosterNanos = nanoClock.getAsLong();
        session.unavailableNotified.set(false);
        List<PresenceEntry> members = DiscoveryProtocol.parseRosterMembers(msg);
        if (isSessionActive(session)) {
            session.listener.onRosterUpdated(session.binding, members);
        }
    }

    private void markUnavailableIfNeeded(ActiveSession session, String reason) {
        if (isSessionActive(session) && session.unavailableNotified.compareAndSet(false, true)) {
            session.listener.onPresenceUnavailable(session.binding, reason);
        }
    }

    private boolean isSessionActive(ActiveSession session) {
        return session != null
                && session.running.get()
                && !session.socket.isClosed()
                && activeSession.get() == session;
    }

    private static final class ActiveSession {
        private final long generation;
        private final InetAddress targetAddress;
        private final int targetPort;
        private final RoomBinding binding;
        private final PresenceListener listener;
        private final DatagramSocket socket;
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final AtomicBoolean unavailableNotified = new AtomicBoolean(false);
        private final Object seqLock = new Object();

        private long lastAppliedSeq = 0L;
        private volatile long lastValidRosterNanos;
        private volatile ScheduledExecutorService scheduler;
        private volatile Thread receiverThread;

        private ActiveSession(
                long generation,
                InetAddress targetAddress,
                int targetPort,
                RoomBinding binding,
                PresenceListener listener,
                DatagramSocket socket,
                long startedAtNanos
        ) {
            this.generation = generation;
            this.targetAddress = targetAddress;
            this.targetPort = targetPort;
            this.binding = binding;
            this.listener = listener;
            this.socket = socket;
            this.lastValidRosterNanos = startedAtNanos;
        }

        private void shutdown() {
            running.set(false);
            if (scheduler != null) {
                scheduler.shutdownNow();
            }
            if (!socket.isClosed()) {
                socket.close();
            }
            if (receiverThread != null && receiverThread != Thread.currentThread()) {
                try {
                    receiverThread.join(1_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
