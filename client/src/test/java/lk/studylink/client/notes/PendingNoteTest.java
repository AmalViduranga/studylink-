package lk.studylink.client.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Set;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.NoteProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PendingNoteTest {

    private static final String MARKER = "PURPLE-ELEPHANT-7731";
    private static final RoomBinding BINDING = new RoomBinding("s-amal", "netprog", 2L);

    @Test
    void createKeepsBindingAndTextAndGeneratesARequestId() throws Exception {
        PendingNote note = PendingNote.create(BINDING, "Could you explain question 3?", 2048);
        assertSame(BINDING, note.binding());
        assertEquals("Could you explain question 3?", note.text());
        assertTrue(NoteProtocol.isValidRequestId(note.requestId()), note.requestId());
        assertTrue(note.requestId().startsWith(NoteProtocol.REQUEST_ID_PREFIX));
        assertEquals(29, note.textUtf8Bytes());
    }

    @Test
    void everyNewNoteGetsANewRequestIdEvenForTheSameText() throws Exception {
        Set<String> ids = new HashSet<>();
        PendingNote first = PendingNote.create(BINDING, "same text", 2048);
        for (int i = 0; i < 50; i++) {
            ids.add(PendingNote.create(BINDING, "same text", 2048).requestId());
        }
        assertEquals(50, ids.size());
        assertNotEquals(first, PendingNote.create(BINDING, "same text", 2048));
        assertEquals(first, first);
    }

    @Test
    void isImmutable() {
        assertTrue(Modifier.isFinal(PendingNote.class.getModifiers()), "PendingNote must be final");
        for (Field field : PendingNote.class.getDeclaredFields()) {
            if (!field.isSynthetic()) {
                assertTrue(Modifier.isFinal(field.getModifiers()), "field must be final: " + field.getName());
            }
        }
        for (Method method : PendingNote.class.getDeclaredMethods()) {
            assertFalse(method.getName().startsWith("set") || method.getName().startsWith("with"),
                    "PendingNote must not offer mutators: " + method.getName());
        }
    }

    @Test
    void acceptsExactlyTheMaximumSize() throws Exception {
        assertEquals(2048, PendingNote.create(BINDING, "ස".repeat(682) + "ab", 2048).textUtf8Bytes());
        assertEquals(2048, PendingNote.create(BINDING, "😀".repeat(512), 2048).textUtf8Bytes());
        assertEquals("tabs\tand\nnew\r\nlines", PendingNote.create(BINDING, "tabs\tand\nnew\r\nlines", 2048).text());
    }

    @ParameterizedTest(name = "blank text #{index}")
    @ValueSource(strings = {"", " ", "\n\t \r\n"})
    void blankTextIsInvalid(String text) {
        PrivateNoteException e = assertThrows(PrivateNoteException.class, () -> PendingNote.create(BINDING, text, 2048));
        assertEquals(PrivateNoteException.Kind.INVALID_NOTE, e.kind());
        assertTrue(e.hasErrorCode(NoteProtocol.ERR_BAD_REQUEST));
        assertTrue(e.getMessage().contains("empty"), e.getMessage());
        assertFalse(e.canRetrySameNote());
    }

    @Test
    void nullTextIsInvalid() {
        PrivateNoteException e = assertThrows(PrivateNoteException.class, () -> PendingNote.create(BINDING, null, 2048));
        assertEquals(PrivateNoteException.Kind.INVALID_NOTE, e.kind());
    }

    @Test
    void controlCharactersAndLoneSurrogatesAreInvalid() {
        for (String text : new String[]{MARKER + "\u0000", MARKER + "\u0007", MARKER + "\uD83D"}) {
            PrivateNoteException e = assertThrows(PrivateNoteException.class,
                    () -> PendingNote.create(BINDING, text, 2048));
            assertEquals(PrivateNoteException.Kind.INVALID_NOTE, e.kind());
            assertTrue(e.hasErrorCode(NoteProtocol.ERR_BAD_REQUEST));
            assertFalse(e.getMessage().contains(MARKER), "the message must never contain the text");
        }
    }

    @Test
    void oversizedTextIsTooLarge() {
        PrivateNoteException e = assertThrows(PrivateNoteException.class,
                () -> PendingNote.create(BINDING, MARKER + "ස".repeat(683), 2048));
        assertEquals(PrivateNoteException.Kind.INVALID_NOTE, e.kind());
        assertTrue(e.hasErrorCode(NoteProtocol.ERR_TOO_LARGE));
        assertTrue(e.getMessage().contains("2048"), e.getMessage());
        assertFalse(e.getMessage().contains(MARKER), "the message must never contain the text");
    }

    @Test
    void toStringNeverContainsTheTextOrTheRequestId() throws Exception {
        PendingNote note = PendingNote.create(BINDING, MARKER + " secret question", 2048);
        String s = note.toString();
        assertFalse(s.contains(MARKER), s);
        assertFalse(s.contains(note.requestId()), s);
        assertTrue(s.contains("redacted") && s.contains("netprog"), s);
    }

    @Test
    void rejectsInvalidArguments() {
        assertThrows(NullPointerException.class, () -> PendingNote.create(null, "text", 2048));
        assertThrows(IllegalArgumentException.class, () -> PendingNote.create(BINDING, "text", 0));
    }
}
