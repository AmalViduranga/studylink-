package lk.studylink.server.notes;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import javax.net.ssl.SSLContext;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.MembershipView;

/**
 * Startup policy and lifecycle of Member 4's private-note feature, as used by {@code ServerMain}
 * (protocol.md §3.5.1).
 *
 * <ul>
 *   <li><b>Missing or invalid TLS material</b> (keystore file, password variable, wrong password,
 *       no or mismatched private key, expired certificate, or a listener that cannot be restricted to
 *       TLS 1.3): the service is <em>unavailable</em> with a safe reason. Nothing is bound on the notes
 *       port, so there is no plaintext listener or fallback, and the other services keep running.</li>
 *   <li><b>A notes-port bind failure</b>: {@link #start} throws {@link IOException}, and the caller
 *       aborts startup exactly as for the other services.</li>
 * </ul>
 */
public final class PrivateNoteService implements AutoCloseable {

    private static final System.Logger LOGGER = System.getLogger(PrivateNoteService.class.getName());

    private final HostInbox inbox;
    private final PrivateNoteServer server;
    private final String unavailableReason;

    private PrivateNoteService(HostInbox inbox, PrivateNoteServer server, String unavailableReason) {
        this.inbox = inbox;
        this.server = server;
        this.unavailableReason = unavailableReason;
    }

    /**
     * Starts the service on {@code server.host:port.notes}, or returns it as unavailable.
     *
     * @param env environment lookup for {@value ServerTlsContexts#KEYSTORE_PASSWORD_ENV}, normally {@code System::getenv}
     * @throws IOException if the TLS material is valid but the notes port cannot be bound
     */
    public static PrivateNoteService start(StudyLinkConfig config, MembershipView membership, Function<String, String> env)
            throws IOException {
        Objects.requireNonNull(config, "config must not be null");
        return start(config.serverHost(), config.notesPort(), config, membership, env);
    }

    /** As {@link #start(StudyLinkConfig, MembershipView, Function)}, on an explicit host and port (tests). */
    static PrivateNoteService start(
            String bindHost,
            int port,
            StudyLinkConfig config,
            MembershipView membership,
            Function<String, String> env
    ) throws IOException {
        Objects.requireNonNull(config, "config must not be null");
        Objects.requireNonNull(membership, "membership must not be null");
        Objects.requireNonNull(env, "env must not be null");

        SSLContext sslContext;
        try {
            sslContext = ServerTlsContexts.fromConfig(config, env);
        } catch (TlsSetupException e) {
            return unavailable(e.getMessage());
        } catch (RuntimeException e) {
            return unavailable("TLS setup failed (" + e.getClass().getSimpleName() + ")");
        }

        HostInbox inbox = new HostInbox(config.maxInboxNotesPerRoom());
        PrivateNoteServer server = new PrivateNoteServer(bindHost, port, config, membership, inbox, sslContext);
        try {
            server.start();
        } catch (IOException e) {
            server.close();
            throw e;
        } catch (RuntimeException e) {
            server.close();
            return unavailable("the TLS 1.3 listener could not be configured (" + e.getClass().getSimpleName() + ")");
        }
        return new PrivateNoteService(inbox, server, null);
    }

    private static PrivateNoteService unavailable(String reason) {
        LOGGER.log(System.Logger.Level.WARNING, "Private notes unavailable: " + reason);
        return new PrivateNoteService(null, null, reason);
    }

    /** {@code true} while the TLS listener is running. */
    public boolean isRunning() {
        return server != null && server.isRunning();
    }

    /** Why the service did not start; empty if it started. */
    public Optional<String> unavailableReason() {
        return Optional.ofNullable(unavailableReason);
    }

    /** The host inbox (for the local console); empty if the service is unavailable. */
    public Optional<HostInbox> inbox() {
        return Optional.ofNullable(inbox);
    }

    /**
     * The bound listener address.
     *
     * @throws IllegalStateException if the service is unavailable
     */
    public InetSocketAddress boundAddress() {
        if (server == null) {
            throw new IllegalStateException("Private notes are unavailable: " + unavailableReason);
        }
        return server.boundAddress();
    }

    /**
     * The bound listener port.
     *
     * @throws IllegalStateException if the service is unavailable
     */
    public int boundPort() {
        return boundAddress().getPort();
    }

    /** Stops the listener, if any. Idempotent. */
    @Override
    public void close() {
        if (server != null) {
            server.close();
        }
    }
}
