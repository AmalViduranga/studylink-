package lk.studylink.shared.protocol;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import lk.studylink.shared.model.PresenceEntry;
import lk.studylink.shared.model.RoomBinding;

/**
 * Shared Protocol v1 UDP datagram builders, parsers, and size guards for Member 2's
 * Discovery and Online Presence service (UDP port {@code 45400}, SRS Sections 5.2, 6.2 Q06, 6.3).
 *
 * <p>Every UDP datagram carries exactly one UTF-8 JSON object without a 4-byte length prefix
 * and must be {@code 1..1,200} bytes ({@link ProtocolConstants#MAX_UDP_PAYLOAD_BYTES}).
 */
public final class DiscoveryProtocol {

    public static final String OP_DISCOVER = "DISCOVER";
    public static final String OP_OFFER = "OFFER";
    public static final String OP_HEARTBEAT = "HEARTBEAT";
    public static final String OP_ROSTER = "ROSTER";

    private static final BigDecimal EXPECTED_VERSION =
            BigDecimal.valueOf(ProtocolConstants.PROTOCOL_VERSION);
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private DiscoveryProtocol() {
    }

    public static JsonObject buildDiscover(String nonce) {
        Objects.requireNonNull(nonce, "nonce must not be null");
        String trimmed = nonce.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("nonce must not be blank");
        }
        JsonObject obj = new JsonObject();
        obj.addProperty("v", ProtocolConstants.PROTOCOL_VERSION);
        obj.addProperty("op", OP_DISCOVER);
        obj.addProperty("nonce", trimmed);
        return obj;
    }

    public static JsonObject buildOffer(String nonce, String serverId, int controlPort) {
        Objects.requireNonNull(nonce, "nonce must not be null");
        Objects.requireNonNull(serverId, "serverId must not be null");
        JsonObject obj = new JsonObject();
        obj.addProperty("v", ProtocolConstants.PROTOCOL_VERSION);
        obj.addProperty("op", OP_OFFER);
        obj.addProperty("nonce", nonce.trim());
        obj.addProperty("serverId", serverId.trim());
        obj.addProperty("controlPort", controlPort);
        return obj;
    }

    public static JsonObject buildHeartbeat(RoomBinding binding, long seq) {
        Objects.requireNonNull(binding, "binding must not be null");
        if (seq < 1L) {
            throw new IllegalArgumentException("seq must be >= 1, found " + seq);
        }
        JsonObject bindingObj = new JsonObject();
        bindingObj.addProperty("sessionId", binding.sessionId());
        bindingObj.addProperty("roomId", binding.roomId());
        bindingObj.addProperty("revision", binding.revision());

        JsonObject obj = new JsonObject();
        obj.addProperty("v", ProtocolConstants.PROTOCOL_VERSION);
        obj.addProperty("op", OP_HEARTBEAT);
        obj.addProperty("seq", seq);
        obj.add("binding", bindingObj);
        return obj;
    }

    /**
     * Builds a {@code ROSTER} datagram echoing {@code seq}, {@code roomId}, {@code revision},
     * and as many {@link PresenceEntry} items as fit within {@link ProtocolConstants#MAX_UDP_PAYLOAD_BYTES}.
     */
    public static byte[] encodeRoster(
            long seq,
            String roomId,
            long revision,
            List<PresenceEntry> members
    ) {
        Objects.requireNonNull(roomId, "roomId must not be null");
        Objects.requireNonNull(members, "members must not be null");

        JsonObject obj = new JsonObject();
        obj.addProperty("v", ProtocolConstants.PROTOCOL_VERSION);
        obj.addProperty("op", OP_ROSTER);
        obj.addProperty("seq", seq);
        obj.addProperty("roomId", roomId);
        obj.addProperty("revision", revision);

        JsonArray arr = new JsonArray();
        obj.add("members", arr);

        byte[] bestBytes = GSON.toJson(obj).getBytes(StandardCharsets.UTF_8);
        if (bestBytes.length > ProtocolConstants.MAX_UDP_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("ROSTER envelope exceeds max UDP bytes even when empty");
        }

        for (PresenceEntry entry : members) {
            if (entry == null) {
                continue;
            }
            JsonObject memberObj = new JsonObject();
            memberObj.addProperty("name", entry.displayName());
            arr.add(memberObj);
            byte[] candidate = GSON.toJson(obj).getBytes(StandardCharsets.UTF_8);
            if (candidate.length > ProtocolConstants.MAX_UDP_PAYLOAD_BYTES) {
                arr.remove(arr.size() - 1);
                break;
            }
            bestBytes = candidate;
        }
        return bestBytes;
    }

    /**
     * Serializes a UDP JSON object and verifies it fits within {@code 1..1,200} UTF-8 bytes.
     */
    public static byte[] encodePacket(JsonObject payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        byte[] bytes = GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > ProtocolConstants.MAX_UDP_PAYLOAD_BYTES) {
            throw new IllegalArgumentException(
                    "UDP payload size out of bounds (1.." + ProtocolConstants.MAX_UDP_PAYLOAD_BYTES + "): " + bytes.length
            );
        }
        return bytes;
    }

    /**
     * Decodes a raw UDP packet if and only if its length is in {@code 1..1,200} bytes,
     * it is valid UTF-8, a single JSON object, and carries {@code "v": 1} and a non-blank {@code "op"}.
     * Returns {@link Optional#empty()} for any invalid, oversized, or unsupported-version packet.
     */
    public static Optional<JsonObject> decodePacket(byte[] data, int offset, int length) {
        if (data == null || offset < 0 || length < 1 || length > ProtocolConstants.MAX_UDP_PAYLOAD_BYTES) {
            return Optional.empty();
        }
        if (offset + length > data.length) {
            return Optional.empty();
        }

        CharsetDecoder decoder = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        final String jsonText;
        try {
            jsonText = decoder.decode(ByteBuffer.wrap(data, offset, length)).toString();
        } catch (CharacterCodingException e) {
            return Optional.empty();
        }

        final JsonObject root;
        try (JsonReader reader = new JsonReader(new StringReader(jsonText))) {
            reader.setStrictness(Strictness.STRICT);
            JsonElement element = JsonParser.parseReader(reader);
            if (element == null || !element.isJsonObject()) {
                return Optional.empty();
            }
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                return Optional.empty();
            }
            root = element.getAsJsonObject();
        } catch (Exception e) {
            return Optional.empty();
        }

        if (!hasExactProtocolVersion(root)) {
            return Optional.empty();
        }
        if (extractNonBlankString(root, "op") == null) {
            return Optional.empty();
        }
        return Optional.of(root);
    }

    public static Optional<RoomBinding> parseBinding(JsonObject obj) {
        if (obj == null) {
            return Optional.empty();
        }
        String sessionId = extractNonBlankString(obj, "sessionId");
        String roomId = extractNonBlankString(obj, "roomId");
        Long revision = extractPositiveLong(obj, "revision");
        if (sessionId == null || roomId == null || revision == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(new RoomBinding(sessionId, roomId, revision));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public static List<PresenceEntry> parseRosterMembers(JsonObject obj) {
        if (obj == null || !obj.has("members") || !obj.get("members").isJsonArray()) {
            return List.of();
        }
        JsonArray arr = obj.getAsJsonArray("members");
        List<PresenceEntry> entries = new ArrayList<>(arr.size());
        for (JsonElement element : arr) {
            if (element != null && element.isJsonObject()) {
                String name = extractNonBlankString(element.getAsJsonObject(), "name");
                if (name != null) {
                    entries.add(new PresenceEntry(name));
                }
            }
        }
        return List.copyOf(entries);
    }

    public static String extractNonBlankString(JsonObject obj, String field) {
        if (obj == null || !obj.has(field)) {
            return null;
        }
        JsonElement el = obj.get(field);
        if (el == null || !el.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive prim = el.getAsJsonPrimitive();
        if (!prim.isString()) {
            return null;
        }
        String val = prim.getAsString().trim();
        return val.isEmpty() ? null : val;
    }

    public static Integer extractPort(JsonObject obj, String field) {
        Long val = extractPositiveLong(obj, field);
        if (val == null || val > 65_535L) {
            return null;
        }
        return val.intValue();
    }

    public static Long extractPositiveLong(JsonObject obj, String field) {
        if (obj == null || !obj.has(field)) {
            return null;
        }
        JsonElement el = obj.get(field);
        if (el == null || !el.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive prim = el.getAsJsonPrimitive();
        if (!prim.isNumber()) {
            return null;
        }
        try {
            BigDecimal bd = prim.getAsBigDecimal();
            long val = bd.longValueExact();
            return val >= 1L ? val : null;
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }

    private static boolean hasExactProtocolVersion(JsonObject obj) {
        if (!obj.has("v")) {
            return false;
        }
        JsonElement el = obj.get("v");
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            return false;
        }
        try {
            return el.getAsJsonPrimitive().getAsBigDecimal().compareTo(EXPECTED_VERSION) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
