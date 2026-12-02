package lk.studylink.shared.protocol;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.RoomBinding;

/**
 * Builders and strict parsers for Member 3's file-transfer messages on port {@code 45403}
 * ({@code FILE_LIST}, {@code FILE_PUT}, {@code FILE_GET}), exactly as frozen in protocol.md §3.4.
 *
 * <p>This class only converts between {@link JsonObject} frames and typed values. Framing is done by
 * {@link FrameCodec}; sockets, raw file bytes, membership checks and storage belong to the server and
 * client modules.
 *
 * <p><b>Reuse.</b> Envelopes are built with {@link ChatProtocol#buildSuccessResponse} and
 * {@link ChatProtocol#buildErrorResponse}, and strings are read with
 * {@link ChatProtocol#extractStrictString}. Numbers are <em>not</em> read with
 * {@link ChatProtocol#extractStrictLong} or {@link ChatProtocol#hasSupportedProtocolVersion}: those
 * accept values outside the {@code long} range by silently wrapping them (for example
 * {@code 18446744073709551617} becomes {@code 1}), and accept {@code v = 1.0000000000000001}.
 * §3.4 requires exact integral values, so this class uses exact {@link BigDecimal} checks.
 *
 * <p><b>Request IDs (C1, C8).</b> Builders reject a request ID that is blank or has surrounding
 * whitespace; they never trim it. The request parser accepts any non-blank string {@code id} and
 * returns it verbatim, so the server echoes exactly what it received. A request without a non-blank
 * string {@code id} causes a {@link FrameFormatException}; the server then closes the connection
 * without a response.
 */
public final class FileProtocol {

    public static final String OP_FILE_LIST = "FILE_LIST";
    public static final String OP_FILE_PUT = "FILE_PUT";
    public static final String OP_FILE_GET = "FILE_GET";

    public static final String STATUS_READY = "READY";
    public static final String STATUS_COMMITTED = "COMMITTED";
    public static final String STATUS_SENDING = "SENDING";

    // Existing protocol codes: aliases of the existing constants, never redefined.
    public static final String ERR_BAD_REQUEST = FileTransferRules.ERR_BAD_REQUEST;
    public static final String ERR_UNSUPPORTED_VERSION = ChatProtocol.ERR_UNSUPPORTED_VERSION;
    public static final String ERR_UNSUPPORTED_OP = ChatProtocol.ERR_UNSUPPORTED_OP;
    public static final String ERR_STALE_BINDING = ChatProtocol.ERR_STALE_BINDING;
    public static final String ERR_TOO_LARGE = FileTransferRules.ERR_TOO_LARGE;
    public static final String ERR_INVALID_FILE = FileTransferRules.ERR_INVALID_FILE;

    // Codes listed in protocol.md §3.2 that had no constant before M3.
    public static final String ERR_ROOM_FILE_LIMIT = "ROOM_FILE_LIMIT";
    public static final String ERR_BUSY = "BUSY";
    // Additive M3 codes (protocol.md §3.2, §3.4.8).
    public static final String ERR_FILE_NOT_FOUND = "FILE_NOT_FOUND";
    public static final String ERR_STORAGE_ERROR = "STORAGE_ERROR";

    /** Every error code a file-transfer response may carry (protocol.md §3.4.8). */
    public static final Set<String> ERROR_CODES = Set.of(
            ERR_BAD_REQUEST,
            ERR_UNSUPPORTED_VERSION,
            ERR_UNSUPPORTED_OP,
            ERR_STALE_BINDING,
            ERR_TOO_LARGE,
            ERR_INVALID_FILE,
            ERR_ROOM_FILE_LIMIT,
            ERR_BUSY,
            ERR_FILE_NOT_FOUND,
            ERR_STORAGE_ERROR
    );

    private static final BigDecimal MAX_LONG = BigDecimal.valueOf(Long.MAX_VALUE);

    private FileProtocol() {
    }

    // ---------------------------------------------------------------------------------------------
    // Parsed request types
    // ---------------------------------------------------------------------------------------------

    /** A structurally valid file request. Membership ({@code STALE_BINDING}) is checked by the server. */
    public sealed interface FileRequest permits ListRequest, PutRequest, GetRequest {
        /** The request ID exactly as received (never trimmed). */
        String requestId();

        /** The binding built from {@code data.sessionId/roomId/revision}. */
        RoomBinding binding();
    }

    /** A parsed {@code FILE_LIST} request. */
    public record ListRequest(String requestId, RoomBinding binding) implements FileRequest {
        public ListRequest {
            Objects.requireNonNull(requestId, "requestId must not be null");
            Objects.requireNonNull(binding, "binding must not be null");
        }
    }

    /**
     * A parsed {@code FILE_PUT} request whose name, size and digest have all passed §3.4.4 validation.
     *
     * @param sha256 declared digest in canonical lowercase form
     */
    public record PutRequest(String requestId, RoomBinding binding, String name, long size, String sha256)
            implements FileRequest {
        public PutRequest {
            Objects.requireNonNull(requestId, "requestId must not be null");
            Objects.requireNonNull(binding, "binding must not be null");
            Objects.requireNonNull(name, "name must not be null");
            Objects.requireNonNull(sha256, "sha256 must not be null");
        }
    }

    /**
     * A parsed {@code FILE_GET} request. {@code fileId} is any string exactly as received: a
     * malformed ID is <em>not</em> a parse error, because the server must check the binding first and
     * then answer {@code FILE_NOT_FOUND} (§3.4.7, C2, C4).
     */
    public record GetRequest(String requestId, RoomBinding binding, String fileId) implements FileRequest {
        public GetRequest {
            Objects.requireNonNull(requestId, "requestId must not be null");
            Objects.requireNonNull(binding, "binding must not be null");
            Objects.requireNonNull(fileId, "fileId must not be null");
        }

        /** {@code true} if {@code fileId} matches {@link FileTransferRules#FILE_ID_PATTERN}. */
        public boolean hasWellFormedFileId() {
            return FileTransferRules.isValidFileId(fileId);
        }
    }

    /** A parsed successful {@code FILE_LIST} response. */
    public record FileListResponse(String roomId, List<FileRecord> files) {
        public FileListResponse {
            Objects.requireNonNull(roomId, "roomId must not be null");
            files = List.copyOf(Objects.requireNonNull(files, "files must not be null"));
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Request builders (client side)
    // ---------------------------------------------------------------------------------------------

    /** Builds {@code {"v":1,"id":..,"op":"FILE_LIST","data":{sessionId,roomId,revision}}}. */
    public static JsonObject buildListRequest(String requestId, RoomBinding binding) {
        return buildRequest(requestId, OP_FILE_LIST, bindingData(binding));
    }

    /**
     * Builds a {@code FILE_PUT} metadata request. The digest is written in canonical lowercase.
     *
     * @throws IllegalArgumentException if the request ID has surrounding whitespace or is blank, the
     *                                  name is invalid, {@code size < 1}, or the digest is malformed
     */
    public static JsonObject buildPutRequest(
            String requestId,
            RoomBinding binding,
            String name,
            long size,
            String sha256
    ) {
        Objects.requireNonNull(name, "name must not be null");
        if (!FileTransferRules.isValidDisplayName(name)) {
            throw new IllegalArgumentException("name is not a valid display file name");
        }
        if (size < 1L) {
            throw new IllegalArgumentException("size must be >= 1, but was " + size);
        }
        String canonicalSha = FileTransferRules.normalizeSha256(sha256);
        JsonObject data = bindingData(binding);
        data.addProperty("name", name);
        data.addProperty("size", size);
        data.addProperty("sha256", canonicalSha);
        return buildRequest(requestId, OP_FILE_PUT, data);
    }

    /**
     * Builds a {@code FILE_GET} request.
     *
     * @throws IllegalArgumentException if the request ID is invalid or {@code fileId} is not a
     *                                  well-formed server file ID
     */
    public static JsonObject buildGetRequest(String requestId, RoomBinding binding, String fileId) {
        if (!FileTransferRules.isValidFileId(fileId)) {
            throw new IllegalArgumentException("fileId is not a well-formed server file ID: " + fileId);
        }
        JsonObject data = bindingData(binding);
        data.addProperty("fileId", fileId);
        return buildRequest(requestId, OP_FILE_GET, data);
    }

    // ---------------------------------------------------------------------------------------------
    // Response builders (server side)
    // ---------------------------------------------------------------------------------------------

    /** Builds a {@code FILE_LIST} success: {@code data = {roomId, files}}, with no {@code status} field. */
    public static JsonObject buildListResponse(String requestId, String roomId, List<FileRecord> files) {
        Objects.requireNonNull(roomId, "roomId must not be null");
        if (roomId.isBlank()) {
            throw new IllegalArgumentException("roomId must not be blank");
        }
        Objects.requireNonNull(files, "files must not be null");
        JsonArray array = new JsonArray();
        for (FileRecord record : files) {
            array.add(toJson(Objects.requireNonNull(record, "files must not contain null")));
        }
        JsonObject data = new JsonObject();
        data.addProperty("roomId", roomId);
        data.add("files", array);
        return ChatProtocol.buildSuccessResponse(requireEchoRequestId(requestId), data);
    }

    /** Builds {@code {"v":1,"id":..,"ok":true,"data":{"status":"READY"}}}. */
    public static JsonObject buildReadyResponse(String requestId) {
        JsonObject data = new JsonObject();
        data.addProperty("status", STATUS_READY);
        return ChatProtocol.buildSuccessResponse(requireEchoRequestId(requestId), data);
    }

    /** Builds the final upload receipt: {@code data = {"status":"COMMITTED","file":{record}}}. */
    public static JsonObject buildCommittedResponse(String requestId, FileRecord file) {
        return buildStatusWithFile(requestId, STATUS_COMMITTED, file);
    }

    /** Builds the download header: {@code data = {"status":"SENDING","file":{record}}}. */
    public static JsonObject buildSendingResponse(String requestId, FileRecord file) {
        return buildStatusWithFile(requestId, STATUS_SENDING, file);
    }

    /**
     * Builds an error response {@code {"v":1,"id":..,"ok":false,"error":{"code":..,"message":..}}}.
     *
     * @param requestId request ID to echo verbatim; {@code null} is allowed <b>only</b> for
     *                  {@link #ERR_BUSY} (written as JSON {@code null})
     * @param code      one of {@link #ERROR_CODES}
     * @param message   human-readable message (non-null)
     * @throws IllegalArgumentException for an unknown code, a blank ID, or a {@code null} ID with a
     *                                  code other than {@code BUSY}
     */
    public static JsonObject buildErrorResponse(String requestId, String code, String message) {
        Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(message, "message must not be null");
        if (!ERROR_CODES.contains(code)) {
            throw new IllegalArgumentException("Unknown file-transfer error code: " + code);
        }
        if (requestId == null) {
            if (!ERR_BUSY.equals(code)) {
                throw new IllegalArgumentException("A null request id is only allowed for BUSY");
            }
        } else {
            requireEchoRequestId(requestId);
        }
        return ChatProtocol.buildErrorResponse(requestId, code, message);
    }

    /** Builds an error response for a rejected request. */
    public static JsonObject buildErrorResponse(FileProtocolException error) {
        Objects.requireNonNull(error, "error must not be null");
        return buildErrorResponse(error.requestId(), error.errorCode(), error.getMessage());
    }

    /** Serializes a file record with exactly the five §3.4.4 fields, in contract order. */
    public static JsonObject toJson(FileRecord file) {
        Objects.requireNonNull(file, "file must not be null");
        JsonObject json = new JsonObject();
        json.addProperty("fileId", file.fileId());
        json.addProperty("name", file.name());
        json.addProperty("size", file.size());
        json.addProperty("sha256", file.sha256());
        json.addProperty("uploadedAtEpochMs", file.uploadedAtEpochMs());
        return json;
    }

    // ---------------------------------------------------------------------------------------------
    // Request parser (server side)
    // ---------------------------------------------------------------------------------------------

    /**
     * Strictly parses one file request frame, applying the §3.4.2 / C4 check order.
     *
     * <ol>
     *   <li>Non-blank string {@code id}, else {@link FrameFormatException} (close, no response).</li>
     *   <li>{@code v} exactly {@code 1} → {@code UNSUPPORTED_VERSION}.</li>
     *   <li>{@code op} non-blank string → {@code BAD_REQUEST}.</li>
     *   <li>{@code data} is an object → {@code BAD_REQUEST}.</li>
     *   <li>Known {@code op} → {@code UNSUPPORTED_OP}.</li>
     *   <li>Operation fields. For {@code FILE_PUT}: field presence/types and binding → {@code BAD_REQUEST};
     *       digest format → {@code BAD_REQUEST}; name → {@code INVALID_FILE}; size → {@code INVALID_FILE}
     *       or {@code TOO_LARGE}. For {@code FILE_GET}: binding and string {@code fileId} →
     *       {@code BAD_REQUEST} (a malformed ID string is returned, not rejected).</li>
     * </ol>
     * Membership ({@code STALE_BINDING}), the room limit and file lookup are the server's job.
     *
     * @param frame            decoded request frame (non-null)
     * @param maxFileSizeBytes configured upload limit, for example {@code config.maxFileSizeBytes()} ({@code >= 1})
     * @throws FrameFormatException  if the frame has no non-blank string {@code id}
     * @throws FileProtocolException if the request is rejected; carries the code and the verbatim {@code id}
     */
    public static FileRequest parseRequest(JsonObject frame, long maxFileSizeBytes)
            throws FrameFormatException, FileProtocolException {
        Objects.requireNonNull(frame, "frame must not be null");
        if (maxFileSizeBytes < 1L) {
            throw new IllegalArgumentException("maxFileSizeBytes must be >= 1, but was " + maxFileSizeBytes);
        }

        String requestId = ChatProtocol.extractStrictString(frame, "id");
        if (requestId == null || requestId.isBlank()) {
            throw new FrameFormatException("File request has no non-blank string 'id'; closing without a response");
        }
        if (!isExactlyProtocolVersion(frame)) {
            throw reject(ERR_UNSUPPORTED_VERSION, requestId, "Unsupported or missing protocol version 'v' (expected 1)");
        }
        String op = ChatProtocol.extractStrictString(frame, "op");
        if (op == null || op.isBlank()) {
            throw reject(ERR_BAD_REQUEST, requestId, "Request field 'op' must be a non-blank string");
        }
        JsonElement dataElement = frame.get("data");
        if (dataElement == null || !dataElement.isJsonObject()) {
            throw reject(ERR_BAD_REQUEST, requestId, "Request field 'data' must be a JSON object");
        }
        JsonObject data = dataElement.getAsJsonObject();

        return switch (op) {
            case OP_FILE_LIST -> new ListRequest(requestId, parseBinding(data, requestId));
            case OP_FILE_PUT -> parsePut(requestId, data, maxFileSizeBytes);
            case OP_FILE_GET -> parseGet(requestId, data);
            default -> throw reject(ERR_UNSUPPORTED_OP, requestId, "Unsupported file operation: '" + op + "'");
        };
    }

    private static PutRequest parsePut(String requestId, JsonObject data, long maxFileSizeBytes)
            throws FileProtocolException {
        // Step 1: presence and JSON types (BAD_REQUEST).
        RoomBinding binding = parseBinding(data, requestId);
        String name = ChatProtocol.extractStrictString(data, "name");
        if (name == null) {
            throw reject(ERR_BAD_REQUEST, requestId, "FILE_PUT requires a string 'name'");
        }
        BigDecimal sizeNumber = integralNumber(data, "size");
        if (sizeNumber == null) {
            throw reject(ERR_BAD_REQUEST, requestId, "FILE_PUT requires an integral numeric 'size'");
        }
        String sha256 = ChatProtocol.extractStrictString(data, "sha256");
        if (sha256 == null) {
            throw reject(ERR_BAD_REQUEST, requestId, "FILE_PUT requires a string 'sha256'");
        }
        // Step 2: digest format (BAD_REQUEST).
        Optional<String> digestError = FileTransferRules.validateSha256(sha256);
        if (digestError.isPresent()) {
            throw reject(digestError.get(), requestId, "sha256 must be exactly 64 hexadecimal characters");
        }
        // Step 3: display name (INVALID_FILE).
        Optional<String> nameError = FileTransferRules.validateDisplayName(name);
        if (nameError.isPresent()) {
            throw reject(nameError.get(), requestId,
                    "Invalid file name: must be a .pdf or .txt basename of at most "
                            + FileTransferRules.MAX_DISPLAY_NAME_UTF8_BYTES
                            + " UTF-8 bytes without separators or control characters");
        }
        // Step 4: size (INVALID_FILE / TOO_LARGE). Integral values outside the long range are clamped
        // by sign, so they are still reported as empty (negative) or too large (positive), never wrapped.
        long size = clampToLong(sizeNumber);
        Optional<String> sizeError = FileTransferRules.validateSize(size, maxFileSizeBytes);
        if (sizeError.isPresent()) {
            String message = ERR_TOO_LARGE.equals(sizeError.get())
                    ? "File exceeds the maximum upload size of " + maxFileSizeBytes + " bytes"
                    : "File is empty: size must be at least 1 byte";
            throw reject(sizeError.get(), requestId, message);
        }
        return new PutRequest(requestId, binding, name, size, FileTransferRules.normalizeSha256(sha256));
    }

    private static GetRequest parseGet(String requestId, JsonObject data) throws FileProtocolException {
        RoomBinding binding = parseBinding(data, requestId);
        String fileId = ChatProtocol.extractStrictString(data, "fileId");
        if (fileId == null) {
            throw reject(ERR_BAD_REQUEST, requestId, "FILE_GET requires a string 'fileId'");
        }
        return new GetRequest(requestId, binding, fileId);
    }

    /**
     * Parses the binding fields directly inside {@code data} (§3.4.3).
     *
     * @throws FileProtocolException {@code BAD_REQUEST} for a missing or wrong-typed field, a blank
     *                               string, or a {@code revision} that is not an integral value {@code >= 1}
     */
    public static RoomBinding parseBinding(JsonObject data, String requestId) throws FileProtocolException {
        Objects.requireNonNull(data, "data must not be null");
        String sessionId = ChatProtocol.extractStrictString(data, "sessionId");
        String roomId = ChatProtocol.extractStrictString(data, "roomId");
        Long revision = exactLong(data, "revision");
        if (sessionId == null || sessionId.isBlank()
                || roomId == null || roomId.isBlank()
                || revision == null || revision < 1L) {
            throw reject(ERR_BAD_REQUEST, requestId,
                    "Binding requires non-blank sessionId, roomId, and integral revision >= 1");
        }
        return new RoomBinding(sessionId, roomId, revision);
    }

    // ---------------------------------------------------------------------------------------------
    // Response parsers (client side)
    // ---------------------------------------------------------------------------------------------

    /**
     * Parses a {@code FILE_LIST} response.
     *
     * @throws FileProtocolException if the server replied {@code ok:false}
     * @throws FrameFormatException  if the response is malformed or does not correlate to {@code expectedRequestId}
     */
    public static FileListResponse parseListResponse(JsonObject frame, String expectedRequestId)
            throws FrameFormatException, FileProtocolException {
        JsonObject data = requireSuccessData(frame, expectedRequestId);
        String roomId = ChatProtocol.extractStrictString(data, "roomId");
        if (roomId == null || roomId.isBlank()) {
            throw new FrameFormatException("FILE_LIST response requires a non-blank string 'roomId'");
        }
        JsonElement filesElement = data.get("files");
        if (filesElement == null || !filesElement.isJsonArray()) {
            throw new FrameFormatException("FILE_LIST response requires a 'files' array");
        }
        List<FileRecord> files = new ArrayList<>();
        for (JsonElement element : filesElement.getAsJsonArray()) {
            if (!element.isJsonObject()) {
                throw new FrameFormatException("FILE_LIST 'files' must contain only file record objects");
            }
            files.add(parseFileRecord(element.getAsJsonObject()));
        }
        return new FileListResponse(roomId, files);
    }

    /** Verifies a {@code READY} response to a {@code FILE_PUT}; raw bytes may be sent only after it returns. */
    public static void parseReadyResponse(JsonObject frame, String expectedRequestId)
            throws FrameFormatException, FileProtocolException {
        requireStatus(requireSuccessData(frame, expectedRequestId), STATUS_READY);
    }

    /** Parses the final {@code COMMITTED} upload receipt and returns the committed file record. */
    public static FileRecord parseCommittedResponse(JsonObject frame, String expectedRequestId)
            throws FrameFormatException, FileProtocolException {
        return parseStatusWithFile(frame, expectedRequestId, STATUS_COMMITTED);
    }

    /** Parses the {@code SENDING} download header; exactly {@code file.size()} raw bytes follow it. */
    public static FileRecord parseSendingResponse(JsonObject frame, String expectedRequestId)
            throws FrameFormatException, FileProtocolException {
        return parseStatusWithFile(frame, expectedRequestId, STATUS_SENDING);
    }

    /**
     * Strictly parses a file record (§3.4.4). Unknown extra fields are ignored.
     *
     * @throws FrameFormatException if a field is missing, wrongly typed, non-integral, out of range,
     *                              or violates a {@link FileRecord} rule (ID, name, size, lowercase digest, timestamp)
     */
    public static FileRecord parseFileRecord(JsonObject json) throws FrameFormatException {
        if (json == null) {
            throw new FrameFormatException("File record must be a JSON object");
        }
        String fileId = ChatProtocol.extractStrictString(json, "fileId");
        String name = ChatProtocol.extractStrictString(json, "name");
        Long size = exactLong(json, "size");
        String sha256 = ChatProtocol.extractStrictString(json, "sha256");
        Long uploadedAt = exactLong(json, "uploadedAtEpochMs");
        if (fileId == null || name == null || size == null || sha256 == null || uploadedAt == null) {
            throw new FrameFormatException(
                    "File record requires string fileId/name/sha256 and integral size/uploadedAtEpochMs");
        }
        try {
            return new FileRecord(fileId, name, size, sha256, uploadedAt);
        } catch (IllegalArgumentException e) {
            throw new FrameFormatException("Invalid file record: " + e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------------------------------

    private static JsonObject buildRequest(String requestId, String op, JsonObject data) {
        requireClientRequestId(requestId);
        JsonObject frame = new JsonObject();
        frame.addProperty("v", ProtocolConstants.PROTOCOL_VERSION);
        frame.addProperty("id", requestId);
        frame.addProperty("op", op);
        frame.add("data", data);
        return frame;
    }

    private static JsonObject bindingData(RoomBinding binding) {
        Objects.requireNonNull(binding, "binding must not be null");
        JsonObject data = new JsonObject();
        data.addProperty("sessionId", binding.sessionId());
        data.addProperty("roomId", binding.roomId());
        data.addProperty("revision", binding.revision());
        return data;
    }

    private static JsonObject buildStatusWithFile(String requestId, String status, FileRecord file) {
        JsonObject data = new JsonObject();
        data.addProperty("status", status);
        data.add("file", toJson(file));
        return ChatProtocol.buildSuccessResponse(requireEchoRequestId(requestId), data);
    }

    private static void requireClientRequestId(String requestId) {
        Objects.requireNonNull(requestId, "requestId must not be null");
        if (requestId.isBlank()) {
            throw new IllegalArgumentException("requestId must not be blank");
        }
        if (!requestId.equals(requestId.strip())) {
            throw new IllegalArgumentException("requestId must not have leading or trailing whitespace");
        }
    }

    private static String requireEchoRequestId(String requestId) {
        Objects.requireNonNull(requestId, "requestId must not be null");
        if (requestId.isBlank()) {
            throw new IllegalArgumentException("requestId must not be blank");
        }
        return requestId;
    }

    private static FileProtocolException reject(String code, String requestId, String message) {
        return new FileProtocolException(code, requestId, message);
    }

    private static JsonObject requireSuccessData(JsonObject frame, String expectedRequestId)
            throws FrameFormatException, FileProtocolException {
        Objects.requireNonNull(expectedRequestId, "expectedRequestId must not be null");
        if (frame == null) {
            throw new FrameFormatException("Response frame must be a JSON object");
        }
        if (!isExactlyProtocolVersion(frame)) {
            throw new FrameFormatException("Response has unsupported or missing protocol version 'v'");
        }
        JsonElement okElement = frame.get("ok");
        if (okElement == null || !okElement.isJsonPrimitive() || !okElement.getAsJsonPrimitive().isBoolean()) {
            throw new FrameFormatException("Response requires a boolean 'ok'");
        }
        JsonElement idElement = frame.get("id");

        if (!okElement.getAsBoolean()) {
            JsonElement errorElement = frame.get("error");
            if (errorElement == null || !errorElement.isJsonObject()) {
                throw new FrameFormatException("Error response requires an 'error' object");
            }
            JsonObject error = errorElement.getAsJsonObject();
            String code = ChatProtocol.extractStrictString(error, "code");
            if (code == null || code.isBlank()) {
                throw new FrameFormatException("Error response requires a non-blank string 'error.code'");
            }
            String message = ChatProtocol.extractStrictString(error, "message");
            boolean nullId = idElement == null || idElement.isJsonNull();
            if (nullId) {
                if (!ERR_BUSY.equals(code)) {
                    throw new FrameFormatException("Only a BUSY error response may have a null 'id'");
                }
            } else {
                requireMatchingId(idElement, expectedRequestId);
            }
            throw new FileProtocolException(code, nullId ? null : expectedRequestId, message == null ? "" : message);
        }

        requireMatchingId(idElement, expectedRequestId);
        JsonElement dataElement = frame.get("data");
        if (dataElement == null || !dataElement.isJsonObject()) {
            throw new FrameFormatException("Success response requires a 'data' object");
        }
        return dataElement.getAsJsonObject();
    }

    private static void requireMatchingId(JsonElement idElement, String expectedRequestId) throws FrameFormatException {
        if (idElement == null || !idElement.isJsonPrimitive() || !idElement.getAsJsonPrimitive().isString()
                || !expectedRequestId.equals(idElement.getAsString())) {
            throw new FrameFormatException("Response 'id' does not match request id '" + expectedRequestId + "'");
        }
    }

    private static void requireStatus(JsonObject data, String expected) throws FrameFormatException {
        String status = ChatProtocol.extractStrictString(data, "status");
        if (!expected.equals(status)) {
            throw new FrameFormatException("Expected status '" + expected + "' but got '" + status + "'");
        }
    }

    private static FileRecord parseStatusWithFile(JsonObject frame, String expectedRequestId, String status)
            throws FrameFormatException, FileProtocolException {
        JsonObject data = requireSuccessData(frame, expectedRequestId);
        requireStatus(data, status);
        JsonElement file = data.get("file");
        if (file == null || !file.isJsonObject()) {
            throw new FrameFormatException(status + " response requires a 'file' object");
        }
        return parseFileRecord(file.getAsJsonObject());
    }

    private static boolean isExactlyProtocolVersion(JsonObject frame) {
        BigDecimal v = number(frame, "v");
        return v != null && v.compareTo(BigDecimal.valueOf(ProtocolConstants.PROTOCOL_VERSION)) == 0;
    }

    /** The exact numeric value of a JSON number field, or {@code null} if absent or not a number. */
    private static BigDecimal number(JsonObject obj, String key) {
        JsonElement element = obj.get(key);
        if (element == null || !element.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        if (!primitive.isNumber()) {
            return null;
        }
        try {
            return new BigDecimal(primitive.getAsString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The field's value if it is a JSON number with an integral value (any magnitude), else {@code null}. */
    private static BigDecimal integralNumber(JsonObject obj, String key) {
        BigDecimal value = number(obj, key);
        if (value == null) {
            return null;
        }
        return (value.signum() == 0 || value.stripTrailingZeros().scale() <= 0) ? value : null;
    }

    /** The field's value if it is an integral JSON number within the {@code long} range, else {@code null}. */
    private static Long exactLong(JsonObject obj, String key) {
        BigDecimal value = integralNumber(obj, key);
        if (value == null) {
            return null;
        }
        try {
            return value.longValueExact();
        } catch (ArithmeticException e) {
            return null;
        }
    }

    private static long clampToLong(BigDecimal integral) {
        try {
            return integral.longValueExact();
        } catch (ArithmeticException e) {
            return integral.compareTo(MAX_LONG) > 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
    }
}
