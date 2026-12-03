package lk.studylink.client.chat;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.channels.UnresolvedAddressException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.ChatEvent;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.ChatProtocol;
import lk.studylink.shared.protocol.FrameCodec;
import lk.studylink.shared.protocol.FrameFormatException;
import lk.studylink.shared.protocol.NioFrameAccumulator;
import lk.studylink.shared.protocol.ProtocolConstants;

/**
 * Non-blocking Java NIO client for Member 5's Live Room Chat service (TCP port {@code 45402},
 * SRS Sections 5.5, F06, F07, Q03, Q06, T04, T05, T12).
 *
 * <p>Manages a single active room subscription at a time using {@link SocketChannel},
 * {@link Selector}, and {@link ByteBuffer} on a background I/O thread (never blocking the Swing
 * EDT). Calling {@link #subscribe(RoomBinding, ChatListener)} closes any previous subscription first
 * and binds all callbacks to the captured {@link RoomBinding} revision so late events from old
 * rooms are discarded.
 */
public final class ChatClient implements AutoCloseable {

    private static final int READ_BUFFER_CAPACITY_BYTES = 8_192;
    private static final long DEFAULT_OP_TIMEOUT_MS = 5_000L;
    private static final long CONNECT_TIMEOUT_MS = 5_000L;
    private static final HostResolver DEFAULT_HOST_RESOLVER = InetAddress::getByName;
    private static final BooleanSupplier NEVER_CANCELLED = () -> false;

    /**
     * Resolves a chat server hostname or IPv4 literal to an {@link InetAddress}.
     */
    @FunctionalInterface
    public interface HostResolver {
        InetAddress resolve(String host) throws IOException;
    }

    private record EndpointTarget(String host, int port) {
    }

    private volatile EndpointTarget endpoint;
    private volatile HostResolver hostResolver = DEFAULT_HOST_RESOLVER;
    private final int maxFrameBytes;
    private final int maxChatTextBytes;
    private final AtomicLong requestCounter = new AtomicLong(0L);
    private final AtomicLong subscribeGeneration = new AtomicLong(0L);
    private final Set<SubscriptionAttempt> trackedAttempts = ConcurrentHashMap.newKeySet();
    private final Object lifecycleLock = new Object();

    private volatile ActiveSubscription activeSubscription;
    private volatile boolean closed = false;
    private volatile boolean lastFailedAttemptResourcesClosed = false;
    private volatile Runnable beforeSelectSendTransportTestHook;
    private volatile Runnable beforePublishSubscriptionTestHook;
    private volatile Consumer<ChatEvent> onPrePublishEventBufferedTestHook;

    /**
     * Creates a chat client targeting {@code config.serverHost()} and {@code config.chatPort()}
     * with configured frame and text limits.
     */
    public ChatClient(StudyLinkConfig config) {
        this(
                Objects.requireNonNull(config, "config must not be null").serverHost(),
                config.chatPort(),
                config.maxFrameBytes(),
                config.maxChatTextBytes()
        );
    }

    /**
     * Creates a chat client targeting {@code host:port} with SRS default limits.
     */
    public ChatClient(String host, int port) {
        this(
                host,
                port,
                ProtocolConstants.MAX_FRAME_PAYLOAD_BYTES,
                ProtocolConstants.MAX_TEXT_MESSAGE_BYTES
        );
    }

    /**
     * Creates a chat client with explicit host, port, and size limits.
     */
    public ChatClient(String host, int port, int maxFrameBytes, int maxChatTextBytes) {
        Objects.requireNonNull(host, "host must not be null");
        if (host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("port must be 1..65535, found " + port);
        }
        if (maxFrameBytes < ProtocolConstants.MIN_FRAME_PAYLOAD_BYTES
                || maxFrameBytes > ProtocolConstants.MAX_FRAME_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("maxFrameBytes out of range: " + maxFrameBytes);
        }
        if (maxChatTextBytes < 1 || maxChatTextBytes > maxFrameBytes) {
            throw new IllegalArgumentException("maxChatTextBytes out of range: " + maxChatTextBytes);
        }
        this.endpoint = new EndpointTarget(host.trim(), port);
        this.maxFrameBytes = maxFrameBytes;
        this.maxChatTextBytes = maxChatTextBytes;
    }

    /**
     * Updates the target chat server host and TCP NIO port used for subsequent
     * {@link #subscribe(RoomBinding, ChatListener)} calls (for example, from the host and
     * {@code chatNioTcp} port advertised by Member 1's {@code HELLO} handshake).
     *
     * <p>Lock-free so calling this on the Swing EDT never stalls on an in-flight DNS lookup or
     * socket connection attempt.
     */
    public void setEndpoint(String host, int port) {
        Objects.requireNonNull(host, "host must not be null");
        String trimmedHost = host.trim();
        if (trimmedHost.isEmpty()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("port must be 1..65535, found " + port);
        }
        this.endpoint = new EndpointTarget(trimmedHost, port);
    }

    /**
     * Overrides the hostname resolver (used by deterministic tests to hold or fail chat DNS lookups).
     */
    public void setHostResolver(HostResolver hostResolver) {
        this.hostResolver = Objects.requireNonNull(hostResolver, "hostResolver must not be null");
    }

    /**
     * Returns the configured hostname resolver.
     */
    public HostResolver hostResolver() {
        return hostResolver;
    }

    /**
     * Returns the current target chat server hostname or IPv4 address.
     */
    public String host() {
        return endpoint.host();
    }

    /**
     * Returns the current target chat server TCP NIO port.
     */
    public int port() {
        return endpoint.port();
    }

    /**
     * Returns {@code true} if the most recent failed connection attempt closed both its opened
     * {@link SocketChannel} and {@link Selector}.
     */
    public boolean lastFailedAttemptResourcesClosed() {
        return lastFailedAttemptResourcesClosed;
    }

    /**
     * Returns the number of currently in-flight connection/subscription attempts.
     */
    public int pendingAttemptCount() {
        return trackedAttempts.size();
    }

    /**
     * Atomically reserves the next subscription attempt generation without blocking on any lock or
     * I/O, immediately marking all earlier pending attempts as superseded.
     */
    public long reserveSubscriptionGeneration() {
        return subscribeGeneration.incrementAndGet();
    }

    /**
     * Returns the current subscription attempt generation counter.
     */
    public long currentSubscriptionGeneration() {
        return subscribeGeneration.get();
    }

    /**
     * Test hook invoked inside {@code send(...)} after text validation and immediately before
     * selecting the transport subscription.
     */
    public void setBeforeSelectSendTransportTestHook(Runnable hook) {
        this.beforeSelectSendTransportTestHook = hook;
    }

    /**
     * Test hook invoked inside {@code subscribe(...)} after a successful {@code SUBSCRIBE} reply
     * is received and immediately before publishing {@code activeSubscription}.
     */
    public void setBeforePublishSubscriptionTestHook(Runnable hook) {
        this.beforePublishSubscriptionTestHook = hook;
    }

    /**
     * Test hook invoked on the NIO I/O thread when a valid {@code CHAT_EVENT} arrives after a
     * successful {@code SUBSCRIBE} reply while {@code activeSubscription} is not yet published.
     */
    public void setOnPrePublishEventBufferedTestHook(Consumer<ChatEvent> hook) {
        this.onPrePublishEventBufferedTestHook = hook;
    }

    /**
     * Closes any previous room subscription, opens a fresh NIO TCP connection to the chat server,
     * and subscribes using {@code binding}.
     *
     * @param binding  authoritative {@link RoomBinding} issued by Member 1's room control service
     * @param listener listener receiving {@link ChatEvent}s for this subscription
     * @throws ChatException if connection fails, times out, is superseded, or the server rejects the binding
     */
    public void subscribe(RoomBinding binding, ChatListener listener) throws ChatException {
        long attemptId = reserveSubscriptionGeneration();
        subscribe(attemptId, binding, listener, NEVER_CANCELLED);
    }

    /**
     * Executes a subscription attempt for a pre-reserved {@code attemptId} and external
     * cancellation check without holding {@code lifecycleLock} across DNS lookup or socket connect.
     */
    public void subscribe(
            long attemptId,
            RoomBinding binding,
            ChatListener listener,
            BooleanSupplier externalCancelCheck
    ) throws ChatException {
        Objects.requireNonNull(binding, "binding must not be null");
        Objects.requireNonNull(listener, "listener must not be null");
        Objects.requireNonNull(externalCancelCheck, "externalCancelCheck must not be null");

        if (closed) {
            throw new ChatException("CLIENT_CLOSED", "ChatClient is closed");
        }

        EndpointTarget target = this.endpoint;
        SubscriptionAttempt attempt = new SubscriptionAttempt(attemptId, externalCancelCheck);
        trackedAttempts.add(attempt);

        try {
            detachAndCloseActiveSubscriptionIfAtMost(attemptId - 1L);
            cancelTrackedAttemptsAtMost(attemptId - 1L);

            if (isAttemptAborted(attempt)) {
                throw new ChatException("SUPERSEDED", "Chat subscription attempt was cancelled or superseded");
            }

            ActiveSubscription newSub = openSubscription(attempt, target, binding, listener);
            try {
                if (isAttemptAborted(attempt)) {
                    newSub.discardBufferedEventsAndMarkClosed();
                    closeSubscriptionInternal(newSub, false);
                    throw new ChatException("SUPERSEDED", "Chat subscription attempt was cancelled or superseded");
                }
                String reqId = nextRequestId();
                newSub.markSubscribeRequest(reqId);
                JsonObject request = ChatProtocol.buildSubscribeRequest(reqId, binding);
                JsonObject response = newSub.sendAndAwait(reqId, request, DEFAULT_OP_TIMEOUT_MS);
                assertSuccessResponse(response);
            } catch (ChatException e) {
                newSub.discardBufferedEventsAndMarkClosed();
                closeSubscriptionInternal(newSub, false);
                synchronized (lifecycleLock) {
                    if (activeSubscription == newSub) {
                        activeSubscription = null;
                    }
                }
                throw e;
            }

            Runnable publishHook = this.beforePublishSubscriptionTestHook;
            if (publishHook != null) {
                publishHook.run();
            }

            ActiveSubscription displaced = null;
            boolean published = false;
            synchronized (lifecycleLock) {
                if (!closed && !isAttemptAborted(attempt)) {
                    displaced = this.activeSubscription;
                    this.activeSubscription = newSub;
                    published = true;
                }
            }
            if (displaced != null && displaced != newSub) {
                closeSubscriptionInternal(displaced, false);
            }
            if (!published) {
                newSub.discardBufferedEventsAndMarkClosed();
                closeSubscriptionInternal(newSub, false);
                throw new ChatException("SUPERSEDED", "Chat subscription attempt was cancelled or superseded");
            }
            newSub.activateAndFlushBufferedEvents();
        } finally {
            trackedAttempts.remove(attempt);
        }
    }

    /**
     * Validates and submits a chat message for the currently subscribed room.
     *
     * @param text UTF-8 chat text (1..2,048 bytes, non-blank)
     * @return server-assigned message ID once accepted
     * @throws ChatException if not subscribed, validation fails, or the server rejects the message
     */
    public String send(String text) throws ChatException {
        return send(0L, null, text);
    }

    /**
     * Validates and submits a chat message bound to a specific {@code expectedBinding} (and
     * optional {@code expectedAttemptId} when {@code > 0}). If the active subscription has been
     * closed, replaced, or superseded since the send was initiated, the send is rejected with
     * {@code SUPERSEDED} without forwarding the text on the replacement subscription.
     *
     * @param expectedAttemptId expected subscription attempt generation ({@code <= 0} to check binding only)
     * @param expectedBinding   expected room binding that owned the compose action (or {@code null} for any current)
     * @param text              UTF-8 chat text (1..2,048 bytes, non-blank)
     * @return server-assigned message ID once accepted
     * @throws ChatException if not subscribed, superseded, validation fails, or the server rejects the message
     */
    public String send(long expectedAttemptId, RoomBinding expectedBinding, String text)
            throws ChatException {
        String validationError = ChatProtocol.validateChatTextErrorCode(text, maxChatTextBytes);
        if (validationError != null) {
            String message = ChatProtocol.ERR_TOO_LARGE.equals(validationError)
                    ? "Chat message exceeds " + maxChatTextBytes + " UTF-8 bytes"
                    : "Chat message must not be empty or contain NUL bytes";
            throw new ChatException(validationError, message);
        }

        Runnable hook = this.beforeSelectSendTransportTestHook;
        if (hook != null) {
            hook.run();
        }

        ActiveSubscription sub = this.activeSubscription;
        if (sub == null || !sub.isOpen()) {
            if (expectedBinding != null || expectedAttemptId > 0L) {
                throw new ChatException(
                        "SUPERSEDED",
                        "Original room chat subscription was closed or superseded before send"
                );
            }
            throw new ChatException(ChatProtocol.ERR_NOT_SUBSCRIBED,
                    "Not subscribed to an active chat room");
        }
        if ((expectedBinding != null && !expectedBinding.equals(sub.binding))
                || (expectedAttemptId > 0L && sub.attemptId != expectedAttemptId)
                || (expectedAttemptId > 0L && subscribeGeneration.get() != expectedAttemptId)) {
            throw new ChatException(
                    "SUPERSEDED",
                    "Original room chat subscription was superseded before send"
            );
        }

        String reqId = nextRequestId();
        JsonObject request = ChatProtocol.buildChatSendRequest(reqId, text);
        JsonObject response = sub.sendChatAndAwait(reqId, request, DEFAULT_OP_TIMEOUT_MS);
        JsonObject data = assertSuccessResponse(response);
        String messageId = ChatProtocol.extractStrictString(data, "messageId");
        return messageId != null ? messageId : "";
    }

    /**
     * Returns the currently subscribed {@link RoomBinding}, or {@code null} if not subscribed.
     */
    public RoomBinding currentBinding() {
        ActiveSubscription sub = this.activeSubscription;
        return (sub != null && sub.isOpen()) ? sub.binding : null;
    }

    /**
     * Returns {@code true} if there is an active, open chat subscription.
     */
    public boolean isConnected() {
        ActiveSubscription sub = this.activeSubscription;
        return sub != null && sub.isOpen();
    }

    /**
     * Unsubscribes from the current room (if any) without closing this {@link ChatClient} instance
     * permanently, allowing a subsequent {@link #subscribe(RoomBinding, ChatListener)} call.
     */
    public void unsubscribe() {
        long gen = reserveSubscriptionGeneration();
        unsubscribeIfAtMost(gen);
    }

    /**
     * Closes any active or in-flight subscription whose attempt generation is {@code <= maxAttemptId}
     * without affecting any newer attempt that was started concurrently.
     */
    public void unsubscribeIfAtMost(long maxAttemptId) {
        detachAndCloseActiveSubscriptionIfAtMost(maxAttemptId);
        cancelTrackedAttemptsAtMost(maxAttemptId);
    }

    /**
     * Permanently closes this client and any active NIO channel, selector, and background thread.
     */
    @Override
    public void close() {
        ActiveSubscription toClose;
        synchronized (lifecycleLock) {
            if (closed) {
                return;
            }
            closed = true;
            toClose = this.activeSubscription;
            this.activeSubscription = null;
        }
        long finalGen = subscribeGeneration.incrementAndGet();
        cancelTrackedAttemptsAtMost(finalGen);
        closeSubscriptionInternal(toClose, false);
    }

    private void detachAndCloseActiveSubscriptionIfAtMost(long maxAttemptId) {
        ActiveSubscription toClose = null;
        synchronized (lifecycleLock) {
            if (activeSubscription != null && activeSubscription.attemptId <= maxAttemptId) {
                toClose = activeSubscription;
                activeSubscription = null;
            }
        }
        if (toClose != null) {
            closeSubscriptionInternal(toClose, false);
        }
    }

    private void cancelTrackedAttemptsAtMost(long maxAttemptId) {
        for (SubscriptionAttempt attempt : trackedAttempts) {
            if (attempt.attemptId <= maxAttemptId) {
                attempt.cancel();
            }
        }
    }

    private boolean isAttemptAborted(SubscriptionAttempt attempt) {
        return closed
                || attempt.cancelled.get()
                || subscribeGeneration.get() != attempt.attemptId
                || attempt.externalCancelCheck.getAsBoolean();
    }

    private ActiveSubscription openSubscription(
            SubscriptionAttempt attempt,
            EndpointTarget target,
            RoomBinding binding,
            ChatListener listener
    ) throws ChatException {
        Selector selector = null;
        SocketChannel channel = null;
        try {
            selector = Selector.open();
            channel = SocketChannel.open();
            channel.configureBlocking(false);
            try {
                channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
            } catch (IOException ignored) {
            }
            attempt.attachResources(channel, selector);

            if (isAttemptAborted(attempt)) {
                throw new ChatException("SUPERSEDED", "Chat subscription attempt was cancelled or superseded");
            }

            InetAddress resolvedHost = hostResolver.resolve(target.host());
            if (isAttemptAborted(attempt)) {
                throw new ChatException(
                        "SUPERSEDED",
                        "Chat subscription attempt was cancelled or superseded during hostname resolution"
                );
            }
            InetSocketAddress remoteAddress = (resolvedHost != null)
                    ? new InetSocketAddress(resolvedHost, target.port())
                    : InetSocketAddress.createUnresolved(target.host(), target.port());

            boolean connectedImmediately = channel.connect(remoteAddress);
            if (!connectedImmediately) {
                SelectionKey connectKey = channel.register(selector, SelectionKey.OP_CONNECT);
                long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONNECT_TIMEOUT_MS);
                while (!channel.finishConnect()) {
                    if (isAttemptAborted(attempt)) {
                        throw new ChatException("SUPERSEDED", "Chat subscription attempt was cancelled or superseded");
                    }
                    long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                    if (remainingMs <= 0L) {
                        throw new ChatException("CONNECTION_TIMEOUT",
                                "Timed out connecting to chat server at " + target.host() + ":" + target.port());
                    }
                    selector.select(remainingMs);
                    if (isAttemptAborted(attempt)) {
                        throw new ChatException("SUPERSEDED", "Chat subscription attempt was cancelled or superseded");
                    }
                    if (connectKey.isValid() && connectKey.isConnectable()) {
                        if (channel.finishConnect()) {
                            break;
                        }
                    }
                }
            }

            if (isAttemptAborted(attempt)) {
                throw new ChatException("SUPERSEDED", "Chat subscription attempt was cancelled or superseded");
            }

            SelectionKey ioKey = channel.register(selector, SelectionKey.OP_READ);
            ActiveSubscription sub = new ActiveSubscription(
                    attempt.attemptId,
                    binding,
                    listener,
                    channel,
                    selector,
                    ioKey,
                    maxFrameBytes
            );
            sub.start();
            return sub;
        } catch (ChatException e) {
            closeAttemptResources(channel, selector);
            throw e;
        } catch (IOException | UnresolvedAddressException | SecurityException e) {
            closeAttemptResources(channel, selector);
            throw new ChatException(
                    "CONNECTION_FAILED",
                    "Failed to connect to chat server at " + target.host() + ":" + target.port()
                            + ": " + formatConnectFailureDetail(target.host(), e),
                    e
            );
        }
    }

    private void closeAttemptResources(SocketChannel channel, Selector selector) {
        closeQuietly(channel);
        closeQuietly(selector);
        lastFailedAttemptResourcesClosed = (channel == null || !channel.isOpen())
                && (selector == null || !selector.isOpen());
    }

    private static String formatConnectFailureDetail(String targetHost, Throwable error) {
        if (error instanceof UnresolvedAddressException || error instanceof UnknownHostException) {
            String msg = error.getMessage();
            if (msg != null && !msg.isBlank() && !msg.equals(targetHost)) {
                return "Unable to resolve chat host '" + targetHost + "' (" + msg + ")";
            }
            return "Unable to resolve chat host '" + targetHost + "'";
        }
        String msg = error.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : error.getClass().getSimpleName();
    }

    private void closeSubscriptionInternal(ActiveSubscription sub, boolean notifyDisconnect) {
        if (sub != null) {
            sub.shutdown(notifyDisconnect, "Subscription closed");
        }
    }

    private String nextRequestId() {
        return "c-" + requestCounter.incrementAndGet();
    }

    private static JsonObject assertSuccessResponse(JsonObject response) throws ChatException {
        JsonElement okElem = response.get("ok");
        boolean ok = okElem != null && okElem.isJsonPrimitive()
                && okElem.getAsJsonPrimitive().isBoolean() && okElem.getAsBoolean();
        if (ok) {
            JsonElement dataElem = response.get("data");
            return (dataElem != null && dataElem.isJsonObject()) ? dataElem.getAsJsonObject() : new JsonObject();
        }
        String code = "SERVER_ERROR";
        String message = "Chat server rejected request";
        JsonElement errElem = response.get("error");
        if (errElem != null && errElem.isJsonObject()) {
            JsonObject errObj = errElem.getAsJsonObject();
            String parsedCode = ChatProtocol.extractStrictString(errObj, "code");
            String parsedMessage = ChatProtocol.extractStrictString(errObj, "message");
            if (parsedCode != null && !parsedCode.isBlank()) {
                code = parsedCode;
            }
            if (parsedMessage != null && !parsedMessage.isBlank()) {
                message = parsedMessage;
            }
        }
        throw new ChatException(code, message);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static final class SubscriptionAttempt {
        private final long attemptId;
        private final BooleanSupplier externalCancelCheck;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile SocketChannel channel;
        private volatile Selector selector;

        private SubscriptionAttempt(long attemptId, BooleanSupplier externalCancelCheck) {
            this.attemptId = attemptId;
            this.externalCancelCheck = externalCancelCheck;
        }

        private void attachResources(SocketChannel channel, Selector selector) {
            this.channel = channel;
            this.selector = selector;
            if (cancelled.get()) {
                closeQuietly(channel);
                closeQuietly(selector);
            }
        }

        private void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                Selector sel = this.selector;
                if (sel != null) {
                    try {
                        sel.wakeup();
                    } catch (Exception ignored) {
                    }
                }
                closeQuietly(this.channel);
                closeQuietly(sel);
            }
        }
    }

    private enum DeliveryState {
        HANDSHAKING,
        ACCEPTED_BUFFERING,
        PUBLISHED_LIVE,
        REJECTED_OR_CLOSED
    }

    private final class ActiveSubscription {

        private final long attemptId;
        private final RoomBinding binding;
        private final ChatListener listener;
        private final SocketChannel channel;
        private final Selector selector;
        private final SelectionKey key;
        private final NioFrameAccumulator accumulator;
        private final ArrayDeque<ByteBuffer> outboundQueue = new ArrayDeque<>();
        private final Object outboundLock = new Object();
        private final Object deliveryLock = new Object();
        private final List<ChatEvent> prePublishEvents = new ArrayList<>();
        private final Map<String, CompletableFuture<JsonObject>> pendingResponses = new ConcurrentHashMap<>();
        private final AtomicBoolean closedFlag = new AtomicBoolean(false);
        private final Thread ioThread;
        private volatile String subscribeRequestId;
        private DeliveryState deliveryState = DeliveryState.HANDSHAKING;

        private ActiveSubscription(
                long attemptId,
                RoomBinding binding,
                ChatListener listener,
                SocketChannel channel,
                Selector selector,
                SelectionKey key,
                int maxFrameBytes
        ) {
            this.attemptId = attemptId;
            this.binding = binding;
            this.listener = listener;
            this.channel = channel;
            this.selector = selector;
            this.key = key;
            this.accumulator = new NioFrameAccumulator(maxFrameBytes);
            this.ioThread = new Thread(
                    this::runIoLoop,
                    "studylink-chat-client-rev-" + binding.revision()
            );
            this.ioThread.setDaemon(true);
        }

        private void start() {
            ioThread.start();
        }

        private void markSubscribeRequest(String requestId) {
            this.subscribeRequestId = requestId;
        }

        private void discardBufferedEventsAndMarkClosed() {
            synchronized (deliveryLock) {
                deliveryState = DeliveryState.REJECTED_OR_CLOSED;
                prePublishEvents.clear();
            }
        }

        private void activateAndFlushBufferedEvents() {
            synchronized (deliveryLock) {
                if (closedFlag.get()
                        || deliveryState != DeliveryState.ACCEPTED_BUFFERING
                        || !isCurrentActiveSubscription()) {
                    prePublishEvents.clear();
                    deliveryState = DeliveryState.REJECTED_OR_CLOSED;
                    return;
                }
                for (ChatEvent buffered : prePublishEvents) {
                    if (!isCurrentActiveSubscription()) {
                        break;
                    }
                    listener.onChatEvent(buffered);
                }
                prePublishEvents.clear();
                deliveryState = isCurrentActiveSubscription()
                        ? DeliveryState.PUBLISHED_LIVE
                        : DeliveryState.REJECTED_OR_CLOSED;
            }
        }

        private boolean isOpen() {
            return !closedFlag.get() && channel.isOpen() && selector.isOpen();
        }

        private JsonObject sendChatAndAwait(String requestId, JsonObject frame, long timeoutMs)
                throws ChatException {
            if (!isCurrentActiveSubscription() || ChatClient.this.subscribeGeneration.get() != attemptId) {
                throw new ChatException("SUPERSEDED", "Original room chat subscription was superseded before send");
            }
            return sendAndAwaitInternal(requestId, frame, timeoutMs, true);
        }

        private JsonObject sendAndAwait(String requestId, JsonObject frame, long timeoutMs)
                throws ChatException {
            return sendAndAwaitInternal(requestId, frame, timeoutMs, false);
        }

        private JsonObject sendAndAwaitInternal(
                String requestId,
                JsonObject frame,
                long timeoutMs,
                boolean requirePublishedCurrentSubscription
        ) throws ChatException {
            if (!isOpen()) {
                throw new ChatException("DISCONNECTED", "Chat connection is closed");
            }

            final byte[] encoded;
            try {
                encoded = FrameCodec.encodeFrameBytes(frame);
            } catch (FrameFormatException e) {
                throw new ChatException(ChatProtocol.ERR_TOO_LARGE, e.getMessage(), e);
            }

            CompletableFuture<JsonObject> future = new CompletableFuture<>();
            pendingResponses.put(requestId, future);

            synchronized (outboundLock) {
                if (!isOpen()) {
                    pendingResponses.remove(requestId);
                    throw new ChatException("DISCONNECTED", "Chat connection closed before send");
                }
                if (requirePublishedCurrentSubscription
                        && (!isCurrentActiveSubscription()
                                || ChatClient.this.subscribeGeneration.get() != attemptId)) {
                    pendingResponses.remove(requestId);
                    throw new ChatException(
                            "SUPERSEDED",
                            "Original room chat subscription was superseded before send"
                    );
                }
                outboundQueue.addLast(ByteBuffer.wrap(encoded));
            }
            selector.wakeup();

            try {
                return future.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                pendingResponses.remove(requestId);
                Thread.currentThread().interrupt();
                throw new ChatException("INTERRUPTED", "Interrupted waiting for chat server reply", e);
            } catch (TimeoutException e) {
                pendingResponses.remove(requestId);
                throw new ChatException("TIMEOUT", "Timed out waiting for chat server reply", e);
            } catch (ExecutionException e) {
                pendingResponses.remove(requestId);
                Throwable cause = e.getCause();
                if (cause instanceof ChatException ce) {
                    throw ce;
                }
                throw new ChatException("CONNECTION_FAILED",
                        "Chat request failed: " + (cause != null ? cause.getMessage() : e.getMessage()),
                        cause);
            }
        }

        private void runIoLoop() {
            ByteBuffer readBuffer = ByteBuffer.allocate(READ_BUFFER_CAPACITY_BYTES);
            String disconnectReason = "Connection closed by server";
            boolean notifyDisconnect = false;

            try {
                while (!closedFlag.get() && selector.isOpen() && channel.isOpen()) {
                    syncWriteInterest();
                    selector.select();
                    if (closedFlag.get() || !selector.isOpen()) {
                        break;
                    }

                    Iterator<SelectionKey> iter = selector.selectedKeys().iterator();
                    while (iter.hasNext()) {
                        SelectionKey selected = iter.next();
                        iter.remove();
                        if (!selected.isValid()) {
                            continue;
                        }
                        if (selected.isReadable()) {
                            if (!readIncoming(readBuffer)) {
                                notifyDisconnect = true;
                                return;
                            }
                        }
                        if (selected.isValid() && selected.isWritable()) {
                            flushOutbound(selected);
                        }
                    }
                }
            } catch (FrameFormatException e) {
                disconnectReason = "Invalid frame from server: " + e.getMessage();
                notifyErrorIfActive("FRAME_ERROR", disconnectReason);
                notifyDisconnect = true;
            } catch (IOException e) {
                if (!closedFlag.get()) {
                    disconnectReason = "Chat connection lost: " + e.getMessage();
                    notifyDisconnect = true;
                }
            } finally {
                shutdown(notifyDisconnect, disconnectReason);
            }
        }

        private boolean readIncoming(ByteBuffer readBuffer) throws IOException {
            readBuffer.clear();
            int read = channel.read(readBuffer);
            if (read < 0) {
                return false;
            }
            if (read == 0) {
                return true;
            }
            readBuffer.flip();
            List<JsonObject> frames = accumulator.drainFrames(readBuffer);
            for (JsonObject frame : frames) {
                dispatchServerFrame(frame);
            }
            return true;
        }

        private void syncWriteInterest() {
            synchronized (outboundLock) {
                if (!key.isValid()) {
                    return;
                }
                int desiredOps = outboundQueue.isEmpty()
                        ? SelectionKey.OP_READ
                        : (SelectionKey.OP_READ | SelectionKey.OP_WRITE);
                if (key.interestOps() != desiredOps) {
                    key.interestOps(desiredOps);
                }
            }
        }

        private void flushOutbound(SelectionKey selectedKey) throws IOException {
            synchronized (outboundLock) {
                while (!outboundQueue.isEmpty()) {
                    ByteBuffer head = outboundQueue.peekFirst();
                    channel.write(head);
                    if (head.hasRemaining()) {
                        return;
                    }
                    outboundQueue.pollFirst();
                }
                if (outboundQueue.isEmpty() && selectedKey.isValid()) {
                    selectedKey.interestOps(selectedKey.interestOps() & ~SelectionKey.OP_WRITE);
                }
            }
        }

        private void dispatchServerFrame(JsonObject frame) {
            String requestId = ChatProtocol.extractValidRequestId(frame);
            if (requestId != null) {
                if (requestId.equals(this.subscribeRequestId)) {
                    synchronized (deliveryLock) {
                        JsonElement okElem = frame.get("ok");
                        boolean ok = okElem != null && okElem.isJsonPrimitive()
                                && okElem.getAsJsonPrimitive().isBoolean()
                                && okElem.getAsJsonPrimitive().getAsBoolean();
                        if (ok && !closedFlag.get() && deliveryState == DeliveryState.HANDSHAKING) {
                            deliveryState = DeliveryState.ACCEPTED_BUFFERING;
                        } else {
                            deliveryState = DeliveryState.REJECTED_OR_CLOSED;
                            prePublishEvents.clear();
                        }
                    }
                }
                CompletableFuture<JsonObject> future = pendingResponses.remove(requestId);
                if (future != null) {
                    future.complete(frame);
                }
                return;
            }

            String op = ChatProtocol.extractStrictString(frame, "op");
            if (!ChatProtocol.OP_CHAT_EVENT.equals(op)) {
                return;
            }

            final ChatEvent event;
            try {
                event = ChatProtocol.parseChatEventFrame(frame);
            } catch (FrameFormatException e) {
                notifyErrorIfActive("INVALID_EVENT", e.getMessage());
                return;
            }

            if (!binding.roomId().equals(event.roomId())) {
                return;
            }

            Consumer<ChatEvent> bufferedHookToRun = null;
            synchronized (deliveryLock) {
                if (closedFlag.get()
                        || deliveryState == DeliveryState.HANDSHAKING
                        || deliveryState == DeliveryState.REJECTED_OR_CLOSED) {
                    return;
                }
                if (deliveryState == DeliveryState.ACCEPTED_BUFFERING) {
                    prePublishEvents.add(event);
                    bufferedHookToRun = ChatClient.this.onPrePublishEventBufferedTestHook;
                } else if (deliveryState == DeliveryState.PUBLISHED_LIVE && isCurrentActiveSubscription()) {
                    listener.onChatEvent(event);
                }
            }
            if (bufferedHookToRun != null) {
                bufferedHookToRun.accept(event);
            }
        }

        private boolean isCurrentActiveSubscription() {
            return !closedFlag.get() && ChatClient.this.activeSubscription == this;
        }

        private void notifyErrorIfActive(String code, String message) {
            if (isCurrentActiveSubscription()) {
                listener.onError(code, message);
            }
        }

        private void shutdown(boolean notifyDisconnect, String reason) {
            boolean wasCurrent = (ChatClient.this.activeSubscription == this);
            if (!closedFlag.compareAndSet(false, true)) {
                return;
            }
            synchronized (deliveryLock) {
                deliveryState = DeliveryState.REJECTED_OR_CLOSED;
                prePublishEvents.clear();
            }

            ChatException disconnectEx = new ChatException("DISCONNECTED", reason);
            for (var entry : pendingResponses.entrySet()) {
                CompletableFuture<JsonObject> future = pendingResponses.remove(entry.getKey());
                if (future != null) {
                    future.completeExceptionally(disconnectEx);
                }
            }

            synchronized (outboundLock) {
                outboundQueue.clear();
            }

            selector.wakeup();
            try {
                key.cancel();
            } catch (RuntimeException ignored) {
            }
            closeQuietly(channel);
            closeQuietly(selector);

            if (notifyDisconnect && wasCurrent) {
                listener.onDisconnected(reason);
            }
        }
    }
}
