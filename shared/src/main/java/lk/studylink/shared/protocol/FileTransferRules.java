package lk.studylink.shared.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Pure, side-effect-free validation rules for Member 3's file transfers (protocol.md §3.4.4,
 * SRS §6.4, F09). Shared by the host server and the desktop client so both endpoints apply
 * identical rules.
 *
 * <p>Validation methods return an {@link Optional} protocol error code (empty when valid), using
 * the same plain {@code String} codes as the rest of protocol v1 ({@code ChatProtocol},
 * {@code RoomControlServer}). Inputs are never trimmed, normalized or otherwise modified, except
 * {@link #normalizeSha256(String)}, which lowercases an already-valid digest.
 *
 * <p>The digest helpers ({@link #newSha256()}, {@link #toHex(byte[])}, {@link #sha256Hex(Path)})
 * are the single SHA-256 implementation shared by the server store and the client.
 *
 * <p>Type checks (a missing or non-string JSON field gives {@code BAD_REQUEST}) belong to the
 * protocol parser, not to this class.
 */
public final class FileTransferRules {

    /** Error code for an invalid display name, an empty file, a truncated payload or a digest mismatch. */
    public static final String ERR_INVALID_FILE = "INVALID_FILE";

    /** Error code for a declared upload size above the configured maximum (same value as {@link ChatProtocol#ERR_TOO_LARGE}). */
    public static final String ERR_TOO_LARGE = ChatProtocol.ERR_TOO_LARGE;

    /** Error code for a malformed request field such as a digest (same value as {@link ChatProtocol#ERR_BAD_REQUEST}). */
    public static final String ERR_BAD_REQUEST = ChatProtocol.ERR_BAD_REQUEST;

    /** Maximum UTF-8 encoded length of an upload display name (SRS §6.4). */
    public static final int MAX_DISPLAY_NAME_UTF8_BYTES = 100;

    /** Accepted display-name extensions, lowercase and including the dot (compared case-insensitively). */
    public static final List<String> ALLOWED_EXTENSIONS = List.of(".pdf", ".txt");

    /** Length in characters of a hexadecimal SHA-256 digest. */
    public static final int SHA256_HEX_LENGTH = 64;

    /** Prefix of every server-generated file ID. */
    public static final String FILE_ID_PREFIX = "f-";

    /** Strict server file ID pattern: {@code "f-"} followed by a lowercase canonical UUID. */
    public static final Pattern FILE_ID_PATTERN = Pattern.compile(
            "^f-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"
    );

    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

    private FileTransferRules() {
    }

    /**
     * Validates an upload display name exactly as submitted (protocol.md §3.4.4).
     *
     * <p>Valid if and only if it:
     * <ul>
     *   <li>is not blank;</li>
     *   <li>contains no {@code /}, no {@code \}, and no ISO control character (which includes NUL);</li>
     *   <li>contains no unpaired UTF-16 surrogate;</li>
     *   <li>encodes to at most {@value #MAX_DISPLAY_NAME_UTF8_BYTES} UTF-8 bytes;</li>
     *   <li>is not {@code .} or {@code ..};</li>
     *   <li>ends with {@code .pdf} or {@code .txt} (case-insensitive), with at least one character before it.</li>
     * </ul>
     *
     * @param name candidate display name (must not be {@code null}; the protocol parser maps a
     *             missing or non-string name to {@code BAD_REQUEST} before calling this)
     * @return empty if valid, otherwise {@link #ERR_INVALID_FILE}
     * @throws NullPointerException if {@code name} is {@code null}
     */
    public static Optional<String> validateDisplayName(String name) {
        Objects.requireNonNull(name, "name must not be null");
        return isValidDisplayName(name) ? Optional.empty() : Optional.of(ERR_INVALID_FILE);
    }

    /**
     * Returns {@code true} if {@code name} satisfies every display-name rule of
     * {@link #validateDisplayName(String)}; {@code false} for {@code null}.
     */
    public static boolean isValidDisplayName(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || Character.isISOControl(c)) {
                return false;
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= name.length() || !Character.isLowSurrogate(name.charAt(i + 1))) {
                    return false;
                }
                i++; // skip the paired low surrogate
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        // Surrogates are known to be paired here, so the UTF-8 encoding is exact (no '?' replacement).
        if (name.getBytes(StandardCharsets.UTF_8).length > MAX_DISPLAY_NAME_UTF8_BYTES) {
            return false;
        }
        if (name.equals(".") || name.equals("..")) {
            return false;
        }
        return hasAllowedExtensionWithBaseName(name);
    }

    private static boolean hasAllowedExtensionWithBaseName(String name) {
        for (String extension : ALLOWED_EXTENSIONS) {
            int extLength = extension.length();
            if (name.length() > extLength
                    && name.regionMatches(true, name.length() - extLength, extension, 0, extLength)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Validates a declared upload size against the SRS default maximum
     * ({@link ProtocolConstants#MAX_FILE_UPLOAD_BYTES}, 5,242,880 bytes).
     *
     * @see #validateSize(long, long)
     */
    public static Optional<String> validateSize(long size) {
        return validateSize(size, ProtocolConstants.MAX_FILE_UPLOAD_BYTES);
    }

    /**
     * Validates a declared upload size against a configured maximum
     * (for example {@code StudyLinkConfig.maxFileSizeBytes()}).
     *
     * @param size     declared size in bytes
     * @param maxBytes configured inclusive maximum (must be {@code >= 1})
     * @return empty if {@code 1 <= size <= maxBytes}; {@link #ERR_INVALID_FILE} if {@code size <= 0}
     *         (empty file); {@link #ERR_TOO_LARGE} if {@code size > maxBytes}
     * @throws IllegalArgumentException if {@code maxBytes < 1}
     */
    public static Optional<String> validateSize(long size, long maxBytes) {
        if (maxBytes < 1L) {
            throw new IllegalArgumentException("maxBytes must be >= 1, but was " + maxBytes);
        }
        if (size <= 0L) {
            return Optional.of(ERR_INVALID_FILE);
        }
        if (size > maxBytes) {
            return Optional.of(ERR_TOO_LARGE);
        }
        return Optional.empty();
    }

    /**
     * Returns {@code true} if {@code digest} is exactly 64 hexadecimal characters (either case).
     */
    public static boolean isValidSha256Hex(String digest) {
        return digest != null && SHA256_HEX_PATTERN.matcher(digest).matches();
    }

    /**
     * Returns {@code true} if {@code digest} is exactly 64 <em>lowercase</em> hexadecimal characters
     * (the canonical form stored by the server and returned in file records).
     */
    public static boolean isCanonicalSha256Hex(String digest) {
        return isValidSha256Hex(digest) && digest.equals(digest.toLowerCase(Locale.ROOT));
    }

    /**
     * Validates a request digest.
     *
     * @param digest candidate digest ({@code null} is treated as missing)
     * @return empty if valid; otherwise {@link #ERR_BAD_REQUEST}
     */
    public static Optional<String> validateSha256(String digest) {
        return isValidSha256Hex(digest) ? Optional.empty() : Optional.of(ERR_BAD_REQUEST);
    }

    /**
     * Returns the canonical lowercase form of a valid digest.
     *
     * @throws IllegalArgumentException if {@code digest} is not exactly 64 hexadecimal characters
     */
    public static String normalizeSha256(String digest) {
        if (!isValidSha256Hex(digest)) {
            throw new IllegalArgumentException(
                    "sha256 must be exactly " + SHA256_HEX_LENGTH + " hexadecimal characters");
        }
        return digest.toLowerCase(Locale.ROOT);
    }

    /** Buffer size used when hashing a file from disk (64 KiB; the file is never fully loaded). */
    public static final int DIGEST_BUFFER_BYTES = 64 * 1024;

    /**
     * Returns a new SHA-256 {@link MessageDigest}. SHA-256 is mandatory on every Java platform, so a
     * missing algorithm is reported as an {@link IllegalStateException}.
     */
    public static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available on this Java platform", e);
        }
    }

    /** Encodes bytes as lowercase hexadecimal (a 32-byte SHA-256 becomes 64 characters). */
    public static String toHex(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes must not be null");
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * Computes the canonical lowercase SHA-256 of a file by streaming it in
     * {@value #DIGEST_BUFFER_BYTES}-byte chunks.
     *
     * @throws IOException if the file cannot be read
     */
    public static String sha256Hex(Path file) throws IOException {
        Objects.requireNonNull(file, "file must not be null");
        MessageDigest digest = newSha256();
        byte[] buffer = new byte[DIGEST_BUFFER_BYTES];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                digest.update(buffer, 0, n);
            }
        }
        return toHex(digest.digest());
    }

    /**
     * Generates a new server file ID: {@code "f-"} followed by a random lowercase UUID.
     */
    public static String newFileId() {
        return FILE_ID_PREFIX + UUID.randomUUID().toString().toLowerCase(Locale.ROOT);
    }

    /**
     * Returns {@code true} only if {@code fileId} matches {@link #FILE_ID_PATTERN} exactly
     * (no uppercase, no whitespace, no alternative UUID formats). A {@code FILE_GET} with a
     * string {@code fileId} that fails this check is answered with {@code FILE_NOT_FOUND}.
     */
    public static boolean isValidFileId(String fileId) {
        return fileId != null && FILE_ID_PATTERN.matcher(fileId).matches();
    }
}
