# CLAUDE.md — StudyLink persistent context for Claude Code

> **Read this file and [AGENTS.md](AGENTS.md) at the start of every request in this repository, before making any change.**
> This session's user is **Member 3 (M3, Concurrent Room File Sharing)**. Default scope is the `files` feature.
> **Before every Member 3 implementation task, read [M3_IMPLEMENTATION_PLAN.md](M3_IMPLEMENTATION_PLAN.md) and follow its "Instructions for Every Future Claude Session" (§2).** These include absolute Git restrictions (no commit/stage/branch/stash/reset; read-only Git only), staying within the requested stage, the blocker-resolution procedure, and the mandatory end-of-task report.

## A. Project overview

StudyLink is a Java 21 classroom IPv4-LAN study tool. One **host server** (`studylink-server.jar`, `lk.studylink.server.ServerMain`) runs five network services; students run a **Swing desktop client** (`studylink-client.jar`, `lk.studylink.client.DesktopMain`). Students discover/enter the host, pick a display name, join one of three rooms (`netprog`, `revision`, `workshop`), then chat, share PDF/TXT files and send private notes to the host. There is **no web UI**: the client is a Swing window and the server speaks custom TCP/UDP/TLS protocols.

Authoritative spec, in priority order: `docs/report/StudyLink_Project_Report_and_SRS.pdf` (approved requirements; M3 = §5.3, F08–F10, F14, Q02–Q04, Q06, tests T07/T08/T10/T12) → `docs/architecture/protocol.md` (wire contracts) → `docs/testing/test-plan.md`. The README status table can lag behind the code; always verify against source.

Maven reactor (root `pom.xml`): `shared` (config loader, models, protocol codecs) ← `server` and `client`.

| Member | Feature | Port | Server package | Client package(s) |
|---|---|---|---|---|
| M1 | rooms: sessions, membership, framing codec | TCP 45401 | `server.rooms` | `client.rooms`, window shell (`StarterFrame`, `RoomLifecyclePanel`) |
| M2 | discovery + presence | UDP 45400 | `server.discovery` | `client.discovery`, `DiscoveryConnectionPanel`, `PresenceRosterPanel` |
| **M3** | **files** | **TCP 45403** | **`server.files`** | **`client.files`, Shared files tab in `client.ui`** |
| M4 | private notes | TLS 1.3 45404 | `server.notes` | `client.notes`, note dialog in `client.ui` |
| M5 | chat | NIO TCP 45402 | `server.chat` | `client.chat`, `ChatPanel` |

## B. Locked technology stack

Java 21 (`maven.compiler.release=21`, UTF-8) · Maven 3.9.11 via the checked-in wrapper (`.\mvnw.cmd` / `./mvnw`) · Swing + FlatLaf 3.6.1 (client only) · Gson 2.13.2 · JUnit Jupiter 5.13.4 (test scope).
Networking: JDK standard library only. **M3 uses** `java.net.ServerSocket/Socket`, `java.util.concurrent.ThreadPoolExecutor` (4 workers, queue capacity 8), `java.nio.file`, and `java.security.MessageDigest` (SHA-256).
**Never add** Spring/Spring Boot, Netty, Jetty, WebSocket, REST or HTTP frameworks, or any new dependency or POM change without explicit approval.

## C. Architecture and ownership boundaries

- `server` → `shared` and `client` → `shared`. **Client and server main code must never depend on each other.** (`client/pom.xml` already has a *test-scope* dependency on `studylink-server` so that client integration tests can start real servers. Main code must not import `lk.studylink.server.*`.)
- **M1 owns membership and binding validity.** Consume the `MembershipView` interface; do not reimplement it. `RoomSessionRegistry` implements it.
- **M5 owns the NIO chat** (selector, channel buffers, `ChatServer`, `ChatClient`, `ChatPanel`). Do not modify it. File I/O must never run on the chat selector thread.
- **Shared contracts** (`lk.studylink.shared.*`, `config/studylink.example.properties`, wire messages) are changed only after documenting them in `protocol.md` and getting review from a consuming owner (see CONTRIBUTING §3).
- M3 must not modify unrelated features. Minimal integration edits to `ServerMain`, `StarterFrame` or `RoomLifecyclePanel` are allowed only with a stated reason and must be reported.

Key existing contracts that M3 consumes (verified 2026-12-01):
- `shared.model.RoomBinding(String sessionId, String roomId, long revision)`: an immutable record (revision ≥ 1).
- `shared.model.MembershipView`: `boolean isCurrent(RoomBinding)`; `<T,E> Optional<T> executeIfCurrent(RoomBinding, GuardedAction<T,E>) throws E`; `runIfCurrent`; `add/removeInvalidationListener(BindingInvalidationListener)`.
  - **Important:** `RoomSessionRegistry.executeIfCurrent` runs the action under the registry's single global `ReentrantLock`. Pass **only** the short commit step (atomic move plus catalogue insert). Never pass streaming or hashing.
- `shared.protocol.FrameCodec`: `writeFrame(OutputStream, JsonObject)`; `readFrame(InputStream)` returns `null` on clean EOF and **does not read ahead**, so raw file bytes after a frame stay unread on the stream.
- `shared.protocol.ProtocolConstants`: `MAX_FILE_UPLOAD_BYTES`, `DEFAULT_FILE_WORKER_THREADS`, `DEFAULT_FILE_QUEUE_CAPACITY`, `DEFAULT_FILES_TCP_PORT`, `MAX_FRAME_PAYLOAD_BYTES`.
- `shared.config.StudyLinkConfig`: `filesPort()`, `dataDir()`, `maxFileSizeBytes()`, `fileWorkerThreads()`, `fileQueueCapacity()`, `maxFilesPerRoom()`, `serverHost()`.
- Client side: `RoomClient.currentBinding()`, `RoomClient.advertisedPorts()` → `AdvertisedServicePorts.filesTcp()`; `RoomLifecyclePanel.currentBinding()`, `isConnectedInUi()`, `hostField()`.
- Pattern to follow: `shared.protocol.ChatProtocol` (op/error constants, request builders, strict field extractors; the binding is encoded as `sessionId`/`roomId`/`revision` inside `data`).

## D. Member 3 requirements (SRS §5.3, §6.1, §6.3, §6.4; protocol.md §3.4)

- Dedicated TCP connection **per operation** on port 45403 (`port.files`). Operations: `FILE_LIST`, `FILE_PUT`, `FILE_GET`. Control messages use the 4-byte big-endian length-prefixed UTF-8 JSON frames (`FrameCodec`).
- `ThreadPoolExecutor` with **4 workers + bounded queue of 8**. When the pool is saturated, reply **`BUSY`**.
- **FILE_LIST:** takes a binding and returns the committed records of the current room only (`fileId`, `name`, `size`, `sha256`).
- **FILE_PUT:** metadata frame (binding, `name`, `size`, `sha256`) → `READY` (or `BUSY`/`TOO_LARGE`/`INVALID_FILE`/`STALE_BINDING`/`ROOM_FILE_LIMIT`) → exactly `size` raw bytes → final frame with the server-assigned `fileId`.
  - Only **nonempty `.pdf`/`.txt`** files, `size` 1..5,242,880 bytes, at most **25 completed files per room**.
  - The display basename is at most **100 UTF-8 bytes**. It has no separators or traversal components and is treated as display metadata only.
  - Stream to a **temporary staging bundle under `data.dir`** on the same filesystem, without loading the whole file into memory. Verify the byte count and SHA-256.
  - **Re-check the binding under `executeIfCurrent`** and publish atomically. Only complete, verified uploads become visible.
  - Same-name uploads get distinct server IDs.
- **FILE_GET:** takes a binding and `fileId` → header frame (`size`, `sha256`) → raw bytes. The server checks that the file belongs to the binding's room. The client verifies the byte count and SHA-256 before exposing the file (write to temp, then move).
- **Cleanup:** on truncation, digest mismatch, disk error, stale binding or disconnect, delete staging data and keep the catalogue usable.
- **Persistence:** committed bundles (bytes + metadata) survive restart. At startup, rebuild the catalogue from committed bundles and discard incomplete staging. Resolve storage paths **only from server-generated IDs**.
- **Membership:** check the binding for every transfer: before streaming and again at commit.
- **Client:** transfers run off the EDT on worker threads; progress and results are posted with `SwingUtilities.invokeLater`. Cancel old transfers on a room switch (SRS §6.4). A 100 ms Swing timer must never be more than 500 ms late during 2 parallel transfers (Q02).
- SRS interface (verify actual Java signatures once they are written): `FileClient.list(binding)`, `FileClient.upload(binding, path, progress)` (returns the ID only after commit), `FileClient.download(binding, id, target)` (verifies the digest before exposing the file).
- Error codes already reserved in protocol.md: `TOO_LARGE`, `INVALID_FILE`, `ROOM_FILE_LIMIT`, `BUSY`, `STALE_BINDING`, `BAD_REQUEST`, `UNSUPPORTED_OP`, `UNSUPPORTED_VERSION`.

## E. Development rules

1. Read `CLAUDE.md` and `AGENTS.md` before every task. Read `protocol.md` before touching any wire contract.
2. Inspect existing code before creating classes. Reuse `FrameCodec`, `ProtocolConstants`, `StudyLinkConfig`, `MembershipView`, and the `ChatProtocol` patterns. Never duplicate them.
3. Stay in M3 scope. Never silently change the approved architecture, requirements, shared contracts or config defaults.
4. Tests: headless, loopback **port 0**, `@TempDir` for any `data.dir`, `@Timeout` or `setSoTimeout` on everything. Include a normal path and a failure path. Never hard-code 4540x ports in new tests.
5. Swing updates go on the EDT only. Network and file I/O never run on the EDT.
6. Verify with `.\mvnw.cmd clean verify` from the repo root.
   - Note: on Windows, `clean` fails if a running `studylink-*.jar` process locks `target/*.jar`, and `ChatServerIntegrationTest` (M5) binds the fixed port 45402. Stop any locally running StudyLink server or client before verifying, or use `.\mvnw.cmd test` for a quick check. Maven also needs free space on C: (`%TEMP%`, `~/.m2`).
7. Never claim something works without running it. Report the modified files, the tests executed and their results, and any remaining issues after every task.
8. **Git is read-only for Claude:** never commit, push, stage, branch, merge, rebase, reset, clean, stash or amend. The user does all Git operations; end each task with a suggested commit message. Never commit `config/studylink.properties`, `local/`, `var/`, `*.p12`, `target/`.
9. Keep section F below and the stage tracker in `M3_IMPLEMENTATION_PLAN.md` up to date whenever M3 status materially changes.

## F. Project status (updated 2026-12-02 at the end of M3 S14, branch `feature/concurrent-file-transfers`, HEAD `9e198a5` + S14 working tree)

**M3 is implemented and verified (S01–S14):**
- **Shared:** `FileRecord`, `FileTransferRules`, `FileProtocol`, `FileProtocolException`, and `RoomDefinition.isSafeId` (enforced in `ConfigLoader`).
- **Server:** `RoomFileStore` (staging, `ATOMIC_MOVE` publication, recovery), `FileTransferServer` (4+8 pool, `BUSY`, `FILE_LIST`/`PUT`/`GET`, cancellation on binding invalidation, download watchdog), all wired into `ServerMain`.
- **Client:** `FileClient` (list/upload/download, cancellation, verified `.part` downloads), `SharedFilesPanel`, and `SharedFilesRoomSync`; the "Shared Files" tab is in `StarterFrame`.
- **Last full verification** (`.\mvnw.cmd -o verify`, no exclusions, 2026-12-02): shared 362/362; server 243 run, 0 failures, 4 skipped (Windows symlink tests without Developer Mode); client 133/133.
- **Evidence:** `docs/testing/T07-T08-T10-T12-file-sharing.md`, which also records the user-reported manual GUI checks.

**Other members (not M3):** M1 rooms, M2 discovery/presence and M5 chat are integrated; M4 notes is not implemented. Their status belongs to their owners.

**Outstanding:**
- M1/group-leader review of the room-ID rule (no approval recorded in the repository).
- The manual checks in `M3_IMPLEMENTATION_PLAN.md` under "S14 — remaining manual acceptance checks".
- `ChatServerIntegrationTest` (M5) still binds fixed port 45402: stop any local server before `verify`.

**Design decisions:** D1–D10 are in `M3_IMPLEMENTATION_PLAN.md` §4. The wire contract is frozen in `protocol.md` §3.4.

### M3 progress
The authoritative 14-stage tracker (S01–S14) lives in `M3_IMPLEMENTATION_PLAN.md` §0. All stages are completed and verified, with the outstanding items listed there.
