package lk.studylink.client.files;

import com.google.gson.JsonObject;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import lk.studylink.client.rooms.AdvertisedServicePorts;
import lk.studylink.client.rooms.RoomClient;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.FileProtocol;
import lk.studylink.shared.protocol.FileProtocolException;
import lk.studylink.shared.protocol.FileTransferRules;
import lk.studylink.shared.protocol.FrameCodec;
import lk.studylink.shared.protocol.FrameFormatException;

/**
 * Blocking client for Member 3's file-transfer service (protocol.md §3.4): {@code FILE_LIST},
 * {@code FILE_PUT} and verified {@code FILE_GET} downloads.
 *
 * <p>Every call opens one fresh TCP connection, performs exactly one operation and closes it. Calls are
 * blocking and must run off the Swing event dispatch thread; an instance is immutable and thread-safe, so
 * one {@code FileClient} can serve concurrent transfers.
 *
 * <p><b>Room safety.</b> When a current-binding supplier is given (normally {@code roomClient::currentBinding}),
 * the binding passed to an operation must equal the current one before connecting, and again before a
 * result is returned. A room switch during a transfer can therefore never yield a "successful" result
 * for the previous room: it surfaces as {@link FileTransferException.Kind#BINDING_CHANGED}. The server is
 * still the authority, and it cancels transfers whose binding was invalidated.
 *
 * <p><b>Timeouts.</b> The connect timeout is {@value #DEFAULT_CONNECT_TIMEOUT_MS} ms. The first response
 * may wait in the server's queue, so up to {@value #DEFAULT_FIRST_RESPONSE_TIMEOUT_MS} ms are allowed.
 * After that, each read during a transfer and the wait for {@code COMMITTED} may take up to
 * {@value #DEFAULT_IO_TIMEOUT_MS} ms (protocol.md §3.4.9).
 */
public final class FileClient {

    public static final int DEFAULT_CONNECT_TIMEOUT_MS = RoomClient.DEFAULT_CONNECT_TIMEOUT_MS;
    public static final int DEFAULT_FIRST_RESPONSE_TIMEOUT_MS = 60_000;
    public static final int DEFAULT_IO_TIMEOUT_MS = 30_000;

    /** Chunk size for streaming upload bytes (the same as the server's copy buffer). */
    public static final int TRANSFER_BUFFER_BYTES = 64 * 1024;

    /** How long to wait for an error frame after the server stopped accepting upload bytes. */
    static final int ERROR_FRAME_GRACE_MS = 2_000;

    private static final String UNCERTAIN_MESSAGE =
            "The connection ended after the whole file was sent, so the upload may or may not have been saved."
                    + " Refresh the file list before trying again.";

    private final String host;
    private final int port;
    private final long maxFileSizeBytes;
    private final int connectTimeoutMs;
    private final int firstResponseTimeoutMs;
    private final int ioTimeoutMs;
    private final Supplier<Optional<RoomBinding>> currentBinding;

    /**
     * Creates a client for {@code host:port} without room tracking. The maximum upload size comes from
     * {@code config.maxFileSizeBytes()}.
     */
    public FileClient(String host, int port, StudyLinkConfig config) {
        this(host, port, config, null);
    }

    /**
     * Creates a client for {@code host:port}.
     *
     * @param currentBinding supplier of the caller's current binding (for example
     *                       {@code roomClient::currentBinding}), or {@code null} to skip the room-change checks
     */
    public FileClient(String host, int port, StudyLinkConfig config, Supplier<Optional<RoomBinding>> currentBinding) {
        this(host, port, Objects.requireNonNull(config, "config must not be null").maxFileSizeBytes(),
                DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_FIRST_RESPONSE_TIMEOUT_MS, DEFAULT_IO_TIMEOUT_MS, currentBinding);
    }

    /** Full constructor (package-private; tests use short timeouts). */
    FileClient(
            String host,
            int port,
            long maxFileSizeBytes,
            int connectTimeoutMs,
            int firstResponseTimeoutMs,
            int ioTimeoutMs,
            Supplier<Optional<RoomBinding>> currentBinding
    ) {
        Objects.requireNonNull(host, "host must not be null");
        if (host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("port must be 1..65535, but was " + port);
        }
        if (maxFileSizeBytes < 1 || connectTimeoutMs < 1 || firstResponseTimeoutMs < 1 || ioTimeoutMs < 1) {
            throw new IllegalArgumentException("limits and timeouts must be positive");
        }
        this.host = host.trim();
        this.port = port;
        this.maxFileSizeBytes = maxFileSizeBytes;
        this.connectTimeoutMs = connectTimeoutMs;
        this.firstResponseTimeoutMs = firstResponseTimeoutMs;
        this.ioTimeoutMs = ioTimeoutMs;
        this.currentBinding = currentBinding;
    }

    /**
     * Creates a client for the server that {@code roomClient} is connected to. It uses the control
     * connection's host, the {@code filesTcp} port advertised in {@code HELLO} (falling back to
     * {@code config.filesPort()}), and {@code roomClient::currentBinding} for room-change checks.
     *
     * @throws IllegalStateException if {@code roomClient} is not connected
     */
    public static FileClient forRoomClient(RoomClient roomClient, StudyLinkConfig config) {
        Objects.requireNonNull(roomClient, "roomClient must not be null");
        Objects.requireNonNull(config, "config must not be null");
        InetSocketAddress control = roomClient.remoteEndpoint()
                .orElseThrow(() -> new IllegalStateException("RoomClient is not connected"));
        int filesPort = roomClient.advertisedPorts().map(AdvertisedServicePorts::filesTcp).orElse(config.filesPort());
        return new FileClient(control.getHostString(), filesPort, config, roomClient::currentBinding);
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public long maxFileSizeBytes() {
        return maxFileSizeBytes;
    }

    // ---------------------------------------------------------------------------------------------
    // FILE_LIST
    // ---------------------------------------------------------------------------------------------

    /**
     * Lists the committed files of {@code binding}'s room, in the server's order (oldest first).
     *
     * @return an immutable list
     * @throws FileTransferException {@code SERVER_REJECTED} (for example {@code STALE_BINDING} or
     *                               {@code BUSY}), {@code PROTOCOL_VIOLATION} (including a response for
     *                               another room), {@code CONNECTION_FAILED} or {@code BINDING_CHANGED}
     */
    public List<FileRecord> list(RoomBinding binding) throws FileTransferException {
        return list(binding, null);
    }

    /**
     * Like {@link #list(RoomBinding)}, but {@link TransferCancellation#cancel()} aborts a listing that
     * is still waiting (for example in the server's queue), so a UI never has to wait for it.
     *
     * @throws FileTransferException additionally {@code CANCELLED}
     */
    public List<FileRecord> list(RoomBinding binding, TransferCancellation cancellation) throws FileTransferException {
        Objects.requireNonNull(binding, "binding must not be null");
        if (cancellation != null && cancellation.isCancelled()) {
            throw cancelled(false);
        }
        requireStillCurrent(binding, false);
        String requestId = newRequestId("l");
        Socket socket;
        try {
            socket = connect(cancellation);
        } catch (IOException e) {
            throw failureAfter(cancellation, binding, "Could not list files", e, false);
        }
        try (socket) {
            InputStream in = socket.getInputStream();
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            sendFrame(out, FileProtocol.buildListRequest(requestId, binding));
            JsonObject frame;
            try {
                frame = readFrame(in, "the file list", false);
            } catch (FileTransferException e) {
                throw reclassify(e, cancellation, binding);
            }
            FileProtocol.FileListResponse list;
            try {
                list = FileProtocol.parseListResponse(frame, requestId);
            } catch (FileProtocolException e) {
                throw serverRejected(e, false);
            } catch (FrameFormatException e) {
                throw protocolViolation("The server sent an invalid file list", e, false);
            }
            if (!binding.roomId().equals(list.roomId())) {
                throw protocolViolation("The server returned the file list of a different room", null, false);
            }
            requireStillCurrent(binding, false);
            return list.files(); // already immutable (List.copyOf in FileListResponse)
        } catch (IOException e) {
            throw failureAfter(cancellation, binding, "Could not list files", e, false);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // FILE_PUT
    // ---------------------------------------------------------------------------------------------

    /** Uploads without progress reporting or cancellation. */
    public FileRecord upload(RoomBinding binding, Path file) throws FileTransferException {
        return upload(binding, file, TransferProgressListener.NONE, null);
    }

    /** Uploads with progress reporting. */
    public FileRecord upload(RoomBinding binding, Path file, TransferProgressListener progress) throws FileTransferException {
        return upload(binding, file, progress, null);
    }

    /**
     * Uploads a local {@code .pdf} or {@code .txt} file into {@code binding}'s room and returns the record
     * only after the server has committed it.
     * <ol>
     *   <li>Local validation (before any connection): a regular file, a valid display name (its file name),
     *       a size of {@code 1..maxFileSizeBytes}. The SHA-256 is computed by streaming the file.</li>
     *   <li>{@code FILE_PUT}, then wait for {@code READY}. A rejection means no byte is sent.</li>
     *   <li>Exactly {@code size} bytes are sent in {@value #TRANSFER_BUFFER_BYTES}-byte chunks; never more.</li>
     *   <li>{@code COMMITTED} is read. The record's name, size and digest must match the file.</li>
     * </ol>
     * The source file is only read, never modified.
     *
     * @param progress     receives {@code (sent, size)} after each chunk, on the calling thread
     * @param cancellation optional; {@link TransferCancellation#cancel()} aborts the transfer
     * @throws FileTransferException see {@link FileTransferException.Kind}. If the connection is lost after
     *                               every byte was sent, {@link FileTransferException#isOutcomeUncertain()}
     *                               is {@code true}. There is never an automatic retry.
     */
    public FileRecord upload(
            RoomBinding binding,
            Path file,
            TransferProgressListener progress,
            TransferCancellation cancellation
    ) throws FileTransferException {
        Objects.requireNonNull(binding, "binding must not be null");
        Objects.requireNonNull(file, "file must not be null");
        TransferProgressListener listener = (progress != null) ? progress : TransferProgressListener.NONE;

        LocalFile local = inspectLocalFile(file);
        if (cancellation != null && cancellation.isCancelled()) {
            throw cancelled(false);
        }
        requireStillCurrent(binding, false);

        String requestId = newRequestId("u");
        Socket socket;
        try {
            socket = connect(cancellation);
        } catch (IOException e) {
            throw failureAfter(cancellation, binding, "Could not connect to the file service", e, false);
        }
        try (socket) {
            InputStream in = socket.getInputStream(); // unbuffered: raw bytes never follow a frame here
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), TRANSFER_BUFFER_BYTES);

            // 1. Metadata request, then READY (no file byte is sent before READY).
            try {
                sendFrame(out, FileProtocol.buildPutRequest(requestId, binding, local.name, local.size, local.sha256));
            } catch (IOException e) {
                throw failureAfter(cancellation, binding, "Could not send the upload request", e, false);
            }
            JsonObject readyFrame;
            try {
                readyFrame = readFrame(in, "READY", false);
            } catch (FileTransferException e) {
                throw reclassify(e, cancellation, binding);
            }
            try {
                FileProtocol.parseReadyResponse(readyFrame, requestId);
            } catch (FileProtocolException e) {
                throw serverRejected(e, false);
            } catch (FrameFormatException e) {
                throw protocolViolation("The server did not confirm the upload correctly", e, false);
            }

            // 2. Exactly `size` raw bytes.
            socket.setSoTimeout(ioTimeoutMs);
            listener.onProgress(0L, local.size);
            streamFile(file, local.size, out, in, socket, listener, cancellation, binding, requestId);

            // 3. COMMITTED. From here on a lost connection leaves the outcome uncertain.
            JsonObject finalFrame;
            try {
                finalFrame = readFrame(in, "COMMITTED", true);
            } catch (FileTransferException e) {
                throw reclassify(e, cancellation, binding);
            }
            FileRecord committed;
            try {
                committed = FileProtocol.parseCommittedResponse(finalFrame, requestId);
            } catch (FileProtocolException e) {
                throw serverRejected(e, false); // an explicit rejection is definite: nothing was published
            } catch (FrameFormatException e) {
                throw protocolViolation("The server sent an invalid upload receipt", e, true);
            }
            if (!committed.name().equals(local.name) || committed.size() != local.size
                    || !committed.sha256().equals(local.sha256)) {
                throw protocolViolation("The server's upload receipt does not match the selected file", null, true);
            }
            requireStillCurrent(binding, false); // committed, but in a room the caller has left
            return committed;
        } catch (IOException e) {
            // socket.close() from try-with-resources, or setSoTimeout
            throw failureAfter(cancellation, binding, "The upload connection failed", e, false);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // FILE_GET
    // ---------------------------------------------------------------------------------------------

    /** Downloads without progress reporting or cancellation. */
    public FileRecord download(RoomBinding binding, String fileId, Path target) throws FileTransferException {
        return download(binding, fileId, target, TransferProgressListener.NONE, null);
    }

    /**
     * Downloads a committed file of {@code binding}'s room to {@code target}. Only bytes whose exact size
     * and SHA-256 match the server's record are ever published, and an existing file is never overwritten.
     * <ol>
     *   <li>Local checks (before any connection): a well-formed {@code fileId}; the parent of {@code target}
     *       exists and is a directory; {@code target} does not exist.</li>
     *   <li>{@code FILE_GET}, then the {@code SENDING} header is parsed strictly. Its record must have the
     *       requested {@code fileId} and a size within {@code maxFileSizeBytes}.</li>
     *   <li>Exactly {@code size} raw bytes are read in {@value #TRANSFER_BUFFER_BYTES}-byte chunks into a
     *       unique {@code .part} file next to {@code target}. The SHA-256 is computed on the way, then the
     *       file is fsynced and closed. Nothing is read beyond {@code size}.</li>
     *   <li>The digest is compared, then cancellation and the room binding are re-checked.</li>
     *   <li>Publication: {@link Files#createLink} ({@code target} → {@code .part}) fails atomically if
     *       {@code target} exists, on both NTFS and POSIX file systems, and makes the complete file appear
     *       in one step. Only where hard links are unsupported (for example FAT32) does it fall back to
     *       {@link Files#move} <em>without</em> {@code REPLACE_EXISTING}. That is an atomic, non-replacing
     *       rename on Windows, and a check-then-rename with a tiny race window on POSIX.</li>
     * </ol>
     * The {@code .part} file is deleted on every path. A failed download has no server-side effect, so it
     * is never outcome-uncertain and may simply be tried again (there is no automatic retry).
     *
     * @param target       destination file; its name may differ from the server's display name
     * @param progress     receives {@code (written, size)} on the calling thread; non-decreasing, ends at {@code size}
     * @param cancellation optional; {@link TransferCancellation#cancel()} aborts the download
     * @return the server's record of the downloaded file
     * @throws FileTransferException {@code LOCAL_VALIDATION}, {@code SERVER_REJECTED} (for example
     *                               {@code FILE_NOT_FOUND}, {@code STALE_BINDING}, {@code BUSY}),
     *                               {@code PROTOCOL_VIOLATION} (including a digest mismatch),
     *                               {@code CONNECTION_FAILED}, {@code BINDING_CHANGED}, {@code CANCELLED}
     *                               or {@code LOCAL_STORAGE_FAILED}
     */
    public FileRecord download(
            RoomBinding binding,
            String fileId,
            Path target,
            TransferProgressListener progress,
            TransferCancellation cancellation
    ) throws FileTransferException {
        Objects.requireNonNull(binding, "binding must not be null");
        Objects.requireNonNull(fileId, "fileId must not be null");
        Objects.requireNonNull(target, "target must not be null");
        TransferProgressListener listener = (progress != null) ? progress : TransferProgressListener.NONE;

        Path destination = inspectDestination(target);
        if (!FileTransferRules.isValidFileId(fileId)) {
            throw local(null, "That is not a valid shared-file ID", null);
        }
        if (cancellation != null && cancellation.isCancelled()) {
            throw cancelled(false);
        }
        requireStillCurrent(binding, false);

        String requestId = newRequestId("g");
        Path part = null;
        Socket socket;
        try {
            socket = connect(cancellation);
        } catch (IOException e) {
            throw failureAfter(cancellation, binding, "Could not connect to the file service", e, false);
        }
        try (socket) {
            InputStream in = socket.getInputStream(); // unbuffered: the raw bytes follow the SENDING frame directly
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            try {
                sendFrame(out, FileProtocol.buildGetRequest(requestId, binding, fileId));
            } catch (IOException e) {
                throw failureAfter(cancellation, binding, "Could not send the download request", e, false);
            }

            JsonObject header;
            try {
                header = readFrame(in, "the download header", false);
            } catch (FileTransferException e) {
                throw reclassify(e, cancellation, binding);
            }
            FileRecord record;
            try {
                record = FileProtocol.parseSendingResponse(header, requestId);
            } catch (FileProtocolException e) {
                throw serverRejected(e, false);
            } catch (FrameFormatException e) {
                throw protocolViolation("The server sent an invalid download header", e, false);
            }
            if (!record.fileId().equals(fileId)) {
                throw protocolViolation("The server sent a different file than the one requested", null, false);
            }
            if (record.size() > maxFileSizeBytes) {
                throw protocolViolation("The server announced a file larger than the " + maxFileSizeBytes
                        + "-byte limit", null, false);
            }

            try {
                part = Files.createTempFile(destination.getParent(), ".studylink-download-", ".part");
            } catch (IOException e) {
                throw localStorage("Could not create a temporary file next to \"" + destination.getFileName() + "\"", e);
            }
            socket.setSoTimeout(ioTimeoutMs);
            listener.onProgress(0L, record.size());
            String actualSha = receiveInto(in, part, record.size(), listener, cancellation, binding);
            if (!actualSha.equals(record.sha256())) {
                throw protocolViolation("The downloaded file failed its integrity check (SHA-256 mismatch);"
                        + " nothing was saved", null, false);
            }
            if (cancellation != null && cancellation.isCancelled()) {
                throw cancelled(false);
            }
            requireStillCurrent(binding, false);
            publish(part, destination);
            return record;
        } catch (IOException e) {
            // socket close or setSoTimeout
            throw failureAfter(cancellation, binding, "The download connection failed", e, false);
        } finally {
            deletePartQuietly(part);
        }
    }

    /** Resolves and checks the destination before any network traffic. */
    private static Path inspectDestination(Path target) throws FileTransferException {
        Path destination = target.toAbsolutePath().normalize();
        Path parent = destination.getParent();
        Path fileName = destination.getFileName();
        if (parent == null || fileName == null || fileName.toString().isBlank()) {
            throw local(null, "Choose a file name to save the download as", null);
        }
        if (!Files.isDirectory(parent)) {
            throw local(null, "The folder chosen for \"" + fileName + "\" does not exist", null);
        }
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            throw local(null, "A file named \"" + fileName + "\" already exists; choose another name", null);
        }
        return destination;
    }

    /** Reads exactly {@code size} bytes into {@code part}, fsyncs it, and returns the SHA-256 of what was written. */
    private String receiveInto(
            InputStream in,
            Path part,
            long size,
            TransferProgressListener listener,
            TransferCancellation cancellation,
            RoomBinding binding
    ) throws FileTransferException {
        MessageDigest digest = FileTransferRules.newSha256();
        byte[] buffer = new byte[TRANSFER_BUFFER_BYTES];
        long received = 0L;
        try (FileChannel channel = FileChannel.open(part, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            while (received < size) {
                int n;
                try {
                    n = in.read(buffer, 0, (int) Math.min(buffer.length, size - received));
                } catch (IOException e) {
                    throw failureAfter(cancellation, binding,
                            "The download stopped after " + received + " of " + size + " bytes", e, false);
                }
                if (n < 0) {
                    throw failureAfter(cancellation, binding,
                            "The server closed the connection after " + received + " of " + size + " bytes", null, false);
                }
                ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, n);
                try {
                    while (chunk.hasRemaining()) {
                        channel.write(chunk);
                    }
                } catch (IOException e) {
                    throw localStorage("Could not write the download to disk", e);
                }
                digest.update(buffer, 0, n);
                received += n;
                listener.onProgress(received, size);
            }
            try {
                channel.force(true);
            } catch (IOException e) {
                throw localStorage("Could not write the download to disk", e);
            }
        } catch (IOException e) {
            throw localStorage("Could not write the download to disk", e);
        }
        return FileTransferRules.toHex(digest.digest());
    }

    /** Publishes the verified {@code part} at {@code destination} without ever replacing an existing file. */
    private static void publish(Path part, Path destination) throws FileTransferException {
        try {
            Files.createLink(destination, part); // atomic, never replaces (link(2) / CreateHardLink)
            return;
        } catch (FileAlreadyExistsException e) {
            throw destinationTaken(destination, e);
        } catch (UnsupportedOperationException | IOException linkUnsupported) {
            // Hard links unavailable (for example FAT32 or some network shares): use a non-replacing rename.
        }
        try {
            Files.move(part, destination); // no REPLACE_EXISTING: refuses an existing destination
        } catch (FileAlreadyExistsException e) {
            throw destinationTaken(destination, e);
        } catch (IOException e) {
            throw localStorage("Could not save \"" + destination.getFileName() + "\"", e);
        }
    }

    private static FileTransferException destinationTaken(Path destination, Throwable cause) {
        return new FileTransferException(FileTransferException.Kind.LOCAL_VALIDATION, null,
                "A file named \"" + destination.getFileName() + "\" appeared while downloading; it was left"
                        + " untouched and the download was not saved", cause, false);
    }

    private static FileTransferException localStorage(String message, Throwable cause) {
        return new FileTransferException(FileTransferException.Kind.LOCAL_STORAGE_FAILED, null, message, cause, false);
    }

    private static void deletePartQuietly(Path part) {
        if (part != null) {
            try {
                Files.deleteIfExists(part);
            } catch (IOException ignored) {
                // best effort; the .part file is a hidden-style temporary next to the destination
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Upload internals
    // ---------------------------------------------------------------------------------------------

    private record LocalFile(String name, long size, String sha256) {
    }

    private LocalFile inspectLocalFile(Path file) throws FileTransferException {
        Path fileName = file.getFileName();
        String name = (fileName == null) ? "" : fileName.toString();
        if (!Files.isRegularFile(file)) { // follows links: the user chose this file and it is only read
            throw local(null, "\"" + name + "\" is not a readable file", null);
        }
        Optional<String> nameError = FileTransferRules.validateDisplayName(name);
        if (nameError.isPresent()) {
            throw local(nameError.get(), "Only .pdf and .txt files with names of at most "
                    + FileTransferRules.MAX_DISPLAY_NAME_UTF8_BYTES
                    + " UTF-8 bytes (no control characters) can be shared", null);
        }
        try {
            long size = Files.size(file);
            Optional<String> sizeError = FileTransferRules.validateSize(size, maxFileSizeBytes);
            if (sizeError.isPresent()) {
                throw local(sizeError.get(), FileProtocol.ERR_TOO_LARGE.equals(sizeError.get())
                        ? "\"" + name + "\" is larger than the " + maxFileSizeBytes + "-byte limit"
                        : "\"" + name + "\" is empty", null);
            }
            String sha256 = FileTransferRules.sha256Hex(file);
            if (Files.size(file) != size) {
                throw new FileTransferException(FileTransferException.Kind.SOURCE_CHANGED, null,
                        "\"" + name + "\" changed while it was being read; try again", null, false);
            }
            return new LocalFile(name, size, sha256);
        } catch (NoSuchFileException e) {
            throw local(null, "\"" + name + "\" no longer exists", e);
        } catch (IOException e) {
            throw local(null, "\"" + name + "\" could not be read", e);
        }
    }

    private void streamFile(
            Path file,
            long size,
            OutputStream out,
            InputStream in,
            Socket socket,
            TransferProgressListener listener,
            TransferCancellation cancellation,
            RoomBinding binding,
            String requestId
    ) throws FileTransferException {
        byte[] buffer = new byte[TRANSFER_BUFFER_BYTES];
        long sent = 0L;
        try (InputStream source = Files.newInputStream(file)) {
            while (sent < size) {
                int n;
                try {
                    n = source.read(buffer, 0, (int) Math.min(buffer.length, size - sent));
                } catch (IOException e) {
                    throw sourceChanged(socket, "could not be read during the upload", e);
                }
                if (n < 0) {
                    throw sourceChanged(socket, "became shorter during the upload", null);
                }
                try {
                    out.write(buffer, 0, n);
                } catch (IOException e) {
                    throw writeFailed(in, socket, cancellation, binding, requestId, e);
                }
                sent += n;
                listener.onProgress(sent, size);
            }
            try {
                out.flush();
            } catch (IOException e) {
                throw writeFailed(in, socket, cancellation, binding, requestId, e);
            }
        } catch (IOException e) {
            throw sourceChanged(socket, "could not be opened for the upload", e);
        }
    }

    /** The local file failed mid-upload: close the connection so the server discards the staged upload. */
    private static FileTransferException sourceChanged(Socket socket, String what, Throwable cause) {
        closeQuietly(socket);
        return new FileTransferException(FileTransferException.Kind.SOURCE_CHANGED, null,
                "The selected file " + what + "; nothing was saved", cause, false);
    }

    /**
     * Sending stopped. The server may have rejected the upload with an error frame (for example
     * {@code STORAGE_ERROR} or a stall), so try to read one within a short grace period (§3.4.6).
     */
    private FileTransferException writeFailed(
            InputStream in,
            Socket socket,
            TransferCancellation cancellation,
            RoomBinding binding,
            String requestId,
            IOException cause
    ) {
        if (cancellation == null || !cancellation.isCancelled()) {
            try {
                socket.setSoTimeout(ERROR_FRAME_GRACE_MS);
                JsonObject frame = FrameCodec.readFrame(in);
                if (frame != null) {
                    try {
                        FileProtocol.parseReadyResponse(frame, requestId); // an ok:false frame raises FileProtocolException
                    } catch (FileProtocolException e) {
                        return serverRejected(e, false);
                    } catch (FrameFormatException ignored) {
                        // not an error frame we can use
                    }
                }
            } catch (IOException ignored) {
                // no frame available
            }
        }
        return failureAfter(cancellation, binding, "The upload was interrupted before the whole file was sent", cause, false);
    }

    // ---------------------------------------------------------------------------------------------
    // Shared plumbing
    // ---------------------------------------------------------------------------------------------

    private Socket connect(TransferCancellation cancellation) throws IOException {
        Socket socket = new Socket();
        try {
            if (cancellation != null) {
                cancellation.attach(socket);
            }
            socket.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            socket.setSoTimeout(firstResponseTimeoutMs); // the request may wait in the server's queue
            socket.setTcpNoDelay(true);
            return socket;
        } catch (IOException | RuntimeException e) {
            closeQuietly(socket);
            throw e;
        }
    }

    private static void sendFrame(OutputStream out, JsonObject frame) throws IOException {
        FrameCodec.writeFrame(out, frame);
        out.flush();
    }

    /** Reads exactly one frame; EOF, timeouts and malformed frames become {@link FileTransferException}s. */
    private static JsonObject readFrame(InputStream in, String what, boolean uncertain) throws FileTransferException {
        JsonObject frame;
        try {
            frame = FrameCodec.readFrame(in);
        } catch (FrameFormatException e) {
            throw protocolViolation("The server sent an unreadable response", e, uncertain);
        } catch (EOFException e) {
            throw connectionFailed("The server closed the connection while sending " + what, e, uncertain);
        } catch (IOException e) {
            throw connectionFailed("No response (" + what + ") from the file service", e, uncertain);
        }
        if (frame == null) {
            throw connectionFailed("The server closed the connection before sending " + what, null, uncertain);
        }
        return frame;
    }

    /**
     * After a failure, check whether the caller cancelled or left the room; otherwise keep the failure.
     * The uncertainty flag is preserved.
     */
    private FileTransferException reclassify(FileTransferException e, TransferCancellation cancellation, RoomBinding binding) {
        if (e.kind() != FileTransferException.Kind.CONNECTION_FAILED) {
            return e;
        }
        return failureAfter(cancellation, binding, e.getMessage(), e.getCause(), e.isOutcomeUncertain());
    }

    private FileTransferException failureAfter(
            TransferCancellation cancellation,
            RoomBinding binding,
            String message,
            Throwable cause,
            boolean uncertain
    ) {
        if (cancellation != null && cancellation.isCancelled()) {
            return cancelled(uncertain);
        }
        if (bindingChanged(binding)) {
            return new FileTransferException(FileTransferException.Kind.BINDING_CHANGED, null,
                    uncertain ? "You left the room while the upload was finishing; " + UNCERTAIN_MESSAGE
                            : "You left the room, so the transfer was stopped",
                    cause, uncertain);
        }
        return connectionFailed(uncertain ? UNCERTAIN_MESSAGE : message, cause, uncertain);
    }

    private void requireStillCurrent(RoomBinding binding, boolean uncertain) throws FileTransferException {
        if (bindingChanged(binding)) {
            throw new FileTransferException(FileTransferException.Kind.BINDING_CHANGED, null,
                    "Your room changed; the result belongs to a room you are no longer in", null, uncertain);
        }
    }

    private boolean bindingChanged(RoomBinding binding) {
        if (currentBinding == null) {
            return false;
        }
        Optional<RoomBinding> current = currentBinding.get();
        return current == null || current.isEmpty() || !current.get().equals(binding);
    }

    private static FileTransferException local(String code, String message, Throwable cause) {
        return new FileTransferException(FileTransferException.Kind.LOCAL_VALIDATION, code, message, cause, false);
    }

    private static FileTransferException serverRejected(FileProtocolException e, boolean uncertain) {
        return new FileTransferException(FileTransferException.Kind.SERVER_REJECTED, e.errorCode(),
                e.getMessage().isBlank() ? "The server rejected the request (" + e.errorCode() + ")" : e.getMessage(),
                e, uncertain);
    }

    private static FileTransferException protocolViolation(String message, Throwable cause, boolean uncertain) {
        return new FileTransferException(FileTransferException.Kind.PROTOCOL_VIOLATION, null,
                uncertain ? message + ". " + UNCERTAIN_MESSAGE : message, cause, uncertain);
    }

    private static FileTransferException connectionFailed(String message, Throwable cause, boolean uncertain) {
        return new FileTransferException(FileTransferException.Kind.CONNECTION_FAILED, null, message, cause, uncertain);
    }

    private static FileTransferException cancelled(boolean uncertain) {
        return new FileTransferException(FileTransferException.Kind.CANCELLED, null,
                uncertain ? "Upload cancelled after the whole file was sent; " + UNCERTAIN_MESSAGE : "Transfer cancelled",
                null, uncertain);
    }

    private static String newRequestId(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // closing
        }
    }
}
