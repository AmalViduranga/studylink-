package lk.studylink.server.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOError;
import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.model.RoomDefinition;
import lk.studylink.shared.protocol.NoteProtocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The host inbox console: startup policy (notes unavailable, no verified terminal, {@code isTerminal}
 * rules), the daemon command loop with a fake terminal, and an end-to-end run against the real TLS 1.3
 * private-note service. Note text must reach only the terminal's writer.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class HostInboxConsoleTest {

    private static final String MARKER = "COBALT-PELICAN-5817";
    private static final List<RoomDefinition> ROOMS = RoomDefinition.defaultRooms();

    @TempDir
    Path tempDir;

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
    private final PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);
    private final List<HostInboxConsole.Startup> startups = new CopyOnWriteArrayList<>();
    private final List<FakeTerminal> terminals = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() throws InterruptedException {
        startups.forEach(HostInboxConsole.Startup::close);
        terminals.forEach(FakeTerminal::endInput);
        for (HostInboxConsole.Startup startup : startups) {
            Optional<HostInboxConsole> console = startup.console();
            if (console.isPresent()) {
                assertTrue(console.get().awaitStopped(10, TimeUnit.SECONDS), "console thread did not stop");
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Startup policy
    // ---------------------------------------------------------------------------------------------

    @Test
    void unavailableNotesMeanNoConsoleAndTheTerminalIsNeverTouched() {
        HostInboxConsole.Startup startup = track(HostInboxConsole.prepare(Optional.empty(), ROOMS, ZoneOffset.UTC,
                () -> {
                    throw new AssertionError("the terminal must not be checked when notes are unavailable");
                }));
        assertEquals(HostInboxConsole.Startup.Status.NOTES_UNAVAILABLE, startup.status());
        assertTrue(startup.console().isEmpty());
        startup.announceAndStart(out, err);
        assertEquals("[studylink-server] Host inbox console not started: private notes are unavailable."
                + System.lineSeparator(), out());
        assertEquals("", err());
        assertFalse(consoleThreadAlive());
    }

    @Test
    void noVerifiedTerminalDisablesTheConsoleWithAWarningOnStderr() {
        HostInboxConsole.Startup startup = track(HostInboxConsole.prepare(Optional.of(new HostInbox(100)), ROOMS,
                ZoneOffset.UTC, () -> HostInboxConsole.TerminalLookup.none(HostInboxConsole.NOT_A_TERMINAL)));
        assertEquals(HostInboxConsole.Startup.Status.NO_TERMINAL, startup.status());
        startup.announceAndStart(out, err);
        assertEquals("", out());
        assertEquals("[studylink-server] WARNING: host inbox console disabled: standard input or output is not an "
                + "interactive terminal (redirected or piped). Private notes are still accepted; run the server in a "
                + "terminal window without redirection to read them." + System.lineSeparator(), err());
        assertFalse(consoleThreadAlive());
    }

    @Test
    void aTerminalCheckThatFailsDisablesTheConsole() {
        HostInboxConsole.Startup startup = track(HostInboxConsole.prepare(Optional.of(new HostInbox(100)), ROOMS,
                ZoneOffset.UTC, () -> {
                    throw new SecurityException("isTerminal lookup refused");
                }));
        assertEquals(HostInboxConsole.Startup.Status.NO_TERMINAL, startup.status());
        assertEquals("the terminal could not be checked (SecurityException)", startup.reason().orElseThrow());
    }

    @Test
    void notRequestedReportsNothing() {
        HostInboxConsole.Startup startup = HostInboxConsole.Startup.notRequested();
        startup.announceAndStart(out, err);
        startup.close();
        assertEquals("", out());
        assertEquals("", err());
    }

    @Test
    void theSystemConsoleUnderTheTestRunnerIsNotAVerifiedTerminal() {
        // Maven Surefire and IDE runners give the test JVM piped standard input and output.
        assumeTrue(System.console() == null || HostInboxConsole.isTerminalMethod().isPresent(),
                "this test assumes a non-interactive test JVM");
        HostInboxConsole.TerminalLookup lookup = HostInboxConsole.systemTerminal();
        assertNull(lookup.terminal(), "a redirected or piped JVM must never get the console");
        assertEquals(HostInboxConsole.NOT_A_TERMINAL, lookup.unavailableReason());

        HostInboxConsole.Startup startup = track(HostInboxConsole.prepareForServer(Optional.of(new HostInbox(100)),
                StudyLinkConfig.srsDefaults()));
        assertEquals(HostInboxConsole.Startup.Status.NO_TERMINAL, startup.status());
        startup.announceAndStart(out, err);
        assertFalse(consoleThreadAlive(), "no reader thread, so standard input is never read");
    }

    @Test
    void isTerminalExistsExactlyOnJava22AndLater() {
        assertEquals(Runtime.version().feature() >= 22, HostInboxConsole.isTerminalMethod().isPresent());
    }

    @Test
    void isTerminalRulesDisableTheConsoleUnlessItAnswersTrue() throws Exception {
        Method yes = TerminalYes.class.getMethod("isTerminal");
        Method no = TerminalNo.class.getMethod("isTerminal");
        Method fails = TerminalFails.class.getMethod("isTerminal");
        Method notBoolean = TerminalNotBoolean.class.getMethod("isTerminal");

        assertEquals(Optional.empty(), HostInboxConsole.whyNotInteractive(Optional.empty(), new Object()),
                "Java 21: a non-null System.console() is a terminal");
        assertEquals(Optional.empty(), HostInboxConsole.whyNotInteractive(Optional.of(yes), new TerminalYes()));
        assertEquals(Optional.of(HostInboxConsole.NOT_A_TERMINAL),
                HostInboxConsole.whyNotInteractive(Optional.of(no), new TerminalNo()));
        assertEquals(Optional.of(HostInboxConsole.NOT_A_TERMINAL),
                HostInboxConsole.whyNotInteractive(Optional.of(notBoolean), new TerminalNotBoolean()));
        assertEquals(Optional.of("the terminal could not be verified (InvocationTargetException)"),
                HostInboxConsole.whyNotInteractive(Optional.of(fails), new TerminalFails()));
        assertEquals(Optional.of("the terminal could not be verified (IllegalArgumentException)"),
                HostInboxConsole.whyNotInteractive(Optional.of(yes), new Object()), "wrong receiver");
        assertEquals(Optional.of(HostInboxConsole.NOT_A_TERMINAL),
                HostInboxConsole.whyNotInteractive(Optional.of(yes), null));
    }

    // ---------------------------------------------------------------------------------------------
    // Command loop
    // ---------------------------------------------------------------------------------------------

    @Test
    void runsCommandsInOrderFlushesEachReplyAndStopsAtEndOfInput() throws Exception {
        HostInbox inbox = new HostInbox(100);
        RoomBinding amal = new RoomBinding("s-11111111-aaaa-4bbb-8ccc-0000000000a1", "netprog", 1L);
        String noteId = ((HostInbox.Stored) inbox.accept(amal, "q-amal-1", MARKER + " ස 😀")).receipt().noteId();
        FakeTerminal terminal = terminal(StandardCharsets.UTF_8);
        HostInboxConsole.Startup startup = track(HostInboxConsole.prepare(Optional.of(inbox), ROOMS, ZoneOffset.UTC,
                () -> HostInboxConsole.TerminalLookup.found(terminal)));
        assertEquals(HostInboxConsole.Startup.Status.READY, startup.status());
        assertEquals(0, terminal.prompts.size(), "nothing is read before the status line is printed");

        startup.announceAndStart(out, err);
        assertEquals("[studylink-server] Host inbox console ready: type 'help', 'list' or 'read <noteId>'. Note text "
                + "appears only on this terminal." + System.lineSeparator(), out());

        waitUntil(() -> terminal.prompts.size() == 1, "first prompt");
        Thread reader = consoleThread();
        assertTrue(reader.isDaemon(), "a reader blocked on input must never keep the JVM alive");

        terminal.type("help");
        terminal.type("list");
        terminal.type("read " + noteId);
        terminal.endInput();
        assertTrue(startup.console().orElseThrow().awaitStopped(10, TimeUnit.SECONDS));

        assertEquals(List.of("inbox> ", "inbox> ", "inbox> ", "inbox> "), terminal.prompts);
        // What had reached the terminal (past the BufferedWriter) when each later prompt was shown:
        assertTrue(terminal.visibleAtPrompt.get(1).contains("Host inbox commands"), "help flushed before the next prompt");
        assertTrue(terminal.visibleAtPrompt.get(2).contains(noteId), "list flushed before the next prompt");
        assertFalse(terminal.visibleAtPrompt.get(2).contains(MARKER), "list never shows the text");
        assertTrue(terminal.visibleAtPrompt.get(3).contains("  | " + MARKER + " ස 😀"), "read flushed");
        String screen = terminal.screen();
        assertTrue(screen.endsWith(HostInboxConsole.END_OF_INPUT_MESSAGE + System.lineSeparator()), screen);
        assertFalse(screen.contains(amal.sessionId()) || screen.contains("q-amal-1"));
        assertFalse(out().contains(MARKER) || err().contains(MARKER), "note text only on the terminal");
    }

    @Test
    void closingWhileTheReaderIsBlockedNeverWaitsAndIgnoresTheNextLine() throws Exception {
        HostInbox inbox = new HostInbox(100);
        String noteId = ((HostInbox.Stored) inbox.accept(new RoomBinding("s-a", "netprog", 1L), "q-1", MARKER))
                .receipt().noteId();
        FakeTerminal terminal = terminal(StandardCharsets.UTF_8);
        HostInboxConsole.Startup startup = track(HostInboxConsole.prepare(Optional.of(inbox), ROOMS, ZoneOffset.UTC,
                () -> HostInboxConsole.TerminalLookup.found(terminal)));
        startup.announceAndStart(out, err);
        waitUntil(() -> terminal.prompts.size() == 1, "blocked waiting for input");

        long start = System.nanoTime();
        startup.close();
        startup.close(); // idempotent
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 500, "close must never block");
        assertTrue(consoleThread().isAlive() && consoleThread().isDaemon(),
                "the blocked reader stays a daemon thread, so it cannot prevent JVM shutdown");

        terminal.type("read " + noteId); // typed after close: never executed
        assertTrue(startup.console().orElseThrow().awaitStopped(10, TimeUnit.SECONDS));
        assertTrue(startup.console().orElseThrow().isClosed());
        assertFalse(terminal.screen().contains(MARKER), "a line read after close is ignored");
        assertEquals(1, terminal.prompts.size());
    }

    @Test
    void aReadErrorEndsTheConsoleWithoutAStackTrace() throws Exception {
        FakeTerminal terminal = terminal(StandardCharsets.UTF_8);
        HostInboxConsole.Startup startup = track(HostInboxConsole.prepare(Optional.of(new HostInbox(100)), ROOMS,
                ZoneOffset.UTC, () -> HostInboxConsole.TerminalLookup.found(terminal)));
        startup.announceAndStart(out, err);
        terminal.failNextRead();
        assertTrue(startup.console().orElseThrow().awaitStopped(10, TimeUnit.SECONDS));
        String screen = terminal.screen();
        assertEquals("Host inbox console stopped (IOError while reading input). The server keeps running."
                + System.lineSeparator(), screen);
        assertEquals("", err());
    }

    // ---------------------------------------------------------------------------------------------
    // End to end with the real TLS 1.3 service
    // ---------------------------------------------------------------------------------------------

    @Test
    void aNoteSentOverTlsIsListedWithoutTextAndReadOnlyOnTheTerminal() throws Exception {
        TestTlsMaterial.Identity host = TestTlsMaterial.create(tempDir.resolve("tls"), "console",
                TestTlsMaterial.SAN_LOOPBACK);
        StudyLinkConfig config = TestTlsMaterial.configWithStore(host.keyStore());
        RoomSessionRegistry registry = new RoomSessionRegistry(config);
        Function<String, String> env = name -> ServerTlsContexts.KEYSTORE_PASSWORD_ENV.equals(name)
                ? host.keyStorePassword() : null;

        Logger logger = Logger.getLogger("lk.studylink.server.notes");
        Level previous = logger.getLevel();
        List<String> logs = new CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                logs.add(String.valueOf(record.getMessage()));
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
        try (PrivateNoteService service = PrivateNoteService.start("127.0.0.1", 0, config, registry, env)) {
            String sessionId = registry.registerSession("Amal").sessionId();
            RoomBinding binding = registry.joinRoom(sessionId, "revision");
            String text = "Private question " + MARKER + " ස 😀";
            NoteReceipt receipt = NoteProtocol.parseReceiptResponse(TestTlsMaterial.submit(host.clientContext(),
                    service.boundPort(), NoteProtocol.buildPrivateNoteRequest(binding, "q-console-1", text, 2048)),
                    "q-console-1");

            FakeTerminal terminal = terminal(StandardCharsets.UTF_8);
            HostInboxConsole.Startup startup = track(HostInboxConsole.prepare(service.inbox(), config.rooms(),
                    ZoneOffset.UTC, () -> HostInboxConsole.TerminalLookup.found(terminal)));
            startup.announceAndStart(out, err);
            terminal.type("list");
            terminal.type("read " + receipt.noteId());
            terminal.endInput();
            assertTrue(startup.console().orElseThrow().awaitStopped(10, TimeUnit.SECONDS));

            String screen = terminal.screen();
            String listPart = screen.substring(0, screen.indexOf("Note " + receipt.noteId() + " from"));
            assertTrue(listPart.contains(receipt.noteId()) && listPart.contains("revision")
                    && listPart.contains("Sender 1"), listPart);
            assertFalse(listPart.contains(MARKER), "list never shows the text");
            assertTrue(screen.contains("  | " + text), screen);
            assertFalse(screen.contains(sessionId) || screen.contains("Amal") || screen.contains("q-console-1"),
                    "no session ID, display name or request ID on the terminal");

            assertTrue(logs.stream().anyMatch(l -> l.contains(receipt.noteId())), "the server logs metadata: " + logs);
            assertTrue(logs.stream().noneMatch(l -> l.contains(MARKER)), "never the text: " + logs);
            assertTrue(logs.stream().noneMatch(l -> l.contains(sessionId)), "never the session ID: " + logs);
            assertFalse(out().contains(MARKER) || err().contains(MARKER));
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previous);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private HostInboxConsole.Startup track(HostInboxConsole.Startup startup) {
        startups.add(startup);
        return startup;
    }

    private FakeTerminal terminal(Charset charset) {
        FakeTerminal terminal = new FakeTerminal(charset);
        terminals.add(terminal);
        return terminal;
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    private static Thread consoleThread() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> HostInboxConsole.THREAD_NAME.equals(t.getName()) && t.isAlive())
                .findFirst().orElseThrow(() -> new AssertionError("no console thread"));
    }

    private static boolean consoleThreadAlive() {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> HostInboxConsole.THREAD_NAME.equals(t.getName()) && t.isAlive());
    }

    private static void waitUntil(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("not reached: " + what);
            }
            Thread.sleep(10);
        }
    }

    /** A fake interactive terminal whose writer is buffered, so only flushed output is visible. */
    private static final class FakeTerminal implements HostInboxConsole.Terminal {
        private static final String END = "\u0000end-of-input";
        private static final String FAIL = "\u0000fail";

        final List<String> prompts = new CopyOnWriteArrayList<>();
        final List<String> visibleAtPrompt = new CopyOnWriteArrayList<>();
        private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        private final StringWriter sink = new StringWriter();
        private final PrintWriter writer = new PrintWriter(new BufferedWriter(sink, 64 * 1024));
        private final Charset charset;

        FakeTerminal(Charset charset) {
            this.charset = charset;
        }

        void type(String line) {
            lines.add(line);
        }

        void endInput() {
            lines.add(END);
        }

        void failNextRead() {
            lines.add(FAIL);
        }

        String screen() {
            return sink.toString(); // StringWriter is backed by a synchronized StringBuffer
        }

        @Override
        public String readLine(String prompt) {
            visibleAtPrompt.add(screen());
            prompts.add(prompt);
            try {
                String line = lines.take();
                if (END.equals(line)) {
                    return null;
                }
                if (FAIL.equals(line)) {
                    throw new IOError(new IOException("terminal read failed"));
                }
                return line;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }

        @Override
        public PrintWriter writer() {
            return writer;
        }

        @Override
        public Charset charset() {
            return charset;
        }
    }

    public static final class TerminalYes {
        public boolean isTerminal() {
            return true;
        }
    }

    public static final class TerminalNo {
        public boolean isTerminal() {
            return false;
        }
    }

    public static final class TerminalFails {
        public boolean isTerminal() {
            throw new IllegalStateException("cannot tell");
        }
    }

    public static final class TerminalNotBoolean {
        public String isTerminal() {
            return "yes";
        }
    }
}
