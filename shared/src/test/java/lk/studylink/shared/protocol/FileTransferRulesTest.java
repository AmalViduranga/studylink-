package lk.studylink.shared.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 10, unit = TimeUnit.SECONDS)
class FileTransferRulesTest {

    private static final String SINHALA_A = "\u0D85"; // අ — 1 UTF-16 char, 3 UTF-8 bytes
    private static final String EMOJI = "\uD83D\uDE00"; // 😀 — 2 UTF-16 chars (surrogate pair), 4 UTF-8 bytes

    private static int utf8Length(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    @Test
    void errorCodesReuseExistingProtocolStrings() {
        assertEquals("INVALID_FILE", FileTransferRules.ERR_INVALID_FILE);
        assertEquals("TOO_LARGE", FileTransferRules.ERR_TOO_LARGE);
        assertEquals("BAD_REQUEST", FileTransferRules.ERR_BAD_REQUEST);
        assertEquals(ChatProtocol.ERR_TOO_LARGE, FileTransferRules.ERR_TOO_LARGE);
        assertEquals(ChatProtocol.ERR_BAD_REQUEST, FileTransferRules.ERR_BAD_REQUEST);
    }

    @Nested
    class DisplayName {

        @ParameterizedTest
        @ValueSource(strings = {
                "revision.pdf",
                "notes.txt",
                "Notes.PDF",
                "LECTURE.Txt",
                "a.pdf",
                "x.tXt",
                "my notes (week 3).pdf",
                " leading space.pdf",
                "multi.part.name.txt",
                "archive.zip.pdf",
                "\u0DC3\u0DD2\u0D82\u0DC4\u0DBD.pdf", // Sinhala
                "\uD83D\uDE00 smile.txt"              // supplementary character (valid surrogate pair)
        })
        void acceptsValidNames(String name) {
            assertEquals(Optional.empty(), FileTransferRules.validateDisplayName(name), name);
            assertTrue(FileTransferRules.isValidDisplayName(name), name);
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "",
                " ",
                "   \t ",
                "noextension",
                "report.doc",
                "report.exe",
                "report.pdfx",
                "report.pdf.exe",
                "report.",
                "report.pd",
                "report.pdf ",        // trailing space is not trimmed, so the extension does not match
                ".pdf",
                ".TXT",
                ".",
                "..",
                "../a.pdf",
                "dir/a.pdf",
                "a\\b.txt",
                "C:\\temp\\a.pdf",
                "a\u0000.pdf",
                "a\n.pdf",
                "a\t.txt",
                "a\r.pdf",
                "a\u001F.pdf",
                "a\u007F.pdf",
                "a\u0085.pdf",
                "a\u009F.txt",
                "a\uD83D.pdf",         // unpaired high surrogate
                "a\uDE00.pdf",         // unpaired low surrogate
                "a\uDE00\uD83D.pdf",   // reversed pair
                "a.pdf\uD83D"          // high surrogate at the very end
        })
        void rejectsInvalidNames(String name) {
            assertEquals(Optional.of("INVALID_FILE"), FileTransferRules.validateDisplayName(name));
            assertFalse(FileTransferRules.isValidDisplayName(name));
        }

        @Test
        void asciiUtf8ByteBoundaryIs100() {
            String exact = "a".repeat(96) + ".pdf";
            String over = "a".repeat(97) + ".pdf";
            assertEquals(100, utf8Length(exact));
            assertEquals(101, utf8Length(over));
            assertTrue(FileTransferRules.validateDisplayName(exact).isEmpty());
            assertEquals(Optional.of("INVALID_FILE"), FileTransferRules.validateDisplayName(over));
        }

        @Test
        void multibyteUtf8ByteBoundaryUsesEncodedLengthNotCharCount() {
            String exact = SINHALA_A.repeat(32) + ".pdf"; // 96 + 4 bytes
            String over = SINHALA_A.repeat(33) + ".pdf";  // 99 + 4 bytes
            assertEquals(36, exact.length());
            assertEquals(100, utf8Length(exact));
            assertEquals(37, over.length());
            assertEquals(103, utf8Length(over));
            assertTrue(FileTransferRules.validateDisplayName(exact).isEmpty());
            assertEquals(Optional.of("INVALID_FILE"), FileTransferRules.validateDisplayName(over));

            String mixedOver = SINHALA_A.repeat(32) + "a.pdf"; // 101 bytes, only 37 chars
            assertEquals(101, utf8Length(mixedOver));
            assertFalse(FileTransferRules.isValidDisplayName(mixedOver));
        }

        @Test
        void supplementaryCharactersCountFourBytes() {
            String exact = EMOJI.repeat(24) + ".txt"; // 96 + 4 bytes, 52 chars
            String over = EMOJI.repeat(25) + ".txt";  // 104 bytes
            assertEquals(52, exact.length());
            assertEquals(100, utf8Length(exact));
            assertTrue(FileTransferRules.isValidDisplayName(exact));
            assertFalse(FileTransferRules.isValidDisplayName(over));
        }

        @Test
        void validationNeverTrimsOrNormalizes() {
            String padded = "  spaced name .pdf";
            assertTrue(FileTransferRules.isValidDisplayName(padded));
            // The rules only return a code; the caller's original string is what is stored and echoed.
            assertEquals("  spaced name .pdf", padded);
            // Surrounding whitespace is significant: a trailing space breaks the extension rather than being removed.
            assertFalse(FileTransferRules.isValidDisplayName("notes.txt\u0020"));
            // Unicode is not normalized: precomposed and decomposed forms are distinct, both valid names.
            String precomposed = "caf\u00E9.txt";
            String decomposed = "cafe\u0301.txt";
            assertNotEquals(precomposed, decomposed);
            assertTrue(FileTransferRules.isValidDisplayName(precomposed));
            assertTrue(FileTransferRules.isValidDisplayName(decomposed));
        }

        @Test
        void nullNameIsAProgrammingErrorNotAProtocolCode() {
            assertThrows(NullPointerException.class, () -> FileTransferRules.validateDisplayName(null));
            assertFalse(FileTransferRules.isValidDisplayName(null));
        }
    }

    @Nested
    class Size {

        @ParameterizedTest
        @ValueSource(longs = {0L, -1L, Long.MIN_VALUE})
        void nonPositiveSizeIsInvalidFile(long size) {
            assertEquals(Optional.of("INVALID_FILE"), FileTransferRules.validateSize(size));
        }

        @Test
        void defaultMaximumIsTheSrsFiveMiB() {
            assertEquals(5_242_880, ProtocolConstants.MAX_FILE_UPLOAD_BYTES);
            assertTrue(FileTransferRules.validateSize(1L).isEmpty());
            assertTrue(FileTransferRules.validateSize(5_242_880L).isEmpty());
            assertEquals(Optional.of("TOO_LARGE"), FileTransferRules.validateSize(5_242_881L));
            assertEquals(Optional.of("TOO_LARGE"), FileTransferRules.validateSize(Long.MAX_VALUE));
        }

        @Test
        void customConfiguredMaximum() {
            assertTrue(FileTransferRules.validateSize(1_000L, 1_000L).isEmpty());
            assertEquals(Optional.of("TOO_LARGE"), FileTransferRules.validateSize(1_001L, 1_000L));
            assertEquals(Optional.of("INVALID_FILE"), FileTransferRules.validateSize(0L, 1_000L));
            assertTrue(FileTransferRules.validateSize(1L, 1L).isEmpty());
            assertEquals(Optional.of("TOO_LARGE"), FileTransferRules.validateSize(2L, 1L));
        }

        @ParameterizedTest
        @ValueSource(longs = {0L, -5L})
        void rejectsNonPositiveConfiguredMaximum(long max) {
            assertThrows(IllegalArgumentException.class, () -> FileTransferRules.validateSize(1L, max));
        }
    }

    @Nested
    class Sha256 {

        private static final String ABC_LOWER =
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

        @Test
        void acceptsLowercaseUppercaseAndMixedCase() {
            String upper = ABC_LOWER.toUpperCase();
            String mixed = "BA7816bf8F01cfea414140de5dae2223b00361a396177a9cb410ff61f20015AD";
            for (String d : new String[]{ABC_LOWER, upper, mixed}) {
                assertTrue(FileTransferRules.isValidSha256Hex(d), d);
                assertEquals(Optional.empty(), FileTransferRules.validateSha256(d));
                assertEquals(ABC_LOWER, FileTransferRules.normalizeSha256(d));
            }
        }

        @Test
        void canonicalFormIsLowercaseOnly() {
            assertTrue(FileTransferRules.isCanonicalSha256Hex(ABC_LOWER));
            assertFalse(FileTransferRules.isCanonicalSha256Hex(ABC_LOWER.toUpperCase()));
            assertFalse(FileTransferRules.isCanonicalSha256Hex("abc"));
            assertFalse(FileTransferRules.isCanonicalSha256Hex(null));
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {
                "",
                "ba7816bf",
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015a",   // 63
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad0", // 65
                "ga7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",  // 'g'
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015a ",  // space
                " ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015a",
                "ba7816bf-f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                "0xba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015"
        })
        void malformedDigestIsBadRequest(String digest) {
            assertFalse(FileTransferRules.isValidSha256Hex(digest));
            assertEquals(Optional.of("BAD_REQUEST"), FileTransferRules.validateSha256(digest));
            assertThrows(IllegalArgumentException.class, () -> FileTransferRules.normalizeSha256(digest));
        }

        @Test
        void rejectsFullWidthDigitsThatJavaWouldTreatAsDigits() {
            String fullWidth = "\uFF10".repeat(64); // FULLWIDTH DIGIT ZERO
            assertFalse(FileTransferRules.isValidSha256Hex(fullWidth));
        }
    }

    @Nested
    class FileId {

        @Test
        void generatedIdsMatchStrictPatternAndAreLowercaseAndUnique() {
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < 1_000; i++) {
                String id = FileTransferRules.newFileId();
                assertTrue(FileTransferRules.isValidFileId(id), id);
                assertTrue(FileTransferRules.FILE_ID_PATTERN.matcher(id).matches(), id);
                assertEquals(id.toLowerCase(), id);
                assertTrue(id.startsWith("f-"));
                assertEquals(38, id.length());
                UUID parsed = UUID.fromString(id.substring(2));
                assertEquals(id.substring(2), parsed.toString());
                assertTrue(seen.add(id), "duplicate id " + id);
            }
        }

        @Test
        void patternIsTheFrozenContractRegex() {
            assertEquals(
                    "^f-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
                    FileTransferRules.FILE_ID_PATTERN.pattern()
            );
        }

        @Test
        void acceptsCanonicalLowercaseId() {
            assertTrue(FileTransferRules.isValidFileId("f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f"));
            assertTrue(FileTransferRules.isValidFileId("f-00000000-0000-0000-0000-000000000000"));
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {
                "",
                "f-",
                "F-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f",   // uppercase prefix
                "f-3F2A9C4E-8B1D-4C7A-9E2F-0A1B2C3D4E5F",   // uppercase UUID
                "f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5F",   // one uppercase hex char
                "3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f",     // missing prefix
                "g-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f",   // wrong prefix
                "f_3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f",
                "f-3f2a9c4e8b1d4c7a9e2f0a1b2c3d4e5f",       // no hyphens
                "f-{3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f}", // braces
                "f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5",    // short last group
                "f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f0",  // long last group
                "f-3f2a9c4-e8b1d-4c7a-9e2f-0a1b2c3d4e5f",   // misplaced hyphen
                "f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5g",   // non-hex
                " f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f",  // leading space
                "f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f ",  // trailing space
                "f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f\n", // trailing newline ($ must not allow it)
                "f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f/..",
                "../f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f"
        })
        void rejectsMalformedIds(String id) {
            assertFalse(FileTransferRules.isValidFileId(id));
        }
    }

    @Nested
    class Digest {

        @org.junit.jupiter.api.io.TempDir
        java.nio.file.Path tempDir;

        @Test
        void toHexIsLowercaseAndZeroPadded() {
            assertEquals("00ff0a7f80", FileTransferRules.toHex(new byte[]{0, (byte) 0xFF, 0x0A, 0x7F, (byte) 0x80}));
            assertEquals("", FileTransferRules.toHex(new byte[0]));
            assertThrows(NullPointerException.class, () -> FileTransferRules.toHex(null));
        }

        @Test
        void newSha256ReturnsIndependentInstances() {
            java.security.MessageDigest a = FileTransferRules.newSha256();
            java.security.MessageDigest b = FileTransferRules.newSha256();
            assertEquals("SHA-256", a.getAlgorithm());
            a.update((byte) 1);
            assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                    FileTransferRules.toHex(b.digest()));
        }

        @Test
        void sha256HexOfKnownVectors() throws Exception {
            java.nio.file.Path abc = java.nio.file.Files.writeString(tempDir.resolve("abc.txt"), "abc");
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    FileTransferRules.sha256Hex(abc));
            java.nio.file.Path empty = java.nio.file.Files.write(tempDir.resolve("empty.bin"), new byte[0]);
            assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                    FileTransferRules.sha256Hex(empty));
        }

        @Test
        void sha256HexStreamsFilesLargerThanItsBuffer() throws Exception {
            byte[] data = new byte[FileTransferRules.DIGEST_BUFFER_BYTES * 3 + 17];
            new java.util.Random(3).nextBytes(data);
            java.nio.file.Path file = java.nio.file.Files.write(tempDir.resolve("big.bin"), data);
            String expected = FileTransferRules.toHex(FileTransferRules.newSha256().digest(data));
            assertEquals(expected, FileTransferRules.sha256Hex(file));
            assertTrue(FileTransferRules.isCanonicalSha256Hex(expected));
            assertEquals(64 * 1024, FileTransferRules.DIGEST_BUFFER_BYTES);
        }

        @Test
        void sha256HexOfMissingFileThrows() {
            assertThrows(java.io.IOException.class, () -> FileTransferRules.sha256Hex(tempDir.resolve("missing")));
        }
    }

    @Test
    void allowedExtensionsAreImmutable() {
        assertEquals(java.util.List.of(".pdf", ".txt"), FileTransferRules.ALLOWED_EXTENSIONS);
        assertThrows(UnsupportedOperationException.class,
                () -> FileTransferRules.ALLOWED_EXTENSIONS.add(".exe"));
        assertSame(FileTransferRules.ALLOWED_EXTENSIONS, FileTransferRules.ALLOWED_EXTENSIONS);
        assertEquals(100, FileTransferRules.MAX_DISPLAY_NAME_UTF8_BYTES);
    }
}
