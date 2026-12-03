package lk.studylink.shared.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lk.studylink.shared.model.PresenceEntry;
import lk.studylink.shared.model.RoomBinding;
import org.junit.jupiter.api.Test;

class DiscoveryProtocolTest {

    @Test
    void acceptsMax1200BytePacketAndRejects1201Bytes() {
        String basePrefix = "{\"v\":1,\"op\":\"DISCOVER\",\"nonce\":\"";
        String baseSuffix = "\"}";
        int paddingLen = ProtocolConstants.MAX_UDP_PAYLOAD_BYTES - basePrefix.length() - baseSuffix.length();
        String exact1200 = basePrefix + "a".repeat(paddingLen) + baseSuffix;
        byte[] validBytes = exact1200.getBytes(StandardCharsets.UTF_8);
        assertEquals(1_200, validBytes.length);

        Optional<JsonObject> decoded = DiscoveryProtocol.decodePacket(validBytes, 0, validBytes.length);
        assertTrue(decoded.isPresent());
        assertEquals("DISCOVER", DiscoveryProtocol.extractNonBlankString(decoded.get(), "op"));

        byte[] oversize = (basePrefix + "a".repeat(paddingLen + 1) + baseSuffix)
                .getBytes(StandardCharsets.UTF_8);
        assertEquals(1_201, oversize.length);
        assertTrue(DiscoveryProtocol.decodePacket(oversize, 0, oversize.length).isEmpty());
    }

    @Test
    void rejectsUnsupportedVersionAndMalformedJson() {
        byte[] wrongVersion = "{\"v\":2,\"op\":\"DISCOVER\",\"nonce\":\"n1\"}"
                .getBytes(StandardCharsets.UTF_8);
        assertTrue(DiscoveryProtocol.decodePacket(wrongVersion, 0, wrongVersion.length).isEmpty());

        byte[] malformed = "{\"v\":1,\"op\":\"DISCOVER\"".getBytes(StandardCharsets.UTF_8);
        assertTrue(DiscoveryProtocol.decodePacket(malformed, 0, malformed.length).isEmpty());
    }

    @Test
    void encodeRosterCapsOutputAt1200Bytes() {
        List<PresenceEntry> manyMembers = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            manyMembers.add(new PresenceEntry("StudentMemberName_" + String.format("%02d", i) + "_XYZ"));
        }
        byte[] encoded = DiscoveryProtocol.encodeRoster(5L, "netprog", 1L, manyMembers);
        assertTrue(encoded.length <= ProtocolConstants.MAX_UDP_PAYLOAD_BYTES);
        Optional<JsonObject> decoded = DiscoveryProtocol.decodePacket(encoded, 0, encoded.length);
        assertTrue(decoded.isPresent());
        List<PresenceEntry> parsed = DiscoveryProtocol.parseRosterMembers(decoded.get());
        assertTrue(parsed.size() > 10 && parsed.size() < 60);
    }

    @Test
    void buildsAndParsesHeartbeatBinding() {
        RoomBinding binding = new RoomBinding("s-123", "netprog", 3L);
        byte[] bytes = DiscoveryProtocol.encodePacket(DiscoveryProtocol.buildHeartbeat(binding, 7L));
        JsonObject decoded = DiscoveryProtocol.decodePacket(bytes, 0, bytes.length).orElseThrow();
        assertEquals(7L, DiscoveryProtocol.extractPositiveLong(decoded, "seq"));
        assertEquals(binding, DiscoveryProtocol.parseBinding(decoded.getAsJsonObject("binding")).orElseThrow());
    }

    @Test
    void encodePacketRejectsOversizedPayload() {
        JsonObject huge = DiscoveryProtocol.buildDiscover("x".repeat(1_250));
        assertThrows(IllegalArgumentException.class, () -> DiscoveryProtocol.encodePacket(huge));
    }
}
