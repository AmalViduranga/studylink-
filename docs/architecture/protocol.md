# StudyLink Wire Protocol Specification (Protocol v1)

- **Baseline reference:** [StudyLink Project Report and SRS](../report/StudyLink_Project_Report_and_SRS.pdf) (Sections 3, 5, and 6.3–6.4)
- **Protocol version:** `v = 1`
- **Current implementation status:** Protocol constants (`lk.studylink.shared.protocol.ProtocolConstants`), the shared 4-byte length-prefixed UTF-8 JSON stream frame codec (`lk.studylink.shared.protocol.FrameCodec`, `FrameFormatException`, `NioFrameAccumulator`, `ChatProtocol`), the shared membership and chat models (`lk.studylink.shared.model.RoomBinding`, `SessionInfo`, `MembershipView`, `BindingInvalidationListener`, `ChatEvent`), the server's in-memory session and room membership registry (`lk.studylink.server.rooms.RoomSessionRegistry`, `DisplayNamePolicy`, `RoomRegistryErrorCode`, `RoomRegistryException`), the blocking TCP room-control server with 20-second inactive-session expiry (`lk.studylink.server.rooms.RoomControlServer`), the blocking TCP room-control client with automatic 5-second `PING` heartbeats (`lk.studylink.client.rooms.RoomClient`, `AdvertisedServicePorts`, `RoomClientException`), and **Member 5's Java NIO Live Room Chat** (`lk.studylink.server.chat.ChatServer`, `lk.studylink.client.chat.ChatClient`, `lk.studylink.client.ui.ChatPanel`) are **implemented, tested, and wired end-to-end into `ServerMain` and `DesktopMain`/`StarterFrame` (`M1 + M5`)**. **Member 3's file transfer service** (`lk.studylink.server.files.RoomFileStore`, `FileTransferServer`; `lk.studylink.client.files.FileClient`; `lk.studylink.client.ui.SharedFilesPanel`) implements §3.4 exactly and is wired into `ServerMain` and `StarterFrame` (M3 S01–S14). Status of the `M2` and `M4` listeners is maintained by their owners.

---

## 1. Endpoints and Feature Ownership

One host server process operates all five network services on configurable ports. All feature handlers consult Member 1's in-memory session and room membership registry (`MembershipView.isCurrent(binding)`) so that stale room revisions cannot read or publish data after a student leaves or switches rooms.

| Port (Default) | Config Property | Transport & JDK API | Owner | Planned Operations |
| :--- | :--- | :--- | :--- | :--- |
| `45400` | `port.discovery` | UDP (`java.net.DatagramSocket`, `DatagramPacket`) | **M2** (`discovery`) | `DISCOVER` (broadcast request), `OFFER` (unicast reply), `HEARTBEAT` (unicast every 3 s), `ROSTER` (unicast online member list) |
| `45401` | `port.rooms` | Blocking TCP (`java.net.ServerSocket`, `Socket`) | **M1** (`rooms`) | `HELLO`, `LIST_ROOMS`, `JOIN`, `LEAVE`, `PING`, `QUIT` |
| `45402` | `port.chat` | Non-blocking TCP with Java NIO (`ServerSocketChannel`, `SocketChannel`, `Selector`, `ByteBuffer`) | **M5** (`chat`) | `SUBSCRIBE`, `CHAT_SEND`, and server-pushed `CHAT_EVENT` |
| `45403` | `port.files` | Blocking TCP with bounded `ThreadPoolExecutor` (`4` workers + `8` queued) and `java.nio.file` | **M3** (`files`) | `FILE_LIST`, `FILE_PUT` (metadata -> `READY` -> raw bytes -> commit), `FILE_GET` (request -> metadata header -> raw bytes) |
| `45404` | `port.notes` | TLS 1.3 over TCP (`javax.net.ssl.SSLServerSocket`, `SSLSocket`, `SSLContext`) | **M4** (`notes`) | `PRIVATE_NOTE` and delivery receipt (`noteId`); host reads inbox locally from server console |

---

## 2. Predefined Classroom Rooms

The server exposes three predefined study rooms (SRS Section 1 & Section 6.4):

| Room ID (`roomId`) | Visible Display Name |
| :--- | :--- |
| `netprog` | `Network Programming` |
| `revision` | `Exam Revision` |
| `workshop` | `Project Workshop` |

**Configured room IDs** (`rooms.catalog`) must be 1–64 ASCII letters, digits, `_` or `-`, starting with a letter or digit. They must not be Windows device names (`con`, `prn`, `aux`, `nul`, `com1`–`com9`, `lpt1`–`lpt9`), and they must be unique ignoring case.

- `ConfigLoader` enforces this rule (since M3 S05), because the host file store uses room IDs as directory names. The rule is `RoomDefinition.isSafeId`.
- The three default IDs satisfy it.
- The `RoomDefinition` constructor does not enforce the rule, so clients still accept any room ID a server sends.

Each student session holds **at most one active room** at a time. Joining or switching rooms issues a fresh monotonic `revision` and invalidates any previous `RoomBinding(sessionId, roomId, revision)`.

---

## 3. Framing and Transport Rules

### 3.1 Reliable Stream Control Messages (TCP `45401`, NIO TCP `45402`, TCP `45403` metadata, TLS `45404`)

Every stream control message consists of:

1. **Length prefix:** 4-byte unsigned big-endian integer (`int32`, network byte order) declaring the exact byte length $L$ of the UTF-8 JSON payload.
2. **Payload:** Exactly $L$ bytes of UTF-8 encoded JSON object.

```text
+-----------------------------------+-------------------------------------------+
| 4-byte big-endian length L        | UTF-8 JSON payload (L bytes)              |
| (1 <= L <= 16,384)                | {"v":1,"id":"...","op":"...","data":{...}}|
+-----------------------------------+-------------------------------------------+
```

**Stream framing rules (SRS Section 5.1, 5.5, 6.2 Q06, 6.3):**
- Valid frame payload lengths satisfy `1 <= L <= 16,384` bytes (`ProtocolConstants.MAX_FRAME_PAYLOAD_BYTES`).
- Frames with `L <= 0` or `L > 16,384` must be rejected immediately before allocating payload memory or dispatching.
- Readers must loop (blocking TCP) or accumulate per-channel `ByteBuffer` state (NIO) until all `4 + L` bytes have arrived, preserving trailing bytes across reads when multiple frames arrive in a single socket read.
- **Shared implementation (`lk.studylink.shared.protocol.FrameCodec`):**
  - **Blocking streams (`M1`, `M3` metadata, `M4` TLS):** `FrameCodec.writeFrame(OutputStream, JsonObject)` preserves explicit JSON `null` properties (`JsonNull`), rejects non-finite numeric values (`NaN`, `+Infinity`, `-Infinity`), and validates that the serialized UTF-8 byte count is in `1..16,384` before writing any byte to the stream. `FrameCodec.readFrame(InputStream)` reads raw bytes without a lookahead buffer (leaving subsequent frames or `M3` raw file bytes untouched), returns `null` on a clean EOF at a frame boundary (`0` prefix bytes available), throws `EOFException` on a truncated prefix or payload, and throws `FrameFormatException` on out-of-range lengths, invalid UTF-8, malformed JSON, trailing non-whitespace tokens, or non-object JSON roots.
  - **Non-blocking NIO reuse (`M5`):** `M5` owns `Selector` registrations, per-channel `ByteBuffer` accumulation, and partial socket writes, and reuses `FrameCodec.encodeFrameBytes(JsonObject)` for outbound write queues plus `FrameCodec.validatePayloadLength(int)` / `FrameCodec.decodeLengthPrefix(byte[], int)` and `FrameCodec.decodePayloadBytes(byte[], int, int)` once a complete `4 + L` frame has accumulated in a channel buffer.

### 3.2 TCP Room-Control Operations (`45401` — `RoomControlServer`) and Membership Handoff (SRS Sections 5.1 & 6.3)

`lk.studylink.server.rooms.RoomControlServer` serves the six blocking TCP control operations below using `FrameCodec`. Each request must carry `"v": 1` (exact numeric value `1`, compared without floating-point precision loss so `1` and `1.0` are accepted while `1.0000000000000001` or `"1"` is rejected with `UNSUPPORTED_VERSION`) and a non-blank string `"id"` (echoed verbatim without trimming in both success and error responses). Each TCP connection owns at most one registered session bound during `HELLO`. All post-`HELLO` operations execute strictly against the connection's own bound `sessionId`; any request supplying a mismatched `sessionId` is rejected with `STALE_BINDING` without modifying another client's session. If a frame is unreadable/truncated or lacks a non-blank string `"id"`, the server closes that connection and releases its bound session in `finally`.

#### 1. `HELLO` (Register Display Name & Bind Connection Session)
**Request (`Client -> Server`):**
```json
{"v":1,"id":"r01","op":"HELLO","data":{"displayName":"Amal"}}
```
**Success Response (`Server -> Client`):**
```json
{"v":1,"id":"r01","ok":true,"data":{"sessionId":"s-demo","displayName":"Amal","ports":{"discoveryUdp":45400,"roomsTcp":45401,"chatNioTcp":45402,"filesTcp":45403,"notesTlsTcp":45404}}}
```

#### 2. `LIST_ROOMS` (Retrieve Configured Room Catalogue)
**Request (`Client -> Server`):**
```json
{"v":1,"id":"r02","op":"LIST_ROOMS","data":{}}
```
**Success Response (`Server -> Client`):**
```json
{"v":1,"id":"r02","ok":true,"data":{"rooms":[{"id":"netprog","name":"Network Programming"},{"id":"revision","name":"Exam Revision"},{"id":"workshop","name":"Project Workshop"}]}}
```

#### 3. `JOIN` (Join or Switch Active Room)
**Request (`Client -> Server`):**
```json
{"v":1,"id":"r17","op":"JOIN","data":{"roomId":"netprog"}}
```
**Success Response (`Server -> Client`):**
```json
{"v":1,"id":"r17","ok":true,"data":{"sessionId":"s-demo","roomId":"netprog","revision":2}}
```

#### 4. `LEAVE` (Release Active Room Binding While Keeping Session & Name)
**Request (`Client -> Server`):**
```json
{"v":1,"id":"r18","op":"LEAVE","data":{}}
```
**Success Response (`Server -> Client`):**
```json
{"v":1,"id":"r18","ok":true,"data":{"sessionId":"s-demo","leftRoomId":"netprog"}}
```
*(If the session was already outside all rooms, `"leftRoomId"` is `null`.)*

#### 5. `PING` (Connection Liveness Check & Inactivity Expiry)
**Request (`Client -> Server`):**
```json
{"v":1,"id":"r19","op":"PING","data":{}}
```
**Success Response (`Server -> Client`):**
```json
{"v":1,"id":"r19","ok":true,"data":{"sessionId":"s-demo","pong":true}}
```
- **Automatic Client Heartbeats (`RoomClient`):** After `HELLO` succeeds, `RoomClient` schedules periodic `PING` frames every `timeouts.controlPingIntervalMs` (`5,000 ms` default), serialized through the connection's request-response lock so heartbeats and user actions (`LIST_ROOMS`, `JOIN`, `LEAVE`, `QUIT`) never interleave or consume each other's responses.
- **Server-Side Inactivity Expiry (`RoomControlServer`):** After `HELLO` succeeds, `RoomControlServer` tracks the connection on a monotonic clock (`System.nanoTime`) and refreshes the lease only when a complete, valid control frame (`HELLO`, `LIST_ROOMS`, `JOIN`, `LEAVE`, `PING`, `QUIT`) arrives. Partial frame bytes do not renew the lease. If a registered connection remains silent for `timeouts.controlSessionExpiryMs` (`20,000 ms` default, swept every `<= 200 ms`), the server atomically marks it expired, closes its TCP socket, releases its display name, and invalidates its active `RoomBinding`.
- **Client Endpoint Handoff (`RoomClient` <-> `M2` Discovery):** Until `M2`'s shared `Endpoint` model is added, `RoomClient.connect(InetSocketAddress, String)` and `RoomClient.connect(String, int, String)` accept a standard `java.net.InetSocketAddress` or `(host, controlPort)` pair and expose `sessionInfo()`, `advertisedPorts()`, and `currentBinding()`.

#### 6. `QUIT` (Release Session & Close Connection Cleanly)
**Request (`Client -> Server`):**
```json
{"v":1,"id":"r20","op":"QUIT","data":{}}
```
**Success Response (`Server -> Client`):**
```json
{"v":1,"id":"r20","ok":true,"data":{"closed":true}}
```

#### Error Response Envelope (`ok = false`)
When an operation fails validation, the server echoes the request `"id"` with `"ok": false` and a stable error code:
```json
{"v":1,"id":"r17","ok":false,"error":{"code":"NAME_IN_USE","message":"Display name 'Amal' is already in use"}}
```

Standard error codes across features (SRS Sections 5 & 6.3–6.4):
- `NAME_IN_USE` — Display name is already taken by an active session (locale-independent code-point case-insensitive comparison via `Character.toLowerCase(Character.toUpperCase(cp))`, matching `String.equalsIgnoreCase`).
- `INVALID_NAME` — Display name is missing, empty, or outside `2–24` letters/digits/spaces (`<= 48` UTF-8 bytes after trim).
- `UNKNOWN_ROOM` — `roomId` is missing or not one of the configured rooms (`netprog`, `revision`, `workshop`).
- `STALE_BINDING` — `(sessionId, roomId, revision)` is no longer current, session is closed, or a request supplied a `sessionId` that does not match the connection's bound session.
- `NOT_REGISTERED` — `LIST_ROOMS`, `JOIN`, `LEAVE`, or `PING` was sent before completing `HELLO` on the connection.
- `ALREADY_REGISTERED` — A second `HELLO` was sent on a connection that already owns a registered session.
- `UNSUPPORTED_OP` — Request `"op"` is not one of the supported operations.
- `UNSUPPORTED_VERSION` — Request `"v"` is missing or not `1`.
- `BAD_REQUEST` — Request `"op"` is blank or `"data"` is not a JSON object.
- `TOO_LARGE` — Frame (`> 16,384` bytes), chat/note text (`> 2,048` UTF-8 bytes), or file upload (`> 5,242,880` bytes) exceeds limits.
- `INVALID_FILE` — Disallowed extension (only `.pdf` and `.txt` allowed), path separator/traversal in basename,basename `> 100` UTF-8 bytes, empty file, truncated stream, or SHA-256 digest mismatch.
- `ROOM_FILE_LIMIT` — Room already holds the maximum `25` completed files.
- `BUSY` — File transfer worker pool (`4` active workers + `8` queued tasks) is full.
- `FILE_NOT_FOUND` — (`M3`) `FILE_GET` names a `fileId` that is unknown, is not a well-formed server file ID, or belongs to a different room than the request's binding. All three cases return the identical response, so another room's files are never revealed. Do not retry; refresh the file list. See §3.4.
- `STORAGE_ERROR` — (`M3`) The host failed to stage, publish or read file data, for example because the disk is full or an I/O or atomic-move error occurred. A failed upload is never published. The client may retry later. See §3.4.
- `INBOX_FULL` — Host private-note inbox for the room has reached `100` notes.
- `NOT_SUBSCRIBED` — `CHAT_SEND` was sent on a chat channel before completing `SUBSCRIBE`.
- `BAD_REQUEST` — Missing/malformed fields, blank `"op"`, non-object `"data"`, or empty/NUL-containing chat message.
- `UNSUPPORTED_OP` / `UNSUPPORTED_VERSION` — Unknown `"op"` or `"v" != 1`.

#### Consumer API Handoff (`MembershipView` & `RoomSessionRegistry`)

- **Shared models (`lk.studylink.shared.model`):**
  - `SessionInfo(String sessionId, String displayName)`
  - `RoomBinding(String sessionId, String roomId, long revision)`
  - `MembershipView` (`isCurrent`, `executeIfCurrent`, `runIfCurrent`, `addInvalidationListener`, `removeInvalidationListener`)
  - `BindingInvalidationListener` (`void onBindingInvalidated(RoomBinding invalidatedBinding)`)
- **Server registry (`lk.studylink.server.rooms.RoomSessionRegistry implements MembershipView`):**
  - `listRooms()`, `registerSession(String)`, `joinRoom(String, String)`, `leaveRoom(String)`, `closeSession(String)`, `findSession(String)`, `currentBinding(String)`, `listRoomMembers(String)`

**Consumer Usage Examples:**
- **`M2` (UDP Presence) & `M4` (TLS Private Notes) — Read-only binding check:**
  ```java
  if (!membershipView.isCurrent(requestBinding)) {
      // Reject with STALE_BINDING
  }
  ```
- **`M3` (Concurrent File Transfers) — Atomic final publication guard:**
  ```java
  // 1. Check membership before streaming; stream bytes to temp staging file & verify SHA-256 outside the guard.
  // 2. Atomically re-verify binding and publish the verified bundle under the membership-change guard:
  Optional<String> committedFileId = membershipView.executeIfCurrent(uploadBinding, () ->
          roomCatalogue.commitVerifiedBundle(uploadBinding.roomId(), stagedBundlePath, sha256Hex)
  );
  if (committedFileId.isEmpty()) {
      Files.deleteIfExists(stagedBundlePath); // Stale binding: discard staged file
  }
  ```
- **`M5` (Java NIO Live Chat) — Lock-free exact old-binding invalidation notification:**
  ```java
  // Registered once at startup; invoked outside the registry lock after state change is committed:
  membershipView.addInvalidationListener(invalidatedBinding -> {
      pendingInvalidations.add(invalidatedBinding);
      selector.wakeup(); // Selector thread removes only the subscription matching invalidatedBinding (including revision)
  });
  ```

### 3.3 UDP Datagrams (Port `45400` — M2 Discovery & Presence)

Implemented by `lk.studylink.server.discovery.DiscoveryServer`, `lk.studylink.server.discovery.PresenceRegistry`, `lk.studylink.client.discovery.DiscoveryClient`, `lk.studylink.client.discovery.PresenceClient`, and `lk.studylink.shared.protocol.DiscoveryProtocol`.

- Each UDP packet carries **one** UTF-8 JSON object without a 4-byte length prefix.
- Datagrams exceeding `1,200` bytes (`ProtocolConstants.MAX_UDP_PAYLOAD_BYTES`, SRS Q06), invalid UTF-8, malformed JSON, or carrying an unknown protocol version `"v"` (`!= 1`) are silently ignored.
- **Discovery (`DISCOVER` -> `OFFER`):**
  - Client broadcasts `DISCOVER`: `{"v":1,"op":"DISCOVER","nonce":"<uuid>"}`
  - Server replies via unicast `OFFER`: `{"v":1,"op":"OFFER","nonce":"<uuid>","serverId":"studylink-local","controlPort":45401}`
  - Client derives the host IP address from the responding datagram sender address, matches `"nonce"` and `"v"`, and deduplicates offers by `serverId` within `timeouts.discoveryMs` (`3,000 ms`, retrying once at midpoint).
- **Presence (`HEARTBEAT` -> `ROSTER`):**
  - Joined client sends unicast `HEARTBEAT` every `timeouts.heartbeatIntervalMs` (`3,000 ms`):
    `{"v":1,"op":"HEARTBEAT","seq":7,"binding":{"sessionId":"s-demo","roomId":"netprog","revision":2}}`
  - Server validates `binding` against `MembershipView.isCurrent(binding)`, ignores out-of-order `seq <= lastSeq`, updates a `10,000 ms` (`timeouts.presenceExpiryMs`) monotonic lease, and replies via unicast `ROSTER`:
    `{"v":1,"op":"ROSTER","seq":7,"roomId":"netprog","revision":2,"members":[{"name":"Amal"}]}`
  - Client ignores `ROSTER` replies with mismatched `roomId`/`revision` or `seq <= lastAppliedSeq`. Silent members are hidden within `12,000 ms`, and UDP loss affects only the presence indicator (`Presence unavailable`) without closing the TCP session.
- **Security / Authentication Note:** Discovery and presence UDP datagrams are unauthenticated. The `nonce` in `DISCOVER`/`OFFER` only correlates a reply to its request and rejects stale or unsolicited replies; it does **not** prove server identity. On the supervised classroom LAN this is accepted, while server identity verification for confidential private notes is handled by M4's TLS 1.3 certificate and SAN validation (`45404`).

### 3.4 File Transfer Stream Handshake (Port `45403` — M3 Files)

**Contract status:** frozen for M3 implementation (stage S01, 2026-12-02). Source requirements: SRS §5.3, §6.1 (F08–F10), §6.3 and §6.4. In this section, **MUST**, **MUST NOT**, **SHOULD** and **MAY** are normative.

#### 3.4.1 Connection model and framing

- **One operation per connection.** The client opens a new TCP connection to `port.files` (default `45403`, advertised as `ports.filesTcp` in the `HELLO` response) for every `FILE_LIST`, `FILE_PUT` or `FILE_GET`. It sends exactly one request frame. The server closes the connection after the operation ends: after its final response frame, after the `FILE_GET` payload, or on any error. Clients MUST NOT send a second request on the same connection.
- **JSON frames.** Every JSON message uses the §3.1 framing: a 4-byte unsigned big-endian length `L` (`1..16,384`), followed by `L` bytes of a UTF-8 JSON object. Both endpoints use `FrameCodec.writeFrame` and `FrameCodec.readFrame`. `readFrame` never reads past the end of a frame, so raw file bytes that follow a frame stay unread on the stream.
- **Raw file bytes.** File content is sent as raw, unframed binary. It is never JSON, Base64, or chunked. Exactly `size` bytes are sent, where `size` is the value declared in the message just before. No length prefix or JSON frame appears inside a payload. There are exactly two byte-stream boundaries:
  - **Upload (`FILE_PUT`):** the client sends raw bytes **only after** it has received and parsed a `READY` response. The first byte after that response frame is byte `0` of the file. After byte `size - 1`, the next item on the server→client direction is the final JSON response frame.
  - **Download (`FILE_GET`):** the server sends raw bytes **immediately after** the `SENDING` response frame. The first byte after that frame is byte `0` of the file. After byte `size - 1`, the server closes the connection. No further frame follows.
- **Worker pool.** Accepted connections are served by a `ThreadPoolExecutor` with `limits.fileWorkerThreads` workers (`4`) and a bounded queue of `limits.fileQueueCapacity` (`8`). A connection that is accepted while both are full receives `BUSY` (§3.4.2, §3.4.8).

#### 3.4.2 Common envelopes

**Request (client → server):**
```json
{"v":1,"id":"u1","op":"FILE_PUT","data":{ ... }}
```

| Field | JSON type | Rule |
| :--- | :--- | :--- |
| `v` | number | MUST be exactly `1`. Otherwise the reply is `UNSUPPORTED_VERSION`. |
| `id` | string | MUST be non-blank. Clients SHOULD generate IDs without leading or trailing whitespace (for example `l1`, `u7`, `g3`), so the echoed `id` is byte-identical. |
| `op` | string | One of `FILE_LIST`, `FILE_PUT`, `FILE_GET`. A blank or non-string `op` gives `BAD_REQUEST`. Any other value gives `UNSUPPORTED_OP`. |
| `data` | object | Required. A missing, `null` or non-object `data` gives `BAD_REQUEST`. |

**Success response (server → client):**
```json
{"v":1,"id":"u1","ok":true,"data":{ ... }}
```

**Error response (server → client):**
```json
{"v":1,"id":"u1","ok":false,"error":{"code":"STALE_BINDING","message":"Room binding is no longer current"}}
```
- `error.code` is one of the stable codes in §3.4.8. Clients MUST branch on `code` only. `error.message` is human-readable text whose wording may change.

**Request ID rules:**
- Every response echoes the request's `id`.
- If the first frame cannot be read (truncated frame, bad length, invalid UTF-8 or JSON, non-object root) or has no non-blank string `id`, the server **closes the connection without a response**. This follows the existing `RoomControlServer` (§3.2) and `ChatServer` behaviour.
- **Only exception, `BUSY`:** when the pool rejects a connection, the server may be unable to read the request in time. In that case it replies with `"id":null`:
  ```json
  {"v":1,"id":null,"ok":false,"error":{"code":"BUSY","message":"File transfer service is busy (4 active, 8 queued); retry shortly"}}
  ```
  If the server did read the request, it echoes the `id` instead. Clients MUST accept a `BUSY` response whose `id` is either their own request ID or `null`. `FrameCodec` preserves the explicit JSON `null`.

**Check order.** The server checks the envelope in this order and stops at the first failure:
1. Readable frame with a valid `id`. If this fails, the server closes without a response.
2. `v` → `UNSUPPORTED_VERSION`.
3. `op` is a non-blank string → `BAD_REQUEST`.
4. `data` is an object → `BAD_REQUEST`.
5. Known `op` → `UNSUPPORTED_OP`.

This is the same order `ChatServer` uses.

**Forward compatibility.** Clients MUST ignore unknown fields in any response `data` object and in file records. Servers MUST ignore unknown request fields, but no extra field can override the binding (§3.4.3).

**Telling success from failure.** A client reads exactly one frame and checks `ok`:
- `ok:false`: the operation failed. No raw bytes follow, and the server closes the connection.
- `ok:true`: the client reads `data`. For `FILE_PUT` and `FILE_GET` it MUST then check `data.status` (`READY`, `COMMITTED` or `SENDING`). An unexpected status is a protocol error, and the client closes the connection.

#### 3.4.3 Room binding inside `data`

Every file request carries the student's current `RoomBinding` as three fields directly inside `data`. This is the same layout as the M5 `SUBSCRIBE` request (`ChatProtocol.buildSubscribeRequest`).

| Field | JSON type | Rule |
| :--- | :--- | :--- |
| `sessionId` | string | Non-blank. The value from `HELLO` / `JOIN`. |
| `roomId` | string | Non-blank. The value from `JOIN`. |
| `revision` | number | An integral value `>= 1` from `JOIN`. Non-integral, non-numeric or `< 1` values are malformed. |

- **Malformed binding → `BAD_REQUEST`.** This covers a missing field, a wrong JSON type, a blank string, a non-integral `revision`, or `revision < 1`.
- **Valid but stale binding → `STALE_BINDING`.** The server builds `RoomBinding(sessionId, roomId, revision)`, which trims surrounding whitespace, and checks `MembershipView.isCurrent(binding)`. The check fails when the session has closed or expired, when the student has left, switched or re-joined (any newer revision), or when the server has restarted (all earlier sessions are gone). Clients SHOULD send the values exactly as `JOIN` returned them.
- **The binding alone decides the room.** The target room is always `data.roomId` from the binding. Requests contain no other room identifier. A client MUST NOT send a room that differs from its current binding, and the server never reads a room from any other field.
- `STALE_BINDING` is final for that binding. The client MUST obtain a current binding (re-join) before it retries.

Example error:
```json
{"v":1,"id":"l1","ok":false,"error":{"code":"BAD_REQUEST","message":"Binding requires non-blank sessionId, roomId, and integral revision >= 1"}}
```

#### 3.4.4 File record and validation rules

Responses describe a committed file with this **file record**. Digest and ID values in all §3.4 examples are illustrative and do not correspond to the example sizes:
```json
{"fileId":"f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f","name":"revision.pdf","size":48213,"sha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08","uploadedAtEpochMs":1764590000000}
```

| Field | JSON type | Rule |
| :--- | :--- | :--- |
| `fileId` | string | A server-generated ID: `"f-"` followed by a lowercase random UUID. Strict pattern: `^f-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`. It is unique per committed upload, so uploads with the same `name` get different `fileId`s. |
| `name` | string | The display file name, exactly as submitted in `FILE_PUT`. The server preserves it and never trims or rewrites it. |
| `size` | number | An integral byte count, `1..limits.maxFileSizeBytes`. |
| `sha256` | string | The SHA-256 of the content: exactly 64 **lowercase** hexadecimal characters. |
| `uploadedAtEpochMs` | number | An integral server wall-clock time (ms since the Unix epoch) of publication. It is an additive field used for ordering. |

The room is implied by the binding and is not repeated in each record.

**Display name rules (`FILE_PUT.name`).** A name that violates any of these rules gives `INVALID_FILE`. A missing or non-string `name` gives `BAD_REQUEST`.
1. It is not blank, and its UTF-8 encoding is at most **100 bytes**.
2. It ends with `.pdf` or `.txt`, compared case-insensitively (`Notes.PDF` is accepted). At least one character precedes the extension, so `.pdf` alone is rejected.
3. It contains no `/`, no `\`, no NUL (`U+0000`), and no ISO control characters (`U+0000`–`U+001F`, `U+007F`–`U+009F`).
4. It is not `.` or `..` and contains no path components. It is a single basename.
5. It is well-formed Unicode (no unpaired surrogate code units).

The name is display metadata only. The server never uses it to build a path; storage paths come only from server-generated IDs. Clients that propose `name` as a local save name MUST sanitize it for the local filesystem.

**Size rules (`FILE_PUT.size`).**
- It is an integral JSON number. A missing, non-numeric or non-integral `size` gives `BAD_REQUEST`.
- `size <= 0` gives `INVALID_FILE` (empty file).
- `size > limits.maxFileSizeBytes` gives `TOO_LARGE`. The SRS value and shipped default is `5,242,880` bytes (5 MiB): exactly `5,242,880` is accepted and `5,242,881` is rejected.

**Digest rules.**
- In requests, `sha256` is exactly 64 hexadecimal characters; either case is accepted.
- A missing, non-string, wrong-length or non-hex value gives `BAD_REQUEST`.
- The server compares and stores the digest in lowercase, and always returns lowercase.

**`fileId` rules (`FILE_GET.fileId`).**
- A missing or non-string value gives `BAD_REQUEST`.
- A string that does not match the strict pattern gives `FILE_NOT_FOUND`: it is treated as an unknown ID.

**Room limit.** A room holds at most `limits.maxFilesPerRoom` (`25`) completed files. There is no delete operation in protocol v1.

#### 3.4.5 `FILE_LIST`

**Request:**
```json
{"v":1,"id":"l1","op":"FILE_LIST","data":{"sessionId":"s-demo","roomId":"revision","revision":3}}
```

**Success response.** It contains only **completed (committed)** files of the binding's room, sorted by ascending `uploadedAtEpochMs` and then by `fileId`:
```json
{"v":1,"id":"l1","ok":true,"data":{"roomId":"revision","files":[{"fileId":"f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f","name":"revision.pdf","size":48213,"sha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08","uploadedAtEpochMs":1764590000000},{"fileId":"f-0c1d2e3f-4a5b-4c6d-8e7f-9a0b1c2d3e4f","name":"revision.pdf","size":1024,"sha256":"2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae","uploadedAtEpochMs":1764590060000}]}}
```

**Empty room:**
```json
{"v":1,"id":"l1","ok":true,"data":{"roomId":"revision","files":[]}}
```

- `data.roomId` echoes the binding's room. `data.files` is always an array, never absent or `null`. Uploads that are staging or failed never appear.
- Errors: `BAD_REQUEST`, `UNSUPPORTED_VERSION`, `UNSUPPORTED_OP`, `STALE_BINDING`, `BUSY`.
- After sending the response, the server closes the connection.

#### 3.4.6 `FILE_PUT` (upload)

**Exchange:**
```text
Client                                              Server
  | -- frame: FILE_PUT {binding, name, size, sha256} -> |  1. validate envelope, binding syntax, name, size, digest,
  |                                                      |     binding currency, room limit
  | <- frame: ok:true  data.status="READY"  ----------- |  2. (or ok:false error frame, then close)
  | -- exactly `size` RAW BYTES ---------------------- > |  3. streamed to private staging; SHA-256 computed while streaming
  |                                                      |  4. verify byte count and digest
  |                                                      |  5. re-check binding under the membership guard; atomically publish
  | <- frame: ok:true  data.status="COMMITTED" + file - |  6. (or ok:false error frame); then close
```

**1. Metadata request:**
```json
{"v":1,"id":"u1","op":"FILE_PUT","data":{"sessionId":"s-demo","roomId":"revision","revision":3,"name":"revision.pdf","size":48213,"sha256":"9F86D081884C7D659A2FEAA0C55AD015A3BF4F1B2B0B822CD15D6C15B0F00A08"}}
```

**2. Pre-transfer checks.** These run in order, and the first failure is returned as an error frame **instead of** `READY`, after which the server closes the connection:
1. Envelope checks (§3.4.2).
2. Field syntax: binding (§3.4.3), `name` and `size` types, digest format → `BAD_REQUEST`.
3. Name rules → `INVALID_FILE`.
4. Size rules → `INVALID_FILE` (empty) or `TOO_LARGE`.
5. `MembershipView.isCurrent(binding)` → `STALE_BINDING`.
6. The room already holds `limits.maxFilesPerRoom` completed files → `ROOM_FILE_LIMIT`.

If all checks pass, the server replies:
```json
{"v":1,"id":"u1","ok":true,"data":{"status":"READY"}}
```

The client MUST NOT send any file byte before it has received `READY`. A rejected upload therefore never transfers file data.

**3. Raw payload.** The client then sends exactly `size` raw bytes and waits for the final frame. It MAY call `shutdownOutput()` after the last byte. It MUST NOT send anything beyond `size` bytes: extra bytes are a protocol violation, and the server never reads them. The server writes the bytes to private staging storage on the host and never keeps the whole file in memory.

**4–6. Commit.**
- After exactly `size` bytes have arrived, the server verifies the byte count and the SHA-256 digest.
- It then re-checks the binding **under the same membership-change guard** used by `JOIN`/`LEAVE`/close (`MembershipView.executeIfCurrent`).
- It re-checks the room limit and atomically publishes the complete file. Only then does it reply:
```json
{"v":1,"id":"u1","ok":true,"data":{"status":"COMMITTED","file":{"fileId":"f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f","name":"revision.pdf","size":48213,"sha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08","uploadedAtEpochMs":1764590000000}}}
```

A `COMMITTED` response guarantees that the file is published and will appear in `FILE_LIST` for that room, including after a server restart.

**Outcomes after `READY`.** In every failure case nothing is published, the staged data is deleted, and the existing catalogue stays unchanged and usable:

| Situation | Server behaviour | Client sees |
| :--- | :--- | :--- |
| Connection closes before all `size` bytes arrive | Discard staging. Best-effort `INVALID_FILE` (`"Upload truncated after N of M bytes"`); the peer is usually gone. | Write failure or EOF. **Uncertain outcome:** see below. |
| No payload byte received for the server's inactivity timeout (stalled transfer) | Best-effort `INVALID_FILE` with a message such as `"Upload truncated or stalled after N of M bytes"`, then close. | `INVALID_FILE` |
| All bytes received but SHA-256 differs from the declared digest | `INVALID_FILE` (`"SHA-256 mismatch"`) | `INVALID_FILE` |
| Binding no longer current at the commit re-check | `STALE_BINDING` | `STALE_BINDING` |
| Room filled by concurrent uploads while streaming | `ROOM_FILE_LIMIT` | `ROOM_FILE_LIMIT` |
| Disk full, I/O error, or failed atomic publication while staging or committing | `STORAGE_ERROR`. It may be sent before the client has finished sending, then the server closes. | `STORAGE_ERROR`, or a write failure followed by that frame |
| Binding invalidated by a room switch, leave or session close **during** streaming | The server MAY abort at once by closing the connection without a final frame (cancelling old transfers, SRS §6.4). | EOF or reset. **Uncertain outcome.** |
| Server shutdown during the transfer | Connection closed. Staged data is discarded now or at the next startup. | EOF or reset. **Uncertain outcome.** |

**Client handling rules:**
- If a write fails, the client SHOULD still try to read one final frame with a short timeout, because the server may have sent an error.
- If no final frame arrives after `READY`, the outcome is **uncertain**. A `COMMITTED` reply can be lost after a successful commit. The client MUST report the transfer as interrupted and MUST refresh `FILE_LIST` before retrying (SRS §6.4). It MUST NOT treat the upload as successful.

#### 3.4.7 `FILE_GET` (download)

**Request:**
```json
{"v":1,"id":"g1","op":"FILE_GET","data":{"sessionId":"s-demo","roomId":"revision","revision":3,"fileId":"f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f"}}
```

**Server checks** run in order and stop at the first failure:
1. Envelope checks.
2. Binding syntax and `fileId` type → `BAD_REQUEST`.
3. Binding currency → `STALE_BINDING`.
4. The file exists **in the binding's room** → `FILE_NOT_FOUND`. An unknown ID, a pattern-mismatched ID and an ID that belongs to **another room** all get the identical `FILE_NOT_FOUND` response, so the existence of another room's file is never revealed:
   ```json
   {"v":1,"id":"g1","ok":false,"error":{"code":"FILE_NOT_FOUND","message":"No such file in this room"}}
   ```
5. The committed content can be opened for reading → `STORAGE_ERROR`.

**Success header, followed by the payload:**
```json
{"v":1,"id":"g1","ok":true,"data":{"status":"SENDING","file":{"fileId":"f-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f","name":"revision.pdf","size":48213,"sha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08","uploadedAtEpochMs":1764590000000}}}
```

Immediately after this frame the server sends exactly `file.size` raw bytes and then closes the connection. Once `SENDING` has been sent, the server cannot send an error frame. If it fails part-way, or aborts because the binding was invalidated, it closes the connection early.

**Client verification (SRS F08, Q04):**
- The client writes the incoming bytes to a temporary file, not the final target.
- It reads exactly `file.size` bytes. EOF before that is a failed download.
- It computes the SHA-256 while reading and compares it with `file.sha256`.
- Only if both the byte count and the digest match may it move the temporary file into place and report success.
- On any mismatch, EOF, timeout or cancellation, it deletes the temporary file and reports failure.

Errors: `BAD_REQUEST`, `UNSUPPORTED_VERSION`, `UNSUPPORTED_OP`, `STALE_BINDING`, `FILE_NOT_FOUND`, `STORAGE_ERROR`, `BUSY`.

#### 3.4.8 Error codes used on port `45403`

| Code | Returned when | Client may retry? |
| :--- | :--- | :--- |
| `BAD_REQUEST` | Malformed request: blank `op`, missing or non-object `data`, malformed binding, missing or wrong-typed `name`/`size`/`sha256`/`fileId`, or a digest that is not 64 hex characters. | No. This is a client bug. |
| `UNSUPPORTED_VERSION` | `v` is missing or not exactly `1`. | No. |
| `UNSUPPORTED_OP` | `op` is not `FILE_LIST`, `FILE_PUT` or `FILE_GET`. | No. |
| `STALE_BINDING` | The binding is not current, either before the transfer or at the upload commit re-check. | Only after obtaining a current binding (re-join). |
| `TOO_LARGE` | Declared `size` > `limits.maxFileSizeBytes` (5 MiB). Returned before `READY`. | No, not with the same file. |
| `INVALID_FILE` | Invalid display name or extension, an empty file (`size <= 0`), a truncated or stalled payload, or a SHA-256 mismatch. | Name and empty-file errors: no. Truncated, stalled or mismatched payloads: yes, after refreshing `FILE_LIST`. |
| `ROOM_FILE_LIMIT` | The room already has `limits.maxFilesPerRoom` (25) completed files, either before `READY` or at commit. | No. There is no delete operation in v1. |
| `BUSY` | The worker pool (4 active + 8 queued) is full. `id` is the echoed request ID or `null`. No file byte has been accepted. | Yes, after a short back-off, on a new connection. |
| `FILE_NOT_FOUND` | **New (M3).** `FILE_GET` names an unknown or malformed `fileId`, or one from another room. All three cases return the same response. | No. Refresh `FILE_LIST`. |
| `STORAGE_ERROR` | **New (M3).** A host disk or I/O failure while staging, publishing or reading. An upload that fails this way is never published. | Yes, later. The host operator should check disk space. |

A connection that closes **without** any response frame (an unreadable request, no valid `id`, an extreme overload, an abort on binding invalidation, or a server shutdown) is reported by the client as *interrupted / server unavailable*. For an upload after `READY`, the client follows the uncertain-outcome rule in §3.4.6.

#### 3.4.9 Timeouts

- **Server inactivity timeout.** The server applies a per-read inactivity timeout (`SO_TIMEOUT`; implementation default `15 s`, not configurable in v1) while it waits for the request frame and while it receives upload bytes. If it expires before a complete request frame has arrived, the server closes the connection without a response (there is no `id` to echo). If it expires during an upload payload, the upload is discarded with a best-effort `INVALID_FILE` (stalled). This is an inactivity limit, not a limit on the total transfer time. A slow but progressing transfer is allowed.
- **Stalled downloads.** The server MAY close a download whose peer stops reading for longer than the same inactivity period. This frees the worker.
- **Client timeouts** (recommended values; not part of the wire contract):
  - Connect timeout: about `3 s`, matching `RoomClient`.
  - Waiting for the **first** response frame: generous, at least `60 s`, because a connection can wait in the pool queue before a worker reads it.
  - Per-read inactivity during payload transfer and while waiting for `COMMITTED`: at least `30 s`.
  - On a client timeout the transfer has failed. For an upload after `READY`, apply the uncertain-outcome rule.

#### 3.4.10 Server storage (not part of the wire contract)

- The on-disk layout under `data.dir` (staging area, committed per-room bundles, metadata files) is a server implementation detail owned by M3. Clients never see host paths.
- **Guarantees visible to clients:**
  - Only verified, atomically published files are listed.
  - Published files survive a server restart (F14).
  - Incomplete uploads are discarded at startup.
  - Storage paths are derived only from server-generated IDs and configured room IDs.

### 3.5 Private Notes over TLS 1.3 (Port `45404` — M4 Notes)

**Contract status:** specified and implemented by M4 (2026-12-02; server `lk.studylink.server.notes`, client `lk.studylink.client.notes`); main reviewer M2. Source requirements: SRS §5.4, §6.1 (F11, F12, F14), §6.2 (Q05), §6.3 and §6.4. In this section, **MUST**, **MUST NOT**, **SHOULD** and **MAY** are normative. Shared implementation: `lk.studylink.shared.protocol.NoteProtocol`, `NoteProtocolException` and `lk.studylink.shared.model.NoteReceipt`.

#### 3.5.1 Transport security (TLS 1.3)

- **TLS 1.3 only.** Both endpoints use JSSE (`SSLContext`, `SSLServerSocket`, `SSLSocket`) and enable only the `TLSv1.3` protocol (`tls.protocol`; `ConfigLoader` rejects any other value). A peer that cannot negotiate TLS 1.3 fails the handshake. There is **no plaintext fallback** and no plaintext listener on this port.
- **Server identity.** The server loads its private key and certificate from the PKCS12 keystore `tls.serverStore` (default `local/host.p12`). The password comes from the environment variable `STUDYLINK_KEYSTORE_PASSWORD`. The demo certificate is self-signed.
- **Client trust.** The client trusts **only** the PKCS12 truststore `tls.clientTrustStore` (default `local/host-trust.p12`; password from `STUDYLINK_TRUSTSTORE_PASSWORD`). It MUST NOT use the JVM default truststore (`cacerts`) or `SSLContext.getDefault()`, and MUST NOT install a trust manager or hostname verifier that skips validation.
- **Endpoint identity.** Before the handshake the client sets `SSLParameters.setEndpointIdentificationAlgorithm("HTTPS")` and creates the `SSLSocket` for the **exact host string it used for the room-control connection** (`RoomClient.remoteEndpoint().getHostString()`: the discovered IPv4 literal, or the hostname or IP the student typed). The server certificate's Subject Alternative Name (SAN) MUST contain that DNS name or IP address.
- **Verify before send.** The client completes the handshake (`startHandshake()`) before it writes any application byte. If the chain is not trusted, the identity does not match, the truststore is missing or unreadable, or the handshake fails for any other reason, the submission fails, no note byte is sent, and the client keeps the text for correction or retry (SRS §5.4, F11, Q05).
- **Certificate naming rule (handoff to M2).** The host certificate's SAN MUST list every IPv4 address students may reach the host on (discovery yields the IP literal of the host's reply datagram), every hostname students may type, and `IP:127.0.0.1` plus `DNS:localhost` for same-machine tests. If the host's IP changes, the certificate and the distributed `host-trust.p12` MUST be regenerated. The M4 setup script `tools/prepare-demo-tls.ps1` (see `tools/README.md`) creates both stores (`server/local/host.p12` and `client/local/host-trust.p12`, which `tls.serverStore` and `tls.clientTrustStore` must then name) and prints the certificate's SHA-256 fingerprint for comparison with the host.
- **Port.** `port.notes` (default `45404`), advertised as `ports.notesTlsTcp` in the `HELLO` response (§3.2). If the host's TLS material is missing or invalid at startup, the notes service does not start (the port refuses connections) while the other services keep running.

#### 3.5.2 Connection model and framing

- **One note per connection.** After the handshake the client sends exactly one `PRIVATE_NOTE` request frame and reads exactly one response frame. The server closes the connection after its response or on any error. Clients MUST NOT send a second request on the same connection.
- **Framing.** Both frames use the §3.1 framing inside the TLS stream (`FrameCodec.writeFrame` / `FrameCodec.readFrame`, `1..16,384` bytes).
- **No `BUSY`.** If the host cannot serve an accepted connection (worker pool full, shutdown, unreadable request), it closes the connection without a response. The client reports *host unavailable* and keeps the text, so the student can retry with the same `requestId` (§3.5.6).
- **Only one operation.** `PRIVATE_NOTE` is the only operation on this port. There is no remote operation to list or read the inbox: any other `op` gives `UNSUPPORTED_OP` (SRS T09, T12).

#### 3.5.3 `PRIVATE_NOTE` request

**Request (client → server):**
```json
{"v":1,"id":"q-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f","op":"PRIVATE_NOTE","data":{"sessionId":"s-demo","roomId":"netprog","revision":2,"requestId":"q-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f","text":"Could you explain question 3 again?"}}
```

| Field | JSON type | Rule |
| :--- | :--- | :--- |
| `v` | number | MUST be exactly `1` (`1` and `1.0` are accepted; `"1"` and `1.0000000000000001` are not). Otherwise `UNSUPPORTED_VERSION`. |
| `id` | string | Envelope correlation ID. MUST be non-blank and is echoed verbatim. Clients SHOULD use the same value as `data.requestId` (`NoteProtocol.buildPrivateNoteRequest` does). |
| `op` | string | `PRIVATE_NOTE`. A blank or non-string `op` gives `BAD_REQUEST`. Any other value gives `UNSUPPORTED_OP`. |
| `data` | object | Required. A missing, `null` or non-object `data` gives `BAD_REQUEST`. |
| `data.sessionId`, `data.roomId`, `data.revision` | string, string, number | The student's current `RoomBinding`, with exactly the rules of §3.4.3. Malformed → `BAD_REQUEST`. The note is always stored in the binding's room; no other room field exists. |
| `data.requestId` | string | Idempotency key chosen by the client: 1–64 characters matching `[A-Za-z0-9][A-Za-z0-9._:-]{0,63}`. Anything else gives `BAD_REQUEST`. `NoteProtocol.newRequestId()` returns `q-<random UUID>`. |
| `data.text` | string | The note body (§3.5.4). A missing or non-string `text` gives `BAD_REQUEST`. |

Unknown request fields are ignored.

**Check order.** The server stops at the first failure:
1. A readable frame with a non-blank string `id`. Otherwise the server closes the connection without a response.
2. `v` → `UNSUPPORTED_VERSION`.
3. `op` is a non-blank string → `BAD_REQUEST`.
4. `data` is an object → `BAD_REQUEST`.
5. `op` is `PRIVATE_NOTE` → `UNSUPPORTED_OP`.
6. Binding fields → `BAD_REQUEST`.
7. `requestId` → `BAD_REQUEST`.
8. `text`: missing, non-string or invalid content → `BAD_REQUEST`; too long → `TOO_LARGE`.
9. Current membership: `MembershipView.isCurrent(binding)` → `STALE_BINDING`.
10. In one `MembershipView.executeIfCurrent(binding, …)` action: return the existing receipt for `(sessionId, requestId)` if there is one; otherwise reject with `INBOX_FULL` if the room is full; otherwise insert the note. If the binding stopped being current in the meantime → `STALE_BINDING`.

Steps 1–8 are `NoteProtocol.parseRequest`. Steps 9–10 belong to the server.

#### 3.5.4 Note text rules

- **Size:** `1..limits.maxNoteTextBytes` (default `2,048`) **UTF-8 bytes**, measured on the encoded text, not in characters. For example, 682 Sinhala letters (3 bytes each) plus two ASCII letters is exactly 2,048 bytes; one more byte gives `TOO_LARGE`.
- **Not blank:** empty or whitespace-only text (`String.isBlank()`) gives `BAD_REQUEST`.
- **Control characters:** only tab (`U+0009`), line feed (`U+000A`) and carriage return (`U+000D`) are allowed. Any other ISO control character (`U+0000–U+001F`, `U+007F–U+009F`, including NUL and ESC) gives `BAD_REQUEST`. This is stricter than chat, so that a note cannot inject terminal escape sequences into the host console when the host reads it.
- **Unpaired UTF-16 surrogates** (possible through JSON `\uD800` escapes) give `BAD_REQUEST`.
- Content rules are checked before size, so invalid text gives `BAD_REQUEST` whatever its length.
- The text is stored verbatim, without trimming or normalisation.
- Clients apply the same rules before connecting (`NoteProtocol.validateNoteText`) and can show the byte count (`NoteProtocol.utf8ByteLength`).

#### 3.5.5 Receipt (success response)

```json
{"v":1,"id":"q-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f","ok":true,"data":{"noteId":"n-7f3a9c2e41b0","requestId":"q-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f","roomId":"netprog","acceptedAtEpochMs":1764590000000}}
```

| Field | JSON type | Rule |
| :--- | :--- | :--- |
| `noteId` | string | Server-generated: `n-` followed by 12 lowercase hexadecimal characters (48 random bits from `SecureRandom`). IDs are not sequential. Before inserting a note the server checks that the new ID is not already in the inbox and generates another one if it is, so note IDs are unique for the server's lifetime. |
| `requestId` | string | Echo of `data.requestId`. |
| `roomId` | string | Room of the binding the note was accepted for. |
| `acceptedAtEpochMs` | number | Host wall-clock time (ms since the Unix epoch) when the note entered the inbox. |

- The receipt **never contains the note text** (`NoteReceipt` has no text field).
- A `noteId` confirms delivery to the host's inbox. It does not mean the host has read the note.
- Clients MUST check that the envelope `id` and `data.requestId` match the request (`NoteProtocol.parseReceiptResponse`) and MUST ignore unknown `data` fields.
- **Old binding.** If the student left or switched rooms while a submission was in progress, the client discards the late receipt or error for the old binding before changing the UI (SRS §6.4).

#### 3.5.6 Idempotency, membership and the inbox limit

- **Key.** The server de-duplicates on `(sessionId, requestId)`. A client generates a new `requestId` for every new note and reuses it for every retry of that note (lost receipt, timeout, closed connection, *host unavailable*).
- **Membership first.** Every request, including a retry, must carry a binding that is current at steps 9 and 10 of §3.5.3. A retry after the student left, switched or re-joined a room, or after the session expired, gets `STALE_BINDING`, **even if the original attempt succeeded**. The duplicate lookup and the insert run together in one `executeIfCurrent` action, so a note is never committed for a room the student left while the request was processed. This keeps F12 (a retry from the same session and binding returns the original receipt) consistent with §6.4 (every service checks the current binding) and with the client rule above, under which a receipt for an old binding is discarded anyway. After `STALE_BINDING`, sending the note from the new room is a **new** note with a new `requestId`.
- **Duplicate.** If the key is already in the inbox, the server returns the **original receipt unchanged** (same `noteId`, `roomId` and `acceptedAtEpochMs`) and stores nothing. The retry's text is ignored, even if it differs.
- **Inbox limit.** At most `limits.maxInboxNotesPerRoom` (default `100`) notes per room. A **new** note for a full room gets `INBOX_FULL`. A duplicate still gets its original receipt. v1 has no delete operation.
- **Memory only.** The inbox and the duplicate index live only in host memory. A server restart clears both (F14). Sessions from before the restart are no longer current, so old retries get `STALE_BINDING`.

#### 3.5.7 Error codes used on port `45404`

| Code | Returned when | Client may retry? |
| :--- | :--- | :--- |
| `BAD_REQUEST` | Malformed request: blank `op`, missing or non-object `data`, malformed binding or `requestId`, missing or non-string `text`, blank text, a forbidden control character or an unpaired surrogate. | No. The student corrects the text, which is kept. |
| `UNSUPPORTED_VERSION` | `v` is missing or not exactly `1`. | No. |
| `UNSUPPORTED_OP` | `op` is not `PRIVATE_NOTE`, including any attempt to list or read the inbox. | No. |
| `TOO_LARGE` | The text is longer than `limits.maxNoteTextBytes` (2,048) UTF-8 bytes. | No, not with the same text. |
| `STALE_BINDING` | The binding is not current (step 9 or 10). | Only as a new note, with a new `requestId`, from a current binding. |
| `INBOX_FULL` | The binding's room already holds `limits.maxInboxNotesPerRoom` (100) notes. | No. The inbox is cleared only by a server restart. |

Error responses use the common envelope, echo the envelope `id`, and never contain the note text. Clients MUST branch on `error.code` only. Example:
```json
{"v":1,"id":"q-3f2a9c4e-8b1d-4c7a-9e2f-0a1b2c3d4e5f","ok":false,"error":{"code":"INBOX_FULL","message":"The host's private-note inbox for this room is full"}}
```
A TLS failure, or a connection that closes without a response, is a failed submission (*host identity not verified* or *host unavailable*). The client keeps the text.

#### 3.5.8 Timeouts

- **Server:** a per-read inactivity timeout (`SO_TIMEOUT`, implementation default `15 s`, as on `45403`) covers the TLS handshake and the request frame. On expiry the server closes the connection without a response.
- **Client** (recommended values, not part of the wire contract): connect timeout about `3 s` (as `RoomClient`); handshake and response timeout about `10 s`. A timeout is a failed submission: the text is kept, and a retry reuses the same `requestId`.

#### 3.5.9 Privacy and host inbox access (not part of the wire contract)

- Note bodies are **never** written to public room traffic (chat, presence, file list), durable files, test evidence or ordinary logs. Logs MAY contain metadata only: `noteId`, `requestId`, room, byte count and error code. Code MUST NOT log request frames (their `JsonObject.toString()` contains the text); `PrivateNoteRequest.toString()` hides the text.
- JSSE debug output (`-Djavax.net.debug`) MUST NOT be enabled for the demo or tests, because it prints decrypted application data.
- Only the operator at the host reads notes, from the local server console: `list` shows note IDs, rooms, times and sizes without bodies, and `read <noteId>` shows one body. The console has no network interface.

### 3.6 Live Room Chat over Java NIO (Port `45402` — M5 Chat)

Implemented by `lk.studylink.server.chat.ChatServer`, `lk.studylink.client.chat.ChatClient`, `lk.studylink.shared.protocol.ChatProtocol`, `lk.studylink.shared.protocol.NioFrameAccumulator`, and `lk.studylink.shared.model.ChatEvent` (full architecture details in [chat-nio.md](chat-nio.md)).

#### 1. `SUBSCRIBE` (Bind Chat Channel to Active `RoomBinding`)
**Request (`Client -> Server` on NIO TCP `45402`):**
```json
{"v":1,"id":"c-1","op":"SUBSCRIBE","data":{"sessionId":"s-demo","roomId":"netprog","revision":2}}
```
**Success Response (`Server -> Client`):**
```json
{"v":1,"id":"c-1","ok":true,"data":{"sessionId":"s-demo","roomId":"netprog","revision":2,"subscribed":true}}
```
*(If `MembershipView.isCurrent(binding)` is `false` or the session is closed, returns `ok: false` with `STALE_BINDING`.)*

#### 2. `CHAT_SEND` (Submit UTF-8 Chat Message `1..2,048` Bytes)
**Request (`Client -> Server` on NIO TCP `45402`):**
```json
{"v":1,"id":"c-2","op":"CHAT_SEND","data":{"text":"Lecture 07 covers Selector!"}}
```
- The server ignores any client-supplied room target and always broadcasts to the channel's verified server-side `RoomBinding.roomId()` after re-checking `MembershipView.isCurrent(binding)`. Any mismatched `sessionId`/`roomId`/`revision` in `data` is rejected with `STALE_BINDING`.
- Empty/blank messages or messages containing `\0` return `BAD_REQUEST`; messages exceeding `2,048` UTF-8 bytes return `TOO_LARGE`.

**Success ACK (`Server -> Sender`):**
```json
{"v":1,"id":"c-2","ok":true,"data":{"messageId":"m-1","roomId":"netprog","sentAtEpochMs":1732624800000,"displayTime":"18:10:00"}}
```

#### 3. `CHAT_EVENT` (Server-Pushed Broadcast to Current Room Subscribers)
**Unsolicited Event (`Server -> All Current Room Subscribers, Including Sender`):**
```json
{"v":1,"op":"CHAT_EVENT","data":{"messageId":"m-1","roomId":"netprog","senderSessionId":"s-demo","senderName":"Amal","text":"Lecture 07 covers Selector!","sentAtEpochMs":1732624800000,"displayTime":"18:10:00"}}
```
- Slow-client protection disconnects any peer whose pending outbound byte queue exceeds `65,536` bytes (`limits.maxSlowClientQueueBytes`).
- Messages are strictly transient in RAM with no permanent disk storage or history replay.

---

## 4. Limits and Timeouts Summary (SRS Sections 5 & 6.2–6.4)

| Parameter | SRS Value | Config Property |
| :--- | :--- | :--- |
| Stream frame payload range | `1 .. 16,384` bytes | `limits.maxFrameBytes` |
| Max UDP datagram payload | `1,200` bytes | `limits.maxUdpBytes` |
| Max chat or private note text | `2,048` UTF-8 bytes (2 KiB) | `limits.maxChatTextBytes`, `limits.maxNoteTextBytes` |
| Max PDF/TXT file upload size | `5,242,880` bytes (5 MiB) | `limits.maxFileSizeBytes` |
| File worker pool threads / queue | `4` threads / `8` waiting tasks | `limits.fileWorkerThreads`, `limits.fileQueueCapacity` |
| Slow-client NIO outbound queue cap | `65,536` bytes (64 KiB) | `limits.maxSlowClientQueueBytes` |
| Max completed files per room | `25` files | `limits.maxFilesPerRoom` |
| Max private notes per room in inbox | `100` notes | `limits.maxInboxNotesPerRoom` |
| Display name length | `2 .. 24` chars (`<= 48` UTF-8 bytes, case-insensitive) | Protocol rule (SRS 6.4) |
| Upload basename length | `<= 100` UTF-8 bytes, `.pdf` or `.txt` only | Protocol rule (SRS 6.4) |
| UDP discovery search window | `3,000 ms` (1 retry, then manual fallback) | `timeouts.discoveryMs` |
| Unicast presence heartbeat interval | `3,000 ms` | `timeouts.heartbeatIntervalMs` |
| Presence lease / hide threshold | `10,000 ms` lease / hide within `12,000 ms` | `timeouts.presenceExpiryMs`, `timeouts.presenceHideMs` |
| TCP control ping / inactivity expiry | `5,000 ms` ping / `20,000 ms` (+1 s tick) expiry | `timeouts.controlPingIntervalMs`, `timeouts.controlSessionExpiryMs` |
