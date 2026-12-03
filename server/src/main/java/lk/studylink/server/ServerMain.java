package lk.studylink.server;

import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import lk.studylink.server.chat.ChatServer;
import lk.studylink.server.discovery.DiscoveryServer;
import lk.studylink.server.files.FileTransferServer;
import lk.studylink.server.files.RoomFileStore;
import lk.studylink.server.notes.HostInboxConsole;
import lk.studylink.server.notes.PrivateNoteService;
import lk.studylink.server.rooms.RoomControlServer;
import lk.studylink.server.rooms.RoomSessionRegistry;
import lk.studylink.shared.config.CliOptions;
import lk.studylink.shared.config.ConfigException;
import lk.studylink.shared.config.ConfigLoader;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.FeatureServiceSpec;

/**
 * Entry point for the StudyLink host server executable ({@code server/target/studylink-server.jar}).
 *
 * <p>Supports headless {@code --help} and {@code --config <path> --check-config} validation. On a
 * normal launch it initializes the shared {@link RoomSessionRegistry} and starts the services in this
 * order (plan D9):
 * <ol>
 *   <li>the blocking TCP {@link RoomControlServer} ({@code server.host:port.rooms});</li>
 *   <li>the NIO {@link ChatServer} ({@code server.host:port.chat});</li>
 *   <li>Member 3's {@link RoomFileStore}, whose startup recovery runs only after the TCP ports above
 *       are bound (so a duplicate launch never touches a running server's data), and its
 *       {@link FileTransferServer} ({@code server.host:port.files});</li>
 *   <li>Member 4's TLS 1.3 {@link PrivateNoteService} ({@code server.host:port.notes}). Missing or
 *       invalid TLS material leaves only private notes unavailable (nothing is bound on the notes port,
 *       never a plaintext fallback); a notes-port bind failure aborts startup like the other services;</li>
 *   <li>the UDP {@link DiscoveryServer}, last, so the host is advertised only after every TCP service
 *       is listening.</li>
 * </ol>
 * A failure at any step closes everything already started and returns {@code 1}. Shutdown runs in
 * reverse order: discovery, notes, files, chat, rooms.
 *
 * <p>Only {@link #main} (a real launch) asks for Member 4's local {@link HostInboxConsole}, after the
 * banner: it runs only on a verified interactive terminal and only while private notes are running.
 * The {@code run(...)} overloads used by tests never start it, so they never read standard input.
 */
public final class ServerMain {

    private static final String COMPONENT_NAME = "studylink-server";
    private static final String JAR_PATH = "server/target/studylink-server.jar";

    private ServerMain() {
    }

    public static void main(String[] args) {
        int exitCode = run(args, System.out, System.err, new CountDownLatch(1), null, true);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    /**
     * Executes the server CLI workflow and blocks while the room-control and live room-chat
     * services are running.
     *
     * @param args command-line arguments
     * @param out  standard output stream
     * @param err  error output stream
     * @return {@code 0} on clean help, config check, or normal shutdown; {@code 1} on configuration
     *         or socket bind failure; {@code 2} on malformed CLI flags
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, out, err, new CountDownLatch(1), null);
    }

    /**
     * Package-private overload allowing tests to observe the bound room-control address immediately
     * after both services start and trigger deterministic shutdown via {@code stopSignal}.
     */
    static int run(
            String[] args,
            PrintStream out,
            PrintStream err,
            CountDownLatch stopSignal,
            Consumer<InetSocketAddress> onListeningCallback
    ) {
        return run(args, out, err, stopSignal, onListeningCallback, false);
    }

    /**
     * As above; {@code hostConsole} is {@code true} only for {@link #main}, which may start the local
     * host inbox console (M4) after the banner.
     */
    static int run(
            String[] args,
            PrintStream out,
            PrintStream err,
            CountDownLatch stopSignal,
            Consumer<InetSocketAddress> onListeningCallback,
            boolean hostConsole
    ) {
        Objects.requireNonNull(out, "out must not be null");
        Objects.requireNonNull(err, "err must not be null");
        CountDownLatch effectiveStopSignal = (stopSignal != null) ? stopSignal : new CountDownLatch(1);

        final CliOptions options;
        try {
            options = CliOptions.parse(args);
        } catch (ConfigException e) {
            err.println("[studylink-server] Command-line error: " + e.getMessage());
            err.flush();
            return 2;
        }

        if (options.helpRequested()) {
            out.print(CliOptions.formatUsage(
                    JAR_PATH,
                    ServerMain.class.getName(),
                    "Classroom LAN host server"
            ));
            out.flush();
            return 0;
        }

        if (options.checkConfigRequested()) {
            Path checkPath = options.effectiveCheckConfigPath();
            try {
                StudyLinkConfig config = ConfigLoader.load(checkPath);
                out.println(config.toSummaryJson(COMPONENT_NAME, checkPath.toString()));
                out.flush();
                return 0;
            } catch (ConfigException e) {
                err.println("[studylink-server] Configuration check failed: " + e.getMessage());
                err.flush();
                return 1;
            }
        }

        final ConfigLoader.LoadedConfig loaded;
        try {
            loaded = ConfigLoader.resolveForNormalLaunch(options.configPath());
        } catch (ConfigException e) {
            err.println("[studylink-server] Startup aborted due to invalid configuration: " + e.getMessage());
            err.flush();
            return 1;
        }

        StudyLinkConfig config = loaded.config();
        RoomSessionRegistry registry = new RoomSessionRegistry(config);
        RoomControlServer roomControlServer = new RoomControlServer(config, registry);
        ChatServer chatServer = new ChatServer(config, registry);

        try {
            roomControlServer.start();
        } catch (IOException e) {
            roomControlServer.close();
            chatServer.close();
            err.println("[studylink-server] Failed to bind TCP room-control service on "
                    + config.serverHost() + ":" + config.roomsPort() + ": " + e.getMessage());
            err.flush();
            return 1;
        }

        try {
            chatServer.start();
        } catch (IOException e) {
            try {
                chatServer.close();
            } finally {
                roomControlServer.close();
            }
            err.println("[studylink-server] Failed to bind NIO live room-chat service on "
                    + config.serverHost() + ":" + config.chatPort() + ": " + e.getMessage());
            err.flush();
            return 1;
        }

        int boundRoomsPort = roomControlServer.boundPort();
        int boundChatPort = chatServer.boundPort();

        // M3: storage recovery runs only now that the rooms and chat ports are ours.
        final RoomFileStore fileStore;
        try {
            fileStore = new RoomFileStore(config);
        } catch (IOException | IllegalArgumentException e) {
            try {
                chatServer.close();
            } finally {
                roomControlServer.close();
            }
            err.println("[studylink-server] Failed to initialize file storage in "
                    + Path.of(config.dataDir()).toAbsolutePath().normalize() + ": " + describe(e));
            err.flush();
            return 1;
        }
        FileTransferServer fileServer = new FileTransferServer(config, registry, fileStore);
        try {
            fileServer.start();
        } catch (IOException e) {
            try {
                fileServer.close();
            } finally {
                try {
                    chatServer.close();
                } finally {
                    roomControlServer.close();
                }
            }
            err.println("[studylink-server] Failed to bind TCP file-transfer service on "
                    + config.serverHost() + ":" + config.filesPort() + ": " + e.getMessage());
            err.flush();
            return 1;
        }
        int boundFilesPort = fileServer.boundPort();

        // M4: invalid TLS material makes only private notes unavailable; a bind failure aborts startup.
        final PrivateNoteService notesService;
        try {
            notesService = PrivateNoteService.start(config, registry, System::getenv);
        } catch (IOException e) {
            closeCoreServices(fileServer, chatServer, roomControlServer);
            err.println("[studylink-server] Failed to bind TLS private-note service on "
                    + config.serverHost() + ":" + config.notesPort() + ": " + e.getMessage());
            err.flush();
            return 1;
        }
        String notesEndpoint = notesService.isRunning()
                ? config.serverHost() + ":" + notesService.boundPort()
                : null;
        if (notesEndpoint == null) {
            err.println("[studylink-server] WARNING: TLS private-note service unavailable: "
                    + notesService.unavailableReason().orElse("unknown reason")
                    + ". Other services keep running; notes are never accepted without TLS.");
            err.flush();
        }

        DiscoveryServer discoveryServer = new DiscoveryServer(config, registry, boundRoomsPort);
        try {
            discoveryServer.start();
        } catch (IOException e) {
            try {
                discoveryServer.close();
            } finally {
                closeNotesAndCoreServices(notesService, fileServer, chatServer, roomControlServer);
            }
            err.println("[studylink-server] Failed to bind UDP discovery/presence service on port "
                    + config.discoveryPort() + ": " + e.getMessage());
            err.flush();
            return 1;
        }

        int boundDiscoveryPort = discoveryServer.boundPort();
        String discoveryEndpoint = "0.0.0.0:" + boundDiscoveryPort;
        String roomsEndpoint = config.serverHost() + ":" + boundRoomsPort;
        String chatEndpoint = config.serverHost() + ":" + boundChatPort;
        String filesEndpoint = config.serverHost() + ":" + boundFilesPort;

        Thread shutdownHook = new Thread(() -> {
            effectiveStopSignal.countDown();
            try {
                discoveryServer.close();
            } finally {
                closeNotesAndCoreServices(notesService, fileServer, chatServer, roomControlServer);
            }
        }, "studylink-server-shutdown-hook");

        boolean hookRegistered = false;
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
            hookRegistered = true;
        } catch (IllegalStateException | SecurityException ignored) {
            // JVM is already shutting down or security manager disallowed hook registration
        }

        HostInboxConsole.Startup hostInboxConsole = HostInboxConsole.Startup.notRequested();
        try {
            printStartupBanner(out, loaded, config, discoveryEndpoint, roomsEndpoint, chatEndpoint,
                    filesEndpoint, fileStore, notesEndpoint, notesService);
            if (hostConsole) {
                // M4: local, read-only inbox console; notes are accepted whether or not it starts.
                hostInboxConsole = HostInboxConsole.prepareForServer(notesService.inbox(), config);
                hostInboxConsole.announceAndStart(out, err);
            }
            if (onListeningCallback != null) {
                onListeningCallback.accept(roomControlServer.boundAddress());
            }
            effectiveStopSignal.await();
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } finally {
            hostInboxConsole.close(); // never blocks, even if its thread is waiting for input
            try {
                discoveryServer.close();
            } finally {
                closeNotesAndCoreServices(notesService, fileServer, chatServer, roomControlServer);
            }
            if (hookRegistered) {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdownHook);
                } catch (IllegalStateException ignored) {
                    // Shutdown is already in progress
                }
            }
            out.println("[studylink-server] UDP discovery/presence service stopped (" + discoveryEndpoint + ").");
            if (notesEndpoint != null) {
                out.println("[studylink-server] TLS private-note service stopped (" + notesEndpoint + ").");
            }
            out.println("[studylink-server] TCP room-control service stopped (" + roomsEndpoint + ").");
            out.println("[studylink-server] NIO live room-chat service stopped (" + chatEndpoint + ").");
            out.println("[studylink-server] TCP file-transfer service stopped (" + filesEndpoint + ").");
            out.flush();
        }
    }

    /** Reverse start order for the TCP services: files (which also removes its listener), chat, rooms. */
    private static void closeCoreServices(
            FileTransferServer fileServer,
            ChatServer chatServer,
            RoomControlServer roomControlServer
    ) {
        try {
            fileServer.close();
        } finally {
            try {
                chatServer.close();
            } finally {
                roomControlServer.close();
            }
        }
    }

    /** M4: closes private notes first, then the core services in reverse start order. */
    private static void closeNotesAndCoreServices(
            PrivateNoteService notesService,
            FileTransferServer fileServer,
            ChatServer chatServer,
            RoomControlServer roomControlServer
    ) {
        try {
            notesService.close();
        } finally {
            closeCoreServices(fileServer, chatServer, roomControlServer);
        }
    }

    /** One-line description of a startup failure that keeps the root cause visible. */
    private static String describe(Exception e) {
        String message = String.valueOf(e.getMessage());
        Throwable cause = e.getCause();
        if (cause != null && cause.getMessage() != null && !message.contains(cause.getMessage())) {
            message += " (cause: " + cause.getMessage() + ")";
        }
        return message;
    }

    private static void printStartupBanner(
            PrintStream out,
            ConfigLoader.LoadedConfig loaded,
            StudyLinkConfig config,
            String discoveryEndpoint,
            String roomsEndpoint,
            String chatEndpoint,
            String filesEndpoint,
            RoomFileStore fileStore,
            String notesEndpoint,
            PrivateNoteService notesService
    ) {
        String notesUnavailable = "UNAVAILABLE: " + notesService.unavailableReason().orElse("unknown reason");
        String roomsSummary = config.rooms().stream()
                .map(r -> r.displayName() + " [" + r.id() + "]")
                .collect(Collectors.joining(", "));

        out.println("========================================================================");
        out.println(" StudyLink Host Server");
        out.println("========================================================================");
        out.println("Configuration source : " + loaded.sourceDescription());
        out.println("Server ID / Host     : " + config.serverId() + " @ " + config.serverHost()
                + " (interface: " + config.networkInterface() + ")");
        out.println("Predefined rooms     : " + roomsSummary);
        out.println("Durable data dir     : " + fileStore.dataRoot());
        out.println("TLS server store     : " + config.tlsServerStore() + " (" + config.tlsProtocol() + ")");
        out.println("------------------------------------------------------------------------");
        out.println("Network Service Listeners:");
        for (FeatureServiceSpec service : FeatureServiceSpec.plannedServices(config)) {
            String status = switch (service.ownerCode()) {
                case "M1" -> "LISTENING on " + roomsEndpoint;
                case "M2" -> "LISTENING on " + discoveryEndpoint;
                case "M3" -> "LISTENING on " + filesEndpoint;
                case "M4" -> notesEndpoint != null ? "LISTENING on " + notesEndpoint + " (TLSv1.3)" : notesUnavailable;
                case "M5" -> "LISTENING on " + chatEndpoint;
                default -> service.status();
            };
            out.printf("  %-3s %-10s | port %-5d | %-39s | %s%n",
                    service.ownerCode(),
                    service.featureName(),
                    service.port(),
                    service.transport(),
                    status);
        }
        out.println("------------------------------------------------------------------------");
        out.println("[studylink-server] UDP discovery/presence service listening on " + discoveryEndpoint);
        out.println("[studylink-server] TCP room-control service listening on " + roomsEndpoint);
        out.println("[studylink-server] NIO live room-chat service listening on " + chatEndpoint);
        out.println("[studylink-server] TCP file-transfer service listening on " + filesEndpoint
                + " (data: " + fileStore.dataRoot() + ")");
        RoomFileStore.RecoveryReport recovery = fileStore.recoveryReport();
        int cleared = recovery.stagingEntriesRemoved();
        out.println("[studylink-server] File store recovery: " + recovery.recoveredTotal() + " file(s) recovered "
                + recovery.recoveredPerRoom() + ", " + recovery.rejected().size() + " invalid bundle(s) removed, "
                + cleared + " incomplete upload" + (cleared == 1 ? "" : "s") + " cleared");
        if (notesEndpoint != null) {
            out.println("[studylink-server] TLS 1.3 private-note service listening on " + notesEndpoint
                    + " (host inbox in memory, max " + config.maxInboxNotesPerRoom() + " notes per room)");
        } else {
            out.println("[studylink-server] TLS private-note service " + notesUnavailable);
        }
        out.println("Press Ctrl+C to stop the server.");
        out.flush();
    }
}
