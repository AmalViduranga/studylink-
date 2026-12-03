package lk.studylink.shared.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import lk.studylink.shared.model.FileRecord;
import lk.studylink.shared.model.RoomBinding;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 10, unit = TimeUnit.SECONDS)
class FileProtocolTest {

    private static final long MAX = ProtocolConstants.MAX_FILE_UPLOAD_BYTES;
    private static final RoomBinding BINDING = new RoomBinding("s-demo", "revision", 3L);
    private static final String ID1 = "f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f";
    private static final String ID2 = "f-0c1d2e3f-4a5b-4c6d-8e7f-9a0b1c2d3e4f";
    private static final String SHA1 = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08";
    private static final String SHA2 = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae";
    private static final FileRecord REC1 = new FileRecord(ID1, "revision.pdf", 48_213L, SHA1, 1_764_590_000_000L);
    private static final FileRecord REC2 = new FileRecord(ID2, "revision.pdf", 1_024L, SHA2, 1_764_590_060_000L);

    // Exact protocol.md §3.4 example texts (the FILE_PUT request is shown there with an uppercase digest).
    private static final String DOC_RECORD1 = "{\"fileId\":\"" + ID1 + "\",\"name\":\"revision.pdf\",\"size\":48213,"
            + "\"sha256\":\"" + SHA1 + "\",\"uploadedAtEpochMs\":1764590000000}";
    private static final String DOC_RECORD2 = "{\"fileId\":\"" + ID2 + "\",\"name\":\"revision.pdf\",\"size\":1024,"
            + "\"sha256\":\"" + SHA2 + "\",\"uploadedAtEpochMs\":1764590060000}";
    private static final String DOC_LIST_REQ =
            "{\"v\":1,\"id\":\"l1\",\"op\":\"FILE_LIST\",\"data\":{\"sessionId\":\"s-demo\",\"roomId\":\"revision\",\"revision\":3}}";
    private static final String DOC_LIST_RESP = "{\"v\":1,\"id\":\"l1\",\"ok\":true,\"data\":{\"roomId\":\"revision\",\"files\":["
            + DOC_RECORD1 + "," + DOC_RECORD2 + "]}}";
    private static final String DOC_LIST_EMPTY = "{\"v\":1,\"id\":\"l1\",\"ok\":true,\"data\":{\"roomId\":\"revision\",\"files\":[]}}";
    private static final String DOC_PUT_REQ = "{\"v\":1,\"id\":\"u1\",\"op\":\"FILE_PUT\",\"data\":{\"sessionId\":\"s-demo\","
            + "\"roomId\":\"revision\",\"revision\":3,\"name\":\"revision.pdf\",\"size\":48213,"
            + "\"sha256\":\"9F86D081884C7D659A2FEAA0C55AD015A3BF4F1B2B0B822CD15D6C15B0F00A08\"}}";
    private static final String DOC_READY = "{\"v\":1,\"id\":\"u1\",\"ok\":true,\"data\":{\"status\":\"READY\"}}";
    private static final String DOC_COMMITTED = "{\"v\":1,\"id\":\"u1\",\"ok\":true,\"data\":{\"status\":\"COMMITTED\",\"file\":"
            + DOC_RECORD1 + "}}";
    private static final String DOC_GET_REQ = "{\"v\":1,\"id\":\"g1\",\"op\":\"FILE_GET\",\"data\":{\"sessionId\":\"s-demo\","
            + "\"roomId\":\"revision\",\"revision\":3,\"fileId\":\"" + ID1 + "\"}}";
    private static final String DOC_SENDING = "{\"v\":1,\"id\":\"g1\",\"ok\":true,\"data\":{\"status\":\"SENDING\",\"file\":"
            + DOC_RECORD1 + "}}";
    private static final String DOC_BUSY = "{\"v\":1,\"id\":null,\"ok\":false,\"error\":{\"code\":\"BUSY\","
            + "\"message\":\"File transfer service is busy (4 active, 8 queued); retry shortly\"}}";
    private static final String DOC_NOT_FOUND = "{\"v\":1,\"id\":\"g1\",\"ok\":false,\"error\":{\"code\":\"FILE_NOT_FOUND\","
            + "\"message\":\"No such file in this room\"}}";

    private static String wire(JsonObject frame) throws FrameFormatException {
        return new String(FrameCodec.encodePayloadBytes(frame), StandardCharsets.UTF_8);
    }

    /** Encodes and decodes through the real frame codec, as the socket path will. */
    private static JsonObject viaCodec(JsonObject frame) throws FrameFormatException {
        byte[] bytes = FrameCodec.encodeFrameBytes(frame);
        return FrameCodec.decodePayloadBytes(bytes, 4, bytes.length - 4);
    }

    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private static FileProtocolException rejected(String text) {
        return assertThrows(FileProtocolException.class, () -> FileProtocol.parseRequest(json(text), MAX));
    }

    private static String putWith(String name, String size, String sha) {
        return "{\"v\":1,\"id\":\"u9\",\"op\":\"FILE_PUT\",\"data\":{\"sessionId\":\"s-demo\",\"roomId\":\"revision\","
                + "\"revision\":3,\"name\":" + name + ",\"size\":" + size + ",\"sha256\":" + sha + "}}";
    }

    private static String q(String s) {
        return "\"" + s + "\"";
    }

    // ---------------------------------------------------------------------------------------------

    @Nested
    class Constants {

        @Test
        void operationAndStatusNames() {
            assertEquals("FILE_LIST", FileProtocol.OP_FILE_LIST);
            assertEquals("FILE_PUT", FileProtocol.OP_FILE_PUT);
            assertEquals("FILE_GET", FileProtocol.OP_FILE_GET);
            assertEquals("READY", FileProtocol.STATUS_READY);
            assertEquals("COMMITTED", FileProtocol.STATUS_COMMITTED);
            assertEquals("SENDING", FileProtocol.STATUS_SENDING);
        }

        @Test
        void errorCodesUseExactContractSpellingAndReuseExistingConstants() {
            assertEquals("BAD_REQUEST", FileProtocol.ERR_BAD_REQUEST);
            assertEquals("UNSUPPORTED_VERSION", FileProtocol.ERR_UNSUPPORTED_VERSION);
            assertEquals("UNSUPPORTED_OP", FileProtocol.ERR_UNSUPPORTED_OP);
            assertEquals("STALE_BINDING", FileProtocol.ERR_STALE_BINDING);
            assertEquals("TOO_LARGE", FileProtocol.ERR_TOO_LARGE);
            assertEquals("INVALID_FILE", FileProtocol.ERR_INVALID_FILE);
            assertEquals("ROOM_FILE_LIMIT", FileProtocol.ERR_ROOM_FILE_LIMIT);
            assertEquals("BUSY", FileProtocol.ERR_BUSY);
            assertEquals("FILE_NOT_FOUND", FileProtocol.ERR_FILE_NOT_FOUND);
            assertEquals("STORAGE_ERROR", FileProtocol.ERR_STORAGE_ERROR);

            // Aliases are the very same constants (compile-time constants are interned).
            assertSame(ChatProtocol.ERR_BAD_REQUEST, FileProtocol.ERR_BAD_REQUEST);
            assertSame(ChatProtocol.ERR_UNSUPPORTED_VERSION, FileProtocol.ERR_UNSUPPORTED_VERSION);
            assertSame(ChatProtocol.ERR_UNSUPPORTED_OP, FileProtocol.ERR_UNSUPPORTED_OP);
            assertSame(ChatProtocol.ERR_STALE_BINDING, FileProtocol.ERR_STALE_BINDING);
            assertSame(ChatProtocol.ERR_TOO_LARGE, FileProtocol.ERR_TOO_LARGE);
            assertSame(FileTransferRules.ERR_INVALID_FILE, FileProtocol.ERR_INVALID_FILE);
            assertEquals(10, FileProtocol.ERROR_CODES.size());
        }
    }

    @Nested
    class RequestBuilders {

        @Test
        void listRequestMatchesContractText() throws Exception {
            assertEquals(DOC_LIST_REQ, wire(FileProtocol.buildListRequest("l1", BINDING)));
        }

        @Test
        void putRequestMatchesContractWithCanonicalLowercaseDigest() throws Exception {
            JsonObject req = FileProtocol.buildPutRequest("u1", BINDING, "revision.pdf", 48_213L, SHA1.toUpperCase());
            assertEquals(DOC_PUT_REQ.replace(SHA1.toUpperCase(), SHA1), wire(req));
        }

        @Test
        void getRequestMatchesContractText() throws Exception {
            assertEquals(DOC_GET_REQ, wire(FileProtocol.buildGetRequest("g1", BINDING, ID1)));
        }

        @Test
        void bindingIsFlatInsideDataWithCorrectTypes() {
            for (JsonObject req : List.of(
                    FileProtocol.buildListRequest("a", BINDING),
                    FileProtocol.buildPutRequest("b", BINDING, "a.txt", 1L, SHA1),
                    FileProtocol.buildGetRequest("c", BINDING, ID1))) {
                assertEquals(1, req.get("v").getAsInt());
                JsonObject data = req.getAsJsonObject("data");
                assertFalse(data.has("binding"));
                assertTrue(data.get("sessionId").getAsJsonPrimitive().isString());
                assertTrue(data.get("roomId").getAsJsonPrimitive().isString());
                assertTrue(data.get("revision").getAsJsonPrimitive().isNumber());
                assertEquals(3L, data.get("revision").getAsLong());
            }
        }

        @Test
        void namesArePassedThroughUntrimmed() {
            JsonObject req = FileProtocol.buildPutRequest("u", BINDING, "  spaced .txt", 5L, SHA1);
            assertEquals("  spaced .txt", req.getAsJsonObject("data").get("name").getAsString());
        }

        @ParameterizedTest
        @ValueSource(strings = {"", " ", " l1", "l1 ", "\tl1", "l1\n", " l1"})
        void rejectsBlankOrPaddedRequestIdsInsteadOfTrimming(String badId) {
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildListRequest(badId, BINDING));
            assertThrows(IllegalArgumentException.class,
                    () -> FileProtocol.buildPutRequest(badId, BINDING, "a.pdf", 1L, SHA1));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildGetRequest(badId, BINDING, ID1));
        }

        @Test
        void rejectsInvalidArguments() {
            assertThrows(NullPointerException.class, () -> FileProtocol.buildListRequest(null, BINDING));
            assertThrows(NullPointerException.class, () -> FileProtocol.buildListRequest("l1", null));
            assertThrows(NullPointerException.class, () -> FileProtocol.buildPutRequest("u", BINDING, null, 1L, SHA1));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildPutRequest("u", BINDING, "a.exe", 1L, SHA1));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildPutRequest("u", BINDING, "a.pdf", 0L, SHA1));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildPutRequest("u", BINDING, "a.pdf", -1L, SHA1));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildPutRequest("u", BINDING, "a.pdf", 1L, "abc"));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildPutRequest("u", BINDING, "a.pdf", 1L, null));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildGetRequest("g", BINDING, ID1.toUpperCase()));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildGetRequest("g", BINDING, "f-1"));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildGetRequest("g", BINDING, null));
        }
    }

    @Nested
    class RequestParser {

        @Test
        void parsesContractExamples() throws Exception {
            FileProtocol.FileRequest list = FileProtocol.parseRequest(json(DOC_LIST_REQ), MAX);
            assertEquals(new FileProtocol.ListRequest("l1", BINDING), list);

            FileProtocol.FileRequest put = FileProtocol.parseRequest(json(DOC_PUT_REQ), MAX);
            assertEquals(new FileProtocol.PutRequest("u1", BINDING, "revision.pdf", 48_213L, SHA1), put);

            FileProtocol.FileRequest get = FileProtocol.parseRequest(json(DOC_GET_REQ), MAX);
            assertEquals(new FileProtocol.GetRequest("g1", BINDING, ID1), get);
            assertTrue(((FileProtocol.GetRequest) get).hasWellFormedFileId());
        }

        @Test
        void builtRequestsRoundTripThroughTheFrameCodec() throws Exception {
            assertInstanceOf(FileProtocol.ListRequest.class,
                    FileProtocol.parseRequest(viaCodec(FileProtocol.buildListRequest("l1", BINDING)), MAX));
            assertEquals(new FileProtocol.PutRequest("u1", BINDING, "සි.txt", 7L, SHA2),
                    FileProtocol.parseRequest(viaCodec(
                            FileProtocol.buildPutRequest("u1", BINDING, "සි.txt", 7L, SHA2)), MAX));
            assertEquals(new FileProtocol.GetRequest("g1", BINDING, ID2),
                    FileProtocol.parseRequest(viaCodec(FileProtocol.buildGetRequest("g1", BINDING, ID2)), MAX));
        }

        @Test
        void requestIdIsReturnedVerbatimEvenWithWhitespace() throws Exception {
            String text = DOC_LIST_REQ.replace("\"id\":\"l1\"", "\"id\":\" l1 \"");
            assertEquals(" l1 ", FileProtocol.parseRequest(json(text), MAX).requestId());
            FileProtocolException e = rejected(text.replace("FILE_LIST", "NOPE"));
            assertEquals(" l1 ", e.requestId());
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "{\"v\":1,\"op\":\"FILE_LIST\",\"data\":{}}",
                "{\"v\":1,\"id\":null,\"op\":\"FILE_LIST\",\"data\":{}}",
                "{\"v\":1,\"id\":\"\",\"op\":\"FILE_LIST\",\"data\":{}}",
                "{\"v\":1,\"id\":\"   \",\"op\":\"FILE_LIST\",\"data\":{}}",
                "{\"v\":1,\"id\":7,\"op\":\"FILE_LIST\",\"data\":{}}",
                "{\"v\":1,\"id\":true,\"op\":\"FILE_LIST\",\"data\":{}}",
                "{\"v\":1,\"id\":[\"l1\"],\"op\":\"FILE_LIST\",\"data\":{}}",
                "{\"v\":99,\"op\":\"BOGUS\"}"            // no id wins over every other problem
        })
        void missingOrInvalidIdMeansCloseWithoutResponse(String text) {
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseRequest(json(text), MAX));
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "\"v\":2,", "\"v\":0,", "\"v\":\"1\",", "\"v\":true,", "\"v\":null,",
                "\"v\":1.5,", "\"v\":1.0000000000000001,", "\"v\":4294967297,", "\"v\":18446744073709551617,"})
        void versionMustBeExactlyOne(String versionField) {
            String text = "{" + versionField + "\"id\":\"l1\",\"op\":\"FILE_LIST\",\"data\":{\"sessionId\":\"s\","
                    + "\"roomId\":\"r\",\"revision\":1}}";
            FileProtocolException e = rejected(text);
            assertEquals("UNSUPPORTED_VERSION", e.errorCode());
            assertEquals("l1", e.requestId());
        }

        @Test
        void integralOneVariantsAreAcceptedAsVersion() throws Exception {
            for (String v : new String[]{"1", "1.0", "1e0", "10e-1"}) {
                String text = DOC_LIST_REQ.replace("\"v\":1", "\"v\":" + v);
                assertInstanceOf(FileProtocol.ListRequest.class, FileProtocol.parseRequest(json(text), MAX), v);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "{\"v\":1,\"id\":\"x\",\"data\":{}}",
                "{\"v\":1,\"id\":\"x\",\"op\":\"\",\"data\":{}}",
                "{\"v\":1,\"id\":\"x\",\"op\":\"  \",\"data\":{}}",
                "{\"v\":1,\"id\":\"x\",\"op\":5,\"data\":{}}",
                "{\"v\":1,\"id\":\"x\",\"op\":\"FILE_LIST\"}",
                "{\"v\":1,\"id\":\"x\",\"op\":\"FILE_LIST\",\"data\":null}",
                "{\"v\":1,\"id\":\"x\",\"op\":\"FILE_LIST\",\"data\":[]}",
                "{\"v\":1,\"id\":\"x\",\"op\":\"FILE_LIST\",\"data\":\"s\"}",
                "{\"v\":1,\"id\":\"x\",\"op\":\"BOGUS\"}"     // data is checked before the op is dispatched
        })
        void malformedEnvelopeIsBadRequest(String text) {
            FileProtocolException e = rejected(text);
            assertEquals("BAD_REQUEST", e.errorCode());
            assertEquals("x", e.requestId());
        }

        @ParameterizedTest
        @ValueSource(strings = {"BOGUS", "file_list", "FILE_DELETE", "SUBSCRIBE"})
        void unknownOperationIsUnsupportedOp(String op) {
            FileProtocolException e = rejected("{\"v\":1,\"id\":\"x\",\"op\":\"" + op + "\",\"data\":{}}");
            assertEquals("UNSUPPORTED_OP", e.errorCode());
        }

        @Test
        void envelopeCheckOrderMatchesChatServer() {
            // v before op.
            assertEquals("UNSUPPORTED_VERSION", rejected("{\"v\":2,\"id\":\"x\",\"op\":\"\"}").errorCode());
            // op before data.
            assertTrue(rejected("{\"v\":1,\"id\":\"x\",\"op\":\"\"}").getMessage().contains("'op'"));
            // data before known-op dispatch.
            assertTrue(rejected("{\"v\":1,\"id\":\"x\",\"op\":\"NOPE\"}").getMessage().contains("'data'"));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "{}",
                "{\"sessionId\":\"s-demo\",\"roomId\":\"revision\"}",
                "{\"sessionId\":\"s-demo\",\"revision\":3}",
                "{\"roomId\":\"revision\",\"revision\":3}",
                "{\"sessionId\":\"\",\"roomId\":\"revision\",\"revision\":3}",
                "{\"sessionId\":\"s-demo\",\"roomId\":\"  \",\"revision\":3}",
                "{\"sessionId\":5,\"roomId\":\"revision\",\"revision\":3}",
                "{\"sessionId\":\"s-demo\",\"roomId\":null,\"revision\":3}",
                "{\"sessionId\":\"s-demo\",\"roomId\":\"revision\",\"revision\":0}",
                "{\"sessionId\":\"s-demo\",\"roomId\":\"revision\",\"revision\":-1}",
                "{\"sessionId\":\"s-demo\",\"roomId\":\"revision\",\"revision\":2.5}",
                "{\"sessionId\":\"s-demo\",\"roomId\":\"revision\",\"revision\":\"3\"}",
                "{\"sessionId\":\"s-demo\",\"roomId\":\"revision\",\"revision\":null}",
                "{\"sessionId\":\"s-demo\",\"roomId\":\"revision\",\"revision\":18446744073709551619}",
                "{\"binding\":{\"sessionId\":\"s-demo\",\"roomId\":\"revision\",\"revision\":3}}"
        })
        void malformedBindingIsBadRequestForEveryOperation(String data) {
            for (String op : new String[]{"FILE_LIST", "FILE_PUT", "FILE_GET"}) {
                FileProtocolException e = rejected("{\"v\":1,\"id\":\"x\",\"op\":\"" + op + "\",\"data\":" + data + "}");
                assertEquals("BAD_REQUEST", e.errorCode(), op + " " + data);
            }
        }

        @Test
        void integralRevisionVariantsAreAccepted() throws Exception {
            String text = DOC_LIST_REQ.replace("\"revision\":3", "\"revision\":3.0");
            assertEquals(BINDING, FileProtocol.parseRequest(json(text), MAX).binding());
        }

        @Test
        void unknownRequestFieldsAreIgnored() throws Exception {
            String text = DOC_LIST_REQ.replace("\"revision\":3}", "\"revision\":3,\"extra\":{\"roomId\":\"workshop\"}}")
                    .replace("\"op\"", "\"future\":1,\"op\"");
            assertEquals(new FileProtocol.ListRequest("l1", BINDING), FileProtocol.parseRequest(json(text), MAX));
        }

        @Test
        void putMissingOrWrongTypedFieldsAreBadRequest() {
            String[] cases = {
                    putWith("null", "10", q(SHA1)),
                    putWith("5", "10", q(SHA1)),
                    putWith(q("a.pdf"), "null", q(SHA1)),
                    putWith(q("a.pdf"), q("10"), q(SHA1)),
                    putWith(q("a.pdf"), "10.5", q(SHA1)),
                    putWith(q("a.pdf"), "true", q(SHA1)),
                    putWith(q("a.pdf"), "10", "null"),
                    putWith(q("a.pdf"), "10", "123"),
            };
            for (String c : cases) {
                assertEquals("BAD_REQUEST", rejected(c).errorCode(), c);
            }
            String noName = "{\"v\":1,\"id\":\"u\",\"op\":\"FILE_PUT\",\"data\":{\"sessionId\":\"s\",\"roomId\":\"r\","
                    + "\"revision\":1,\"size\":1,\"sha256\":\"" + SHA1 + "\"}}";
            assertEquals("BAD_REQUEST", rejected(noName).errorCode());
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "abc", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015a",
                "ga7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"})
        void putMalformedDigestIsBadRequest(String digest) {
            assertEquals("BAD_REQUEST", rejected(putWith(q("a.pdf"), "10", q(digest))).errorCode());
        }

        @ParameterizedTest
        @ValueSource(strings = {"a.exe", ".pdf", "", "../a.pdf", "a/b.txt", "a\\\\b.txt", "a\\u0000.pdf", "x\\ud83d.txt"})
        void putInvalidNameIsInvalidFile(String jsonEscapedName) {
            assertEquals("INVALID_FILE", rejected(putWith(q(jsonEscapedName), "10", q(SHA1))).errorCode());
        }

        @Test
        void putNameAtUtf8Boundary() throws Exception {
            String ok = "අ".repeat(32) + ".pdf";
            String over = "අ".repeat(33) + ".pdf";
            assertInstanceOf(FileProtocol.PutRequest.class, FileProtocol.parseRequest(json(putWith(q(ok), "10", q(SHA1))), MAX));
            assertEquals("INVALID_FILE", rejected(putWith(q(over), "10", q(SHA1))).errorCode());
        }

        @Test
        void putSizeBoundaries() throws Exception {
            assertEquals("INVALID_FILE", rejected(putWith(q("a.pdf"), "0", q(SHA1))).errorCode());
            assertEquals("INVALID_FILE", rejected(putWith(q("a.pdf"), "-1", q(SHA1))).errorCode());
            assertEquals("INVALID_FILE", rejected(putWith(q("a.pdf"), "-0.0", q(SHA1))).errorCode());
            assertEquals(1L, ((FileProtocol.PutRequest) FileProtocol.parseRequest(
                    json(putWith(q("a.pdf"), "1", q(SHA1))), MAX)).size());
            assertEquals(5_242_880L, ((FileProtocol.PutRequest) FileProtocol.parseRequest(
                    json(putWith(q("a.pdf"), "5242880", q(SHA1))), MAX)).size());
            assertEquals(5_242_880L, ((FileProtocol.PutRequest) FileProtocol.parseRequest(
                    json(putWith(q("a.pdf"), "5.24288e6", q(SHA1))), MAX)).size());
            assertEquals("TOO_LARGE", rejected(putWith(q("a.pdf"), "5242881", q(SHA1))).errorCode());
        }

        @Test
        void putSizeOutsideLongRangeIsNeverWrapped() {
            // ChatProtocol.extractStrictLong would turn 2^64+1 into 1 and 2^63 into Long.MIN_VALUE.
            assertEquals("TOO_LARGE", rejected(putWith(q("a.pdf"), "18446744073709551617", q(SHA1))).errorCode());
            assertEquals("TOO_LARGE", rejected(putWith(q("a.pdf"), "9223372036854775808", q(SHA1))).errorCode());
            assertEquals("TOO_LARGE", rejected(putWith(q("a.pdf"), "1e999999999", q(SHA1))).errorCode());
            assertEquals("INVALID_FILE", rejected(putWith(q("a.pdf"), "-18446744073709551617", q(SHA1))).errorCode());
        }

        @Test
        void putUsesTheConfiguredMaximum() throws Exception {
            String text = putWith(q("a.pdf"), "1001", q(SHA1));
            FileProtocolException e = assertThrows(FileProtocolException.class,
                    () -> FileProtocol.parseRequest(json(text), 1_000L));
            assertEquals("TOO_LARGE", e.errorCode());
            assertTrue(e.getMessage().contains("1000"));
            assertInstanceOf(FileProtocol.PutRequest.class, FileProtocol.parseRequest(json(text), 1_001L));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.parseRequest(json(text), 0L));
        }

        @Test
        void putValidationFollowsC4Order() {
            // 1. Type errors beat everything else.
            FileProtocolException typeFirst = rejected(putWith("5", "\"big\"", q("zz")));
            assertEquals("BAD_REQUEST", typeFirst.errorCode());
            assertTrue(typeFirst.getMessage().contains("'name'"), typeFirst.getMessage());
            // Binding syntax is part of step 1 too.
            String badBindingBadName = putWith(q("a.exe"), "0", q("zz")).replace("\"revision\":3", "\"revision\":0");
            assertTrue(rejected(badBindingBadName).getMessage().startsWith("Binding"));
            // 2. Malformed digest (BAD_REQUEST) beats an invalid name and an invalid size.
            FileProtocolException digestFirst = rejected(putWith(q("a.exe"), "0", q("zz")));
            assertEquals("BAD_REQUEST", digestFirst.errorCode());
            assertTrue(digestFirst.getMessage().contains("sha256"));
            // 3. Invalid name (INVALID_FILE) beats size errors, including TOO_LARGE.
            FileProtocolException nameBeforeTooLarge = rejected(putWith(q("a.exe"), "999999999", q(SHA1)));
            assertEquals("INVALID_FILE", nameBeforeTooLarge.errorCode());
            assertTrue(nameBeforeTooLarge.getMessage().contains("name"));
            FileProtocolException nameBeforeEmpty = rejected(putWith(q("a.exe"), "0", q(SHA1)));
            assertTrue(nameBeforeEmpty.getMessage().contains("name"));
            // 4. Size is checked last.
            assertTrue(rejected(putWith(q("a.pdf"), "0", q(SHA1))).getMessage().contains("empty"));
            assertEquals("TOO_LARGE", rejected(putWith(q("a.pdf"), "999999999", q(SHA1))).errorCode());
        }

        @Test
        void putNameIsNotTrimmedAndDigestIsNormalized() throws Exception {
            FileProtocol.PutRequest put = (FileProtocol.PutRequest) FileProtocol.parseRequest(
                    json(putWith(q(" a b.txt"), "3", q(SHA1.toUpperCase()))), MAX);
            assertEquals(" a b.txt", put.name());
            assertEquals(SHA1, put.sha256());
        }

        @Test
        void getFileIdTypeErrorsAreBadRequest() {
            String base = "{\"v\":1,\"id\":\"g\",\"op\":\"FILE_GET\",\"data\":{\"sessionId\":\"s\",\"roomId\":\"r\","
                    + "\"revision\":1";
            assertEquals("BAD_REQUEST", rejected(base + "}}").errorCode());
            assertEquals("BAD_REQUEST", rejected(base + ",\"fileId\":null}}").errorCode());
            assertEquals("BAD_REQUEST", rejected(base + ",\"fileId\":42}}").errorCode());
            assertEquals("BAD_REQUEST", rejected(base + ",\"fileId\":{}}}").errorCode());
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "f-1", "F-3F2A9C4E-8B1D-4C7A-9E2F-0A1B2C3D4E5F", "../../etc/passwd", " f-x"})
        void getMalformedFileIdStringIsParsedButFlaggedForFileNotFound(String fileId) throws Exception {
            String text = "{\"v\":1,\"id\":\"g\",\"op\":\"FILE_GET\",\"data\":{\"sessionId\":\"s\",\"roomId\":\"r\","
                    + "\"revision\":1,\"fileId\":\"" + fileId + "\"}}";
            FileProtocol.GetRequest get = (FileProtocol.GetRequest) FileProtocol.parseRequest(json(text), MAX);
            assertEquals(fileId, get.fileId());
            assertFalse(get.hasWellFormedFileId());
        }
    }

    @Nested
    class ResponseBuilders {

        @Test
        void listResponseMatchesContractAndHasNoStatus() throws Exception {
            JsonObject resp = FileProtocol.buildListResponse("l1", "revision", List.of(REC1, REC2));
            assertEquals(DOC_LIST_RESP, wire(resp));
            assertFalse(resp.getAsJsonObject("data").has("status"));
            assertEquals(DOC_LIST_EMPTY, wire(FileProtocol.buildListResponse("l1", "revision", List.of())));
        }

        @Test
        void readyCommittedSendingMatchContract() throws Exception {
            assertEquals(DOC_READY, wire(FileProtocol.buildReadyResponse("u1")));
            assertEquals(DOC_COMMITTED, wire(FileProtocol.buildCommittedResponse("u1", REC1)));
            assertEquals(DOC_SENDING, wire(FileProtocol.buildSendingResponse("g1", REC1)));
            assertEquals(DOC_RECORD1, wire(FileProtocol.toJson(REC1)));
        }

        @Test
        void errorResponsesMatchContractIncludingNullBusyId() throws Exception {
            assertEquals(DOC_NOT_FOUND, wire(FileProtocol.buildErrorResponse("g1", "FILE_NOT_FOUND", "No such file in this room")));
            JsonObject busy = FileProtocol.buildErrorResponse(null, "BUSY",
                    "File transfer service is busy (4 active, 8 queued); retry shortly");
            assertEquals(DOC_BUSY, wire(busy));
            assertTrue(busy.get("id").isJsonNull());
            JsonObject decoded = viaCodec(busy);
            assertSame(JsonNull.INSTANCE, decoded.get("id"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"BAD_REQUEST", "UNSUPPORTED_VERSION", "UNSUPPORTED_OP", "STALE_BINDING", "TOO_LARGE",
                "INVALID_FILE", "ROOM_FILE_LIMIT", "BUSY", "FILE_NOT_FOUND", "STORAGE_ERROR"})
        void everyContractCodeBuildsAStandardEnvelope(String code) throws Exception {
            JsonObject resp = FileProtocol.buildErrorResponse("x1", code, "m");
            assertEquals("{\"v\":1,\"id\":\"x1\",\"ok\":false,\"error\":{\"code\":\"" + code + "\",\"message\":\"m\"}}",
                    wire(resp));
            FileProtocolException parsed = assertThrows(FileProtocolException.class,
                    () -> FileProtocol.parseReadyResponse(viaCodec(resp), "x1"));
            assertEquals(code, parsed.errorCode());
            assertEquals("x1", parsed.requestId());
            assertEquals("m", parsed.getMessage());
        }

        @Test
        void errorResponseFromExceptionEchoesVerbatimId() throws Exception {
            FileProtocolException e = new FileProtocolException("STALE_BINDING", " l1 ", "stale");
            assertEquals("{\"v\":1,\"id\":\" l1 \",\"ok\":false,\"error\":{\"code\":\"STALE_BINDING\",\"message\":\"stale\"}}",
                    wire(FileProtocol.buildErrorResponse(e)));
        }

        @Test
        void rejectsInvalidResponseArguments() {
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildErrorResponse(null, "STALE_BINDING", "m"));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildErrorResponse("x", "NOT_A_CODE", "m"));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildErrorResponse("x", "NAME_IN_USE", "m"));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildErrorResponse(" ", "BUSY", "m"));
            assertThrows(NullPointerException.class, () -> FileProtocol.buildErrorResponse("x", "BUSY", null));
            assertThrows(NullPointerException.class, () -> FileProtocol.buildReadyResponse(null));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildReadyResponse(""));
            assertThrows(NullPointerException.class, () -> FileProtocol.buildCommittedResponse("u", null));
            assertThrows(IllegalArgumentException.class, () -> FileProtocol.buildListResponse("l", " ", List.of()));
            assertThrows(NullPointerException.class, () -> FileProtocol.buildListResponse("l", "r", null));
            assertThrows(NullPointerException.class,
                    () -> FileProtocol.buildListResponse("l", "r", java.util.Arrays.asList(REC1, null)));
        }
    }

    @Nested
    class ResponseParsers {

        @Test
        void parsesContractExamples() throws Exception {
            FileProtocol.FileListResponse list = FileProtocol.parseListResponse(json(DOC_LIST_RESP), "l1");
            assertEquals("revision", list.roomId());
            assertEquals(List.of(REC1, REC2), list.files());
            assertEquals(List.of(), FileProtocol.parseListResponse(json(DOC_LIST_EMPTY), "l1").files());
            FileProtocol.parseReadyResponse(json(DOC_READY), "u1");
            assertEquals(REC1, FileProtocol.parseCommittedResponse(json(DOC_COMMITTED), "u1"));
            assertEquals(REC1, FileProtocol.parseSendingResponse(json(DOC_SENDING), "g1"));
        }

        @Test
        void builtResponsesRoundTripThroughTheFrameCodec() throws Exception {
            assertEquals(List.of(REC2, REC1), FileProtocol.parseListResponse(
                    viaCodec(FileProtocol.buildListResponse("l", "netprog", List.of(REC2, REC1))), "l").files());
            assertEquals(REC2, FileProtocol.parseCommittedResponse(viaCodec(FileProtocol.buildCommittedResponse("u", REC2)), "u"));
            assertEquals(REC2, FileProtocol.parseSendingResponse(viaCodec(FileProtocol.buildSendingResponse("g", REC2)), "g"));
        }

        @Test
        void listResultIsImmutable() throws Exception {
            FileProtocol.FileListResponse list = FileProtocol.parseListResponse(json(DOC_LIST_RESP), "l1");
            assertThrows(UnsupportedOperationException.class, () -> list.files().add(REC1));
        }

        @Test
        void unknownResponseFieldsAreIgnored() throws Exception {
            String withExtras = DOC_SENDING.replace("\"status\":\"SENDING\"", "\"status\":\"SENDING\",\"later\":[1]")
                    .replace("\"uploadedAtEpochMs\"", "\"mime\":\"application/pdf\",\"uploadedAtEpochMs\"");
            assertEquals(REC1, FileProtocol.parseSendingResponse(json(withExtras), "g1"));
        }

        @Test
        void busyWithNullIdIsAcceptedForAnyExpectedId() {
            FileProtocolException e = assertThrows(FileProtocolException.class,
                    () -> FileProtocol.parseListResponse(json(DOC_BUSY), "l7"));
            assertEquals("BUSY", e.errorCode());
            assertNull(e.requestId());
            FileProtocolException echoed = assertThrows(FileProtocolException.class,
                    () -> FileProtocol.parseReadyResponse(json(DOC_BUSY.replace("\"id\":null", "\"id\":\"u1\"")), "u1"));
            assertEquals("u1", echoed.requestId());
        }

        @Test
        void nullIdIsOnlyAcceptedForBusy() {
            String stale = "{\"v\":1,\"id\":null,\"ok\":false,\"error\":{\"code\":\"STALE_BINDING\",\"message\":\"m\"}}";
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseReadyResponse(json(stale), "u1"));
        }

        @Test
        void errorWithoutMessageStillReportsTheCode() {
            String noMessage = "{\"v\":1,\"id\":\"g1\",\"ok\":false,\"error\":{\"code\":\"FILE_NOT_FOUND\"}}";
            FileProtocolException e = assertThrows(FileProtocolException.class,
                    () -> FileProtocol.parseSendingResponse(json(noMessage), "g1"));
            assertEquals("FILE_NOT_FOUND", e.errorCode());
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "{\"v\":1,\"id\":\"OTHER\",\"ok\":true,\"data\":{\"status\":\"READY\"}}",
                "{\"v\":1,\"ok\":true,\"data\":{\"status\":\"READY\"}}",
                "{\"v\":1,\"id\":null,\"ok\":true,\"data\":{\"status\":\"READY\"}}",
                "{\"v\":2,\"id\":\"u1\",\"ok\":true,\"data\":{\"status\":\"READY\"}}",
                "{\"id\":\"u1\",\"ok\":true,\"data\":{\"status\":\"READY\"}}",
                "{\"v\":1,\"id\":\"u1\",\"data\":{\"status\":\"READY\"}}",
                "{\"v\":1,\"id\":\"u1\",\"ok\":\"true\",\"data\":{\"status\":\"READY\"}}",
                "{\"v\":1,\"id\":\"u1\",\"ok\":true}",
                "{\"v\":1,\"id\":\"u1\",\"ok\":true,\"data\":[]}",
                "{\"v\":1,\"id\":\"u1\",\"ok\":true,\"data\":{}}",
                "{\"v\":1,\"id\":\"u1\",\"ok\":true,\"data\":{\"status\":\"COMMITTED\"}}",
                "{\"v\":1,\"id\":\"u1\",\"ok\":true,\"data\":{\"status\":\"ready\"}}",
                "{\"v\":1,\"id\":\"u1\",\"ok\":false}",
                "{\"v\":1,\"id\":\"u1\",\"ok\":false,\"error\":{\"message\":\"m\"}}",
                "{\"v\":1,\"id\":\"u1\",\"ok\":false,\"error\":{\"code\":\"\"}}",
                "{\"v\":1,\"id\":\"OTHER\",\"ok\":false,\"error\":{\"code\":\"BUSY\",\"message\":\"m\"}}"
        })
        void malformedOrUncorrelatedReadyResponsesAreFrameErrors(String text) {
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseReadyResponse(json(text), "u1"));
        }

        @Test
        void wrongStatusIsRejectedForEachParser() {
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseCommittedResponse(
                    json(DOC_SENDING.replace("\"g1\"", "\"u1\"")), "u1"));
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseSendingResponse(
                    json(DOC_COMMITTED.replace("\"u1\"", "\"g1\"")), "g1"));
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseCommittedResponse(json(DOC_READY), "u1"));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "{\"v\":1,\"id\":\"l1\",\"ok\":true,\"data\":{\"files\":[]}}",
                "{\"v\":1,\"id\":\"l1\",\"ok\":true,\"data\":{\"roomId\":\"\",\"files\":[]}}",
                "{\"v\":1,\"id\":\"l1\",\"ok\":true,\"data\":{\"roomId\":\"r\"}}",
                "{\"v\":1,\"id\":\"l1\",\"ok\":true,\"data\":{\"roomId\":\"r\",\"files\":null}}",
                "{\"v\":1,\"id\":\"l1\",\"ok\":true,\"data\":{\"roomId\":\"r\",\"files\":{}}}",
                "{\"v\":1,\"id\":\"l1\",\"ok\":true,\"data\":{\"roomId\":\"r\",\"files\":[1]}}",
                "{\"v\":1,\"id\":\"l1\",\"ok\":true,\"data\":{\"roomId\":\"r\",\"files\":[null]}}"
        })
        void malformedListResponsesAreRejected(String text) {
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseListResponse(json(text), "l1"));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "\"fileId\":\"F-3F2A9C4E-8B1D-4C7A-9E2F-0A1B2C3D4E5F\"",
                "\"fileId\":\"f-1\"",
                "\"fileId\":7",
                "\"name\":\"revision.exe\"",
                "\"name\":\"../revision.pdf\"",
                "\"name\":null",
                "\"size\":0",
                "\"size\":-3",
                "\"size\":1.5",
                "\"size\":\"48213\"",
                "\"size\":18446744073709551617",
                "\"sha256\":\"9F86D081884C7D659A2FEAA0C55AD015A3BF4F1B2B0B822CD15D6C15B0F00A08\"",
                "\"sha256\":\"abc\"",
                "\"uploadedAtEpochMs\":-1",
                "\"uploadedAtEpochMs\":1.5",
                "\"uploadedAtEpochMs\":\"now\""
        })
        void invalidFileRecordFieldsAreRejected(String replacement) {
            String key = replacement.substring(1, replacement.indexOf('"', 1));
            JsonObject record = json(DOC_RECORD1);
            JsonObject bad = json("{" + replacement + "}");
            record.add(key, bad.get(key));
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseFileRecord(record));

            JsonObject sending = json(DOC_SENDING);
            sending.getAsJsonObject("data").add("file", record);
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseSendingResponse(sending, "g1"));

            JsonObject list = json(DOC_LIST_EMPTY);
            JsonArray files = new JsonArray();
            files.add(record);
            list.getAsJsonObject("data").add("files", files);
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseListResponse(list, "l1"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"fileId", "name", "size", "sha256", "uploadedAtEpochMs"})
        void missingFileRecordFieldsAreRejected(String key) {
            JsonObject record = json(DOC_RECORD1);
            record.remove(key);
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseFileRecord(record));
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseFileRecord(null));
        }

        @Test
        void committedOrSendingWithoutFileObjectIsRejected() {
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseCommittedResponse(
                    json("{\"v\":1,\"id\":\"u1\",\"ok\":true,\"data\":{\"status\":\"COMMITTED\"}}"), "u1"));
            assertThrows(FrameFormatException.class, () -> FileProtocol.parseSendingResponse(
                    json("{\"v\":1,\"id\":\"g1\",\"ok\":true,\"data\":{\"status\":\"SENDING\",\"file\":\"x\"}}"), "g1"));
        }
    }
}
