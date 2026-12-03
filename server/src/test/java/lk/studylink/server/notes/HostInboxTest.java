package lk.studylink.server.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.NoteProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(value = 20, unit = TimeUnit.SECONDS)
class HostInboxTest {

    private static final String MARKER = "PURPLE-ELEPHANT-7731";
    private static final RoomBinding AMAL = new RoomBinding("s-amal", "netprog", 2L);
    private static final RoomBinding KASUN = new RoomBinding("s-kasun", "netprog", 1L);

    private final AtomicLong clock = new AtomicLong(1_764_590_000_000L);

    private HostInbox inbox(int cap) {
        return new HostInbox(cap, clock::incrementAndGet, randomIds());
    }

    private static Supplier<String> randomIds() {
        // Deterministic, unique IDs in the real format.
        AtomicLong next = new AtomicLong(1);
        return () -> String.format("n-%012x", next.getAndIncrement());
    }

    private static NoteReceipt stored(HostInbox.Submission submission) {
        return assertInstanceOf(HostInbox.Stored.class, submission).receipt();
    }

    @Test
    void storesANoteAndReturnsATextFreeReceipt() {
        HostInbox inbox = inbox(100);
        NoteReceipt receipt = stored(inbox.accept(AMAL, "q-1", "Could you explain question 3?"));

        assertTrue(NoteProtocol.isValidNoteId(receipt.noteId()));
        assertEquals("q-1", receipt.requestId());
        assertEquals("netprog", receipt.roomId());
        assertEquals(1_764_590_000_001L, receipt.acceptedAtEpochMs());

        HostNote note = inbox.read(receipt.noteId()).orElseThrow();
        assertEquals("Could you explain question 3?", note.text());
        assertEquals("s-amal", note.sessionId());
        assertEquals(receipt, note.receipt());
        assertEquals(1, inbox.size());
        assertEquals(1, inbox.size("netprog"));
        assertEquals(0, inbox.size("workshop"));
    }

    @Test
    void realNoteIdsAreRandomTwelveHexCharactersAndUnique() {
        HostInbox inbox = new HostInbox(100);
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 100; i++) {
            String id = stored(inbox.accept(AMAL, "q-" + i, "note " + i)).noteId();
            assertTrue(id.matches("n-[0-9a-f]{12}"), id);
            ids.add(id);
        }
        assertEquals(100, ids.size());
    }

    @Test
    void duplicateKeyReturnsTheOriginalReceiptAndStoresNothing() {
        HostInbox inbox = inbox(100);
        NoteReceipt original = stored(inbox.accept(AMAL, "q-1", "first text"));

        HostInbox.Submission retry = inbox.accept(AMAL, "q-1", "first text");
        assertEquals(original, assertInstanceOf(HostInbox.Duplicate.class, retry).receipt());

        // Even a different text keeps the original note and receipt (SRS F12).
        HostInbox.Submission changed = inbox.accept(AMAL, "q-1", "a different text");
        assertEquals(original, assertInstanceOf(HostInbox.Duplicate.class, changed).receipt());

        assertEquals(1, inbox.size());
        assertEquals("first text", inbox.read(original.noteId()).orElseThrow().text());
    }

    @Test
    void keyIsSessionAndRequestId() {
        HostInbox inbox = inbox(100);
        NoteReceipt a = stored(inbox.accept(AMAL, "q-1", "amal"));
        NoteReceipt b = stored(inbox.accept(KASUN, "q-1", "kasun, same request id"));
        NoteReceipt c = stored(inbox.accept(AMAL, "q-2", "amal, new request id"));
        assertEquals(3, Set.of(a.noteId(), b.noteId(), c.noteId()).size());
        assertEquals(3, inbox.size());

        // Same session and request ID from a later binding (re-join) is still the same key.
        RoomBinding amalLater = new RoomBinding("s-amal", "netprog", 3L);
        assertEquals(a, assertInstanceOf(HostInbox.Duplicate.class, inbox.accept(amalLater, "q-1", "x")).receipt());
    }

    @Test
    void fullRoomRejectsNewNotesButDuplicatesStillGetTheirReceipt() {
        HostInbox inbox = inbox(3);
        NoteReceipt first = stored(inbox.accept(AMAL, "q-1", "one"));
        stored(inbox.accept(AMAL, "q-2", "two"));
        stored(inbox.accept(KASUN, "q-1", "three"));

        HostInbox.Full full = assertInstanceOf(HostInbox.Full.class, inbox.accept(KASUN, "q-2", "four"));
        assertEquals("netprog", full.roomId());
        assertEquals(3, full.maxNotesPerRoom());
        assertEquals(3, inbox.size("netprog"));

        // The idempotency key is checked before the capacity.
        assertEquals(first, assertInstanceOf(HostInbox.Duplicate.class, inbox.accept(AMAL, "q-1", "one")).receipt());

        // Other rooms are independent.
        stored(inbox.accept(new RoomBinding("s-nimal", "workshop", 1L), "q-1", "workshop note"));
        assertEquals(4, inbox.size());
    }

    @Test
    void defaultCapacityIsOneHundredPerRoom() {
        HostInbox inbox = inbox(100);
        for (int i = 0; i < 100; i++) {
            stored(inbox.accept(AMAL, "q-" + i, "note " + i));
        }
        assertInstanceOf(HostInbox.Full.class, inbox.accept(AMAL, "q-100", "one too many"));
        assertEquals(100, inbox.size("netprog"));
    }

    @Test
    void noteIdCollisionsAreReplacedBeforeTheInsert() {
        Deque<String> ids = new ArrayDeque<>(List.of(
                "n-00000000000a", "n-00000000000a", "not-a-note-id", "n-00000000000b"));
        HostInbox inbox = new HostInbox(100, clock::incrementAndGet, ids::removeFirst);
        assertEquals("n-00000000000a", stored(inbox.accept(AMAL, "q-1", "one")).noteId());
        assertEquals("n-00000000000b", stored(inbox.accept(AMAL, "q-2", "two")).noteId());
        assertEquals(2, inbox.size());
    }

    @Test
    void failsCleanlyIfNoUnusedIdCanBeGenerated() {
        HostInbox inbox = new HostInbox(100, clock::incrementAndGet, () -> "n-00000000000a");
        stored(inbox.accept(AMAL, "q-1", "one"));
        assertThrows(IllegalStateException.class, () -> inbox.accept(AMAL, "q-2", "two"));
        assertEquals(1, inbox.size());
    }

    @Test
    void listShowsSummariesInAcceptanceOrderWithoutText() {
        HostInbox inbox = inbox(100);
        NoteReceipt a = stored(inbox.accept(AMAL, "q-1", MARKER + " ස"));
        NoteReceipt b = stored(inbox.accept(new RoomBinding("s-nimal", "workshop", 1L), "q-1", "workshop"));
        NoteReceipt c = stored(inbox.accept(KASUN, "q-1", "kasun"));

        List<HostInbox.NoteSummary> all = inbox.list();
        assertEquals(List.of(a.noteId(), b.noteId(), c.noteId()), all.stream().map(HostInbox.NoteSummary::noteId).toList());
        assertEquals(NoteProtocol.utf8ByteLength(MARKER + " ස"), all.get(0).textUtf8Bytes());

        List<HostInbox.NoteSummary> netprog = inbox.list("netprog");
        assertEquals(List.of(a.noteId(), c.noteId()), netprog.stream().map(HostInbox.NoteSummary::noteId).toList());
        assertTrue(inbox.list("unknown").isEmpty());
        assertTrue(inbox.list(null).isEmpty());
        assertFalse(all.toString().contains(MARKER));
    }

    @Test
    void readUnknownOrNullIdIsEmpty() {
        HostInbox inbox = inbox(100);
        stored(inbox.accept(AMAL, "q-1", "one"));
        assertTrue(inbox.read("n-ffffffffffff").isEmpty());
        assertTrue(inbox.read("garbage").isEmpty());
        assertTrue(inbox.read(null).isEmpty());
    }

    @Test
    void noteToStringNeverContainsTheText() {
        HostInbox inbox = inbox(100);
        NoteReceipt receipt = stored(inbox.accept(AMAL, "q-1", MARKER));
        String s = inbox.read(receipt.noteId()).orElseThrow().toString();
        assertFalse(s.contains(MARKER), s);
        assertTrue(s.contains("redacted") && s.contains(receipt.noteId()), s);
    }

    @Test
    void aNewInboxIsEmptyLikeAfterARestart() {
        HostInbox before = inbox(100);
        stored(before.accept(AMAL, "q-1", "one"));
        HostInbox afterRestart = inbox(100);
        assertEquals(0, afterRestart.size());
        assertTrue(afterRestart.list().isEmpty());
        // The same key is new to a restarted inbox.
        assertInstanceOf(HostInbox.Stored.class, afterRestart.accept(AMAL, "q-1", "one"));
    }

    @Test
    void rejectsInvalidArguments() {
        HostInbox inbox = inbox(100);
        assertThrows(NullPointerException.class, () -> inbox.accept(null, "q-1", "x"));
        assertThrows(NullPointerException.class, () -> inbox.accept(AMAL, null, "x"));
        assertThrows(NullPointerException.class, () -> inbox.accept(AMAL, "q-1", null));
        assertThrows(IllegalArgumentException.class, () -> inbox.accept(AMAL, "bad id", "x"));
        assertThrows(IllegalArgumentException.class, () -> new HostInbox(0));
        assertEquals(0, inbox.size());
    }

    @Test
    void concurrentSubmissionsWithOverlappingKeysStoreEachKeyOnce() throws Exception {
        HostInbox inbox = new HostInbox(100);
        int threads = 8;
        int perThread = 40;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<List<NoteReceipt>>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                Callable<List<NoteReceipt>> task = () -> {
                    go.await();
                    List<NoteReceipt> receipts = new ArrayList<>();
                    for (int i = 0; i < perThread; i++) {
                        // 40 distinct (session, request) keys over 4 sessions and 2 rooms; every thread
                        // submits all of them, so each key is raced by 8 threads.
                        RoomBinding binding = new RoomBinding("s-" + (i % 4), (i % 2 == 0) ? "netprog" : "revision", 1L);
                        HostInbox.Submission s = inbox.accept(binding, "q-" + i, "text " + i);
                        if (s instanceof HostInbox.Stored stored) {
                            receipts.add(stored.receipt());
                        } else if (s instanceof HostInbox.Duplicate duplicate) {
                            receipts.add(duplicate.receipt());
                        }
                    }
                    return receipts;
                };
                futures.add(pool.submit(task));
            }
            go.countDown();
            Set<String> noteIds = new HashSet<>();
            for (Future<List<NoteReceipt>> f : futures) {
                for (NoteReceipt r : f.get(15, TimeUnit.SECONDS)) {
                    noteIds.add(r.noteId());
                }
            }
            assertEquals(40, inbox.size());
            assertEquals(40, noteIds.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void sixteenThreadsRacingOneKeyCreateExactlyOneNote() throws Exception {
        HostInbox inbox = new HostInbox(100);
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<HostInbox.Submission>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    go.await();
                    return inbox.accept(AMAL, "q-race", "same note");
                }));
            }
            go.countDown();
            int storedCount = 0;
            Set<NoteReceipt> receipts = new HashSet<>();
            for (Future<HostInbox.Submission> f : futures) {
                HostInbox.Submission s = f.get(15, TimeUnit.SECONDS);
                if (s instanceof HostInbox.Stored stored) {
                    storedCount++;
                    receipts.add(stored.receipt());
                } else {
                    receipts.add(assertInstanceOf(HostInbox.Duplicate.class, s).receipt());
                }
            }
            assertEquals(1, storedCount);
            assertEquals(1, receipts.size());
            assertEquals(1, inbox.size());
        } finally {
            pool.shutdownNow();
        }
    }
}
