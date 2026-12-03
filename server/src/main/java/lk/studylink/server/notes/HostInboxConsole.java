package lk.studylink.server.notes;

import java.io.Console;
import java.io.IOError;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.RoomDefinition;

/**
 * Member 4's local host inbox console (SRS §5.4, F12, Q05; protocol.md §3.5.9): the host operator types
 * {@code help}, {@code list}, {@code list <roomId>} or {@code read <noteId>} at the server's own terminal.
 * The commands are implemented by {@link HostInboxCommands}.
 *
 * <h2>Only on a verified interactive terminal</h2>
 * The console runs only if {@link System#console()} is not {@code null} (on Java 21: neither standard input
 * nor standard output is redirected or piped; it is also {@code null} under {@code javaw}, IDE run windows
 * and test runners) <em>and</em>, where {@code Console.isTerminal()} exists (Java 22 and later, where
 * {@code System.console()} may be non-null even when redirected), that method, called through reflection,
 * returns {@code true}. If it returns anything else or cannot be called, the console is disabled.
 *
 * <h2>Where text goes</h2>
 * Commands are read only with {@link Console#readLine}, never from a pipe, file, socket or environment
 * variable, so piped input never runs a command. Every reply, including note text, is written only to
 * that verified console's {@link Console#writer()} and flushed after each command: never to
 * {@code System.out}, {@code System.err}, a logger or the streams given to {@code ServerMain.run}. This
 * class logs nothing, and exception messages are never printed (only the exception class).
 *
 * <h2>Lifecycle</h2>
 * One daemon thread ({@value #THREAD_NAME}) reads commands. End of input (Ctrl+Z / Ctrl+D) stops the
 * console and the server keeps running. {@link #close()} only marks the console closed: a thread blocked
 * in {@code readLine} stays blocked, ignores whatever it reads next, and never prevents JVM shutdown or
 * affects other services. The console only reads the inbox; notes are accepted whether or not it runs.
 */
public final class HostInboxConsole implements AutoCloseable {

    static final String THREAD_NAME = "studylink-host-console";
    static final String PROMPT = "inbox> ";
    static final String NOT_A_TERMINAL = "standard input or output is not an interactive terminal (redirected or piped)";
    static final String END_OF_INPUT_MESSAGE =
            "Host inbox console closed (end of input). The server keeps running; press Ctrl+C to stop it.";

    /** The interactive terminal: the only source of commands and the only place replies are written. */
    interface Terminal {
        /** One line without its line terminator, or {@code null} at end of input. */
        String readLine(String prompt);

        PrintWriter writer();

        Charset charset();
    }

    /** A verified terminal, or why there is none. */
    record TerminalLookup(Terminal terminal, String unavailableReason) {
        static TerminalLookup found(Terminal terminal) {
            return new TerminalLookup(Objects.requireNonNull(terminal, "terminal must not be null"), null);
        }

        static TerminalLookup none(String reason) {
            return new TerminalLookup(null, Objects.requireNonNull(reason, "reason must not be null"));
        }
    }

    private final HostInboxCommands commands;
    private final Terminal terminal;
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final CountDownLatch stopped = new CountDownLatch(1);

    HostInboxConsole(HostInboxCommands commands, Terminal terminal) {
        this.commands = Objects.requireNonNull(commands, "commands must not be null");
        this.terminal = Objects.requireNonNull(terminal, "terminal must not be null");
    }

    // ---------------------------------------------------------------------------------------------
    // Startup (ServerMain)
    // ---------------------------------------------------------------------------------------------

    /**
     * Prepares the console for a real server launch: not started if private notes are unavailable, disabled
     * if the system console is not a verified interactive terminal. Never throws.
     *
     * @param inbox the running private-note service's inbox ({@code PrivateNoteService.inbox()})
     */
    public static Startup prepareForServer(Optional<HostInbox> inbox, StudyLinkConfig config) {
        Objects.requireNonNull(config, "config must not be null");
        return prepare(inbox, config.rooms(), ZoneId.systemDefault(), HostInboxConsole::systemTerminal);
    }

    /** As {@link #prepareForServer}, with an explicit terminal lookup and time zone (tests). */
    static Startup prepare(Optional<HostInbox> inbox, List<RoomDefinition> rooms, ZoneId zone,
                           Supplier<TerminalLookup> terminalLookup) {
        Objects.requireNonNull(inbox, "inbox must not be null");
        if (inbox.isEmpty()) {
            return new Startup(Startup.Status.NOTES_UNAVAILABLE, null, null);
        }
        TerminalLookup lookup;
        try {
            lookup = terminalLookup.get();
        } catch (RuntimeException e) {
            lookup = TerminalLookup.none("the terminal could not be checked (" + e.getClass().getSimpleName() + ")");
        }
        if (lookup.terminal() == null) {
            return new Startup(Startup.Status.NO_TERMINAL, lookup.unavailableReason(), null);
        }
        HostInboxCommands commands = new HostInboxCommands(inbox.get(), rooms, zone, lookup.terminal().charset());
        return new Startup(Startup.Status.READY, null, new HostInboxConsole(commands, lookup.terminal()));
    }

    /** The system console, if it is a verified interactive terminal. */
    static TerminalLookup systemTerminal() {
        Console console = System.console();
        if (console == null) {
            return TerminalLookup.none(NOT_A_TERMINAL);
        }
        Optional<String> notInteractive = whyNotInteractive(isTerminalMethod(), console);
        if (notInteractive.isPresent()) {
            return TerminalLookup.none(notInteractive.get());
        }
        return TerminalLookup.found(new Terminal() {
            @Override
            public String readLine(String prompt) {
                return console.readLine("%s", prompt);
            }

            @Override
            public PrintWriter writer() {
                return console.writer();
            }

            @Override
            public Charset charset() {
                return console.charset();
            }
        });
    }

    /**
     * {@code Console.isTerminal()} if this Java version has it (22 and later); empty on Java 21. Any other
     * failure to look it up (such as a {@code SecurityException}) propagates, and {@link #prepare} then
     * disables the console rather than assuming it is interactive.
     */
    static Optional<Method> isTerminalMethod() {
        try {
            return Optional.of(Console.class.getMethod("isTerminal"));
        } catch (NoSuchMethodException e) {
            return Optional.empty();
        }
    }

    /**
     * Why a non-null console is not usable, given its {@code isTerminal} method if any: empty if there is
     * no such method (Java 21) or it returned {@code true}; otherwise a reason. A method that returns
     * {@code false} or a non-boolean, or that cannot be called, disables the console.
     */
    static Optional<String> whyNotInteractive(Optional<Method> isTerminal, Object console) {
        Objects.requireNonNull(isTerminal, "isTerminal must not be null");
        if (console == null) {
            return Optional.of(NOT_A_TERMINAL);
        }
        if (isTerminal.isEmpty()) {
            return Optional.empty();
        }
        try {
            Object result = isTerminal.get().invoke(console);
            return Boolean.TRUE.equals(result) ? Optional.empty() : Optional.of(NOT_A_TERMINAL);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return Optional.of("the terminal could not be verified (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** What ServerMain reports after its banner, and the console to close on shutdown. */
    public static final class Startup implements AutoCloseable {

        enum Status { READY, NO_TERMINAL, NOTES_UNAVAILABLE, NOT_REQUESTED }

        private static final Startup NOT_REQUESTED = new Startup(Status.NOT_REQUESTED, null, null);

        private final Status status;
        private final String reason;
        private final HostInboxConsole console;

        private Startup(Status status, String reason, HostInboxConsole console) {
            this.status = status;
            this.reason = reason;
            this.console = console;
        }

        /** No console (in-process launches and tests); reports nothing. */
        public static Startup notRequested() {
            return NOT_REQUESTED;
        }

        /**
         * Prints one status line (metadata only) and then, if the console is ready, starts reading commands,
         * so the first prompt follows the line.
         */
        public void announceAndStart(PrintStream out, PrintStream err) {
            Objects.requireNonNull(out, "out must not be null");
            Objects.requireNonNull(err, "err must not be null");
            switch (status) {
                case READY -> {
                    out.println("[studylink-server] Host inbox console ready: type 'help', 'list' or 'read <noteId>'."
                            + " Note text appears only on this terminal.");
                    out.flush();
                    console.start();
                }
                case NO_TERMINAL -> {
                    err.println("[studylink-server] WARNING: host inbox console disabled: " + reason
                            + ". Private notes are still accepted; run the server in a terminal window without"
                            + " redirection to read them.");
                    err.flush();
                }
                case NOTES_UNAVAILABLE -> {
                    out.println("[studylink-server] Host inbox console not started: private notes are unavailable.");
                    out.flush();
                }
                case NOT_REQUESTED -> {
                    // nothing to report
                }
            }
        }

        Status status() {
            return status;
        }

        Optional<String> reason() {
            return Optional.ofNullable(reason);
        }

        Optional<HostInboxConsole> console() {
            return Optional.ofNullable(console);
        }

        /** Closes the console, if any. Never blocks. */
        @Override
        public void close() {
            if (console != null) {
                console.close();
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Command loop
    // ---------------------------------------------------------------------------------------------

    /** Starts the daemon reader thread once; does nothing after {@link #close()}. */
    void start() {
        if (closed.get() || !started.compareAndSet(false, true)) {
            return;
        }
        Thread reader = new Thread(this::runLoop, THREAD_NAME);
        reader.setDaemon(true); // a thread blocked in readLine never keeps the JVM alive
        reader.start();
    }

    /** Marks the console closed; lines read afterwards are ignored. Never blocks; idempotent. */
    @Override
    public void close() {
        closed.set(true);
        if (!started.get()) {
            stopped.countDown();
        }
    }

    private void runLoop() {
        PrintWriter out = terminal.writer();
        try {
            while (!closed.get()) {
                String line;
                try {
                    line = terminal.readLine(PROMPT);
                } catch (IOError | RuntimeException e) {
                    if (!closed.get()) {
                        out.println("Host inbox console stopped (" + e.getClass().getSimpleName()
                                + " while reading input). The server keeps running.");
                        out.flush();
                    }
                    return;
                }
                if (closed.get()) {
                    return; // closed while waiting: ignore what was typed
                }
                if (line == null) {
                    out.println(END_OF_INPUT_MESSAGE);
                    out.flush();
                    return;
                }
                try {
                    commands.execute(line, out);
                } catch (RuntimeException e) {
                    out.println("That command failed (" + e.getClass().getSimpleName() + "). Type 'help'.");
                }
                out.flush();
            }
        } finally {
            stopped.countDown();
        }
    }

    /** Test support: waits for the reader thread to finish. */
    boolean awaitStopped(long timeout, TimeUnit unit) throws InterruptedException {
        return stopped.await(timeout, unit);
    }

    boolean isClosed() {
        return closed.get();
    }
}
