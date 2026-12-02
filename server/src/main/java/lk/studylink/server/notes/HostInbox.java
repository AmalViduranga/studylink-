package lk.studylink.server.notes;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.NoteProtocol;

/**
 * The host's private-note inbox, held in memory only (SRS §5.4, F12, F14; protocol.md §3.5.6).
 *
 * <h2>Rules</h2>
 * <ul>
 *   <li><b>Idempotency:</b> keyed by {@code (sessionId, requestId)}. A known key returns the original
 *       receipt unchanged and stores nothing, even if the text differs or the room is full. The key is
 *       checked <em>before</em> the capacity.</li>
 *   <li><b>Capacity:</b> at most {@code maxNotesPerRoom} notes per room; a new note for a full room is
 *       rejected ({@link Full}). There is no delete operation.</li>
 *   <li><b>Note IDs:</b> {@code n-} plus 12 lowercase hex characters from {@link SecureRandom}. A
 *       candidate that is already in use is replaced before the insert.</li>
 *   <li><b>Memory only:</b> nothing is written to disk; a new instance (server restart) is empty.</li>
 * </ul>
 *
 * <h2>Concurrency and lock order</h2>
 * {@link #accept} is called by {@code PrivateNoteServer} inside
 * {@code MembershipView.executeIfCurrent}, so the lock order is always <b>membership registry lock,
 * then this inbox's lock</b>. This class never calls the membership registry, and {@link #list} /
 * {@link #read} (the host console) take only the inbox lock, so the order can never be inverted.
 * Every operation is short, in memory, and performs no I/O or logging.
 */
public final class HostInbox {

    /** Result of {@link #accept}. Never {@code null}, as {@code executeIfCurrent} requires. */
    public sealed interface Submission permits Stored, Duplicate, Full {
    }

    /** A new note was stored; {@code receipt} is its receipt. */
    public record Stored(NoteReceipt receipt) implements Submission {
        public Stored {
            Objects.requireNonNull(receipt, "receipt must not be null");
        }
    }

    /** The key was already known; {@code receipt} is the original receipt and nothing was stored. */
    public record Duplicate(NoteReceipt receipt) implements Submission {
        public Duplicate {
            Objects.requireNonNull(receipt, "receipt must not be null");
        }
    }

    /** The room already holds the maximum number of notes; nothing was stored. */
    public record Full(String roomId, int maxNotesPerRoom) implements Submission {
        public Full {
            Objects.requireNonNull(roomId, "roomId must not be null");
        }
    }

    /** One inbox entry without its text, for the host's {@code list} command. */
    public record NoteSummary(String noteId, String roomId, long acceptedAtEpochMs, int textUtf8Bytes) {
    }

    /** Attempts to find an unused note ID before giving up (a collision is a 2^-48 event). */
    static final int MAX_NOTE_ID_ATTEMPTS = 16;

    private static final int NOTE_ID_RANDOM_BYTES = NoteProtocol.NOTE_ID_HEX_LENGTH / 2;

    private final int maxNotesPerRoom;
    private final LongSupplier clock;
    private final Supplier<String> noteIdSource;

    private final ReentrantLock lock = new ReentrantLock();
    /** Every note in acceptance order. */
    private final Map<String, HostNote> notesById = new LinkedHashMap<>();
    /** Per room, in acceptance order. */
    private final Map<String, Map<String, HostNote>> notesByRoom = new HashMap<>();
    /** Idempotency index: one entry per stored note, so it is bounded like the inbox. */
    private final Map<IdempotencyKey, NoteReceipt> receiptsByKey = new HashMap<>();

    private record IdempotencyKey(String sessionId, String requestId) {
    }

    /**
     * Creates an empty inbox with the wall clock and {@link SecureRandom} note IDs.
     *
     * @param maxNotesPerRoom {@code limits.maxInboxNotesPerRoom} ({@code >= 1})
     */
    public HostInbox(int maxNotesPerRoom) {
        this(maxNotesPerRoom, System::currentTimeMillis, secureRandomNoteIds());
    }

    /** Test constructor with an injectable clock and note-ID source. */
    HostInbox(int maxNotesPerRoom, LongSupplier clock, Supplier<String> noteIdSource) {
        if (maxNotesPerRoom < 1) {
            throw new IllegalArgumentException("maxNotesPerRoom must be >= 1, but was " + maxNotesPerRoom);
        }
        this.maxNotesPerRoom = maxNotesPerRoom;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.noteIdSource = Objects.requireNonNull(noteIdSource, "noteIdSource must not be null");
    }

    /** The configured per-room capacity. */
    public int maxNotesPerRoom() {
        return maxNotesPerRoom;
    }

    /**
     * Stores a note or answers a duplicate, in this order: idempotency key, room capacity, new unique
     * note ID, insert. Intended to run inside {@code MembershipView.executeIfCurrent(binding, …)}.
     *
     * @param binding   the sender's binding, already verified as current by the caller
     * @param requestId the idempotency key (must match {@link NoteProtocol#REQUEST_ID_PATTERN})
     * @param text      the validated note text
     * @return {@link Stored}, {@link Duplicate} or {@link Full}; never {@code null}
     * @throws IllegalStateException if no unused note ID could be generated
     */
    public Submission accept(RoomBinding binding, String requestId, String text) {
        Objects.requireNonNull(binding, "binding must not be null");
        Objects.requireNonNull(requestId, "requestId must not be null");
        Objects.requireNonNull(text, "text must not be null");
        if (!NoteProtocol.isValidRequestId(requestId)) {
            throw new IllegalArgumentException("requestId does not match the private-note request ID format");
        }
        IdempotencyKey key = new IdempotencyKey(binding.sessionId(), requestId);
        lock.lock();
        try {
            NoteReceipt existing = receiptsByKey.get(key);
            if (existing != null) {
                return new Duplicate(existing);
            }
            Map<String, HostNote> room = notesByRoom.get(binding.roomId());
            if (room != null && room.size() >= maxNotesPerRoom) {
                return new Full(binding.roomId(), maxNotesPerRoom);
            }
            String noteId = nextUnusedNoteIdLocked();
            HostNote note = new HostNote(noteId, binding.roomId(), binding.sessionId(), requestId, text,
                    clock.getAsLong());
            NoteReceipt receipt = note.receipt();
            notesById.put(noteId, note);
            notesByRoom.computeIfAbsent(binding.roomId(), r -> new LinkedHashMap<>()).put(noteId, note);
            receiptsByKey.put(key, receipt);
            return new Stored(receipt);
        } finally {
            lock.unlock();
        }
    }

    /** Summaries (no text) of one room's notes in acceptance order; empty for an unknown room. */
    public List<NoteSummary> list(String roomId) {
        if (roomId == null) {
            return List.of();
        }
        lock.lock();
        try {
            Map<String, HostNote> room = notesByRoom.get(roomId);
            return room == null ? List.of() : summaries(room.values());
        } finally {
            lock.unlock();
        }
    }

    /** Summaries (no text) of every note in acceptance order. */
    public List<NoteSummary> list() {
        lock.lock();
        try {
            return summaries(notesById.values());
        } finally {
            lock.unlock();
        }
    }

    /** The note with this ID, including its text, for the host operator only. */
    public Optional<HostNote> read(String noteId) {
        if (noteId == null) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return Optional.ofNullable(notesById.get(noteId));
        } finally {
            lock.unlock();
        }
    }

    /** Number of notes held for {@code roomId}. */
    public int size(String roomId) {
        lock.lock();
        try {
            Map<String, HostNote> room = notesByRoom.get(roomId);
            return room == null ? 0 : room.size();
        } finally {
            lock.unlock();
        }
    }

    /** Number of notes held across all rooms. */
    public int size() {
        lock.lock();
        try {
            return notesById.size();
        } finally {
            lock.unlock();
        }
    }

    private String nextUnusedNoteIdLocked() {
        for (int attempt = 0; attempt < MAX_NOTE_ID_ATTEMPTS; attempt++) {
            String candidate = noteIdSource.get();
            if (NoteProtocol.isValidNoteId(candidate) && !notesById.containsKey(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Could not generate an unused note ID");
    }

    private static List<NoteSummary> summaries(Iterable<HostNote> notes) {
        List<NoteSummary> result = new ArrayList<>();
        for (HostNote note : notes) {
            result.add(new NoteSummary(note.noteId(), note.roomId(), note.acceptedAtEpochMs(), note.textUtf8Bytes()));
        }
        return List.copyOf(result);
    }

    /**
     * Random note IDs. The generator is used once here so that its first, possibly slower, use never
     * happens under the membership lock.
     */
    private static Supplier<String> secureRandomNoteIds() {
        SecureRandom random = new SecureRandom();
        HexFormat hex = HexFormat.of();
        random.nextBytes(new byte[NOTE_ID_RANDOM_BYTES]);
        return () -> {
            byte[] bytes = new byte[NOTE_ID_RANDOM_BYTES];
            random.nextBytes(bytes);
            return NoteProtocol.NOTE_ID_PREFIX + hex.formatHex(bytes);
        };
    }
}
