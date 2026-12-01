package lk.studylink.shared.model;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Immutable definition of a predefined classroom study room (SRS Section 1 & Section 6.4).
 *
 * @param id          stable room identifier (e.g. "netprog", "revision", "workshop")
 * @param displayName visible room title shown to students
 */
public record RoomDefinition(String id, String displayName) {

    public RoomDefinition {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(displayName, "displayName must not be null");
        id = id.trim();
        displayName = displayName.trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("Room id must not be blank");
        }
        if (displayName.isEmpty()) {
            throw new IllegalArgumentException("Room displayName must not be blank");
        }
    }

    /** Maximum length of a configured room ID. */
    public static final int MAX_ID_LENGTH = 64;

    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{0," + (MAX_ID_LENGTH - 1) + "}$");

    private static final Set<String> RESERVED_IDS = Stream.concat(
            Stream.of("con", "prn", "aux", "nul"),
            IntStream.rangeClosed(1, 9).boxed().flatMap(i -> Stream.of("com" + i, "lpt" + i))
    ).collect(Collectors.toUnmodifiableSet());

    /**
     * Returns {@code true} if {@code id} is safe to use as a <em>configured</em> room ID on the host.
     * A safe ID is 1–{@value #MAX_ID_LENGTH} ASCII letters, digits, {@code _} or {@code -}, starts with
     * a letter or digit, and is not a Windows device name ({@code con}, {@code nul}, {@code com1}, …,
     * compared ignoring case).
     *
     * <p>The host's file store uses room IDs as directory names, so {@code ConfigLoader} and
     * {@code RoomFileStore} both enforce this rule. The constructor deliberately does <em>not</em>
     * enforce it, because clients build {@code RoomDefinition}s from server responses.
     */
    public static boolean isSafeId(String id) {
        return id != null
                && SAFE_ID.matcher(id).matches()
                && !RESERVED_IDS.contains(id.toLowerCase(Locale.ROOT));
    }

    /**
     * Returns the three SRS baseline rooms in standard display order.
     */
    public static List<RoomDefinition> defaultRooms() {
        return List.of(
                new RoomDefinition("netprog", "Network Programming"),
                new RoomDefinition("revision", "Exam Revision"),
                new RoomDefinition("workshop", "Project Workshop")
        );
    }
}
