package lk.studylink.shared.model;

import java.util.Objects;
import lk.studylink.shared.protocol.FileTransferRules;

/**
 * Immutable description of one committed (published) room file, exactly as carried on the wire in
 * {@code FILE_LIST}, {@code COMMITTED} and {@code SENDING} responses (protocol.md §3.4.4, SRS F08/F09).
 *
 * <p>The record holds no room ID (implied by the request's binding) and no storage path (a server
 * implementation detail). Its component names are the JSON field names. Values are validated and
 * never trimmed or normalized: callers must pass the canonical lowercase digest
 * ({@link FileTransferRules#normalizeSha256(String)}).
 *
 * @param fileId            server-generated ID matching {@link FileTransferRules#FILE_ID_PATTERN}
 * @param name              display name satisfying {@link FileTransferRules#isValidDisplayName(String)}
 * @param size              content size in bytes ({@code >= 1}; the configured maximum is enforced at upload)
 * @param sha256            content SHA-256 as exactly 64 lowercase hexadecimal characters
 * @param uploadedAtEpochMs server wall-clock publication time in ms since the Unix epoch ({@code >= 0})
 */
public record FileRecord(
        String fileId,
        String name,
        long size,
        String sha256,
        long uploadedAtEpochMs
) {

    public FileRecord {
        Objects.requireNonNull(fileId, "fileId must not be null");
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(sha256, "sha256 must not be null");
        if (!FileTransferRules.isValidFileId(fileId)) {
            throw new IllegalArgumentException("fileId does not match the server file ID format: " + fileId);
        }
        if (!FileTransferRules.isValidDisplayName(name)) {
            throw new IllegalArgumentException("name is not a valid display file name");
        }
        if (size < 1L) {
            throw new IllegalArgumentException("size must be >= 1, but was " + size);
        }
        if (!FileTransferRules.isCanonicalSha256Hex(sha256)) {
            throw new IllegalArgumentException("sha256 must be exactly 64 lowercase hexadecimal characters");
        }
        if (uploadedAtEpochMs < 0L) {
            throw new IllegalArgumentException("uploadedAtEpochMs must be >= 0, but was " + uploadedAtEpochMs);
        }
    }
}
