package lk.studylink.server.notes;

import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import lk.studylink.shared.model.RoomDefinition;
import lk.studylink.shared.protocol.NoteProtocol;

/**
 * The host operator's inbox commands (SRS §5.4, F12; protocol.md §3.5.9), run by {@link HostInboxConsole}.
 *
 * <ul>
 *   <li>{@code help} (or {@code ?}): the command list;</li>
 *   <li>{@code list}: per-room counts, then one line per note in arrival order: note ID, room, sender
 *       label, time received and size. Never the text;</li>
 *   <li>{@code list <roomId>}: the same for one room;</li>
 *   <li>{@code read <noteId>}: one note's metadata and text.</li>
 * </ul>
 *
 * <h2>Privacy</h2>
 * <ul>
 *   <li>Output goes only to the writer passed to {@link #execute}, which the console gives the verified
 *       interactive terminal. This class never logs and never writes anywhere else.</li>
 *   <li><b>Senders</b> appear only as pseudonymous labels ("Sender 1", "Sender 2", …), numbered by each
 *       session's first note in arrival order across all rooms. The inbox never removes notes, so a label
 *       never changes while the server runs, and one session has the same label in every room. Session
 *       IDs, request IDs and display names are never shown or echoed.</li>
 *   <li><b>Note text</b> is cleaned before display ({@link #displayLines}): every line is indented with
 *       {@value #TEXT_LINE_PREFIX} so a note cannot imitate the prompt or the end marker; CR, CRLF and
 *       Unicode line separators become line breaks; other control characters, bidi controls and lone
 *       surrogates are shown as {@code <U+XXXX>}. Ordinary characters (Sinhala, emoji, joiners) are kept.</li>
 *   <li>Invalid input is never echoed back.</li>
 * </ul>
 *
 * <p>The inbox is only read, under its own lock; this class never calls the membership registry.
 */
final class HostInboxCommands {

    static final String TEXT_LINE_PREFIX = "  | ";

    static final String UNKNOWN_COMMAND = "Unknown command. Type 'help' for the list of commands.";
    static final String READ_USAGE = "Usage: read <noteId>   (type 'list' to see the note IDs)";
    static final String LIST_USAGE = "Usage: list [roomId]";
    static final String NOT_A_NOTE_ID =
            "That is not a note ID. Note IDs look like n-3fa9c2b17d04; type 'list' to see them.";
    static final String NO_SUCH_NOTE = "No note with that ID. Type 'list' to see the notes in memory.";

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final HostInbox inbox;
    private final List<RoomDefinition> rooms;
    private final DateTimeFormatter time;
    private final Charset terminalCharset;

    /**
     * @param rooms           the configured rooms (for display names and {@code list <roomId>})
     * @param zone            time zone for times received (the host's local zone in production)
     * @param terminalCharset the terminal's character encoding, to warn when a note cannot be shown
     */
    HostInboxCommands(HostInbox inbox, List<RoomDefinition> rooms, ZoneId zone, Charset terminalCharset) {
        this.inbox = Objects.requireNonNull(inbox, "inbox must not be null");
        this.rooms = List.copyOf(Objects.requireNonNull(rooms, "rooms must not be null"));
        this.time = TIME.withZone(Objects.requireNonNull(zone, "zone must not be null"));
        this.terminalCharset = Objects.requireNonNull(terminalCharset, "terminalCharset must not be null");
    }

    /** Runs one command line and writes the reply to {@code out}; the caller flushes. */
    void execute(String line, PrintWriter out) {
        Objects.requireNonNull(out, "out must not be null");
        String[] words = line == null ? new String[0] : line.trim().split("\\s+");
        if (words.length == 0 || words[0].isEmpty()) {
            return; // a blank line: just show the prompt again
        }
        switch (words[0].toLowerCase(Locale.ROOT)) {
            case "help", "?" -> help(out);
            case "list" -> {
                if (words.length == 1) {
                    list(out, null);
                } else if (words.length == 2) {
                    Optional<RoomDefinition> room = findRoom(words[1]);
                    if (room.isPresent()) {
                        list(out, room.get());
                    } else {
                        out.println("Unknown room. Rooms: " + roomIds() + ".");
                    }
                } else {
                    out.println(LIST_USAGE);
                }
            }
            case "read" -> {
                if (words.length != 2) {
                    out.println(READ_USAGE);
                } else {
                    read(out, words[1].toLowerCase(Locale.ROOT));
                }
            }
            default -> out.println(UNKNOWN_COMMAND);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Commands
    // ---------------------------------------------------------------------------------------------

    private void help(PrintWriter out) {
        out.println("Host inbox commands (this terminal only; notes stay in memory until the server stops):");
        out.println("  list             every note: ID, room, sender label, time received and size (never the text)");
        out.println("  list <roomId>    one room's notes (rooms: " + roomIds() + ")");
        out.println("  read <noteId>    show one note's text");
        out.println("  help             show this help");
        out.println("Senders are shown as labels, never by name. Press Ctrl+C to stop the server.");
    }

    private void list(PrintWriter out, RoomDefinition onlyRoom) {
        Snapshot snapshot = snapshot();
        out.println("Private notes in memory: " + snapshot.notes().size() + " (cleared when the server stops)");
        out.println("  " + roomCounts(snapshot.notes()));

        List<HostNote> shown = onlyRoom == null
                ? snapshot.notes()
                : snapshot.notes().stream().filter(n -> n.roomId().equals(onlyRoom.id())).toList();
        if (shown.isEmpty()) {
            out.println(onlyRoom == null
                    ? "No private notes yet."
                    : "No private notes for " + oneLine(onlyRoom.displayName()) + " [" + onlyRoom.id() + "] yet.");
            return;
        }
        int roomWidth = Math.max("ROOM".length(), shown.stream().mapToInt(n -> n.roomId().length()).max().orElse(4));
        String format = "  %-14s   %-" + roomWidth + "s   %-10s   %-19s   %6s%n";
        out.printf(format, "NOTE ID", "ROOM", "SENDER", "RECEIVED", "SIZE");
        for (HostNote note : shown) {
            out.printf(format, note.noteId(), note.roomId(), snapshot.labelOf(note),
                    time.format(Instant.ofEpochMilli(note.acceptedAtEpochMs())), note.textUtf8Bytes() + " B");
        }
        out.println("Type 'read <noteId>' to show a note. Note text appears only on this terminal.");
    }

    private void read(PrintWriter out, String noteId) {
        if (!NoteProtocol.isValidNoteId(noteId)) {
            out.println(NOT_A_NOTE_ID);
            return;
        }
        Snapshot snapshot = snapshot();
        Optional<HostNote> found = snapshot.notes().stream().filter(n -> n.noteId().equals(noteId)).findFirst();
        if (found.isEmpty()) {
            out.println(NO_SUCH_NOTE);
            return;
        }
        HostNote note = found.get();
        out.println("Note " + note.noteId() + " from " + snapshot.labelOf(note) + " in " + roomTitle(note.roomId())
                + ", received " + time.format(Instant.ofEpochMilli(note.acceptedAtEpochMs()))
                + ", " + note.textUtf8Bytes() + " UTF-8 bytes");
        List<String> lines = displayLines(note.text());
        if (!terminalCharset.newEncoder().canEncode(String.join("\n", lines))) {
            out.println("Warning: this terminal's character encoding (" + terminalCharset.name() + ") cannot show some"
                    + " characters of this note (for example Sinhala or emoji); they may appear as '?'. Run"
                    + " 'chcp 65001' in this window before starting the server to see them.");
        }
        for (String displayLine : lines) {
            out.println(TEXT_LINE_PREFIX + displayLine);
        }
        out.println("(end of note " + note.noteId() + ")");
    }

    // ---------------------------------------------------------------------------------------------
    // Snapshot and sender labels
    // ---------------------------------------------------------------------------------------------

    /** Every note in arrival order, and each session's label; one consistent view per command. */
    private record Snapshot(List<HostNote> notes, Map<String, Integer> labelBySession) {
        String labelOf(HostNote note) {
            return "Sender " + labelBySession.get(note.sessionId());
        }
    }

    private Snapshot snapshot() {
        List<HostNote> notes = new ArrayList<>();
        for (HostInbox.NoteSummary summary : inbox.list()) {
            inbox.read(summary.noteId()).ifPresent(notes::add); // the inbox never removes notes
        }
        Map<String, Integer> labels = new HashMap<>();
        for (HostNote note : notes) {
            labels.putIfAbsent(note.sessionId(), labels.size() + 1);
        }
        return new Snapshot(List.copyOf(notes), labels);
    }

    // ---------------------------------------------------------------------------------------------
    // Rooms
    // ---------------------------------------------------------------------------------------------

    private String roomCounts(List<HostNote> notes) {
        Map<String, Long> counts = notes.stream().collect(Collectors.groupingBy(HostNote::roomId, Collectors.counting()));
        List<String> parts = new ArrayList<>();
        for (RoomDefinition room : rooms) {
            long count = counts.getOrDefault(room.id(), 0L);
            parts.add(oneLine(room.displayName()) + " [" + room.id() + "] " + count + "/" + inbox.maxNotesPerRoom()
                    + (count >= inbox.maxNotesPerRoom() ? " (full)" : ""));
        }
        return String.join(", ", parts);
    }

    private Optional<RoomDefinition> findRoom(String typed) {
        for (RoomDefinition room : rooms) {
            if (room.id().equals(typed)) {
                return Optional.of(room);
            }
        }
        List<RoomDefinition> ignoringCase = rooms.stream().filter(r -> r.id().equalsIgnoreCase(typed)).toList();
        return ignoringCase.size() == 1 ? Optional.of(ignoringCase.get(0)) : Optional.empty();
    }

    private String roomIds() {
        return rooms.stream().map(RoomDefinition::id).collect(Collectors.joining(", "));
    }

    private String roomTitle(String roomId) {
        for (RoomDefinition room : rooms) {
            if (room.id().equals(roomId)) {
                return oneLine(room.displayName()) + " [" + roomId + "]";
            }
        }
        return "[" + roomId + "]";
    }

    // ---------------------------------------------------------------------------------------------
    // Safe display of text
    // ---------------------------------------------------------------------------------------------

    /**
     * Splits note text into display lines that are safe to print on a terminal: CR, CRLF, U+2028 and
     * U+2029 become line breaks; tab is kept; other control characters (C0, DEL, C1), bidi controls and
     * lone surrogates are shown as {@code <U+XXXX>}; all other characters, including Sinhala, emoji and
     * zero-width joiners, are kept unchanged.
     */
    static List<String> displayLines(String text) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\r') {
                lines.add(line.toString());
                line.setLength(0);
                i += (i + 1 < text.length() && text.charAt(i + 1) == '\n') ? 2 : 1;
                continue;
            }
            if (c == '\n' || c == '\u2028' || c == '\u2029') {
                lines.add(line.toString());
                line.setLength(0);
                i++;
                continue;
            }
            if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                line.append(c).append(text.charAt(i + 1)); // a valid pair (for example an emoji)
                i += 2;
                continue;
            }
            if (Character.isSurrogate(c) || (Character.isISOControl(c) && c != '\t') || isBidiControl(c)) {
                line.append(String.format("<U+%04X>", (int) c));
            } else {
                line.append(c);
            }
            i++;
        }
        lines.add(line.toString());
        return lines;
    }

    /** A single-line value (such as a configured room name) with any control or bidi character escaped. */
    static String oneLine(String value) {
        return String.join(" ", displayLines(value));
    }

    private static boolean isBidiControl(char c) {
        return c == '\u061C' || c == '\u200E' || c == '\u200F'
                || (c >= '\u202A' && c <= '\u202E')
                || (c >= '\u2066' && c <= '\u2069');
    }
}
