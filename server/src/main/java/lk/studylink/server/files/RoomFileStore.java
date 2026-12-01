package lk.studylink.server.files;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lk.studylink.shared.config.StudyLinkConfig;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.RoomDefinition;
import lk.studylink.shared.protocol.FileProtocol;
import lk.studylink.shared.protocol.FileTransferRules;

/**
 * Member 3's durable room file store on the host: private staging, verification, atomic publication
 * and the in-memory catalogue of committed files (SRS §5.3, §6.4, F09, F10; plan D5 and D7).
 *
 * <h2>Layout</h2>
 * <pre>
 * &lt;data.dir&gt;/                     (resolved once to an absolute, normalized path)
 *   staging/&lt;uploadToken&gt;/content.bin   bytes while an upload is streaming
 *   staging/&lt;uploadToken&gt;/bundle.json   written by {@link StagedUpload#verify()}
 *   rooms/&lt;roomId&gt;/&lt;fileId&gt;/content.bin  committed, immutable
 *   rooms/&lt;roomId&gt;/&lt;fileId&gt;/bundle.json  {fileId, roomId, name, size, sha256, uploadedAtEpochMs}
 * </pre>
 * Paths are built only from this store's roots, from configured room IDs (validated here as safe
 * directory names) and from server-generated IDs. A display name is never used in a path.
 *
 * <h2>Upload lifecycle</h2>
 * <ol>
 *   <li>{@link #beginUpload} validates the metadata and creates a private staging directory.</li>
 *   <li>The caller streams exactly {@code size} bytes into {@link StagedUpload#openOutputStream()}.</li>
 *   <li>{@link StagedUpload#verify()} runs <b>outside any lock</b>. It closes and fsyncs the content,
 *       checks the byte count, re-reads the file to compute its SHA-256, compares it with the declared
 *       digest, and writes and fsyncs {@code bundle.json}.</li>
 *   <li>{@link #commit(StagedUpload)} is the <b>only</b> step intended to run inside
 *       {@code MembershipView.executeIfCurrent} (S07). Under the catalogue lock it applies the
 *       authoritative per-room limit, moves the staging directory with {@code ATOMIC_MOVE} and inserts
 *       the record. It does no hashing and no bulk I/O.</li>
 *   <li>{@link StagedUpload#discard()} deletes staging data. It is idempotent and never touches a
 *       committed bundle.</li>
 * </ol>
 *
 * <h2>Locking</h2>
 * Lock order: {@code RoomSessionRegistry} lock (when S07 calls {@code commit} inside
 * {@code executeIfCurrent}) → the {@link StagedUpload} monitor → this store's catalogue lock. The
 * store never calls back into membership code, and nothing blocks while holding the catalogue lock
 * except one directory rename.
 *
 * <p>Startup recovery of existing bundles is not implemented here; that is stage S05. A new store
 * starts with an empty catalogue and ignores anything already on disk.
 */
public final class RoomFileStore {

    public static final String STAGING_DIR = "staging";
    public static final String ROOMS_DIR = "rooms";
    public static final String CONTENT_FILE = "content.bin";
    public static final String BUNDLE_FILE = "bundle.json";

    /** Room IDs used as directory names: ASCII letters, digits, {@code _} and {@code -}, at most 64 characters. */
    private static final Pattern SAFE_ROOM_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$");

    /** Windows device names that cannot be used as directory names on any platform this server targets. */
    private static final Set<String> RESERVED_NAMES = buildReservedNames();

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private static final Comparator<FileRecord> LIST_ORDER = Comparator
            .comparingLong(FileRecord::uploadedAtEpochMs)
            .thenComparing(FileRecord::fileId);

    /** Moves a staging directory to its final location. Package-private seam for tests. */
    @FunctionalInterface
    interface DirectoryMover {
        void move(Path source, Path target) throws IOException;
    }

    /** The production mover: a single atomic rename, with no copy fallback. */
    static final DirectoryMover ATOMIC_MOVER =
            (source, target) -> Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);

    /** A committed file: its wire record and the absolute path of its immutable content. */
    public record StoredFile(FileRecord record, Path contentPath) {
        public StoredFile {
            Objects.requireNonNull(record, "record must not be null");
            Objects.requireNonNull(contentPath, "contentPath must not be null");
        }
    }

    private final Path dataRoot;
    private final Path stagingRoot;
    private final Path roomsRoot;
    private final Map<String, Path> roomDirs;
    private final int maxFilesPerRoom;
    private final long maxFileSizeBytes;
    private final LongSupplier clock;
    private final DirectoryMover mover;

    private final ReentrantLock catalogueLock = new ReentrantLock();
    /** roomId → (fileId → stored file). Guarded by {@link #catalogueLock}. */
    private final Map<String, Map<String, StoredFile>> catalogue = new HashMap<>();

    /**
     * Creates a store from the server configuration ({@code data.dir}, {@code rooms.catalog},
     * {@code limits.maxFilesPerRoom}, {@code limits.maxFileSizeBytes}).
     */
    public RoomFileStore(StudyLinkConfig config) throws IOException {
        this(
                Path.of(Objects.requireNonNull(config, "config must not be null").dataDir()),
                config.rooms(),
                config.maxFilesPerRoom(),
                config.maxFileSizeBytes()
        );
    }

    /**
     * Creates the store and its directories: {@code staging/}, {@code rooms/} and one directory per
     * configured room.
     *
     * @param dataDir          the {@code data.dir} path; resolved once to an absolute, normalized path
     * @param rooms            configured rooms; every ID must be a safe directory name
     * @param maxFilesPerRoom  authoritative per-room limit of committed files ({@code >= 1})
     * @param maxFileSizeBytes maximum declared upload size ({@code >= 1})
     * @throws IllegalArgumentException for invalid arguments or an unsafe or duplicate room ID
     * @throws IOException              if the storage directories cannot be created, or if
     *                                  {@code staging/} and {@code rooms/} are on different file stores
     */
    public RoomFileStore(Path dataDir, List<RoomDefinition> rooms, int maxFilesPerRoom, long maxFileSizeBytes)
            throws IOException {
        this(dataDir, rooms, maxFilesPerRoom, maxFileSizeBytes, System::currentTimeMillis, ATOMIC_MOVER);
    }

    RoomFileStore(
            Path dataDir,
            List<RoomDefinition> rooms,
            int maxFilesPerRoom,
            long maxFileSizeBytes,
            LongSupplier clock,
            DirectoryMover mover
    ) throws IOException {
        Objects.requireNonNull(dataDir, "dataDir must not be null");
        Objects.requireNonNull(rooms, "rooms must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.mover = Objects.requireNonNull(mover, "mover must not be null");
        if (rooms.isEmpty()) {
            throw new IllegalArgumentException("At least one room must be configured");
        }
        if (maxFilesPerRoom < 1) {
            throw new IllegalArgumentException("maxFilesPerRoom must be >= 1, but was " + maxFilesPerRoom);
        }
        if (maxFileSizeBytes < 1L) {
            throw new IllegalArgumentException("maxFileSizeBytes must be >= 1, but was " + maxFileSizeBytes);
        }
        this.maxFilesPerRoom = maxFilesPerRoom;
        this.maxFileSizeBytes = maxFileSizeBytes;

        this.dataRoot = dataDir.toAbsolutePath().normalize();
        this.stagingRoot = dataRoot.resolve(STAGING_DIR);
        this.roomsRoot = dataRoot.resolve(ROOMS_DIR);

        Map<String, Path> dirs = new LinkedHashMap<>();
        Set<String> folded = new HashSet<>();
        for (RoomDefinition room : rooms) {
            String id = Objects.requireNonNull(room, "rooms must not contain null").id();
            requireSafeRoomId(id);
            if (!folded.add(id.toLowerCase(Locale.ROOT))) {
                // Case-insensitive file systems (NTFS) would map both IDs to one directory.
                throw new IllegalArgumentException("Room IDs must be unique ignoring case: '" + id + "'");
            }
            dirs.put(id, requireUnder(roomsRoot, roomsRoot.resolve(id)));
        }
        this.roomDirs = Collections.unmodifiableMap(dirs);

        createDirectory(dataRoot);
        createDirectory(stagingRoot);
        createDirectory(roomsRoot);
        for (Path dir : roomDirs.values()) {
            createDirectory(dir);
        }
        if (!Files.getFileStore(stagingRoot).equals(Files.getFileStore(roomsRoot))) {
            throw new IOException("Staging directory " + stagingRoot + " and rooms directory " + roomsRoot
                    + " are on different file stores; atomic publication would be impossible");
        }
        for (String id : roomDirs.keySet()) {
            catalogue.put(id, new HashMap<>());
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Accessors
    // ---------------------------------------------------------------------------------------------

    /** The absolute, normalized {@code data.dir}. */
    public Path dataRoot() {
        return dataRoot;
    }

    /** {@code <data.dir>/staging}. */
    public Path stagingRoot() {
        return stagingRoot;
    }

    /** {@code <data.dir>/rooms}. */
    public Path roomsRoot() {
        return roomsRoot;
    }

    /** Configured room IDs, in configuration order. */
    public List<String> roomIds() {
        return List.copyOf(roomDirs.keySet());
    }

    public int maxFilesPerRoom() {
        return maxFilesPerRoom;
    }

    public long maxFileSizeBytes() {
        return maxFileSizeBytes;
    }

    // ---------------------------------------------------------------------------------------------
    // Catalogue queries
    // ---------------------------------------------------------------------------------------------

    /**
     * Returns an immutable snapshot of the room's committed files, ordered by ascending
     * {@code uploadedAtEpochMs} and then {@code fileId}.
     *
     * @throws IllegalArgumentException if {@code roomId} is not a configured room
     */
    public List<FileRecord> list(String roomId) {
        requireRoom(roomId);
        catalogueLock.lock();
        try {
            List<FileRecord> records = new ArrayList<>(catalogue.get(roomId).size());
            for (StoredFile stored : catalogue.get(roomId).values()) {
                records.add(stored.record());
            }
            records.sort(LIST_ORDER);
            return List.copyOf(records);
        } finally {
            catalogueLock.unlock();
        }
    }

    /**
     * Finds a committed file of {@code roomId}. A malformed ID, an unknown ID and another room's ID all
     * give an empty result. The ID is validated before it is used anywhere.
     *
     * @throws IllegalArgumentException if {@code roomId} is not a configured room
     */
    public Optional<StoredFile> find(String roomId, String fileId) {
        requireRoom(roomId);
        if (!FileTransferRules.isValidFileId(fileId)) {
            return Optional.empty();
        }
        catalogueLock.lock();
        try {
            return Optional.ofNullable(catalogue.get(roomId).get(fileId));
        } finally {
            catalogueLock.unlock();
        }
    }

    /**
     * Returns the number of committed files in a room.
     *
     * @throws IllegalArgumentException if {@code roomId} is not a configured room
     */
    public int committedCount(String roomId) {
        requireRoom(roomId);
        catalogueLock.lock();
        try {
            return catalogue.get(roomId).size();
        } finally {
            catalogueLock.unlock();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Uploads
    // ---------------------------------------------------------------------------------------------

    /**
     * Validates upload metadata and creates a private staging directory with a server-generated token.
     * The per-room limit is not checked here: the caller does the soft pre-check with
     * {@link #committedCount}, and {@link #commit} applies the authoritative check.
     *
     * @param roomId room the upload will be published to (must be configured)
     * @param name   display name (validated, never used in a path)
     * @param size   declared size in bytes
     * @param sha256 declared SHA-256 hex digest (either case)
     * @throws IllegalArgumentException if {@code roomId} is not a configured room
     * @throws FileStoreException       {@code INVALID_FILE} (name or empty size), {@code TOO_LARGE},
     *                                  {@code BAD_REQUEST} (malformed digest), or {@code STORAGE_ERROR}
     */
    public StagedUpload beginUpload(String roomId, String name, long size, String sha256) throws FileStoreException {
        requireRoom(roomId);
        Objects.requireNonNull(name, "name must not be null");
        Optional<String> nameError = FileTransferRules.validateDisplayName(name);
        if (nameError.isPresent()) {
            throw new FileStoreException(nameError.get(), "Invalid file name");
        }
        Optional<String> sizeError = FileTransferRules.validateSize(size, maxFileSizeBytes);
        if (sizeError.isPresent()) {
            throw new FileStoreException(sizeError.get(), FileProtocol.ERR_TOO_LARGE.equals(sizeError.get())
                    ? "File exceeds the maximum upload size of " + maxFileSizeBytes + " bytes"
                    : "File is empty: size must be at least 1 byte");
        }
        Optional<String> digestError = FileTransferRules.validateSha256(sha256);
        if (digestError.isPresent()) {
            throw new FileStoreException(digestError.get(), "sha256 must be exactly 64 hexadecimal characters");
        }
        Path dir = requireUnder(stagingRoot, stagingRoot.resolve("u-" + UUID.randomUUID()));
        try {
            Files.createDirectory(dir);
        } catch (IOException e) {
            throw new FileStoreException(FileProtocol.ERR_STORAGE_ERROR,
                    "Could not create staging directory: " + e.getMessage(), e);
        }
        return new StagedUpload(roomId, name, size, FileTransferRules.normalizeSha256(sha256),
                FileTransferRules.newFileId(), dir);
    }

    /**
     * Publishes a verified upload. This is the short commit step intended for
     * {@code MembershipView.executeIfCurrent}. Under the catalogue lock it:
     * <ol>
     *   <li>checks the room's committed count against the limit ({@code ROOM_FILE_LIMIT});</li>
     *   <li>refuses to overwrite an existing ID or directory ({@code STORAGE_ERROR});</li>
     *   <li>moves the staging directory to {@code rooms/<roomId>/<fileId>} with {@code ATOMIC_MOVE}
     *       ({@code STORAGE_ERROR} if unsupported or failing, never a copy fallback);</li>
     *   <li>inserts the record into the catalogue only after the move succeeds.</li>
     * </ol>
     * On any failure the staging directory is discarded after the catalogue lock is released, and
     * nothing becomes visible.
     *
     * @return the committed record
     * @throws IllegalArgumentException if the upload belongs to another store
     * @throws IllegalStateException    if the upload is not verified, or is already committed or discarded
     * @throws FileStoreException       {@code ROOM_FILE_LIMIT} or {@code STORAGE_ERROR}
     */
    public FileRecord commit(StagedUpload upload) throws FileStoreException {
        Objects.requireNonNull(upload, "upload must not be null");
        if (upload.store() != this) {
            throw new IllegalArgumentException("Upload belongs to a different RoomFileStore");
        }
        synchronized (upload) {
            if (upload.state != UploadState.VERIFIED) {
                throw new IllegalStateException("Upload cannot be committed in state " + upload.state);
            }
            FileRecord record = upload.record;
            Path target = requireUnder(roomDirs.get(upload.roomId), roomDirs.get(upload.roomId).resolve(record.fileId()));
            FileStoreException failure = null;

            catalogueLock.lock();
            try {
                Map<String, StoredFile> room = catalogue.get(upload.roomId);
                if (room.size() >= maxFilesPerRoom) {
                    failure = new FileStoreException(FileProtocol.ERR_ROOM_FILE_LIMIT,
                            "Room already holds the maximum of " + maxFilesPerRoom + " files");
                } else if (room.containsKey(record.fileId()) || Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    failure = new FileStoreException(FileProtocol.ERR_STORAGE_ERROR,
                            "Refusing to overwrite existing file " + record.fileId());
                } else {
                    try {
                        mover.move(upload.dir, target);
                        room.put(record.fileId(), new StoredFile(record, target.resolve(CONTENT_FILE)));
                        upload.state = UploadState.COMMITTED;
                    } catch (AtomicMoveNotSupportedException e) {
                        failure = new FileStoreException(FileProtocol.ERR_STORAGE_ERROR,
                                "Atomic directory move is not supported by the host file system", e);
                    } catch (FileAlreadyExistsException e) {
                        failure = new FileStoreException(FileProtocol.ERR_STORAGE_ERROR,
                                "Refusing to overwrite existing file " + record.fileId(), e);
                    } catch (IOException e) {
                        failure = new FileStoreException(FileProtocol.ERR_STORAGE_ERROR,
                                "Could not publish file: " + e.getMessage(), e);
                    }
                }
            } finally {
                catalogueLock.unlock();
            }

            if (failure != null) {
                upload.discardLocked();
                throw failure;
            }
            return record;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // StagedUpload
    // ---------------------------------------------------------------------------------------------

    enum UploadState { OPEN, VERIFIED, COMMITTED, DISCARDED }

    /**
     * One upload being staged. It is thread-safe: every method is synchronized on the instance, so a
     * {@link #discard()} from another thread cannot interleave with {@link #verify()} or
     * {@link RoomFileStore#commit}.
     */
    public final class StagedUpload {

        private final String roomId;
        private final String name;
        private final long declaredSize;
        private final String declaredSha256;
        private final String fileId;
        private final Path dir;
        private final Path contentPath;

        private UploadState state = UploadState.OPEN;
        private FileChannel channel;
        private CountingOutputStream stream;
        private boolean streamOpened;
        private FileRecord record;

        private StagedUpload(String roomId, String name, long declaredSize, String declaredSha256, String fileId, Path dir) {
            this.roomId = roomId;
            this.name = name;
            this.declaredSize = declaredSize;
            this.declaredSha256 = declaredSha256;
            this.fileId = fileId;
            this.dir = dir;
            this.contentPath = dir.resolve(CONTENT_FILE);
        }

        RoomFileStore store() {
            return RoomFileStore.this;
        }

        public String roomId() {
            return roomId;
        }

        public String name() {
            return name;
        }

        public long declaredSize() {
            return declaredSize;
        }

        /** Declared digest in canonical lowercase form. */
        public String declaredSha256() {
            return declaredSha256;
        }

        /** The server-generated file ID this upload will be published under. */
        public String fileId() {
            return fileId;
        }

        /** Path of the staged content ({@code staging/<token>/content.bin}). */
        public Path contentPath() {
            return contentPath;
        }

        /** Private staging directory of this upload. */
        Path stagingDirectory() {
            return dir;
        }

        synchronized UploadState state() {
            return state;
        }

        /** Bytes written so far through {@link #openOutputStream()}. */
        public synchronized long bytesWritten() {
            return stream == null ? 0L : stream.count;
        }

        /**
         * Opens the stream for the upload's content. It can be opened only once and only while the
         * upload is open. Writing more than the declared size throws {@link IOException}. Closing the
         * stream fsyncs the content; {@link #verify()} closes it if the caller has not.
         *
         * @throws FileStoreException {@code STORAGE_ERROR} if the content file cannot be created
         */
        public synchronized OutputStream openOutputStream() throws FileStoreException {
            if (state != UploadState.OPEN) {
                throw new IllegalStateException("Upload is " + state);
            }
            if (streamOpened) {
                throw new IllegalStateException("Output stream was already opened");
            }
            try {
                channel = FileChannel.open(contentPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (IOException e) {
                throw new FileStoreException(FileProtocol.ERR_STORAGE_ERROR,
                        "Could not create staged content: " + e.getMessage(), e);
            }
            streamOpened = true;
            stream = new CountingOutputStream(channel, declaredSize);
            return stream;
        }

        /**
         * Verifies the staged content and prepares the bundle. Call it <b>outside</b> any membership lock.
         * <ol>
         *   <li>Closes and fsyncs the content stream.</li>
         *   <li>Checks the on-disk byte count equals the declared size (otherwise {@code INVALID_FILE}).</li>
         *   <li>Re-reads the file and computes its SHA-256 (otherwise {@code INVALID_FILE}, "SHA-256 mismatch").</li>
         *   <li>Writes and fsyncs {@code bundle.json} with all six fields. {@code uploadedAtEpochMs} is taken
         *       here, immediately before publication.</li>
         * </ol>
         * On failure the upload is discarded before the exception is thrown.
         *
         * @throws IllegalStateException if the upload is not open (already verified, committed or discarded)
         * @throws FileStoreException    {@code INVALID_FILE} or {@code STORAGE_ERROR}
         */
        public synchronized FileRecord verify() throws FileStoreException {
            if (state != UploadState.OPEN) {
                throw new IllegalStateException("Upload cannot be verified in state " + state);
            }
            try {
                closeStream();
                long actual = Files.exists(contentPath, LinkOption.NOFOLLOW_LINKS) ? Files.size(contentPath) : 0L;
                boolean overflow = stream != null && stream.overflowed;
                if (overflow || actual > declaredSize) {
                    throw new FileStoreException(FileProtocol.ERR_INVALID_FILE,
                            "Upload exceeded its declared size of " + declaredSize + " bytes");
                }
                if (actual < declaredSize) {
                    throw new FileStoreException(FileProtocol.ERR_INVALID_FILE,
                            "Upload truncated after " + actual + " of " + declaredSize + " bytes");
                }
                String actualSha = FileTransferRules.sha256Hex(contentPath);
                if (!actualSha.equals(declaredSha256)) {
                    throw new FileStoreException(FileProtocol.ERR_INVALID_FILE, "SHA-256 mismatch");
                }
                FileRecord verified = new FileRecord(fileId, name, declaredSize, declaredSha256, clock.getAsLong());
                writeBundle(dir.resolve(BUNDLE_FILE), roomId, verified);
                record = verified;
                state = UploadState.VERIFIED;
                return verified;
            } catch (FileStoreException e) {
                discardLocked();
                throw e;
            } catch (IOException e) {
                discardLocked();
                throw new FileStoreException(FileProtocol.ERR_STORAGE_ERROR,
                        "Could not verify staged upload: " + e.getMessage(), e);
            }
        }

        /**
         * Closes any open stream and deletes this upload's staging directory. It is idempotent and does
         * nothing after a successful commit, so a committed bundle is never deleted. Deletion failures
         * are swallowed (best effort); S05 startup recovery clears whatever remains in {@code staging/}.
         */
        public synchronized void discard() {
            discardLocked();
        }

        private void discardLocked() {
            if (state == UploadState.COMMITTED || state == UploadState.DISCARDED) {
                return;
            }
            state = UploadState.DISCARDED;
            try {
                closeStream();
            } catch (IOException ignored) {
                // The directory is deleted below regardless.
            }
            deleteStagingTree(dir);
        }

        private void closeStream() throws IOException {
            if (stream != null && !stream.closed) {
                stream.close();
            } else if (channel != null && channel.isOpen()) {
                channel.close();
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------------------------------

    /** Counts bytes, refuses writes beyond the declared size, and fsyncs on close. */
    private static final class CountingOutputStream extends OutputStream {
        private final FileChannel channel;
        private final OutputStream delegate;
        private final long limit;
        private long count;
        private boolean overflowed;
        private boolean closed;

        CountingOutputStream(FileChannel channel, long limit) {
            this.channel = channel;
            this.delegate = Channels.newOutputStream(channel);
            this.limit = limit;
        }

        @Override
        public void write(int b) throws IOException {
            ensureCapacity(1);
            delegate.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            ensureCapacity(len);
            delegate.write(b, off, len);
            count += len;
        }

        private void ensureCapacity(int len) throws IOException {
            if (closed) {
                throw new IOException("Staged content stream is closed");
            }
            if (count + len > limit) {
                overflowed = true;
                throw new IOException("Upload exceeds its declared size of " + limit + " bytes");
            }
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try {
                if (channel.isOpen()) {
                    channel.force(true);
                }
            } finally {
                channel.close();
            }
        }
    }

    private static void writeBundle(Path bundlePath, String roomId, FileRecord record) throws IOException {
        JsonObject json = new JsonObject();
        json.addProperty("fileId", record.fileId());
        json.addProperty("roomId", roomId);
        json.addProperty("name", record.name());
        json.addProperty("size", record.size());
        json.addProperty("sha256", record.sha256());
        json.addProperty("uploadedAtEpochMs", record.uploadedAtEpochMs());
        byte[] bytes = GSON.toJson(json).getBytes(StandardCharsets.UTF_8);
        try (FileChannel out = FileChannel.open(bundlePath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                out.write(buffer);
            }
            out.force(true);
        }
    }

    /** Recursively deletes a staging directory, best effort, refusing anything outside {@code staging/}. */
    private void deleteStagingTree(Path dir) {
        Path normalized = dir.toAbsolutePath().normalize();
        if (!normalized.startsWith(stagingRoot) || normalized.equals(stagingRoot)) {
            throw new IllegalStateException("Refusing to delete outside the staging area: " + normalized);
        }
        if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(normalized)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // Best effort; leftovers are removed by S05 startup recovery.
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Best effort, as above.
        }
    }

    private void requireRoom(String roomId) {
        if (roomId == null || !roomDirs.containsKey(roomId)) {
            throw new IllegalArgumentException("Unknown room: " + roomId);
        }
    }

    private static void requireSafeRoomId(String id) {
        if (!SAFE_ROOM_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Room ID '" + id
                    + "' is not a safe directory name (allowed: letters, digits, '_' and '-', at most 64 characters)");
        }
        if (RESERVED_NAMES.contains(id.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Room ID '" + id + "' is a reserved device name");
        }
    }

    private static Path requireUnder(Path parent, Path candidate) {
        Path normalized = candidate.toAbsolutePath().normalize();
        if (!normalized.startsWith(parent) || normalized.equals(parent)) {
            throw new IllegalArgumentException("Path escapes its storage root: " + candidate);
        }
        return normalized;
    }

    private static void createDirectory(Path dir) throws IOException {
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Storage path exists but is not a directory: " + dir);
        }
        Files.createDirectories(dir);
    }

    private static Set<String> buildReservedNames() {
        Set<String> names = new HashSet<>(Set.of("con", "prn", "aux", "nul"));
        for (int i = 1; i <= 9; i++) {
            names.add("com" + i);
            names.add("lpt" + i);
        }
        return Set.copyOf(names);
    }
}
