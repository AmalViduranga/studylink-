package lk.studylink.shared.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import lk.studylink.shared.protocol.FrameCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 10, unit = TimeUnit.SECONDS)
class FileRecordTest {

    private static final String ID = "f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f";
    private static final String SHA = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08";
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private static FileRecord valid() {
        return new FileRecord(ID, "revision.pdf", 48_213L, SHA, 1_764_590_000_000L);
    }

    @Test
    void constructsWithValidValues() {
        FileRecord r = valid();
        assertEquals(ID, r.fileId());
        assertEquals("revision.pdf", r.name());
        assertEquals(48_213L, r.size());
        assertEquals(SHA, r.sha256());
        assertEquals(1_764_590_000_000L, r.uploadedAtEpochMs());
        assertEquals(valid(), r);
        assertEquals(valid().hashCode(), r.hashCode());
    }

    @Test
    void acceptsBoundaryValues() {
        new FileRecord(ID, "a.txt", 1L, SHA, 0L);
        new FileRecord(ID, "a".repeat(96) + ".PDF", 5_242_880L, SHA, Long.MAX_VALUE);
    }

    @Test
    void isAnImmutableRecordWithExactlyTheContractComponents() {
        assertTrue(FileRecord.class.isRecord());
        assertTrue(Modifier.isFinal(FileRecord.class.getModifiers()));
        List<String> names = Arrays.stream(FileRecord.class.getRecordComponents())
                .map(RecordComponent::getName)
                .toList();
        assertEquals(List.of("fileId", "name", "size", "sha256", "uploadedAtEpochMs"), names);
        for (Field f : FileRecord.class.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())) {
                assertTrue(Modifier.isFinal(f.getModifiers()) && Modifier.isPrivate(f.getModifiers()), f.getName());
            }
        }
    }

    @Test
    void namesAreKeptExactlyWithoutTrimming() {
        FileRecord r = new FileRecord(ID, " padded name .txt", 1L, SHA, 0L);
        assertEquals(" padded name .txt", r.name());
        assertNotEquals(new FileRecord(ID, "padded name .txt", 1L, SHA, 0L), r);
    }

    @Test
    void serializesWithExactContractFieldNamesAndOrder() {
        String json = GSON.toJson(valid());
        assertEquals(
                "{\"fileId\":\"" + ID + "\",\"name\":\"revision.pdf\",\"size\":48213,"
                        + "\"sha256\":\"" + SHA + "\",\"uploadedAtEpochMs\":1764590000000}",
                json
        );
        JsonObject tree = GSON.toJsonTree(valid()).getAsJsonObject();
        assertEquals(5, tree.size());
    }

    @Test
    void deserializesTheProtocolMdExampleAndRoundTrips() throws Exception {
        String example = "{\"fileId\":\"f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f\",\"name\":\"revision.pdf\","
                + "\"size\":48213,\"sha256\":\"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08\","
                + "\"uploadedAtEpochMs\":1764590000000}";
        FileRecord parsed = GSON.fromJson(example, FileRecord.class);
        assertEquals(valid(), parsed);

        // Survives the shared frame codec unchanged (non-ASCII name included).
        FileRecord unicode = new FileRecord(ID, "සිංහල <&>.txt", 3L, SHA, 7L);
        JsonObject tree = GSON.toJsonTree(unicode).getAsJsonObject();
        byte[] frame = FrameCodec.encodeFrameBytes(tree);
        JsonObject decoded = FrameCodec.decodePayloadBytes(frame, 4, frame.length - 4);
        assertEquals(unicode, GSON.fromJson(decoded, FileRecord.class));
        assertEquals(JsonParser.parseString(GSON.toJson(unicode)), decoded);
    }

    @Test
    void deserializationStillValidates() {
        String badId = "{\"fileId\":\"f-NOT-VALID\",\"name\":\"a.pdf\",\"size\":1,\"sha256\":\"" + SHA
                + "\",\"uploadedAtEpochMs\":0}";
        assertThrows(RuntimeException.class, () -> GSON.fromJson(badId, FileRecord.class));
        String missingSize = "{\"fileId\":\"" + ID + "\",\"name\":\"a.pdf\",\"sha256\":\"" + SHA
                + "\",\"uploadedAtEpochMs\":0}";
        assertThrows(RuntimeException.class, () -> GSON.fromJson(missingSize, FileRecord.class));
    }

    @Test
    void rejectsNulls() {
        assertThrows(NullPointerException.class, () -> new FileRecord(null, "a.pdf", 1L, SHA, 0L));
        assertThrows(NullPointerException.class, () -> new FileRecord(ID, null, 1L, SHA, 0L));
        assertThrows(NullPointerException.class, () -> new FileRecord(ID, "a.pdf", 1L, null, 0L));
    }

    @ParameterizedTest
    @ValueSource(strings = {"F-3F2A9C4E-8B1D-4C7A-9E2F-0A1B2C3D4E5F", "3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f", "f-x", ""})
    void rejectsInvalidFileId(String badId) {
        assertThrows(IllegalArgumentException.class, () -> new FileRecord(badId, "a.pdf", 1L, SHA, 0L));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a.exe", ".pdf", "../a.pdf", "a/b.txt", "a\u0000.pdf", "a\uD83D.pdf"})
    void rejectsInvalidName(String badName) {
        assertThrows(IllegalArgumentException.class, () -> new FileRecord(ID, badName, 1L, SHA, 0L));
    }

    @Test
    void rejectsNonPositiveSizeAndNegativeTimestamp() {
        assertThrows(IllegalArgumentException.class, () -> new FileRecord(ID, "a.pdf", 0L, SHA, 0L));
        assertThrows(IllegalArgumentException.class, () -> new FileRecord(ID, "a.pdf", -1L, SHA, 0L));
        assertThrows(IllegalArgumentException.class, () -> new FileRecord(ID, "a.pdf", 1L, SHA, -1L));
    }

    @Test
    void requiresCanonicalLowercaseDigest() {
        assertThrows(IllegalArgumentException.class,
                () -> new FileRecord(ID, "a.pdf", 1L, SHA.toUpperCase(), 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new FileRecord(ID, "a.pdf", 1L, SHA.substring(1), 0L));
    }
}
