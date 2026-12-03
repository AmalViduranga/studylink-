package lk.studylink.shared.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import lk.studylink.shared.model.NoteReceipt;
import lk.studylink.shared.model.RoomBinding;
import lk.studylink.shared.protocol.NoteProtocol.PrivateNoteRequest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Parser-level tests for the M4 private-note contract (protocol.md §3.5). Milestone 1 has no socket
 * code: "close without a response" is asserted here as the {@link FrameFormatException} the server
 * acts on; the connection behaviour itself is tested with the server in Milestone 2.
 */
@Timeout(value = 10, unit = TimeUnit.SECONDS)
class NoteProtocolTest {

    private static final int MAX = ProtocolConstants.MAX_TEXT_MESSAGE_BYTES;
    private static final RoomBinding BINDING = new RoomBinding("s-demo", "netprog", 2L);
    private static final String REQ = "q-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f";
    private static final String NOTE_ID = "n-7f3a9c2e41b0";
    private static final String DOC_TEXT = "Could you explain question 3 again?";
    private static final NoteReceipt RECEIPT = new NoteReceipt(NOTE_ID, REQ, "netprog", 1_764_590_000_000L);

    /** Synthetic phrase that must never appear outside the request frame and the parsed text (SRS T09). */
    private static final String MARKER = "PURPLE-ELEPHANT-7731";

    /** 682 Sinhala letters (3 UTF-8 bytes each) plus "ab": exactly 2,048 bytes. */
    private static final String SINHALA_2048 = "ස".repeat(682) + "ab";
    /** 512 emoji (4 UTF-8 bytes each, surrogate pairs in Java): exactly 2,048 bytes. */
    private static final String EMOJI_2048 = "😀".repeat(512);

    // Exact protocol.md §3.5 example texts.
    private static final String DOC_REQ = "{\"v\":1,\"id\":\"" + REQ + "\",\"op\":\"PRIVATE_NOTE\",\"data\":{"
            + "\"sessionId\":\"s-demo\",\"roomId\":\"netprog\",\"revision\":2,\"requestId\":\"" + REQ + "\","
            + "\"text\":\"Could you explain question 3 again?\"}}";
    private static final String DOC_RECEIPT = "{\"v\":1,\"id\":\"" + REQ + "\",\"ok\":true,\"data\":{"
            + "\"noteId\":\"n-7f3a9c2e41b0\",\"requestId\":\"" + REQ + "\",\"roomId\":\"netprog\","
            + "\"acceptedAtEpochMs\":1764590000000}}";
    private static final String DOC_INBOX_FULL = "{\"v\":1,\"id\":\"" + REQ + "\",\"ok\":false,\"error\":{"
            + "\"code\":\"INBOX_FULL\",\"message\":\"The host's private-note inbox for this room is full\"}}";

    // Building blocks for malformed-frame cases (compile-time constants, usable in @ValueSource).
    private static final String BIND = "\"sessionId\":\"s\",\"roomId\":\"r\",\"revision\":1";
    private static final String RECEIPT_Q1 =
            "{\"noteId\":\"n-7f3a9c2e41b0\",\"requestId\":\"q1\",\"roomId\":\"netprog\",\"acceptedAtEpochMs\":5}";

    private static String wire(JsonObject frame) throws FrameFormatException {
        return new String(FrameCodec.encodePayloadBytes(frame), StandardCharsets.UTF_8);
    }

    /** Encodes and decodes through the real frame codec, as the TLS stream path will. */
    private static JsonObject viaCodec(JsonObject frame) throws FrameFormatException {
        byte[] bytes = FrameCodec.encodeFrameBytes(frame);
        return FrameCodec.decodePayloadBytes(bytes, 4, bytes.length - 4);
    }

    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    /** A fresh copy of the valid contract request, for a test to change. */
    private static JsonObject request() {
        return json(DOC_REQ);
    }

    private static JsonObject data(JsonObject frame) {
        return frame.getAsJsonObject("data");
    }

    private static JsonObject withText(String text) {
        JsonObject frame = request();
        data(frame).addProperty("text", text);
        return frame;
    }

    private static NoteProtocolException rejected(JsonObject frame) {
        return assertThrows(NoteProtocolException.class, () -> NoteProtocol.parseRequest(frame, MAX));
    }

    private static NoteProtocolException rejected(String text) {
        return rejected(json(text));
    }

    /** Texts that break a content rule (BAD_REQUEST); display names omit them (control characters). */
    static Stream<String> invalidTexts() {
        return Stream.of(
                "", " ", " \n\t\r ",
                "\u0000", "a\u0000b",
                "\u001b[2J", "bell\u0007", "\u0008back",
                "\u007f", "next\u0085line", "\u009b31m",
                "\ud800", "a\udc00b", "\ude00\ud83d", "end\ud83d");
    }

    @Nested
    class Constants {

        @Test
        void operationAndErrorCodesMatchTheContract() {
            assertEquals("PRIVATE_NOTE", NoteProtocol.OP_PRIVATE_NOTE);
            assertEquals("INBOX_FULL", NoteProtocol.ERR_INBOX_FULL);
            assertEquals(Set.of("BAD_REQUEST", "UNSUPPORTED_VERSION", "UNSUPPORTED_OP", "STALE_BINDING",
                    "TOO_LARGE", "INBOX_FULL"), NoteProtocol.ERROR_CODES);
        }

        @Test
        void existingCodesAreAliasesNotRedefinitions() {
            assertSame(ChatProtocol.ERR_BAD_REQUEST, NoteProtocol.ERR_BAD_REQUEST);
            assertSame(ChatProtocol.ERR_UNSUPPORTED_VERSION, NoteProtocol.ERR_UNSUPPORTED_VERSION);
            assertSame(ChatProtocol.ERR_UNSUPPORTED_OP, NoteProtocol.ERR_UNSUPPORTED_OP);
            assertSame(ChatProtocol.ERR_STALE_BINDING, NoteProtocol.ERR_STALE_BINDING);
            assertSame(ChatProtocol.ERR_TOO_LARGE, NoteProtocol.ERR_TOO_LARGE);
        }

        @Test
        void idFormatsAndLimitMatchTheContract() {
            assertEquals("n-", NoteProtocol.NOTE_ID_PREFIX);
            assertEquals(12, NoteProtocol.NOTE_ID_HEX_LENGTH);
            assertEquals(64, NoteProtocol.MAX_REQUEST_ID_LENGTH);
            assertEquals("q-", NoteProtocol.REQUEST_ID_PREFIX);
            assertEquals(2_048, MAX);
        }
    }

    @Nested
    class IdsAndTextRules {

        @Test
        void newRequestIdsAreValidPrefixedAndUnique() {
            Set<String> ids = new HashSet<>();
            for (int i = 0; i < 200; i++) {
                String id = NoteProtocol.newRequestId();
                assertTrue(NoteProtocol.isValidRequestId(id), id);
                assertTrue(id.startsWith("q-"), id);
                assertEquals(38, id.length(), id);
                ids.add(id);
            }
            assertEquals(200, ids.size());
        }

        @Test
        void requestIdFormat() {
            for (String ok : List.of(REQ, "a", "7", "a".repeat(64), "A1._:-z", "q1")) {
                assertTrue(NoteProtocol.isValidRequestId(ok), ok);
            }
            for (String bad : new String[]{null, "", " ", "a".repeat(65), " q", "q ", "-q", ".q", "q q", "q\n",
                    "q\u001b", "é", "q/1", "q\"1"}) {
                assertFalse(NoteProtocol.isValidRequestId(bad), String.valueOf(bad));
            }
        }

        @Test
        void noteIdFormat() {
            assertTrue(NoteProtocol.isValidNoteId(NOTE_ID));
            assertTrue(NoteProtocol.isValidNoteId("n-000000000000"));
            for (String bad : new String[]{null, "", "n-", "n-7f3a9c2e", "n-7f3a9c2e41b", "n-7f3a9c2e41b0a",
                    "n-7F3A9C2E41B0", "x-7f3a9c2e41b0", " n-7f3a9c2e41b0", "1"}) {
                assertFalse(NoteProtocol.isValidNoteId(bad), String.valueOf(bad));
            }
        }

        @Test
        void utf8ByteLengthCountsEncodedBytes() {
            assertEquals(0, NoteProtocol.utf8ByteLength(""));
            assertEquals(1, NoteProtocol.utf8ByteLength("a"));
            assertEquals(2, NoteProtocol.utf8ByteLength("é"));
            assertEquals(3, NoteProtocol.utf8ByteLength("ස"));
            assertEquals(4, NoteProtocol.utf8ByteLength("😀"));
            assertEquals(2_048, NoteProtocol.utf8ByteLength(SINHALA_2048));
            assertEquals(2_048, NoteProtocol.utf8ByteLength(EMOJI_2048));
            assertThrows(NullPointerException.class, () -> NoteProtocol.utf8ByteLength(null));
        }

        @ParameterizedTest
        @ValueSource(strings = {"a", DOC_TEXT, "ස", "line one\nline two", "tab\tseparated", "windows\r\nline",
                "  leading and trailing  ", "😀 emoji", "ශ්‍රී ලංකා", "<b>&'\"\\</b>", "\u2028 then text"})
        void validTextPasses(String text) {
            assertEquals(Optional.empty(), NoteProtocol.validateNoteText(text, MAX));
        }

        @ParameterizedTest(name = "invalid text #{index}")
        @MethodSource("lk.studylink.shared.protocol.NoteProtocolTest#invalidTexts")
        void invalidContentIsBadRequest(String text) {
            assertEquals(Optional.of("BAD_REQUEST"), NoteProtocol.validateNoteText(text, MAX));
        }

        @Test
        void nullTextIsBadRequest() {
            assertEquals(Optional.of("BAD_REQUEST"), NoteProtocol.validateNoteText(null, MAX));
        }

        @Test
        void sizeIsMeasuredInUtf8BytesNotCharacters() {
            assertEquals(Optional.empty(), NoteProtocol.validateNoteText(SINHALA_2048, MAX));
            assertEquals(Optional.of("TOO_LARGE"), NoteProtocol.validateNoteText(SINHALA_2048 + "c", MAX));
            // Only 683 characters, but 2,049 bytes.
            assertEquals(Optional.of("TOO_LARGE"), NoteProtocol.validateNoteText("ස".repeat(683), MAX));
            assertEquals(Optional.empty(), NoteProtocol.validateNoteText(EMOJI_2048, MAX));
            assertEquals(Optional.of("TOO_LARGE"), NoteProtocol.validateNoteText(EMOJI_2048 + "a", MAX));
            assertEquals(Optional.empty(), NoteProtocol.validateNoteText("a".repeat(2_048), MAX));
            assertEquals(Optional.of("TOO_LARGE"), NoteProtocol.validateNoteText("a".repeat(2_049), MAX));
        }

        @Test
        void respectsTheConfiguredLimit() {
            assertEquals(Optional.empty(), NoteProtocol.validateNoteText("abcde", 5));
            assertEquals(Optional.of("TOO_LARGE"), NoteProtocol.validateNoteText("abcdef", 5));
            assertEquals(Optional.of("TOO_LARGE"), NoteProtocol.validateNoteText("ස", 2));
        }

        @Test
        void contentRulesAreCheckedBeforeSize() {
            assertEquals(Optional.of("BAD_REQUEST"), NoteProtocol.validateNoteText("\u001b" + "a".repeat(5_000), MAX));
            assertEquals(Optional.of("BAD_REQUEST"), NoteProtocol.validateNoteText(" ".repeat(5_000), MAX));
        }

        @Test
        void rejectsLimitBelowOne() {
            assertThrows(IllegalArgumentException.class, () -> NoteProtocol.validateNoteText("a", 0));
            assertThrows(IllegalArgumentException.class, () -> NoteProtocol.validateNoteText("a", -1));
        }
    }

    @Nested
    class RequestBuilder {

        @Test
        void buildsTheContractExampleExactly() throws Exception {
            assertEquals(DOC_REQ, wire(NoteProtocol.buildPrivateNoteRequest(BINDING, REQ, DOC_TEXT, MAX)));
        }

        @Test
        void usesTheRequestIdAsTheEnvelopeId() {
            JsonObject frame = NoteProtocol.buildPrivateNoteRequest(BINDING, "q1", "hi", MAX);
            assertEquals("q1", frame.get("id").getAsString());
            assertEquals("q1", data(frame).get("requestId").getAsString());
        }

        @Test
        void roundTripsThroughTheFrameCodecAndParser() throws Exception {
            String text = "ප්‍රශ්නය 3\n\tPlease explain 😀\r\n<end>";
            JsonObject frame = viaCodec(NoteProtocol.buildPrivateNoteRequest(BINDING, REQ, text, MAX));
            assertEquals(new PrivateNoteRequest(REQ, BINDING, REQ, text), NoteProtocol.parseRequest(frame, MAX));
        }

        @Test
        void maximumSizeNotesFitInOneFrameEvenWhenEscaped() throws Exception {
            List<String> worstCases = List.of(SINHALA_2048, EMOJI_2048, "\"".repeat(2_048), "\\".repeat(2_048),
                    "a\n".repeat(1_024), "\u2028".repeat(682) + "ab");
            for (String text : worstCases) {
                assertEquals(2_048, NoteProtocol.utf8ByteLength(text));
                JsonObject frame = NoteProtocol.buildPrivateNoteRequest(BINDING, REQ, text, MAX);
                assertTrue(FrameCodec.encodePayloadBytes(frame).length <= ProtocolConstants.MAX_FRAME_PAYLOAD_BYTES);
                assertEquals(text, NoteProtocol.parseRequest(viaCodec(frame), MAX).text());
            }
        }

        @Test
        void rejectsNullArguments() {
            assertThrows(NullPointerException.class, () -> NoteProtocol.buildPrivateNoteRequest(null, REQ, "hi", MAX));
            assertThrows(NullPointerException.class, () -> NoteProtocol.buildPrivateNoteRequest(BINDING, null, "hi", MAX));
            assertThrows(NullPointerException.class, () -> NoteProtocol.buildPrivateNoteRequest(BINDING, REQ, null, MAX));
        }

        @ParameterizedTest
        @ValueSource(strings = {"", " ", " q-1", "q-1 ", "q 1", "-q", "q\n1"})
        void rejectsInvalidRequestIds(String requestId) {
            assertThrows(IllegalArgumentException.class,
                    () -> NoteProtocol.buildPrivateNoteRequest(BINDING, requestId, "hi", MAX));
        }

        @Test
        void rejectsATooLongRequestId() {
            NoteProtocol.buildPrivateNoteRequest(BINDING, "a".repeat(64), "hi", MAX);
            assertThrows(IllegalArgumentException.class,
                    () -> NoteProtocol.buildPrivateNoteRequest(BINDING, "a".repeat(65), "hi", MAX));
        }

        @Test
        void rejectsInvalidTextWithoutEchoingIt() {
            for (String text : List.of("", "   ", MARKER + "\u001b[2J", MARKER + "x".repeat(MAX))) {
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        () -> NoteProtocol.buildPrivateNoteRequest(BINDING, REQ, text, MAX));
                assertFalse(e.getMessage().contains(MARKER), e.getMessage());
            }
        }

        @Test
        void enforcesTheGivenLimit() {
            NoteProtocol.buildPrivateNoteRequest(BINDING, REQ, "abcde", 5);
            assertThrows(IllegalArgumentException.class,
                    () -> NoteProtocol.buildPrivateNoteRequest(BINDING, REQ, "abcdef", 5));
            assertThrows(IllegalArgumentException.class,
                    () -> NoteProtocol.buildPrivateNoteRequest(BINDING, REQ, "a", 0));
        }
    }

    @Nested
    class RequestParser {

        @Test
        void parsesTheContractExample() throws Exception {
            assertEquals(new PrivateNoteRequest(REQ, BINDING, REQ, DOC_TEXT), NoteProtocol.parseRequest(json(DOC_REQ), MAX));
        }

        @Test
        void envelopeIdIsReturnedVerbatimAndIndependentOfTheRequestId() throws Exception {
            JsonObject frame = request();
            frame.addProperty("id", " env 1 ");
            PrivateNoteRequest parsed = NoteProtocol.parseRequest(frame, MAX);
            assertEquals(" env 1 ", parsed.envelopeId());
            assertEquals(REQ, parsed.requestId());

            frame.addProperty("op", "NOPE");
            assertEquals(" env 1 ", rejected(frame).envelopeId());
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "{\"v\":1,\"op\":\"PRIVATE_NOTE\",\"data\":{}}",
                "{\"v\":1,\"id\":null,\"op\":\"PRIVATE_NOTE\",\"data\":{}}",
                "{\"v\":1,\"id\":\"\",\"op\":\"PRIVATE_NOTE\",\"data\":{}}",
                "{\"v\":1,\"id\":\"   \",\"op\":\"PRIVATE_NOTE\",\"data\":{}}",
                "{\"v\":1,\"id\":7,\"op\":\"PRIVATE_NOTE\",\"data\":{}}",
                "{\"v\":1,\"id\":true,\"op\":\"PRIVATE_NOTE\",\"data\":{}}",
                "{\"v\":1,\"id\":[\"q1\"],\"op\":\"PRIVATE_NOTE\",\"data\":{}}",
                "{\"v\":99,\"op\":\"BOGUS\"}"            // no id wins over every other problem
        })
        void missingOrInvalidEnvelopeIdIsAFrameFormatError(String text) {
            // The server treats this as "close without a response" (connection behaviour: Milestone 2).
            assertThrows(FrameFormatException.class, () -> NoteProtocol.parseRequest(json(text), MAX));
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "\"v\":2,", "\"v\":0,", "\"v\":\"1\",", "\"v\":true,", "\"v\":null,",
                "\"v\":1.5,", "\"v\":1.0000000000000001,", "\"v\":4294967297,", "\"v\":18446744073709551617,"})
        void versionMustBeExactlyOne(String versionField) {
            NoteProtocolException e = rejected("{" + versionField + "\"id\":\"q1\",\"op\":\"PRIVATE_NOTE\",\"data\":{"
                    + BIND + ",\"requestId\":\"q1\",\"text\":\"hi\"}}");
            assertEquals("UNSUPPORTED_VERSION", e.errorCode());
            assertEquals("q1", e.envelopeId());
        }

        @Test
        void integralOneVariantsAreAcceptedAsVersion() throws Exception {
            for (String v : new String[]{"1", "1.0", "1e0", "10e-1"}) {
                String text = DOC_REQ.replace("{\"v\":1,", "{\"v\":" + v + ",");
                assertEquals(REQ, NoteProtocol.parseRequest(json(text), MAX).requestId(), v);
            }
        }

        @Test
        void versionIsCheckedBeforeOperationAndData() {
            assertEquals("UNSUPPORTED_VERSION", rejected("{\"v\":2,\"id\":\"q1\",\"op\":\"BOGUS\"}").errorCode());
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "\"op\":\"\",", "\"op\":\"   \",", "\"op\":5,", "\"op\":null,",
                "\"op\":[\"PRIVATE_NOTE\"],"})
        void operationMustBeANonBlankString(String opField) {
            NoteProtocolException e = rejected("{\"v\":1,\"id\":\"q1\"," + opField + "\"data\":{}}");
            assertEquals("BAD_REQUEST", e.errorCode());
            assertEquals("q1", e.envelopeId());
        }

        @ParameterizedTest
        @ValueSource(strings = {"", ",\"data\":null", ",\"data\":[]", ",\"data\":\"x\"", ",\"data\":5"})
        void dataMustBeAnObjectAndIsCheckedBeforeTheOperationName(String dataField) {
            assertEquals("BAD_REQUEST",
                    rejected("{\"v\":1,\"id\":\"q1\",\"op\":\"PRIVATE_NOTE\"" + dataField + "}").errorCode());
            assertEquals("BAD_REQUEST",
                    rejected("{\"v\":1,\"id\":\"q1\",\"op\":\"INBOX_LIST\"" + dataField + "}").errorCode());
        }

        @ParameterizedTest
        @ValueSource(strings = {"INBOX_LIST", "INBOX_READ", "READ_NOTE", "LIST", "READ", "list", "read",
                "private_note", "PRIVATE_NOTE ", " PRIVATE_NOTE", "FILE_LIST", "CHAT_SEND", "HELLO"})
        void everyOtherOperationIsUnsupportedSoStudentsCannotReadTheInbox(String op) {
            JsonObject frame = request();
            frame.addProperty("op", op);
            assertEquals("UNSUPPORTED_OP", rejected(frame).errorCode());

            // The operation is checked before the operation's fields.
            frame.add("data", new JsonObject());
            assertEquals("UNSUPPORTED_OP", rejected(frame).errorCode());
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "\"roomId\":\"netprog\",\"revision\":2",
                "\"sessionId\":\"\",\"roomId\":\"netprog\",\"revision\":2",
                "\"sessionId\":\"  \",\"roomId\":\"netprog\",\"revision\":2",
                "\"sessionId\":5,\"roomId\":\"netprog\",\"revision\":2",
                "\"sessionId\":null,\"roomId\":\"netprog\",\"revision\":2",
                "\"sessionId\":\"s-demo\",\"revision\":2",
                "\"sessionId\":\"s-demo\",\"roomId\":\"\",\"revision\":2",
                "\"sessionId\":\"s-demo\",\"roomId\":[],\"revision\":2",
                "\"sessionId\":\"s-demo\",\"roomId\":\"netprog\"",
                "\"sessionId\":\"s-demo\",\"roomId\":\"netprog\",\"revision\":0",
                "\"sessionId\":\"s-demo\",\"roomId\":\"netprog\",\"revision\":-1",
                "\"sessionId\":\"s-demo\",\"roomId\":\"netprog\",\"revision\":1.5",
                "\"sessionId\":\"s-demo\",\"roomId\":\"netprog\",\"revision\":\"2\"",
                "\"sessionId\":\"s-demo\",\"roomId\":\"netprog\",\"revision\":null",
                "\"sessionId\":\"s-demo\",\"roomId\":\"netprog\",\"revision\":true",
                "\"sessionId\":\"s-demo\",\"roomId\":\"netprog\",\"revision\":9223372036854775808",
                "\"sessionId\":\"s-demo\",\"roomId\":\"netprog\",\"revision\":18446744073709551617"
        })
        void malformedBindingIsBadRequest(String bindingFields) {
            NoteProtocolException e = rejected("{\"v\":1,\"id\":\"q1\",\"op\":\"PRIVATE_NOTE\",\"data\":{"
                    + bindingFields + ",\"requestId\":\"q1\",\"text\":\"hi\"}}");
            assertEquals("BAD_REQUEST", e.errorCode());
            assertEquals("q1", e.envelopeId());
        }

        @Test
        void bindingIsBuiltLikeOnEveryOtherPort() throws Exception {
            JsonObject frame = request();
            data(frame).addProperty("sessionId", " s-demo ");
            data(frame).add("revision", new JsonPrimitive(new BigDecimal("2.0")));
            assertEquals(BINDING, NoteProtocol.parseRequest(frame, MAX).binding());

            data(frame).addProperty("revision", Long.MAX_VALUE);
            assertEquals(Long.MAX_VALUE, NoteProtocol.parseRequest(frame, MAX).binding().revision());
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "\"requestId\":\"\",", "\"requestId\":\" \",", "\"requestId\":\" q1\",",
                "\"requestId\":\"q1 \",", "\"requestId\":\"-q1\",", "\"requestId\":\"q 1\",",
                "\"requestId\":\"q\\n1\",", "\"requestId\":\"q\\u001b1\",", "\"requestId\":\"é\",",
                "\"requestId\":5,", "\"requestId\":true,", "\"requestId\":null,", "\"requestId\":[\"q1\"],"})
        void requestIdMustMatchTheFormat(String requestIdField) {
            NoteProtocolException e = rejected("{\"v\":1,\"id\":\"q1\",\"op\":\"PRIVATE_NOTE\",\"data\":{"
                    + BIND + "," + requestIdField + "\"text\":\"hi\"}}");
            assertEquals("BAD_REQUEST", e.errorCode());
        }

        @Test
        void requestIdLengthLimitIs64() throws Exception {
            JsonObject frame = request();
            data(frame).addProperty("requestId", "a".repeat(64));
            assertEquals("a".repeat(64), NoteProtocol.parseRequest(frame, MAX).requestId());
            data(frame).addProperty("requestId", "a".repeat(65));
            assertEquals("BAD_REQUEST", rejected(frame).errorCode());
        }

        @ParameterizedTest
        @ValueSource(strings = {"", ",\"text\":null", ",\"text\":5", ",\"text\":true", ",\"text\":{}",
                ",\"text\":[\"hi\"]"})
        void textMustBeAString(String textField) {
            NoteProtocolException e = rejected("{\"v\":1,\"id\":\"q1\",\"op\":\"PRIVATE_NOTE\",\"data\":{"
                    + BIND + ",\"requestId\":\"q1\"" + textField + "}}");
            assertEquals("BAD_REQUEST", e.errorCode());
        }

        @ParameterizedTest(name = "invalid text #{index}")
        @MethodSource("lk.studylink.shared.protocol.NoteProtocolTest#invalidTexts")
        void invalidTextContentIsBadRequest(String text) {
            assertEquals("BAD_REQUEST", rejected(withText(text)).errorCode());
        }

        @Test
        void jsonEscapesCannotSmuggleControlCharactersOrLoneSurrogates() {
            for (String escaped : List.of("\\u0000", "\\u001b[2J", "\\u007f", "\\u0085", "\\ud800", "hi\\udc00",
                    "\\ude00\\ud83d")) {
                String text = DOC_REQ.replace(DOC_TEXT, escaped);
                assertEquals("BAD_REQUEST", rejected(text).errorCode(), escaped);
            }
        }

        @Test
        void permittedWhitespaceAndUnicodeAreKeptVerbatim() throws Exception {
            for (String text : List.of("Q3:\tWhy?\r\nThanks 😀 ස", "  padded  ", "\"quoted\" \\ back")) {
                assertEquals(text, NoteProtocol.parseRequest(withText(text), MAX).text());
            }
            String escapedPair = DOC_REQ.replace(DOC_TEXT, "smile \\ud83d\\ude00");
            assertEquals("smile 😀", NoteProtocol.parseRequest(json(escapedPair), MAX).text());
        }

        @Test
        void textSizeBoundariesAreUtf8Bytes() throws Exception {
            assertEquals(SINHALA_2048, NoteProtocol.parseRequest(withText(SINHALA_2048), MAX).text());
            assertEquals("TOO_LARGE", rejected(withText(SINHALA_2048 + "c")).errorCode());
            assertEquals(EMOJI_2048, NoteProtocol.parseRequest(withText(EMOJI_2048), MAX).text());
            assertEquals("TOO_LARGE", rejected(withText(EMOJI_2048 + "a")).errorCode());
        }

        @Test
        void respectsTheConfiguredLimit() throws Exception {
            assertEquals("abcdefghij", NoteProtocol.parseRequest(withText("abcdefghij"), 10).text());
            NoteProtocolException e = assertThrows(NoteProtocolException.class,
                    () -> NoteProtocol.parseRequest(withText("abcdefghijk"), 10));
            assertEquals("TOO_LARGE", e.errorCode());
        }

        @Test
        void fieldChecksRunInContractOrder() {
            // Binding before requestId before text.
            JsonObject frame = withText("x".repeat(5_000));
            data(frame).addProperty("revision", 0);
            data(frame).addProperty("requestId", " bad ");
            NoteProtocolException e = rejected(frame);
            assertEquals("BAD_REQUEST", e.errorCode());
            assertTrue(e.getMessage().contains("Binding"), e.getMessage());

            frame = withText("x".repeat(5_000));
            data(frame).addProperty("requestId", " bad ");
            e = rejected(frame);
            assertEquals("BAD_REQUEST", e.errorCode());
            assertTrue(e.getMessage().contains("requestId"), e.getMessage());

            // Text content before text size.
            assertEquals("BAD_REQUEST", rejected(withText("\u001b" + "x".repeat(5_000))).errorCode());
        }

        @Test
        void unknownFieldsAreIgnoredAndCannotChangeTheRoom() throws Exception {
            JsonObject frame = request();
            frame.addProperty("extra", true);
            data(frame).addProperty("targetRoomId", "workshop");
            data(frame).addProperty("noteId", "n-000000000000");
            data(frame).addProperty("inbox", "list");
            PrivateNoteRequest parsed = NoteProtocol.parseRequest(frame, MAX);
            assertEquals(BINDING, parsed.binding());
            assertEquals("netprog", parsed.binding().roomId());
        }

        @Test
        void rejectsInvalidArguments() {
            assertThrows(NullPointerException.class, () -> NoteProtocol.parseRequest(null, MAX));
            assertThrows(IllegalArgumentException.class, () -> NoteProtocol.parseRequest(request(), 0));
        }
    }

    @Nested
    class Privacy {

        @Test
        void rejectionsNeverContainTheNoteText() throws Exception {
            List<JsonObject> frames = new ArrayList<>();
            frames.add(withText(MARKER + " " + "x".repeat(MAX)));          // TOO_LARGE
            frames.add(withText(MARKER + "\u001b[2J"));                      // BAD_REQUEST: control character
            JsonObject frame = withText(MARKER);
            data(frame).addProperty("revision", 0);                          // BAD_REQUEST: binding
            frames.add(frame);
            frame = withText(MARKER);
            data(frame).addProperty("requestId", "bad id");                  // BAD_REQUEST: requestId
            frames.add(frame);
            frame = withText(MARKER);
            frame.addProperty("op", "INBOX_LIST");                           // UNSUPPORTED_OP
            frames.add(frame);
            frame = withText(MARKER);
            frame.addProperty("v", 2);                                       // UNSUPPORTED_VERSION
            frames.add(frame);

            for (JsonObject f : frames) {
                NoteProtocolException e = rejected(f);
                assertFalse(e.getMessage().contains(MARKER), e.getMessage());
                assertFalse(e.toString().contains(MARKER), e.toString());
                assertFalse(wire(NoteProtocol.buildErrorResponse(e)).contains(MARKER));
            }

            JsonObject noId = withText(MARKER);
            noId.remove("id");
            FrameFormatException ffe = assertThrows(FrameFormatException.class,
                    () -> NoteProtocol.parseRequest(noId, MAX));
            assertFalse(ffe.getMessage().contains(MARKER), ffe.getMessage());
        }

        @Test
        void requestToStringHidesTheText() throws Exception {
            String text = MARKER + " ස";
            PrivateNoteRequest parsed = NoteProtocol.parseRequest(withText(text), MAX);
            assertEquals(text, parsed.text());
            String s = parsed.toString();
            assertFalse(s.contains(MARKER), s);
            assertTrue(s.contains("redacted"), s);
            assertTrue(s.contains(NoteProtocol.utf8ByteLength(text) + " UTF-8 bytes"), s);
            assertTrue(s.contains(REQ) && s.contains("netprog"), s);

            assertFalse(new PrivateNoteRequest("e1", BINDING, REQ, MARKER).toString().contains(MARKER));
        }

        @Test
        void receiptsCarryOnlyTheFourMetadataFields() throws Exception {
            JsonObject receipt = json(wire(NoteProtocol.buildReceiptResponse(REQ, RECEIPT)));
            assertEquals(Set.of("noteId", "requestId", "roomId", "acceptedAtEpochMs"),
                    receipt.getAsJsonObject("data").keySet());
            assertFalse(wire(receipt).contains("\"text\""));
        }
    }

    @Nested
    class ResponseBuilders {

        @Test
        void buildsTheContractReceiptExactly() throws Exception {
            assertEquals(DOC_RECEIPT, wire(NoteProtocol.buildReceiptResponse(REQ, RECEIPT)));
        }

        @Test
        void receiptJsonHasExactlyTheContractFieldsInOrder() {
            assertEquals(List.of("noteId", "requestId", "roomId", "acceptedAtEpochMs"),
                    new ArrayList<>(NoteProtocol.toJson(RECEIPT).keySet()));
        }

        @Test
        void buildsTheContractInboxFullErrorExactly() throws Exception {
            assertEquals(DOC_INBOX_FULL, wire(NoteProtocol.buildErrorResponse(REQ, "INBOX_FULL",
                    "The host's private-note inbox for this room is full")));
        }

        @Test
        void echoesTheEnvelopeIdVerbatim() {
            assertEquals(" env 1 ", NoteProtocol.buildReceiptResponse(" env 1 ", RECEIPT).get("id").getAsString());
            NoteProtocolException e = new NoteProtocolException("STALE_BINDING", " env 1 ", "Room binding is no longer current");
            assertEquals(" env 1 ", NoteProtocol.buildErrorResponse(e).get("id").getAsString());
        }

        @Test
        void buildsAnErrorResponseFromARejection() throws Exception {
            NoteProtocolException e = new NoteProtocolException("STALE_BINDING", "q1", "Room binding is no longer current");
            assertEquals("{\"v\":1,\"id\":\"q1\",\"ok\":false,\"error\":{\"code\":\"STALE_BINDING\","
                    + "\"message\":\"Room binding is no longer current\"}}", wire(NoteProtocol.buildErrorResponse(e)));
        }

        @ParameterizedTest
        @ValueSource(strings = {"BUSY", "FILE_NOT_FOUND", "NAME_IN_USE", "NOPE", "", "inbox_full"})
        void rejectsCodesOutsideTheContract(String code) {
            assertThrows(IllegalArgumentException.class, () -> NoteProtocol.buildErrorResponse("q1", code, "m"));
        }

        @Test
        void rejectsInvalidArguments() {
            assertThrows(NullPointerException.class, () -> NoteProtocol.buildReceiptResponse("q1", null));
            assertThrows(NullPointerException.class, () -> NoteProtocol.buildReceiptResponse(null, RECEIPT));
            assertThrows(IllegalArgumentException.class, () -> NoteProtocol.buildReceiptResponse(" ", RECEIPT));
            assertThrows(NullPointerException.class, () -> NoteProtocol.buildErrorResponse(null, "INBOX_FULL", "m"));
            assertThrows(IllegalArgumentException.class, () -> NoteProtocol.buildErrorResponse("", "INBOX_FULL", "m"));
            assertThrows(NullPointerException.class, () -> NoteProtocol.buildErrorResponse("q1", null, "m"));
            assertThrows(NullPointerException.class, () -> NoteProtocol.buildErrorResponse("q1", "INBOX_FULL", null));
            assertThrows(NullPointerException.class,
                    () -> NoteProtocol.buildErrorResponse((NoteProtocolException) null));
            assertThrows(NullPointerException.class, () -> NoteProtocol.toJson(null));
        }
    }

    @Nested
    class ReceiptParser {

        @Test
        void parsesTheContractReceipt() throws Exception {
            assertEquals(RECEIPT, NoteProtocol.parseReceiptResponse(json(DOC_RECEIPT), REQ));
        }

        @Test
        void builtReceiptsRoundTripThroughTheFrameCodec() throws Exception {
            assertEquals(RECEIPT,
                    NoteProtocol.parseReceiptResponse(viaCodec(NoteProtocol.buildReceiptResponse(REQ, RECEIPT)), REQ));
        }

        @Test
        void ignoresUnknownFields() throws Exception {
            JsonObject frame = json(DOC_RECEIPT);
            frame.addProperty("server", "studylink");
            frame.getAsJsonObject("data").addProperty("futureField", true);
            assertEquals(RECEIPT, NoteProtocol.parseReceiptResponse(frame, REQ));
        }

        @Test
        void parsesTheContractInboxFullError() {
            NoteProtocolException e = assertThrows(NoteProtocolException.class,
                    () -> NoteProtocol.parseReceiptResponse(json(DOC_INBOX_FULL), REQ));
            assertEquals("INBOX_FULL", e.errorCode());
            assertEquals(REQ, e.envelopeId());
            assertEquals("The host's private-note inbox for this room is full", e.getMessage());
        }

        @Test
        void everyContractErrorCodeBecomesANoteProtocolException() throws Exception {
            for (String code : NoteProtocol.ERROR_CODES) {
                JsonObject frame = viaCodec(NoteProtocol.buildErrorResponse(REQ, code, "message for " + code));
                NoteProtocolException e = assertThrows(NoteProtocolException.class,
                        () -> NoteProtocol.parseReceiptResponse(frame, REQ));
                assertEquals(code, e.errorCode());
                assertEquals(REQ, e.envelopeId());
                assertEquals("message for " + code, e.getMessage());
            }
        }

        @Test
        void unknownErrorCodesAreStillReportedAsErrors() {
            NoteProtocolException e = assertThrows(NoteProtocolException.class, () -> NoteProtocol.parseReceiptResponse(
                    json("{\"v\":1,\"id\":\"q1\",\"ok\":false,\"error\":{\"code\":\"RATE_LIMITED\"}}"), "q1"));
            assertEquals("RATE_LIMITED", e.errorCode());
            assertEquals("", e.getMessage());
        }

        @ParameterizedTest
        @ValueSource(strings = {
                // Envelope: version, ok, id.
                "{\"id\":\"q1\",\"ok\":true,\"data\":" + RECEIPT_Q1 + "}",
                "{\"v\":2,\"id\":\"q1\",\"ok\":true,\"data\":" + RECEIPT_Q1 + "}",
                "{\"v\":\"1\",\"id\":\"q1\",\"ok\":true,\"data\":" + RECEIPT_Q1 + "}",
                "{\"v\":1,\"id\":\"q1\",\"data\":" + RECEIPT_Q1 + "}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":\"true\",\"data\":" + RECEIPT_Q1 + "}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":1,\"data\":" + RECEIPT_Q1 + "}",
                "{\"v\":1,\"ok\":true,\"data\":" + RECEIPT_Q1 + "}",
                "{\"v\":1,\"id\":null,\"ok\":true,\"data\":" + RECEIPT_Q1 + "}",
                "{\"v\":1,\"id\":\"q2\",\"ok\":true,\"data\":" + RECEIPT_Q1 + "}",
                "{\"v\":1,\"id\":\" q1\",\"ok\":true,\"data\":" + RECEIPT_Q1 + "}",
                "{\"v\":1,\"id\":5,\"ok\":true,\"data\":" + RECEIPT_Q1 + "}",
                // Success without a data object.
                "{\"v\":1,\"id\":\"q1\",\"ok\":true}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":null}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":[]}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":\"x\"}",
                // Malformed errors; private-note errors never have a null id.
                "{\"v\":1,\"id\":\"q1\",\"ok\":false}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":false,\"error\":\"x\"}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":false,\"error\":{\"message\":\"m\"}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":false,\"error\":{\"code\":\" \",\"message\":\"m\"}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":false,\"error\":{\"code\":5,\"message\":\"m\"}}",
                "{\"v\":1,\"id\":\"q2\",\"ok\":false,\"error\":{\"code\":\"INBOX_FULL\",\"message\":\"m\"}}",
                "{\"v\":1,\"id\":null,\"ok\":false,\"error\":{\"code\":\"INBOX_FULL\",\"message\":\"m\"}}",
                // Receipt fields.
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":{\"requestId\":\"q1\",\"roomId\":\"r\",\"acceptedAtEpochMs\":5}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":{\"noteId\":\"n-7f3a9c2e\",\"requestId\":\"q1\",\"roomId\":\"r\",\"acceptedAtEpochMs\":5}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":{\"noteId\":\"N-7F3A9C2E41B0\",\"requestId\":\"q1\",\"roomId\":\"r\",\"acceptedAtEpochMs\":5}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":{\"noteId\":5,\"requestId\":\"q1\",\"roomId\":\"r\",\"acceptedAtEpochMs\":5}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":{\"noteId\":\"n-7f3a9c2e41b0\",\"roomId\":\"r\",\"acceptedAtEpochMs\":5}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":{\"noteId\":\"n-7f3a9c2e41b0\",\"requestId\":\"q2\",\"roomId\":\"r\",\"acceptedAtEpochMs\":5}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":{\"noteId\":\"n-7f3a9c2e41b0\",\"requestId\":\"q1\",\"acceptedAtEpochMs\":5}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":{\"noteId\":\"n-7f3a9c2e41b0\",\"requestId\":\"q1\",\"roomId\":\"\",\"acceptedAtEpochMs\":5}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":{\"noteId\":\"n-7f3a9c2e41b0\",\"requestId\":\"q1\",\"roomId\":\"r\"}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":{\"noteId\":\"n-7f3a9c2e41b0\",\"requestId\":\"q1\",\"roomId\":\"r\",\"acceptedAtEpochMs\":-1}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":{\"noteId\":\"n-7f3a9c2e41b0\",\"requestId\":\"q1\",\"roomId\":\"r\",\"acceptedAtEpochMs\":1.5}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":{\"noteId\":\"n-7f3a9c2e41b0\",\"requestId\":\"q1\",\"roomId\":\"r\",\"acceptedAtEpochMs\":\"5\"}}",
                "{\"v\":1,\"id\":\"q1\",\"ok\":true,\"data\":{\"noteId\":\"n-7f3a9c2e41b0\",\"requestId\":\"q1\",\"roomId\":\"r\",\"acceptedAtEpochMs\":9223372036854775808}}"
        })
        void malformedOrUncorrelatedResponsesAreFrameFormatErrors(String text) {
            assertThrows(FrameFormatException.class, () -> NoteProtocol.parseReceiptResponse(json(text), "q1"));
        }

        @Test
        void rejectsNullInputs() {
            assertThrows(FrameFormatException.class, () -> NoteProtocol.parseReceiptResponse(null, REQ));
            assertThrows(NullPointerException.class, () -> NoteProtocol.parseReceiptResponse(json(DOC_RECEIPT), null));
            assertThrows(FrameFormatException.class, () -> NoteProtocol.parseReceipt(null));
        }
    }

    @Nested
    class Exceptions {

        @Test
        void carriesCodeEnvelopeIdAndMessage() {
            NoteProtocolException e = new NoteProtocolException("INBOX_FULL", " q1 ", "full");
            assertEquals("INBOX_FULL", e.errorCode());
            assertEquals(" q1 ", e.envelopeId());
            assertEquals("full", e.getMessage());
            assertFalse(RuntimeException.class.isAssignableFrom(NoteProtocolException.class));
        }

        @Test
        void rejectsInvalidArguments() {
            assertThrows(NullPointerException.class, () -> new NoteProtocolException(null, "q1", "m"));
            assertThrows(NullPointerException.class, () -> new NoteProtocolException("INBOX_FULL", null, "m"));
            assertThrows(NullPointerException.class, () -> new NoteProtocolException("INBOX_FULL", "q1", null));
            assertThrows(IllegalArgumentException.class, () -> new NoteProtocolException(" ", "q1", "m"));
            assertThrows(IllegalArgumentException.class, () -> new NoteProtocolException("INBOX_FULL", " ", "m"));
        }
    }
}
