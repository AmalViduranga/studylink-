package lk.studylink.server.discovery;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.BindingInvalidationListener;
import lk.studylink.shared.model.MembershipView;
import lk.studylink.shared.model.PresenceEntry;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.SessionInfo;
import lk.studylink.shared.protocol.DiscoveryProtocol;
import lk.studylink.shared.protocol.ProtocolConstants;

/**
 * UDP discovery and unicast presence server for Member 2 (UDP port {@code 45400},
 * SRS Sections 5.2, 6.2 Q06, 6.3, F01, F05, T01, T03, T05).
 *
 * <p>Binds a {@link DatagramSocket} to the wildcard address ({@code 0.0.0.0:port}) so IPv4
 * broadcast {@code DISCOVER} packets are received on all interfaces, replies via unicast
 * {@code OFFER} packets, and handles unicast {@code HEARTBEAT} / {@code ROSTER} presence updates
 * backed by {@link PresenceRegistry} and Member 1's {@link MembershipView}.
 */
public final class DiscoveryServer implements AutoCloseable {

    private static final System.Logger LOGGER = System.getLogger(DiscoveryServer.class.getName());
    private static final long SWEEP_INTERVAL_MS = 2_000L;

    private final int listenPort;
    private final String serverId;
    private final int advertisedControlPort;
    private final PresenceRegistry presenceRegistry;
    private final MembershipView membershipView;
    private final BindingInvalidationListener invalidationListener;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile DatagramSocket socket;
    private volatile Thread receiveThread;
    private volatile ScheduledExecutorService sweepExecutor;

    public DiscoveryServer(
            StudyLinkConfig config,
            RoomSessionRegistry registry,
            int advertisedControlPort
    ) {
        this(
                Objects.requireNonNull(config, "config must not be null").discoveryPort(),
                config.serverId(),
                advertisedControlPort,
                new PresenceRegistry(
                        Objects.requireNonNull(registry, "registry must not be null"),
                        registry::findSession,
                        config.presenceExpiryMs()
                ),
                registry
        );
    }

    public DiscoveryServer(int listenPort, String serverId, int advertisedControlPort) {
        this(listenPort, serverId, advertisedControlPort, null, null);
    }

    public DiscoveryServer(
            int listenPort,
            String serverId,
            int advertisedControlPort,
            MembershipView membershipView,
            Function<String, Optional<SessionInfo>> sessionLookup,
            long presenceExpiryMs
    ) {
        this(
                listenPort,
                serverId,
                advertisedControlPort,
                new PresenceRegistry(membershipView, sessionLookup, presenceExpiryMs),
                membershipView
        );
    }

    public DiscoveryServer(
            int listenPort,
            String serverId,
            int advertisedControlPort,
            PresenceRegistry presenceRegistry,
            MembershipView membershipView
    ) {
        if (listenPort < 0 || listenPort > 65_535) {
            throw new IllegalArgumentException("listenPort must be 0..65535, found " + listenPort);
        }
        Objects.requireNonNull(serverId, "serverId must not be null");
        String trimmedId = serverId.trim();
        if (trimmedId.isEmpty()) {
            throw new IllegalArgumentException("serverId must not be blank");
        }
        if (advertisedControlPort < 1 || advertisedControlPort > 65_535) {
            throw new IllegalArgumentException(
                    "advertisedControlPort must be 1..65535, found " + advertisedControlPort
            );
        }
        this.listenPort = listenPort;
        this.serverId = trimmedId;
        this.advertisedControlPort = advertisedControlPort;
        this.presenceRegistry = presenceRegistry;
        this.membershipView = membershipView;
        this.invalidationListener = (presenceRegistry != null)
                ? presenceRegistry::evictBinding
                : null;
    }

    /**
     * Binds the wildcard UDP socket and starts the daemon receive loop and periodic presence sweep.
     */
    public synchronized void start() throws IOException {
        if (running.get()) {
            return;
        }
        DatagramSocket datagramSocket = new DatagramSocket(null);
        datagramSocket.setReuseAddress(true);
        datagramSocket.setBroadcast(true);
        datagramSocket.bind(new InetSocketAddress(listenPort));
        this.socket = datagramSocket;
        this.running.set(true);

        if (membershipView != null && invalidationListener != null) {
            membershipView.addInvalidationListener(invalidationListener);
        }

        if (presenceRegistry != null) {
            ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread t = new Thread(runnable, "studylink-presence-sweep");
                t.setDaemon(true);
                return t;
            });
            sweeper.scheduleAtFixedRate(
                    presenceRegistry::sweepExpired,
                    SWEEP_INTERVAL_MS,
                    SWEEP_INTERVAL_MS,
                    TimeUnit.MILLISECONDS
            );
            this.sweepExecutor = sweeper;
        }

        Thread thread = new Thread(this::receiveLoop, "studylink-discovery-udp-server");
        thread.setDaemon(true);
        this.receiveThread = thread;
        thread.start();
    }

    public int boundPort() {
        DatagramSocket s = this.socket;
        return (s != null && !s.isClosed()) ? s.getLocalPort() : -1;
    }

    public InetSocketAddress boundAddress() {
        DatagramSocket s = this.socket;
        if (s == null || s.isClosed()) {
            return null;
        }
        return (InetSocketAddress) s.getLocalSocketAddress();
    }

    public boolean isRunning() {
        DatagramSocket s = this.socket;
        return running.get() && s != null && !s.isClosed();
    }

    public Optional<PresenceRegistry> presenceRegistry() {
        return Optional.ofNullable(presenceRegistry);
    }

    @Override
    public void close() {
        running.set(false);
        if (membershipView != null && invalidationListener != null) {
            membershipView.removeInvalidationListener(invalidationListener);
        }
        ScheduledExecutorService sweeper = this.sweepExecutor;
        if (sweeper != null) {
            sweeper.shutdownNow();
            this.sweepExecutor = null;
        }
        DatagramSocket s = this.socket;
        if (s != null && !s.isClosed()) {
            s.close();
        }
        Thread t = this.receiveThread;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(1_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void receiveLoop() {
        // 1,201-byte buffer lets us detect and drop datagrams exceeding 1,200 bytes (SRS Q06).
        byte[] buffer = new byte[ProtocolConstants.MAX_UDP_PAYLOAD_BYTES + 1];
        while (running.get()) {
            DatagramSocket currentSocket = this.socket;
            if (currentSocket == null || currentSocket.isClosed()) {
                break;
            }
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                currentSocket.receive(packet);
            } catch (IOException e) {
                if (!running.get() || currentSocket.isClosed()) {
                    break;
                }
                LOGGER.log(System.Logger.Level.WARNING, "UDP receive error in DiscoveryServer: " + e.getMessage());
                continue;
            }

            try {
                handlePacket(currentSocket, packet);
            } catch (RuntimeException e) {
                LOGGER.log(System.Logger.Level.WARNING, "Ignored malformed UDP packet: " + e.getMessage());
            }
        }
    }

    private void handlePacket(DatagramSocket currentSocket, DatagramPacket packet) {
        if (packet.getLength() > ProtocolConstants.MAX_UDP_PAYLOAD_BYTES) {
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
        if (DiscoveryProtocol.OP_DISCOVER.equals(op)) {
            handleDiscover(currentSocket, packet, msg);
        } else if (DiscoveryProtocol.OP_HEARTBEAT.equals(op)) {
            handleHeartbeat(currentSocket, packet, msg);
        }
    }

    private void handleDiscover(DatagramSocket currentSocket, DatagramPacket packet, JsonObject msg) {
        String nonce = DiscoveryProtocol.extractNonBlankString(msg, "nonce");
        if (nonce == null) {
            return;
        }
        byte[] offerBytes = DiscoveryProtocol.encodePacket(
                DiscoveryProtocol.buildOffer(nonce, serverId, advertisedControlPort)
        );
        sendUnicast(currentSocket, packet, offerBytes);
    }

    private void handleHeartbeat(DatagramSocket currentSocket, DatagramPacket packet, JsonObject msg) {
        if (presenceRegistry == null) {
            return;
        }
        Long seq = DiscoveryProtocol.extractPositiveLong(msg, "seq");
        if (seq == null || !msg.has("binding") || !msg.get("binding").isJsonObject()) {
            return;
        }
        Optional<RoomBinding> bindingOpt = DiscoveryProtocol.parseBinding(msg.getAsJsonObject("binding"));
        if (bindingOpt.isEmpty()) {
            return;
        }
        RoomBinding binding = bindingOpt.get();
        Optional<List<PresenceEntry>> rosterOpt = presenceRegistry.recordHeartbeat(binding, seq);
        if (rosterOpt.isEmpty()) {
            return;
        }
        byte[] rosterBytes = DiscoveryProtocol.encodeRoster(
                seq,
                binding.roomId(),
                binding.revision(),
                rosterOpt.get()
        );
        sendUnicast(currentSocket, packet, rosterBytes);
    }

    private void sendUnicast(DatagramSocket currentSocket, DatagramPacket requestPacket, byte[] payload) {
        DatagramPacket reply = new DatagramPacket(
                payload,
                payload.length,
                requestPacket.getAddress(),
                requestPacket.getPort()
        );
        try {
            currentSocket.send(reply);
        } catch (IOException e) {
            if (running.get() && !currentSocket.isClosed()) {
                LOGGER.log(System.Logger.Level.WARNING, "Failed to send UDP reply: " + e.getMessage());
            }
        }
    }
}
