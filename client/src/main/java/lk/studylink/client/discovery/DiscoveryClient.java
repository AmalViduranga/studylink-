package lk.studylink.client.discovery;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.Endpoint;
import lk.studylink.shared.protocol.DiscoveryProtocol;
import lk.studylink.shared.protocol.ProtocolConstants;

/**
 * UDP broadcast discovery client for Member 2 (SRS Sections 5.2, 6.2 Q06, Q07, 6.3, F01, T01, T05).
 *
 * <p>Broadcasts a {@code DISCOVER} datagram carrying a random {@code nonce} and protocol version
 * {@code 1} on the selected {@link NetworkInterface}, retries once at the midpoint of the
 * discovery window (default {@code 3,000 ms}), validates {@code OFFER} replies by matching
 * {@code nonce} and version, derives the host IP from the datagram sender address, and deduplicates
 * results by {@code serverId}.
 */
public final class DiscoveryClient {

    private static final int SOCKET_POLL_TIMEOUT_MS = 200;

    private final int discoveryPort;
    private final long discoveryTimeoutMs;

    public DiscoveryClient() {
        this(StudyLinkConfig.srsDefaults());
    }

    public DiscoveryClient(StudyLinkConfig config) {
        this(
                Objects.requireNonNull(config, "config must not be null").discoveryPort(),
                config.discoveryTimeoutMs()
        );
    }

    public DiscoveryClient(int discoveryPort, long discoveryTimeoutMs) {
        if (discoveryPort < 1 || discoveryPort > 65_535) {
            throw new IllegalArgumentException("discoveryPort must be 1..65535, found " + discoveryPort);
        }
        if (discoveryTimeoutMs < 50L) {
            throw new IllegalArgumentException("discoveryTimeoutMs must be >= 50, found " + discoveryTimeoutMs);
        }
        this.discoveryPort = discoveryPort;
        this.discoveryTimeoutMs = discoveryTimeoutMs;
    }

    /**
     * Broadcasts {@code DISCOVER} on {@code networkInterface} (or all broadcast fallbacks if
     * {@code networkInterface} is {@code null}), retrying once within the configured discovery
     * window and returning deduplicated {@link Endpoint}s. Never runs on the Swing EDT.
     *
     * @param networkInterface selected LAN interface (may be {@code null} for wildcard broadcast)
     * @return immutable list of discovered host {@link Endpoint}s (empty if none reply in time)
     * @throws IOException if opening the UDP socket fails
     */
    public List<Endpoint> findServers(NetworkInterface networkInterface) throws IOException {
        List<InetAddress> targets = resolveBroadcastTargets(networkInterface);
        return executeDiscovery(targets, discoveryPort, discoveryTimeoutMs);
    }

    /**
     * Package-private directed discovery helper for deterministic loopback tests (T01) targeting a
     * specific address and ephemeral server port.
     */
    List<Endpoint> findServersDirected(InetAddress targetAddress, int targetPort) throws IOException {
        return findServersDirected(targetAddress, targetPort, discoveryTimeoutMs);
    }

    List<Endpoint> findServersDirected(InetAddress targetAddress, int targetPort, long timeoutMs)
            throws IOException {
        Objects.requireNonNull(targetAddress, "targetAddress must not be null");
        if (targetPort < 1 || targetPort > 65_535) {
            throw new IllegalArgumentException("targetPort must be 1..65535, found " + targetPort);
        }
        return executeDiscovery(List.of(targetAddress), targetPort, timeoutMs);
    }

    private List<Endpoint> executeDiscovery(
            List<InetAddress> targets,
            int targetPort,
            long timeoutMs
    ) throws IOException {
        String nonce = UUID.randomUUID().toString();
        byte[] discoverBytes = DiscoveryProtocol.encodePacket(DiscoveryProtocol.buildDiscover(nonce));
        Map<String, Endpoint> byServerId = new LinkedHashMap<>();

        long startNanos = System.nanoTime();
        long deadlineNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        long retryAtNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(timeoutMs / 2L);
        boolean retried = false;

        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            sendDiscoverToAll(socket, discoverBytes, targets, targetPort);

            byte[] buffer = new byte[ProtocolConstants.MAX_UDP_PAYLOAD_BYTES + 1];
            while (true) {
                long now = System.nanoTime();
                if (now >= deadlineNanos) {
                    break;
                }
                if (!retried && now >= retryAtNanos) {
                    sendDiscoverToAll(socket, discoverBytes, targets, targetPort);
                    retried = true;
                }

                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (remainingMs <= 0L) {
                    break;
                }
                int pollMs = (int) Math.min(SOCKET_POLL_TIMEOUT_MS, Math.max(1L, remainingMs));
                socket.setSoTimeout(pollMs);

                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException ignored) {
                    continue;
                }

                processOfferPacket(packet, nonce, byServerId);
            }
        }

        return List.copyOf(byServerId.values());
    }

    private static void processOfferPacket(
            DatagramPacket packet,
            String expectedNonce,
            Map<String, Endpoint> byServerId
    ) {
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
        if (!DiscoveryProtocol.OP_OFFER.equals(op)) {
            return;
        }
        String nonce = DiscoveryProtocol.extractNonBlankString(msg, "nonce");
        if (!expectedNonce.equals(nonce)) {
            return;
        }
        String serverId = DiscoveryProtocol.extractNonBlankString(msg, "serverId");
        Integer controlPort = DiscoveryProtocol.extractPort(msg, "controlPort");
        if (serverId == null || controlPort == null || packet.getAddress() == null) {
            return;
        }

        String host = packet.getAddress().getHostAddress();
        byServerId.putIfAbsent(serverId, new Endpoint(host, controlPort));
    }

    private static void sendDiscoverToAll(
            DatagramSocket socket,
            byte[] discoverBytes,
            List<InetAddress> targets,
            int targetPort
    ) {
        for (InetAddress target : targets) {
            DatagramPacket packet = new DatagramPacket(discoverBytes, discoverBytes.length, target, targetPort);
            try {
                socket.send(packet);
            } catch (IOException ignored) {
                // Best-effort per broadcast target; manual fallback remains available if all fail
            }
        }
    }

    /**
     * Resolves IPv4 broadcast addresses from {@code networkInterface}, falling back to
     * {@code 255.255.255.255} (or loopback when a loopback interface is explicitly selected).
     */
    public static List<InetAddress> resolveBroadcastTargets(NetworkInterface networkInterface)
            throws IOException {
        Set<InetAddress> targets = new LinkedHashSet<>();
        boolean isLoopback = false;
        if (networkInterface != null) {
            isLoopback = networkInterface.isLoopback();
            for (InterfaceAddress ia : networkInterface.getInterfaceAddresses()) {
                if (ia.getBroadcast() != null) {
                    targets.add(ia.getBroadcast());
                }
            }
        }
        if (isLoopback) {
            targets.add(InetAddress.getLoopbackAddress());
        } else {
            targets.add(InetAddress.getByName("255.255.255.255"));
        }
        return new ArrayList<>(targets);
    }
}
