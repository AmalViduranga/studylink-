package lk.studylink.shared.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 10, unit = TimeUnit.SECONDS)
class NoteReceiptTest {

    private static final String NOTE_ID = "n-7f3a9c2e41b0";
    private static final String REQUEST_ID = "q-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f";

    private static NoteReceipt valid() {
        return new NoteReceipt(NOTE_ID, REQUEST_ID, "netprog", 1_764_590_000_000L);
    }

    @Test
    void constructsWithValidValues() {
        NoteReceipt r = valid();
        assertEquals(NOTE_ID, r.noteId());
        assertEquals(REQUEST_ID, r.requestId());
        assertEquals("netprog", r.roomId());
        assertEquals(1_764_590_000_000L, r.acceptedAtEpochMs());
        assertEquals(valid(), r);
        assertEquals(valid().hashCode(), r.hashCode());
    }

    @Test
    void acceptsBoundaryValues() {
        new NoteReceipt("n-000000000000", "a", "r", 0L);
        new NoteReceipt("n-ffffffffffff", "Z" + "9._:-".repeat(12) + "abc", "workshop", Long.MAX_VALUE);
        assertEquals(64, ("Z" + "9._:-".repeat(12) + "abc").length());
    }

    @Test
    void isAnImmutableRecordWithExactlyTheContractComponentsAndNoText() {
        assertTrue(NoteReceipt.class.isRecord());
        assertTrue(Modifier.isFinal(NoteReceipt.class.getModifiers()));
        List<String> names = Arrays.stream(NoteReceipt.class.getRecordComponents())
                .map(RecordComponent::getName)
                .toList();
        // Guard for SRS Q05: a receipt must never be able to carry the note body.
        assertEquals(List.of("noteId", "requestId", "roomId", "acceptedAtEpochMs"), names);
        for (Field f : NoteReceipt.class.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())) {
                assertTrue(Modifier.isFinal(f.getModifiers()) && Modifier.isPrivate(f.getModifiers()), f.getName());
            }
        }
    }

    @Test
    void rejectsNullComponents() {
        assertThrows(NullPointerException.class, () -> new NoteReceipt(null, REQUEST_ID, "netprog", 0L));
        assertThrows(NullPointerException.class, () -> new NoteReceipt(NOTE_ID, null, "netprog", 0L));
        assertThrows(NullPointerException.class, () -> new NoteReceipt(NOTE_ID, REQUEST_ID, null, 0L));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "n-", "1", "42",
            "n-7f3a9c2e",           // 8 hex: the old, shorter format
            "n-7f3a9c2e41b",        // 11 hex
            "n-7f3a9c2e41b0a",      // 13 hex
            "N-7f3a9c2e41b0", "n-7F3A9C2E41B0", "n-7f3a9c2e41bg",
            "f-7f3a9c2e41b0", "n_7f3a9c2e41b0", "n7f3a9c2e41b0",
            " n-7f3a9c2e41b0", "n-7f3a9c2e41b0 ", "n-7f3a9c2e41b0\n"
    })
    void rejectsMalformedNoteIds(String noteId) {
        assertThrows(IllegalArgumentException.class, () -> new NoteReceipt(noteId, REQUEST_ID, "netprog", 0L));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", " q-1", "q-1 ", "-q", ".q", "_q", ":q", "q 1", "q\n1", "q/1", "q\\1",
            "q\"1", "ශ්‍රී", "q-é"})
    void rejectsMalformedRequestIds(String requestId) {
        assertThrows(IllegalArgumentException.class, () -> new NoteReceipt(NOTE_ID, requestId, "netprog", 0L));
    }

    @Test
    void rejectsRequestIdLongerThan64Characters() {
        new NoteReceipt(NOTE_ID, "a".repeat(64), "netprog", 0L);
        assertThrows(IllegalArgumentException.class, () -> new NoteReceipt(NOTE_ID, "a".repeat(65), "netprog", 0L));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\t", " netprog", "netprog ", "netprog\n"})
    void rejectsBlankOrPaddedRoomIds(String roomId) {
        assertThrows(IllegalArgumentException.class, () -> new NoteReceipt(NOTE_ID, REQUEST_ID, roomId, 0L));
    }

    @Test
    void rejectsNegativeTimestamp() {
        assertThrows(IllegalArgumentException.class, () -> new NoteReceipt(NOTE_ID, REQUEST_ID, "netprog", -1L));
        assertThrows(IllegalArgumentException.class,
                () -> new NoteReceipt(NOTE_ID, REQUEST_ID, "netprog", Long.MIN_VALUE));
    }

    @Test
    void exceptionMessagesDoNotEchoRejectedValues() {
        String hostile = "n-<PURPLE-ELEPHANT-7731>";
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new NoteReceipt(hostile, REQUEST_ID, "netprog", 0L));
        assertFalse(e.getMessage().contains("PURPLE-ELEPHANT-7731"), e.getMessage());

        e = assertThrows(IllegalArgumentException.class,
                () -> new NoteReceipt(NOTE_ID, "q PURPLE-ELEPHANT-7731", "netprog", 0L));
        assertFalse(e.getMessage().contains("PURPLE-ELEPHANT-7731"), e.getMessage());
    }

    @Test
    void toStringShowsOnlyMetadata() {
        String s = valid().toString();
        assertTrue(s.contains(NOTE_ID) && s.contains(REQUEST_ID) && s.contains("netprog"), s);
        assertFalse(s.toLowerCase().contains("text"), s);
    }
}
