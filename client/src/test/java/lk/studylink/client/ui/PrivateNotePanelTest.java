package lk.studylink.client.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.swing.SwingUtilities;
import lk.studylink.client.notes.PendingNote;
import lk.studylink.client.notes.PrivateNoteException;
import lk.studylink.client.notes.PrivateNoteException.Kind;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.NoteProtocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Headless tests for {@link PrivateNotePanel}: validation and the UTF-8 counter, background submission,
 * results, retries with the same {@link PendingNote}, room switches (also while a note is in flight),
 * disposal and privacy. Submissions go to a scripted fake on a real background thread.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class PrivateNotePanelTest {

    private static final String MARKER = "PURPLE-ELEPHANT-7731";
    private static final RoomBinding NETPROG = new RoomBinding("s-amal", "netprog", 1L);
    private static final RoomBinding REVISION = new RoomBinding("s-amal", "revision", 2L);

    private ExecutorService executor;
    private PrivateNotePanel panel;
    private ScriptedSubmitter submitter;

    @BeforeEach
    void setUp() throws Exception {
        executor = Executors.newSingleThreadExecutor();
        submitter = new ScriptedSubmitter();
        panel = onEdt(() -> new PrivateNotePanel(2048, executor));
    }

    @AfterEach
    void tearDown() throws Exception {
        onEdt(() -> {
            panel.dispose();
            return null;
        });
        submitter.releaseAll();
        executor.shutdownNow();
    }

    // ---------------------------------------------------------------------------------------------
    // Counter and validation
    // ---------------------------------------------------------------------------------------------

    @Test
    void counterCountsRealUtf8BytesNotJavaCharacters() throws Exception {
        assertEquals("0 / 2048 UTF-8 bytes", type(""));
        assertEquals("3 / 2048 UTF-8 bytes", type("abc"));
        assertEquals("30 / 2048 UTF-8 bytes", type("ස".repeat(10)));           // 10 chars, 3 bytes each
        assertEquals("20 / 2048 UTF-8 bytes", type("😀".repeat(5)));           // 10 Java chars, 4 bytes each
        assertEquals(10, "😀".repeat(5).length(), "sanity: emoji are surrogate pairs");
        assertEquals("9 / 2048 UTF-8 bytes", type("aස😀b"));                  // 1 + 3 + 4 + 1
    }

    @Test
    void sendIsEnabledOnlyForValidTextInARoom() throws Exception {
        type("a valid note");
        assertFalse(onEdt(() -> panel.sendButton().isEnabled()), "no room: Send disabled");
        assertEquals(PrivateNotePanel.NOT_IN_ROOM_HINT, onEdt(panel::hintText));

        attach(NETPROG, "Network Programming");
        assertTrue(onEdt(() -> panel.sendButton().isEnabled()));
        assertTrue(onEdt(panel::headerText).contains("Room: Network Programming"));

        type("   \n ");
        assertFalse(onEdt(() -> panel.sendButton().isEnabled()), "blank text");

        assertEquals("2048 / 2048 UTF-8 bytes", type("ස".repeat(682) + "ab"));
        assertTrue(onEdt(() -> panel.sendButton().isEnabled()), "exactly 2048 bytes is allowed");

        assertEquals("2051 / 2048 UTF-8 bytes", type("ස".repeat(683) + "ab"));
        assertFalse(onEdt(() -> panel.sendButton().isEnabled()), "over the limit");
        assertTrue(onEdt(panel::hintText).contains("the limit is 2048"), onEdt(panel::hintText));

        type("bell\u0007");
        assertFalse(onEdt(() -> panel.sendButton().isEnabled()));
        assertTrue(onEdt(panel::hintText).contains("control characters"), onEdt(panel::hintText));
    }

    // ---------------------------------------------------------------------------------------------
    // Background submission and results
    // ---------------------------------------------------------------------------------------------

    @Test
    void successfulSendRunsOffTheEdtShowsTheReceiptAndClearsTheDraft() throws Exception {
        attach(NETPROG, "Network Programming");
        type("Could you explain question 3?");
        submitter.then(ScriptedSubmitter::receipt);
        clickSend();
        awaitIdle();

        assertEquals(1, submitter.notes.size());
        assertFalse(submitter.onEdt.get(0), "the network call must not run on the EDT");
        assertNotEquals(null, onEdt(panel::lastSubmitThread));
        String result = onEdt(panel::resultText);
        assertTrue(result.startsWith("Delivered to the host from Network Programming · receipt n-0123456789ab"), result);
        assertEquals("", onEdt(() -> panel.textArea().getText()), "a delivered draft is cleared");
        assertNull(onEdt(panel::keptNote));
        assertEquals(PrivateNotePanel.SEND_LABEL, onEdt(() -> panel.sendButton().getText()));
    }

    @Test
    void theEdtStaysResponsiveWhileANoteIsInFlight() throws Exception {
        attach(NETPROG, "Network Programming");
        type("slow host");
        CountDownLatch gate = submitter.thenBlocking(ScriptedSubmitter::receipt);
        clickSend();
        submitter.awaitCalls(1);

        assertTrue(onEdt(panel::isInFlight));
        assertEquals(PrivateNotePanel.SENDING_LABEL, onEdt(() -> panel.sendButton().getText()));
        assertFalse(onEdt(() -> panel.sendButton().isEnabled()));
        long start = System.nanoTime();
        onEdt(() -> panel.textArea().getText());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 500, "the EDT must not be blocked");

        gate.countDown();
        awaitIdle();
        assertTrue(onEdt(panel::resultText).startsWith("Delivered"));
    }

    @Test
    void uncertainOutcomeRetriesTheIdenticalPendingNote() throws Exception {
        attach(NETPROG, "Network Programming");
        type("please answer once");
        submitter.then(note -> uncertain());
        clickSend();
        awaitIdle();

        String result = onEdt(panel::resultText);
        assertTrue(result.startsWith("Uncertain (from Network Programming)"), result);
        assertTrue(result.contains("will not store it twice"), result);
        assertEquals(PrivateNotePanel.RETRY_LABEL, onEdt(() -> panel.sendButton().getText()));
        assertEquals("please answer once", onEdt(() -> panel.textArea().getText()), "the draft is kept");

        submitter.then(ScriptedSubmitter::receipt);
        clickSend();
        awaitIdle();

        assertEquals(2, submitter.notes.size());
        assertSame(submitter.notes.get(0), submitter.notes.get(1), "a retry must resubmit the same PendingNote");
        assertEquals(submitter.notes.get(0).requestId(), submitter.notes.get(1).requestId());
        assertTrue(onEdt(panel::resultText).startsWith("Delivered"));
    }

    @Test
    void notSentButRetryableFailuresKeepTheNoteForRetry() throws Exception {
        attach(NETPROG, "Network Programming");
        for (Kind kind : List.of(Kind.SERVICE_UNAVAILABLE, Kind.HOST_NOT_VERIFIED, Kind.TRUST_STORE_UNAVAILABLE)) {
            type("note for " + kind);
            submitter.then(note -> new PrivateNoteException(kind, null, "Message for " + kind + ".", null, false));
            clickSend();
            awaitIdle();
            assertEquals("Not delivered from Network Programming: Message for " + kind + ".", onEdt(panel::resultText));
            assertEquals(PrivateNotePanel.RETRY_LABEL, onEdt(() -> panel.sendButton().getText()), kind.name());
            assertEquals("note for " + kind, onEdt(() -> panel.textArea().getText()));
        }
    }

    @Test
    void finalRejectionDropsTheNoteButKeepsTheText() throws Exception {
        attach(NETPROG, "Network Programming");
        type("one more note");
        submitter.then(note -> rejected(NoteProtocol.ERR_INBOX_FULL, "The host's private-note inbox for this room is full."));
        clickSend();
        awaitIdle();

        assertEquals("Not delivered from Network Programming: The host's private-note inbox for this room is full.",
                onEdt(panel::resultText));
        assertNull(onEdt(panel::keptNote));
        assertEquals(PrivateNotePanel.SEND_LABEL, onEdt(() -> panel.sendButton().getText()));
        assertEquals("one more note", onEdt(() -> panel.textArea().getText()));

        submitter.then(ScriptedSubmitter::receipt);
        clickSend();
        awaitIdle();
        assertNotEquals(submitter.notes.get(0).requestId(), submitter.notes.get(1).requestId(),
                "after a final rejection, sending again is a new note");
    }

    @Test
    void editingTheTextAfterAFailureMakesTheNextSendANewNote() throws Exception {
        attach(NETPROG, "Network Programming");
        type("first wording");
        submitter.then(note -> uncertain());
        clickSend();
        awaitIdle();

        type("second wording");
        assertEquals(PrivateNotePanel.SEND_LABEL, onEdt(() -> panel.sendButton().getText()));
        assertTrue(onEdt(panel::hintText).contains("sent as a new note"), onEdt(panel::hintText));

        submitter.then(ScriptedSubmitter::receipt);
        clickSend();
        awaitIdle();
        assertNotEquals(submitter.notes.get(0).requestId(), submitter.notes.get(1).requestId());
        assertEquals("second wording", submitter.notes.get(1).text());
    }

    @Test
    void staleBindingFromTheHostNeedsAnExplicitNewSend() throws Exception {
        attach(NETPROG, "Network Programming");
        type("written before a switch");
        submitter.then(note -> rejected(NoteProtocol.ERR_STALE_BINDING,
                "You are no longer in this room, so the host did not accept the note. Send it again from your current room."));
        clickSend();
        awaitIdle();

        assertTrue(onEdt(panel::resultText).contains("Send it again from your current room"));
        assertNull(onEdt(panel::keptNote));
        attach(REVISION, "Exam Revision");
        Thread.sleep(150);
        assertEquals(1, submitter.notes.size(), "nothing is sent until the student clicks Send");

        submitter.then(ScriptedSubmitter::receipt);
        clickSend();
        awaitIdle();
        assertEquals(REVISION, submitter.notes.get(1).binding());
    }

    // ---------------------------------------------------------------------------------------------
    // Room switches
    // ---------------------------------------------------------------------------------------------

    @Test
    void roomSwitchAfterAnUncertainOutcomeWarnsAboutDuplicatesAndNeverAutoSubmits() throws Exception {
        attach(NETPROG, "Network Programming");
        type("maybe delivered");
        submitter.then(note -> uncertain());
        clickSend();
        awaitIdle();

        attach(REVISION, "Exam Revision");
        String result = onEdt(panel::resultText);
        assertTrue(result.contains("The earlier attempt from Network Programming may have reached the host."), result);
        assertTrue(result.contains("Sending from Exam Revision creates a separate note; the host may receive both."), result);
        assertTrue(onEdt(panel::headerText).contains("Room: Exam Revision"));
        assertEquals("maybe delivered", onEdt(() -> panel.textArea().getText()), "the draft is kept");
        assertNull(onEdt(panel::keptNote), "an old-room note can never be retried in the new room");
        assertEquals(PrivateNotePanel.SEND_LABEL, onEdt(() -> panel.sendButton().getText()));
        Thread.sleep(150);
        assertEquals(1, submitter.notes.size(), "nothing is sent automatically");

        submitter.then(ScriptedSubmitter::receipt);
        clickSend();
        awaitIdle();
        PendingNote fromRevision = submitter.notes.get(1);
        assertEquals(REVISION, fromRevision.binding());
        assertNotEquals(submitter.notes.get(0).requestId(), fromRevision.requestId());
    }

    @Test
    void roomSwitchAfterANotSentFailureSaysItWillBeANewNote() throws Exception {
        attach(NETPROG, "Network Programming");
        type("not sent yet");
        submitter.then(note -> new PrivateNoteException(Kind.SERVICE_UNAVAILABLE, null, "Unavailable.", null, false));
        clickSend();
        awaitIdle();

        attach(REVISION, "Exam Revision");
        assertEquals("The earlier note from Network Programming was not delivered. Sending from Exam Revision sends it "
                + "as a new note.", onEdt(panel::resultText));
    }

    @Test
    void successArrivingAfterARoomSwitchOnlyUpdatesTheResultLine() throws Exception {
        attach(NETPROG, "Network Programming");
        type("sent from netprog");
        CountDownLatch gate = submitter.thenBlocking(ScriptedSubmitter::receipt);
        clickSend();
        submitter.awaitCalls(1);

        attach(REVISION, "Exam Revision");
        type("new draft for revision");
        String hintBefore = onEdt(panel::hintText);
        gate.countDown();
        awaitIdle();

        String result = onEdt(panel::resultText);
        assertTrue(result.startsWith("Delivered to the host from Network Programming"), result);
        assertTrue(result.endsWith("Your current draft was not changed."), result);
        assertEquals("new draft for revision", onEdt(() -> panel.textArea().getText()), "the new room's draft is untouched");
        assertTrue(onEdt(panel::headerText).contains("Room: Exam Revision"), "the header stays on the new room");
        assertEquals(hintBefore, onEdt(panel::hintText), "the hint line is not overwritten");
        assertNull(onEdt(panel::keptNote));
        assertEquals(1, submitter.notes.size(), "never resubmitted");
    }

    @Test
    void uncertainResultArrivingAfterARoomSwitchWarnsAndKeepsTheNewDraft() throws Exception {
        attach(NETPROG, "Network Programming");
        type("sent from netprog");
        CountDownLatch gate = submitter.thenBlocking(note -> uncertain());
        clickSend();
        submitter.awaitCalls(1);

        attach(REVISION, "Exam Revision");
        type("draft in revision");
        gate.countDown();
        awaitIdle();

        String result = onEdt(panel::resultText);
        assertTrue(result.startsWith("Uncertain (from Network Programming)"), result);
        assertTrue(result.contains("Sending from Exam Revision creates a separate note; the host may receive both."), result);
        assertEquals("draft in revision", onEdt(() -> panel.textArea().getText()));
        assertNull(onEdt(panel::keptNote), "an old-room note is never kept for retry");
        assertEquals(PrivateNotePanel.SEND_LABEL, onEdt(() -> panel.sendButton().getText()));
        assertTrue(onEdt(() -> panel.sendButton().isEnabled()), "the student may send explicitly from the new room");
        Thread.sleep(150);
        assertEquals(1, submitter.notes.size(), "never resubmitted automatically");
    }

    @Test
    void leavingTheRoomWhileANoteIsInFlightReportsItAndDisablesSend() throws Exception {
        attach(NETPROG, "Network Programming");
        type("leaving soon");
        CountDownLatch gate = submitter.thenBlocking(note -> uncertain());
        clickSend();
        submitter.awaitCalls(1);

        onEdt(() -> {
            panel.detachRoom();
            return null;
        });
        gate.countDown();
        awaitIdle();

        String result = onEdt(panel::resultText);
        assertTrue(result.contains("Sending again after you join a room creates a separate note; the host may receive both."),
                result);
        assertFalse(onEdt(() -> panel.sendButton().isEnabled()));
        assertEquals(PrivateNotePanel.NOT_IN_ROOM_HINT, onEdt(panel::hintText));
        assertEquals("leaving soon", onEdt(() -> panel.textArea().getText()), "the draft is kept");
    }

    @Test
    void detachingKeepsTheDraftAndDisablesSend() throws Exception {
        attach(NETPROG, "Network Programming");
        type("a draft");
        onEdt(() -> {
            panel.detachRoom();
            return null;
        });
        assertFalse(onEdt(panel::isAttached));
        assertTrue(onEdt(panel::headerText).contains("not in a room"));
        assertFalse(onEdt(() -> panel.sendButton().isEnabled()));
        assertEquals("a draft", onEdt(() -> panel.textArea().getText()));
    }

    // ---------------------------------------------------------------------------------------------
    // An earlier uncertain attempt is remembered across retries
    // ---------------------------------------------------------------------------------------------

    @Test
    void aNotSentRetryAfterAnUncertainAttemptKeepsTheWarningThroughARoomSwitch() throws Exception {
        attach(NETPROG, "Network Programming");
        type("first try was uncertain");
        submitter.then(note -> uncertain());
        clickSend();
        awaitIdle();

        submitter.then(note -> new PrivateNoteException(Kind.SERVICE_UNAVAILABLE, null, "Unavailable.", null, false));
        clickSend(); // the retry is definitely not sent, but the first attempt may still have arrived
        awaitIdle();
        assertSame(submitter.notes.get(0), submitter.notes.get(1));
        assertEquals("Not delivered from Network Programming: Unavailable. An earlier attempt may have reached the host. "
                + "The host will not store it twice if you retry.", onEdt(panel::resultText));
        assertEquals(PrivateNotePanel.RETRY_LABEL, onEdt(() -> panel.sendButton().getText()));

        attach(REVISION, "Exam Revision");
        assertEquals("The earlier attempt from Network Programming may have reached the host. Sending from Exam Revision "
                + "creates a separate note; the host may receive both.", onEdt(panel::resultText));
        Thread.sleep(150);
        assertEquals(2, submitter.notes.size(), "nothing is sent automatically");
    }

    @Test
    void aDefiniteHostAnswerToAnIdenticalRetryClearsTheUncertainty() throws Exception {
        attach(NETPROG, "Network Programming");
        type("first try was uncertain");
        submitter.then(note -> uncertain());
        clickSend();
        awaitIdle();

        submitter.then(note -> rejected(NoteProtocol.ERR_INBOX_FULL, "Full."));
        clickSend(); // a stored first attempt would have produced the original receipt instead
        awaitIdle();
        assertEquals("Not delivered from Network Programming: Full.", onEdt(panel::resultText));
        assertNull(onEdt(panel::keptNote));
    }

    @Test
    void staleBindingOnARetryAfterAnUncertainAttemptStillWarnsAboutDuplicates() throws Exception {
        attach(NETPROG, "Network Programming");
        type("first try was uncertain");
        submitter.then(note -> uncertain());
        clickSend();
        awaitIdle();

        submitter.then(note -> rejected(NoteProtocol.ERR_STALE_BINDING, "You are no longer in this room."));
        clickSend(); // membership is checked before duplicates, so this says nothing about the first attempt
        awaitIdle();
        assertEquals("Not delivered from Network Programming: You are no longer in this room. An earlier attempt may "
                + "have reached the host. Sending it again creates a separate note; the host may receive both.",
                onEdt(panel::resultText));
        assertNull(onEdt(panel::keptNote));
    }

    @Test
    void aRetryInFlightDuringARoomSwitchThatFailsDefinitelyStillWarnsAboutTheEarlierAttempt() throws Exception {
        attach(NETPROG, "Network Programming");
        type("first try was uncertain");
        submitter.then(note -> uncertain());
        clickSend();
        awaitIdle();

        CountDownLatch gate = submitter.thenBlocking(
                note -> new PrivateNoteException(Kind.SERVICE_UNAVAILABLE, null, "Unavailable.", null, false));
        clickSend();
        submitter.awaitCalls(2);
        attach(REVISION, "Exam Revision");
        type("new draft");
        gate.countDown();
        awaitIdle();

        assertEquals("Not delivered from Network Programming: Unavailable. An earlier attempt may have reached the host. "
                + "Sending from Exam Revision creates a separate note; the host may receive both.", onEdt(panel::resultText));
        assertEquals("new draft", onEdt(() -> panel.textArea().getText()));
        assertTrue(onEdt(panel::headerText).endsWith("Room: Exam Revision"));
        assertEquals(PrivateNotePanel.SEND_LABEL, onEdt(() -> panel.sendButton().getText()));
        assertEquals(2, submitter.notes.size());
    }

    // ---------------------------------------------------------------------------------------------
    // Disposal
    // ---------------------------------------------------------------------------------------------

    @Test
    void lateResultsAfterDisposeNeverTouchTheUi() throws Exception {
        attach(NETPROG, "Network Programming");
        type("in flight at shutdown");
        CountDownLatch gate = submitter.thenBlocking(ScriptedSubmitter::receipt);
        clickSend();
        submitter.awaitCalls(1);

        onEdt(() -> {
            panel.dispose();
            panel.dispose(); // idempotent
            return null;
        });
        assertTrue(executor.isShutdown(), "dispose shuts the executor down");
        gate.countDown();         // the (uninterruptible) call finishes anyway
        submitter.awaitReturns(1);
        Thread.sleep(200);         // give a late invokeLater the chance to run

        assertEquals("", onEdt(panel::resultText), "a late result must not update the UI");
        assertEquals("in flight at shutdown", onEdt(() -> panel.textArea().getText()));
        assertTrue(onEdt(panel::isDisposed));

        onEdt(() -> {
            panel.attachRoom(note -> { throw new AssertionError("disposed"); }, REVISION, "Exam Revision", 2048);
            panel.sendButton().doClick();
            return null;
        });
        assertFalse(onEdt(() -> panel.sendButton().isEnabled()));
        assertEquals(1, submitter.notes.size());
    }

    // ---------------------------------------------------------------------------------------------
    // Privacy
    // ---------------------------------------------------------------------------------------------

    @Test
    void noteTextNeverAppearsInLabelsOrLogs() throws Exception {
        Logger logger = Logger.getLogger("lk.studylink.client");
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
            attach(NETPROG, "Network Programming");
            for (Function<PendingNote, Object> outcome : List.<Function<PendingNote, Object>>of(
                    note -> uncertain(),
                    note -> rejected(NoteProtocol.ERR_INBOX_FULL, "Full."),
                    note -> new PrivateNoteException(Kind.HOST_NOT_VERIFIED, null, "Not verified.", null, false),
                    ScriptedSubmitter::receipt)) {
                type(MARKER + " secret " + submitter.notes.size());
                submitter.then(outcome);
                clickSend();
                awaitIdle();
                for (String label : List.of(onEdt(panel::resultText), onEdt(panel::headerText), onEdt(panel::hintText),
                        onEdt(panel::counterText), onEdt(() -> panel.sendButton().getText()))) {
                    assertFalse(label.contains(MARKER), () -> "a label leaked the note text: " + label);
                }
            }
            attach(REVISION, "Exam Revision");
            assertFalse(onEdt(panel::resultText).contains(MARKER));
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previous);
        }
        for (LogRecord record : records) {
            assertFalse(String.valueOf(record.getMessage()).contains(MARKER), "a log record leaked the note text");
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private void attach(RoomBinding binding, String title) throws Exception {
        onEdt(() -> {
            panel.attachRoom(submitter, binding, title, 2048);
            return null;
        });
    }

    /** Replaces the draft and returns the counter text. */
    private String type(String text) throws Exception {
        return onEdt(() -> {
            panel.textArea().setText(text);
            return panel.counterText();
        });
    }

    private void clickSend() throws Exception {
        onEdt(() -> {
            panel.sendButton().doClick();
            return null;
        });
    }

    private void awaitIdle() throws Exception {
        waitUntil(() -> {
            try {
                return !onEdt(panel::isInFlight);
            } catch (Exception e) {
                return false;
            }
        });
        onEdt(() -> null); // flush any pending EDT work
    }

    private static PrivateNoteException uncertain() {
        return new PrivateNoteException(Kind.NO_RESPONSE, null,
                "The host closed the connection without answering. The note may or may not have been received; "
                        + "retrying is safe.", null, true);
    }

    private static PrivateNoteException rejected(String code, String message) {
        return new PrivateNoteException(Kind.SERVER_REJECTED, code, message, null, false);
    }

    private static <T> T onEdt(Callable<T> action) throws Exception {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> {
            try {
                result.set(action.call());
            } catch (Exception e) {
                failure.set(e);
            }
        });
        if (failure.get() != null) {
            throw failure.get();
        }
        return result.get();
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("condition not met in time");
    }

    /** A fake submitter with scripted outcomes; optionally holds a call until its gate opens. */
    private static final class ScriptedSubmitter implements PrivateNotePanel.NoteSubmitter {
        final List<PendingNote> notes = new CopyOnWriteArrayList<>();
        final List<Boolean> onEdt = new CopyOnWriteArrayList<>();
        private final Deque<Function<PendingNote, Object>> outcomes = new ArrayDeque<>();
        private final Deque<CountDownLatch> gates = new ArrayDeque<>();
        private final List<CountDownLatch> allGates = new CopyOnWriteArrayList<>();
        private final java.util.concurrent.atomic.AtomicInteger returns = new java.util.concurrent.atomic.AtomicInteger();

        static NoteReceipt receipt(PendingNote note) {
            return new NoteReceipt("n-0123456789ab", note.requestId(), note.binding().roomId(), System.currentTimeMillis());
        }

        synchronized void then(Function<PendingNote, Object> outcome) {
            outcomes.add(outcome);
            gates.add(new CountDownLatch(0));
        }

        synchronized CountDownLatch thenBlocking(Function<PendingNote, Object> outcome) {
            CountDownLatch gate = new CountDownLatch(1);
            outcomes.add(outcome);
            gates.add(gate);
            allGates.add(gate);
            return gate;
        }

        void releaseAll() {
            allGates.forEach(CountDownLatch::countDown);
        }

        void awaitCalls(int count) throws InterruptedException {
            waitUntil(() -> notes.size() >= count);
        }

        void awaitReturns(int count) throws InterruptedException {
            waitUntil(() -> returns.get() >= count);
        }

        @Override
        public NoteReceipt submit(PendingNote note) throws PrivateNoteException {
            Function<PendingNote, Object> outcome;
            CountDownLatch gate;
            synchronized (this) {
                outcome = outcomes.poll();
                gate = gates.poll();
            }
            notes.add(note);
            onEdt.add(SwingUtilities.isEventDispatchThread());
            try {
                awaitIgnoringInterrupts(gate); // like a blocking socket read that ignores interrupts
                Object result = outcome == null ? new AssertionError("unexpected submission") : outcome.apply(note);
                if (result instanceof PrivateNoteException e) {
                    throw e;
                }
                if (result instanceof Error e) {
                    throw e;
                }
                return (NoteReceipt) result;
            } finally {
                returns.incrementAndGet();
            }
        }

        private static void awaitIgnoringInterrupts(CountDownLatch gate) {
            if (gate == null) {
                return;
            }
            boolean interrupted = false;
            while (true) {
                try {
                    if (gate.await(20, TimeUnit.SECONDS)) {
                        break;
                    }
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
