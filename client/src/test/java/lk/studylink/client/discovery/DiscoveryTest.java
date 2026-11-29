package lk.studylink.client.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import lk.studylink.server.discovery.DiscoveryServer;
import lk.studylink.shared.model.Endpoint;
import lk.studylink.shared.protocol.DiscoveryProtocol;
import lk.studylink.shared.protocol.ProtocolConstants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class DiscoveryTest {

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void t01NormalDirectedDiscoveryReturnsServerEndpoint() throws IOException {
        try (DiscoveryServer server = new DiscoveryServer(0, "srv-alpha", 45401)) {
            server.start();
            DiscoveryClient client = new DiscoveryClient(server.boundPort(), 400L);

            List<Endpoint> endpoints = client.findServersDirected(
                    InetAddress.getLoopbackAddress(),
                    server.boundPort(),
                    400L
            );

            assertEquals(1, endpoints.size());
            Endpoint endpoint = endpoints.get(0);
            assertEquals("127.0.0.1", endpoint.host());
            assertEquals(45401, endpoint.port());
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void t01FailureFiltersWrongNonceWrongVersionOversizeAndDeduplicatesOffers() throws Exception {
        try (DatagramSocket fakeServer = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            Thread responder = new Thread(() -> {
                byte[] buf = new byte[ProtocolConstants.MAX_UDP_PAYLOAD_BYTES + 1];
                DatagramPacket req = new DatagramPacket(buf, buf.length);
                try {
                    fakeServer.receive(req);
                    JsonObject discover = DiscoveryProtocol.decodePacket(
                            req.getData(), req.getOffset(), req.getLength()
                    ).orElseThrow();
                    String realNonce = DiscoveryProtocol.extractNonBlankString(discover, "nonce");

                    // 1. Wrong nonce -> must be ignored
                    sendBytes(fakeServer, req, DiscoveryProtocol.encodePacket(
                            DiscoveryProtocol.buildOffer("wrong-nonce", "srv-bad-nonce", 45499)
                    ));
                    // 2. Wrong version -> must be ignored
                    byte[] badVersion = ("{\"v\":99,\"op\":\"OFFER\",\"nonce\":\"" + realNonce
                            + "\",\"serverId\":\"srv-bad-ver\",\"controlPort\":45498}")
                            .getBytes(StandardCharsets.UTF_8);
                    sendBytes(fakeServer, req, badVersion);

                    // 3. Oversize 1,201-byte packet -> must be ignored
                    byte[] oversize = new byte[ProtocolConstants.MAX_UDP_PAYLOAD_BYTES + 1];
                    for (int i = 0; i < oversize.length; i++) {
                        oversize[i] = ' ';
                    }
                    sendBytes(fakeServer, req, oversize);

                    // 4. Two duplicate OFFERs from the same serverId -> deduplicated to 1
                    byte[] validOffer = DiscoveryProtocol.encodePacket(
                            DiscoveryProtocol.buildOffer(realNonce, "srv-real", 45401)
                    );
                    sendBytes(fakeServer, req, validOffer);
                    sendBytes(fakeServer, req, validOffer);
                } catch (IOException ignored) {
                }
            }, "test-fake-discovery-server");
            responder.setDaemon(true);
            responder.start();

            DiscoveryClient client = new DiscoveryClient(fakeServer.getLocalPort(), 500L);
            List<Endpoint> endpoints = client.findServersDirected(
                    InetAddress.getLoopbackAddress(),
                    fakeServer.getLocalPort(),
                    500L
            );

            assertEquals(1, endpoints.size());
            assertEquals(new Endpoint("127.0.0.1", 45401), endpoints.get(0));
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void t01NoResponderReturnsEmptyListWithinWindow() throws IOException {
        try (DatagramSocket silentSocket = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            DiscoveryClient client = new DiscoveryClient(silentSocket.getLocalPort(), 350L);
            long start = System.nanoTime();
            List<Endpoint> endpoints = client.findServersDirected(
                    InetAddress.getLoopbackAddress(),
                    silentSocket.getLocalPort(),
                    350L
            );
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(endpoints.isEmpty());
            assertTrue(elapsedMs >= 300L && elapsedMs < 3_000L, "elapsedMs=" + elapsedMs);
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void t05ServerIgnoresOversize1201ByteDatagramAndSurvives() throws IOException {
        try (DiscoveryServer server = new DiscoveryServer(0, "srv-resilient", 45401);
             DatagramSocket rawSender = new DatagramSocket()) {
            server.start();

            // Send 1,201-byte garbage packet first
            byte[] oversize = new byte[ProtocolConstants.MAX_UDP_PAYLOAD_BYTES + 1];
            for (int i = 0; i < oversize.length; i++) {
                oversize[i] = 'x';
            }
            rawSender.send(new DatagramPacket(
                    oversize,
                    oversize.length,
                    InetAddress.getLoopbackAddress(),
                    server.boundPort()
            ));

            // Follow immediately with a valid DISCOVER to prove the receive loop survived
            DiscoveryClient client = new DiscoveryClient(server.boundPort(), 500L);
            List<Endpoint> endpoints = client.findServersDirected(
                    InetAddress.getLoopbackAddress(),
                    server.boundPort(),
                    500L
            );
            assertEquals(1, endpoints.size());
            assertEquals(45401, endpoints.get(0).port());
        }
    }

    private static void sendBytes(DatagramSocket socket, DatagramPacket req, byte[] bytes)
            throws IOException {
        socket.send(new DatagramPacket(bytes, bytes.length, req.getAddress(), req.getPort()));
    }
}
