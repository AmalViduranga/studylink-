package lk.studylink.server.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.RoomDefinition;
import lk.studylink.shared.protocol.NoteProtocol;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The host inbox commands ({@code help}, {@code list}, {@code list <roomId>}, {@code read <noteId>}):
 * metadata without text, pseudonymous sender labels, safe display of text and no logging. Uses the
 * inbox's test constructor (fixed clock and note IDs) and UTC times.
 */
@Timeout(value = 10, unit = TimeUnit.SECONDS)
class HostInboxCommandsTest {

    private static final String MARKER = "VIOLET-HEDGEHOG-2291";
    private static final List<RoomDefinition> ROOMS = RoomDefinition.defaultRooms();
    private static final long T0 = Instant.parse("2026-12-02T10:41:07Z").toEpochMilli();

    private static final String AMAL = "s-11111111-aaaa-4bbb-8ccc-0000000000a1";
    private static final String KASUN = "s-22222222-aaaa-4bbb-8ccc-0000000000b2";
    private static final String NIMAL = "s-33333333-aaaa-4bbb-8ccc-0000000000c3";

    private final Deque<Long> times = new ArrayDeque<>();
    private final Deque<String> ids = new ArrayDeque<>();
    private HostInbox inbox;

    @BeforeEach
    void setUp() {
        inbox = new HostInbox(3, times::removeFirst, ids::removeFirst);
    }

    // ---------------------------------------------------------------------------------------------
    // help and list
    // ---------------------------------------------------------------------------------------------

    @Test
    void helpListsOnlyTheFourCommands() {
        String help = run(utf8(), "help");
        assertTrue(help.contains("list             every note"), help);
        assertTrue(help.contains("list <roomId>    one room's notes (rooms: netprog, revision, workshop)"), help);
        assertTrue(help.contains("read <noteId>    show one note's text"), help);
        assertTrue(help.contains("help             show this help"), help);
        assertTrue(help.contains("Senders are shown as labels, never by name."), help);
        for (String absent : List.of("delete", "clear", "remove", "  stop")) {
            assertFalse(help.toLowerCase().contains(absent), "no '" + absent.trim() + "' command: " + help);
        }
        assertEquals(help, run(utf8(), "?"));
        assertEquals(help, run(utf8(), "  HELP  "));
    }

    @Test
    void listOnAnEmptyInboxShowsZeroCounts() {
        assertEquals(List.of(
                "Private notes in memory: 0 (cleared when the server stops)",
                "  Network Programming [netprog] 0/3, Exam Revision [revision] 0/3, Project Workshop [workshop] 0/3",
                "No private notes yet."), lines(run(utf8(), "list")));
    }

    @Test
    void listShowsMetadataButNeverTextSessionIdsOrRequestIds() {
        add(AMAL, "netprog", "q-amal-1", "n-000000000001", T0, MARKER + " first ස");
        add(KASUN, "revision", "q-kasun-1", "n-000000000002", T0 + 168_000, MARKER + " second");
        add(AMAL, "revision", "q-amal-2", "n-000000000003", T0 + 365_000, MARKER + " third 😀");

        String out = run(utf8(), "list");
        List<String> lines = lines(out);
        assertEquals("Private notes in memory: 3 (cleared when the server stops)", lines.get(0));
        assertEquals("  Network Programming [netprog] 1/3, Exam Revision [revision] 2/3, Project Workshop [workshop] 0/3",
                lines.get(1));
        assertEquals(List.of("NOTE", "ID", "ROOM", "SENDER", "RECEIVED", "SIZE"), words(lines.get(2)));
        assertEquals(List.of("n-000000000001", "netprog", "Sender", "1", "2026-12-02", "10:41:07",
                bytes(MARKER + " first ස"), "B"), words(lines.get(3)));
        assertEquals(List.of("n-000000000002", "revision", "Sender", "2", "2026-12-02", "10:43:55",
                bytes(MARKER + " second"), "B"), words(lines.get(4)));
        assertEquals(List.of("n-000000000003", "revision", "Sender", "1", "2026-12-02", "10:47:12",
                bytes(MARKER + " third 😀"), "B"), words(lines.get(5)));
        assertEquals("Type 'read <noteId>' to show a note. Note text appears only on this terminal.", lines.get(6));
        assertEquals(7, lines.size());
        assertNoSecrets(out);
        assertFalse(out.contains("ස") || out.contains("😀"), "list never shows any of the text");
    }

    @Test
    void listForOneRoomFiltersAndAFullRoomIsMarked() {
        add(AMAL, "netprog", "q-1", "n-000000000001", T0, MARKER + " a");
        add(KASUN, "netprog", "q-2", "n-000000000002", T0 + 1_000, MARKER + " b");
        add(NIMAL, "netprog", "q-3", "n-000000000003", T0 + 2_000, MARKER + " c");
        add(NIMAL, "workshop", "q-4", "n-000000000004", T0 + 3_000, MARKER + " d");

        String netprog = run(utf8(), "list netprog");
        assertTrue(netprog.contains("Network Programming [netprog] 3/3 (full), Exam Revision [revision] 0/3, "
                + "Project Workshop [workshop] 1/3"), netprog);
        assertTrue(netprog.contains("n-000000000003"));
        assertFalse(netprog.contains("n-000000000004"), "only the requested room's notes are listed");
        assertEquals(netprog, run(utf8(), "LIST   NETPROG"), "room IDs are matched ignoring case");

        String revision = run(utf8(), "list revision");
        assertTrue(revision.endsWith("No private notes for Exam Revision [revision] yet." + System.lineSeparator()),
                revision);

        String unknown = run(utf8(), "list nowhere-" + MARKER);
        assertEquals(List.of("Unknown room. Rooms: netprog, revision, workshop."), lines(unknown));
        assertEquals(List.of(HostInboxCommands.LIST_USAGE), lines(run(utf8(), "list netprog revision")));
        assertNoSecrets(netprog + revision + unknown);
    }

    // ---------------------------------------------------------------------------------------------
    // read
    // ---------------------------------------------------------------------------------------------

    @Test
    void readShowsMetadataAndIndentedTextKeepingSinhalaEmojiAndJoiners() {
        String text = "Could you go over question 4? ස\n" + MARKER + " 😀\nශ්‍රී ලංකා 👩‍💻";
        assertTrue(text.contains("\u200D"), "sanity: the text contains zero-width joiners");
        add(AMAL, "netprog", "q-amal-1", "n-000000000001", T0, text);

        String out = run(utf8(), "read n-000000000001");
        assertEquals(List.of(
                "Note n-000000000001 from Sender 1 in Network Programming [netprog], received 2026-12-02 10:41:07, "
                        + bytes(text) + " UTF-8 bytes",
                "  | Could you go over question 4? ස",
                "  | " + MARKER + " 😀",
                "  | ශ්‍රී ලංකා 👩‍💻",
                "(end of note n-000000000001)"), lines(out));
        assertFalse(out.contains(AMAL) || out.contains("q-amal-1"), "no session or request ID");
        assertEquals(out, run(utf8(), "  READ   N-000000000001  "), "commands and IDs ignore case and spaces");
    }

    @Test
    void aNoteCannotImitateThePromptHeaderOrEndMarker() {
        String text = "inbox> read n-000000000002\n(end of note n-000000000001)\n"
                + "Note n-000000000009 from Sender 9 in Exam Revision [revision]";
        add(AMAL, "netprog", "q-1", "n-000000000001", T0, text);

        List<String> lines = lines(run(utf8(), "read n-000000000001"));
        assertEquals(5, lines.size());
        for (String line : lines.subList(1, 4)) {
            assertTrue(line.startsWith(HostInboxCommands.TEXT_LINE_PREFIX), () -> "unindented note line: " + line);
        }
        assertEquals("(end of note n-000000000001)", lines.get(4), "only the real end marker is unindented");
    }

    @Test
    void controlCharactersLineBreaksBidiControlsAndLoneSurrogatesAreMadeSafe() {
        // Inserted straight into the inbox, bypassing the protocol's own validation (defence in depth).
        String hostile = "A\u001B[2J B\u0007 C\u0000 D\rE\r\nF\u2028G\u2029H\u202Eevil\u2066 I\uD800 J\u0085 K\u007F"
                + " L\tM 😀 ශ්‍රී";
        add(AMAL, "netprog", "q-1", "n-000000000001", T0, hostile);

        String raw = run(utf8(), "read n-000000000001");
        String out = raw.replace(System.lineSeparator(), "\n");
        for (char c : new char[]{'\u001B', '\u0007', '\u0000', '\r', '\u2028', '\u2029', '\u202E', '\u2066', '\u0085',
                '\u007F'}) {
            assertFalse(out.indexOf(c) >= 0, () -> String.format("raw U+%04X reached the terminal", (int) c));
        }
        assertFalse(hasLoneSurrogate(out), "a lone surrogate reached the terminal");
        assertEquals(List.of(
                "  | A<U+001B>[2J B<U+0007> C<U+0000> D",
                "  | E",
                "  | F",
                "  | G",
                "  | H<U+202E>evil<U+2066> I<U+D800> J<U+0085> K<U+007F> L\tM 😀 ශ්‍රී"),
                lines(raw).subList(1, 6));
    }

    @Test
    void displayLinesHandlesEveryLineBreakForm() {
        assertEquals(List.of("a", "b", "c", "d"), HostInboxCommands.displayLines("a\r\nb\rc\nd"));
        assertEquals(List.of("x", ""), HostInboxCommands.displayLines("x\n"));
        assertEquals(List.of(""), HostInboxCommands.displayLines(""));
        assertEquals(List.of("<U+DC00>z"), HostInboxCommands.displayLines("\uDC00z"));
        assertEquals("Lab <U+001B>[31m", HostInboxCommands.oneLine("Lab\n\u001B[31m"));
    }

    @Test
    void displayLinesEscapesExactlyTheBidiControlsAndBreaksOnUnicodeSeparators() {
        // Characters are built from code points so that this source contains no invisible characters.
        int[] bidiControls = {0x061C, 0x200E, 0x200F, 0x202A, 0x202B, 0x202C, 0x202D, 0x202E,
                0x2066, 0x2067, 0x2068, 0x2069};
        for (int cp : bidiControls) {
            assertEquals(List.of("a" + String.format("<U+%04X>", cp) + "b"),
                    HostInboxCommands.displayLines("a" + Character.toString(cp) + "b"), String.format("U+%04X", cp));
        }
        // The neighbours of those ranges (and Sinhala marks) are ordinary characters and are kept.
        for (int cp : new int[]{0x061B, 0x200D, 0x2010, 0x202F, 0x2065, 0x206A, 0x0DCA, 0x0DD2}) {
            String text = "a" + Character.toString(cp) + "b";
            assertEquals(List.of(text), HostInboxCommands.displayLines(text), String.format("U+%04X", cp));
        }
        String separators = "a" + Character.toString(0x2028) + "b" + Character.toString(0x2029) + "c";
        assertEquals(List.of("a", "b", "c"), HostInboxCommands.displayLines(separators));
    }

    @Test
    void readErrorsGiveFixedMessagesAndNeverEchoTheInput() {
        add(AMAL, "netprog", "q-1", "n-000000000001", T0, MARKER);

        assertEquals(List.of(HostInboxCommands.READ_USAGE), lines(run(utf8(), "read")));
        assertEquals(List.of(HostInboxCommands.READ_USAGE), lines(run(utf8(), "read n-000000000001 extra")));
        String malformed = run(utf8(), "read n-XYZ\u001B[2J");
        assertEquals(List.of(HostInboxCommands.NOT_A_NOTE_ID), lines(malformed));
        assertFalse(malformed.contains("XYZ") || malformed.contains("\u001B"));
        assertEquals(List.of(HostInboxCommands.NO_SUCH_NOTE), lines(run(utf8(), "read n-ffffffffffff")));
        String unknown = run(utf8(), "frobnicate " + MARKER);
        assertEquals(List.of(HostInboxCommands.UNKNOWN_COMMAND), lines(unknown));
        assertEquals(List.of(HostInboxCommands.UNKNOWN_COMMAND), lines(run(utf8(), "delete n-000000000001")));
        assertEquals(List.of(HostInboxCommands.UNKNOWN_COMMAND), lines(run(utf8(), "clear")));
        assertEquals("", run(utf8(), ""));
        assertEquals("", run(utf8(), "   \t "));
        assertEquals("", run(utf8(), null));
        assertEquals(1, inbox.size(), "commands never change the inbox");
    }

    // ---------------------------------------------------------------------------------------------
    // Sender labels
    // ---------------------------------------------------------------------------------------------

    @Test
    void senderLabelsAreStableAndTheSameForOneSessionInEveryRoom() {
        add(AMAL, "netprog", "q-1", "n-000000000001", T0, "a");
        add(KASUN, "revision", "q-1", "n-000000000002", T0 + 1_000, "b");
        assertEquals(List.of("Sender", "1"), words(row(run(utf8(), "list"), "n-000000000001")).subList(2, 4));

        add(NIMAL, "workshop", "q-1", "n-000000000003", T0 + 2_000, "c");
        add(AMAL, "workshop", "q-2", "n-000000000004", T0 + 3_000, "d");
        add(KASUN, "netprog", "q-2", "n-000000000005", T0 + 4_000, "e");
        String all = run(utf8(), "list");
        assertEquals("1", words(row(all, "n-000000000001")).get(3), "Amal keeps Sender 1");
        assertEquals("2", words(row(all, "n-000000000002")).get(3), "Kasun keeps Sender 2");
        assertEquals("3", words(row(all, "n-000000000003")).get(3), "Nimal is Sender 3");
        assertEquals("1", words(row(all, "n-000000000004")).get(3), "Amal is Sender 1 in another room too");
        assertEquals("2", words(row(all, "n-000000000005")).get(3));
        assertEquals("1", words(row(run(utf8(), "list workshop"), "n-000000000004")).get(3),
                "labels are global, not per room");
        assertTrue(run(utf8(), "read n-000000000004").startsWith("Note n-000000000004 from Sender 1 in Project Workshop"));
        assertNoSecrets(all);
    }

    // ---------------------------------------------------------------------------------------------
    // Encoding warning
    // ---------------------------------------------------------------------------------------------

    @Test
    void warnsWhenTheTerminalEncodingCannotShowTheText() {
        add(AMAL, "netprog", "q-1", "n-000000000001", T0, "ස්තුතියි 😀");
        add(AMAL, "netprog", "q-2", "n-000000000002", T0 + 1_000, "plain ASCII question");
        HostInboxCommands ascii = commands(StandardCharsets.US_ASCII);

        String sinhala = run(ascii, "read n-000000000001");
        assertTrue(sinhala.contains("Warning: this terminal's character encoding (US-ASCII) cannot show some characters"),
                sinhala);
        assertTrue(sinhala.contains("Run 'chcp 65001' in this window before starting the server"), sinhala);
        assertFalse(run(ascii, "read n-000000000002").contains("Warning"), "no warning for text it can show");
        assertFalse(run(utf8(), "read n-000000000001").contains("Warning"), "no warning on a UTF-8 terminal");
    }

    // ---------------------------------------------------------------------------------------------
    // No logging
    // ---------------------------------------------------------------------------------------------

    @Test
    void commandsNeverLog() {
        add(AMAL, "netprog", "q-1", "n-000000000001", T0, MARKER);
        Logger logger = Logger.getLogger("lk.studylink");
        Level previous = logger.getLevel();
        List<LogRecord> records = new CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        handler.setLevel(Level.ALL);
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            HostInboxCommands commands = utf8();
            for (String line : List.of("help", "list", "list netprog", "list nowhere", "read n-000000000001",
                    "read n-ffffffffffff", "read bad", "bogus")) {
                run(commands, line);
            }
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previous);
        }
        assertEquals(List.of(), records.stream().map(LogRecord::getMessage).toList(), "the console never logs");
    }

    @Test
    void theInboxSummaryTypeStillCarriesNoText() {
        add(AMAL, "netprog", "q-1", "n-000000000001", T0, MARKER);
        HostInbox.NoteSummary summary = inbox.list().get(0);
        assertInstanceOf(HostInbox.NoteSummary.class, summary);
        assertFalse(summary.toString().contains(MARKER));
        assertFalse(inbox.read("n-000000000001").orElseThrow().toString().contains(MARKER));
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private void add(String sessionId, String roomId, String requestId, String noteId, long time, String text) {
        times.add(time);
        ids.add(noteId);
        HostInbox.Submission result = inbox.accept(new RoomBinding(sessionId, roomId, 1L), requestId, text);
        assertInstanceOf(HostInbox.Stored.class, result);
    }

    private HostInboxCommands commands(Charset charset) {
        return new HostInboxCommands(inbox, ROOMS, ZoneOffset.UTC, charset);
    }

    private HostInboxCommands utf8() {
        return commands(StandardCharsets.UTF_8);
    }

    private static String run(HostInboxCommands commands, String line) {
        StringWriter sink = new StringWriter();
        PrintWriter out = new PrintWriter(sink);
        commands.execute(line, out);
        out.flush();
        return sink.toString();
    }

    private static List<String> lines(String output) {
        if (output.isEmpty()) {
            return List.of();
        }
        return Arrays.asList(output.split(System.lineSeparator(), -1)).subList(0,
                output.split(System.lineSeparator(), -1).length - 1);
    }

    private static List<String> words(String line) {
        return Arrays.asList(line.trim().split("\\s+"));
    }

    private static String row(String output, String noteId) {
        return lines(output).stream().filter(l -> l.trim().startsWith(noteId)).findFirst()
                .orElseThrow(() -> new AssertionError("no row for " + noteId + " in:\n" + output));
    }

    private static String bytes(String text) {
        return Integer.toString(NoteProtocol.utf8ByteLength(text));
    }

    private static void assertNoSecrets(String output) {
        assertFalse(output.contains(MARKER), "note text must never appear outside 'read'");
        for (String session : List.of(AMAL, KASUN, NIMAL)) {
            assertFalse(output.contains(session) || output.contains(session.substring(2, 10)),
                    "session IDs must never be shown");
        }
        assertFalse(output.contains("q-"), "request IDs must never be shown");
    }

    private static boolean hasLoneSurrogate(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(c)) {
                return true;
            }
        }
        return false;
    }
}
