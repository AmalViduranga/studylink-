# M3 Implementation Plan — Concurrent Room File Sharing

> Temporary development roadmap for Claude Code sessions. Remove it when M3 development is finished.
> Owner: Member 3 (`files`, TCP 45403). Created 2026-12-01 on branch `feature/concurrent-file-transfers` @ `8ac461d`.
> **Every future session must follow the "Instructions for Every Future Claude Session" section (§2) before doing anything else.**

---

## 0. Stage tracker

Status values: `Not started` · `In progress` · `Completed and verified` · `Blocked` · `Needs re-verification`.
A stage is complete only when its listed verification has passed. Writing the code is not enough.

| ☐/☑ | Stage | Title | Depends on | Status |
|---|---|---|---|---|
| ☑ | S01 | Freeze the FILE_* wire contract in `protocol.md` (docs only) | — | Completed and verified (2026-12-02; doc review only, no Maven run because C: had no free space; see S01 clarifications) |
| ☑ | S02 | Shared `FileRecord` model + `FileTransferRules` (name/size/digest helpers) | S01 | Completed and verified (2026-12-02; shared 175/175 tests, full reactor `test-compile` OK) |
| ☑ | S03 | Shared `FileProtocol` builders/parsers | S01, S02 | Completed and verified (2026-12-02; FileProtocolTest 161/161, shared 336/336, reactor `test-compile` OK) |
| ☑ | S04 | Server `RoomFileStore`: layout, staging, atomic commit, catalogue | S02 | Completed and verified (2026-12-02; RoomFileStoreTest 67/67 ×4 runs, shared 341/341, server 114/114; NTFS directory ATOMIC_MOVE confirmed) |
| ☑ | S05 | Server `RoomFileStore`: startup recovery & persistence | S04 | Completed and verified (2026-12-02; store tests 116 = 112 pass + 4 symlink skips (no Windows symlink privilege); junction tests pass; full reactor `verify`: shared 362, server 163, client 43) |
| ☑ | S06 | Server `FileTransferServer`: lifecycle, 4+8 pool, BUSY, dispatch, FILE_LIST | S03, S05 | Completed and verified (2026-12-02; FileTransferServerTest 27/27 ×6 runs; all-module `test`: shared 362, server 189 (4 symlink skips), client 43, with M5's fixed-port test excluded because a local server held 45402) |
| ☑ | S07 | Server FILE_PUT upload pipeline | S06 | Completed and verified (2026-12-02; upload 29 + S06 27 tests ×6 runs; full reactor `verify` with no exclusions: shared 362, server 219 (4 symlink skips), client 43) |
| ☑ | S08 | Server FILE_GET download + abort transfers on binding invalidation | S07 | Completed and verified (2026-12-02; download/cancellation 18 + upload 33 + S06 27 = 78 tests, 6 consecutive green runs after a test-only race fix; full reactor `verify` with no exclusions: shared 362, server 241 (4 symlink skips), client 43) |
| ☑ | S09 | `ServerMain` integration (start/rollback/shutdown/banner) | S08 | Completed and verified (2026-12-02; smoke test 7/7 ×4 runs; M3 server tests 85 (1 self-skip); full reactor `verify` with no exclusions: shared 362, server 243 (4 symlink skips), client 43; packaged JAR started manually: banner and port 45403 confirmed) |
| ☑ | S10 | Client `FileClient`: connection core, list, upload | S03, S08 | Completed and verified (2026-12-02; FileClientTest 38 + FileClientIntegrationTest 6 = 44 tests ×5 runs; full reactor `verify` with no exclusions: shared 362, server 243 (4 symlink skips), client 87) |
| ☑ | S11 | Client `FileClient`: verified download | S10 | Completed and verified (2026-12-02; FileClientTest 57 + FileClientIntegrationTest 10 = 67 tests ×5 runs; all-module `test`: shared 362, server 242 (4 symlink skips), client 110, with M5 fixed-port test excluded because a local server PID 14120 held 45402; full `verify` ran but failed only on that test; JARs not repackaged; the S12 full `verify` (no exclusions) later covered S11 too and repackaged both JARs) |
| ☑ | S12 | Swing `SharedFilesPanel` (standalone) | S11 | Completed and verified (2026-12-02; SharedFilesPanelTest 12 + FileClient list-cancel 1, client file/UI tests 80 ×4 runs; full reactor `verify` with no exclusions: shared 362, server 243 (4 symlink skips), client 123; JARs repackaged, check-config OK) |
| ☑ | S13 | `StarterFrame` integration + room-binding sync/cancellation | S09, S12 | Completed and verified (2026-12-02; SharedFilesRoomSyncTest 6 incl. a real StarterFrame test, with SharedFilesPanelTest + RoomLifecyclePanelTest 28 ×4 runs; full reactor `verify` with no exclusions: shared 362, server 243 (5 skips: 4 symlink + 1 environment-dependent watchdog self-skip), client 129; JARs repackaged, check-config OK) |
| ☑ | S14 | Acceptance tests (T07/T08/T10/T12), evidence & docs status | S13 | Completed and verified (2026-12-02; FileSharingAcceptanceTest 4 ×5 runs; full reactor `verify` with no exclusions: shared 362, server 243 (4 symlink skips), client 133; JARs repackaged, check-config OK; manual items in §8 remain) |

Critical path: S01 → S02 → S03 → S04 → S05 → S06 → S07 → S08 → S09/S10 → S11 → S12 → S13 → S14.
S09 and S10 can run in either order once S08 is done.

---

## 1. Project context

- **StudyLink:** a Java 21 classroom IPv4-LAN tool. One host server process (`lk.studylink.server.ServerMain` → `server/target/studylink-server.jar`) runs five services. Students run a Swing/FlatLaf desktop client (`lk.studylink.client.DesktopMain` → `client/target/studylink-client.jar`). There is no web UI.
- **Modules:**
  - `shared` holds config (`ConfigLoader`, `StudyLinkConfig`, `CliOptions`), models (`RoomBinding`, `MembershipView`, `SessionInfo`, `RoomDefinition`, …) and protocol code (`FrameCodec`, `ProtocolConstants`, `ChatProtocol`, `DiscoveryProtocol`, `NioFrameAccumulator`). It depends only on Gson.
  - `server` and `client` each depend on `shared`.
  - `client/pom.xml` has a test-scope dependency on `studylink-server`, so client tests can start real servers. Main client code must never import `lk.studylink.server.*`.
- **Members:** M1 rooms (TCP 45401, membership + framing) · M2 discovery/presence (UDP 45400) · **M3 files (TCP 45403)** · M4 TLS private notes (45404, not implemented) · M5 NIO chat (45402).
- **M3 scope:**
  - `lk.studylink.server.files`, `lk.studylink.client.files`, and the Shared files tab in `lk.studylink.client.ui`.
  - M3-specific shared types: file metadata models, SHA-256/name helpers and `FileProtocol` (AGENTS.md assigns these to M3).
  - The §3.4 file section of `protocol.md`, plus M3 tests and evidence docs.
- **Reuse; do not duplicate:**
  - `FrameCodec.writeFrame/readFrame`. `readFrame` does not read past the frame, so raw bytes after it stay on the stream.
  - `ProtocolConstants`.
  - `StudyLinkConfig`: `filesPort()`, `dataDir()`, `maxFileSizeBytes()`, `fileWorkerThreads()`, `fileQueueCapacity()`, `maxFilesPerRoom()`, `serverHost()`, `rooms()`.
  - `MembershipView` (implemented by `RoomSessionRegistry`).
  - `RoomBinding`.
  - `ChatProtocol`'s generic public static helpers: `buildSuccessResponse`, `buildErrorResponse`, `hasSupportedProtocolVersion`, `extractValidRequestId`, `extractStrictString`, `extractStrictLong`, `extractDataObject`.
  - `RoomClient.currentBinding()/advertisedPorts()`.
  - `RoomLifecyclePanel.currentBinding()/isConnectedInUi()/hostField()`.
  - The `StarterFrame` 250 ms sync-timer pattern.
  - The `RoomControlServer` lifecycle pattern (stateLock, `start/close/boundPort/boundAddress`, daemon acceptor, bounded shutdown waits).
- **Restrictions:**
  - Never add Spring, REST, WebSocket, Netty or Jetty, or any new dependency or POM change.
  - Client and server main code never depend on each other.
  - M1 owns membership; M5 owns chat (do not modify).
  - Shared contract changes must be documented in `protocol.md` and flagged for a consuming owner's review.

### Verified facts (2026-12-01; re-check if code changes)
1. **`RoomSessionRegistry.executeIfCurrent`** takes the registry's **single global `ReentrantLock`** (lines ~333–354). It checks `binding.equals(session.currentBinding)` and then runs the action under that lock.
   - The action must be tiny: an atomic directory move plus an in-memory insert.
   - Lock order is always **registry lock → catalogue lock**. The catalogue must never call `MembershipView` while it holds its own lock.
2. **Joins and leaves:** every `joinRoom` (including re-joining the same room) issues `++lastIssuedRevision`. `leaveRoom` and `closeSession` set the binding to null. Invalidation listeners run **outside** the lock, after the state change.
   - A server restart creates a new registry, so every old binding is stale.
3. **Client binding propagation:**
   - `RoomClient.join()` stores `conn.currentBinding`.
   - `RoomLifecyclePanel.joinRoomAsync` sets `visibleBinding` on the EDT and calls `ChatPanel` directly.
   - `StarterFrame.syncPresenceWithRoomState` polls `roomLifecyclePanel.currentBinding()` every 250 ms on the EDT and attaches or detaches `PresenceRosterPanel`.
4. **`ServerMain`:** starts rooms → chat → discovery with nested try/finally rollback, a shutdown hook and a banner switch on `ownerCode` (M1/M2/M5 cases). Discovery starts **last**.
5. **HELLO** (`RoomControlServer` ~L694) advertises `filesTcp = config.filesPort()`, not a bound port. It works because `ServerMain` binds the configured port.
6. **Config:** `config/studylink.example.properties` has `port.files=45403`, `data.dir=var/room-files` (relative to the process working directory), `limits.maxFileSizeBytes=5242880`, `limits.fileWorkerThreads=4`, `limits.fileQueueCapacity=8` and `limits.maxFilesPerRoom=25`. No config changes are needed.
7. **Port 45403** is reserved in config, constants, HELLO and `FeatureServiceSpec`, but nothing binds it yet. `server.files` and `client.files` contain only `.gitkeep`.
8. **Build commands** in AGENTS.md, CONTRIBUTING.md and CI are correct: `.\mvnw.cmd clean verify` plus `--check-config` for both JARs. CI runs Ubuntu headless, Temurin 21.
9. **Tests** use JUnit 5, `@Timeout`, `@TempDir` and loopback port 0.
   - Server tests build `RoomSessionRegistry(StudyLinkConfig.srsDefaults())` and call `registerSession` + `joinRoom` to get bindings directly.
   - Known fixed-port test: `ChatServerIntegrationTest.bindsToConfiguredDefaultPort45402...` (M5).
   - `ServerStarterAndSocketSmokeTest` reserves distinct free ports, but writes `data.dir=var/room-files` (a relative path).
10. **Multiple clients on one laptop:** client UDP sockets (`DiscoveryClient`, `PresenceClient`) bind ephemeral ports, and clients open no listening sockets.
    - The team's T04 evidence (`docs/testing/T04-room-chat.md`) shows three packaged client windows against one local server.
    - `DesktopMain` supports a scripted driver: `-Dstudylink.demoSteps=host=…,port=…,name=…,connect,join=<room>,switch=<room>,leave,disconnect,pause=<ms>,close`.
11. **No GitHub access:** `gh` is not installed, so issues and PRs were not inspected. Local merge history shows PRs #11–#20 (M1 rooms, M1/M5 integration, M2 discovery). There is no prior file-transfer PR.

### Discrepancies vs. the previous audit
- HEAD moved from `048f22b` to `8ac461d` (the user committed `CLAUDE.md`). No code changed.
- The README status table still says M2 is planned, which is stale. Not M3's job; mention it to the team.
- `client/pom.xml` has a test-scope server dependency. This is allowed and useful for M3 client integration tests.

---

## 2. Instructions for Every Future Claude Session (MANDATORY)

### 2.1 Before working
1. Read `CLAUDE.md`, `AGENTS.md` and this file, then the relevant parts of `docs/architecture/protocol.md` (§3.4 file transfer) and the SRS sections cited by the stage.
2. Inspect the current source of every class the stage touches. Never assume the repository matches a previous session. Do not redo completed work.
3. Check Git state with read-only commands (`git status`, `git log -5 --oneline`, `git diff --stat`).

### 2.2 Stay within the requested stage
- Implement **only** the stage the user requests. Never start the next stage automatically.
- No unnecessary refactoring, dependencies, frameworks or architectural changes. Reuse existing utilities and conventions.
- Keep Java 21 + Maven + Swing/FlatLaf + Gson + JUnit 5. Never add Spring Boot, REST, WebSocket, Netty, Jetty or similar.

### 2.3 Resolving blockers
If something blocks M3, you may fix it even outside M3 ownership (an M1 interface, a shared contract, config, `ServerMain` lifecycle, a conflicting test or build setting). Do this:
1. Find the root cause.
2. Pick the smallest safe, preferably backward-compatible fix, and implement it.
3. Add or update tests and confirm existing behaviour still passes.
4. Document what was wrong, what changed (files and behaviour) and why.
5. Name the owning member and give a short message the user can forward to that member or the group leader.

Do not use a blocker as an excuse for unrelated refactoring.

For shared contracts or another member's interface:
- Consult the SRS and `protocol.md` first and prefer existing conventions.
- Never silently introduce an incompatible contract.
- If the requirements genuinely cannot settle a decision, report the exact ambiguity with a proposed resolution instead of inventing one.

### 2.4 Testing
- Use JUnit 5 and the existing conventions:
  - Unit tests for pure logic.
  - Socket integration tests on `127.0.0.1` port **0**.
  - `@TempDir` for every `data.dir`.
  - `@Timeout` on every test and `setSoTimeout` on every socket.
  - Failure, boundary and concurrency cases.
- No fixed ports in new tests. Do not modify unrelated tests just to make the build pass.
- On failure, find the root cause, distinguish code failures from environment ones, and report the exact failure. Never ignore it silently.
- Run the narrowest tests first, then the broader build:
  - Shared tests: `.\mvnw.cmd -pl shared test -Dtest=<TestClass>`
  - Server tests: `.\mvnw.cmd -pl server -am test -Dtest=<TestClass> -Dsurefire.failIfNoSpecifiedTests=false`
  - Client tests: `.\mvnw.cmd -pl client -am test -Dtest=<TestClass> -Dsurefire.failIfNoSpecifiedTests=false`
  - Full build: `.\mvnw.cmd clean verify`
- **Windows pitfalls:**
  - Stop any running StudyLink server or client before `clean verify`. Windows locks `target/*.jar`, and `ChatServerIntegrationTest` needs port 45402.
  - The C: drive needs free space, because Maven uses `%TEMP%` and `~/.m2`.

### 2.5 Manual verification
- Every stage ends with practical manual steps that work on a single laptop: the local server, one or more local clients, and localhost.
- Where the GUI is not ready yet, use the integration tests or the `jshell` harness (§5.4). Do not add permanent testing utilities unless the user asks for them.

### 2.6 Git restrictions (ABSOLUTE)
**Never** commit, push, `git add`, create/switch/delete branches, merge, rebase, reset, clean, stash or amend, or run any other command that changes history, the index or the working tree via Git.
Read-only `git status/log/diff/show` are allowed. Always end with a suggested commit message for the user to run manually.

### 2.7 Mandatory end-of-task report
At the end of every implementation prompt, report:
1. Task completed.
2. Files changed (created, modified, deleted).
3. Implementation details and decisions.
4. Tests added.
5. Verification: exact commands and results.
6. Manual testing steps and expected outcomes.
7. Remaining issues and risks.
8. Blockers resolved: what was wrong, what changed, which member to inform.
9. Integration information for other members.
10. Git state: confirm no Git-mutating operations, plus the branch and `git status`.
11. Suggested commit message.
12. **Next-stage preparation:**
    - New or changed classes, with exact signatures.
    - Protocol fields and messages.
    - Config changes.
    - Test helpers and commands.
    - Dependencies now satisfied.
    - Assumptions made.
    - Items to communicate to other members.
    - Precise scope and prerequisites of the next stage.

Update the stage tracker (§0) and the relevant parts of this file and `CLAUDE.md` whenever status or instructions materially change.

---

## 3. Requirements checklist (SRS §5.3, §6.1 F08–F10/F14, §6.2 Q02–Q04/Q06, §6.3, §6.4; protocol.md §3.4)

| ☐ | ID | Requirement | Stage(s) |
|---|---|---|---|
| ☑ | R01 | FILE_LIST returns only committed files of the binding's current room: `fileId`, `name`, `size`, `sha256` (F08) | S03, S06 |
| ☑ | R02 | Unique server-generated file ID per upload; same display name gives distinct IDs (F09, §5.3) | S04, S07 |
| ☑ | R03 | FILE_PUT exchange: metadata → `READY` → exactly `size` raw bytes → final receipt with `fileId` (§6.3, protocol §3.4) | S03, S07, S10 |
| ☑ | R04 | FILE_GET: request (binding + `fileId`) → header (`size`, `sha256`) → exactly `size` raw bytes (§6.3) | S03, S08, S11 |
| ☑ | R05 | A dedicated TCP connection per operation, on port 45403 (`port.files`) | S06, S10 |
| ☑ | R06 | 4-byte big-endian length-prefixed UTF-8 JSON frames for metadata via `FrameCodec`; raw bytes only after `READY`/header | S03, S06 |
| ☑ | R07 | Binding checked for every operation before streaming; `STALE_BINDING` on failure (§6.4, Q03) | S06–S08 |
| ☑ | R08 | Upload binding re-checked immediately before publication under the membership guard (`executeIfCurrent`) (§6.4) | S07 |
| ☑ | R09 | Stale binding during upload: no commit, staging deleted, catalogue unchanged (F10, Q03, T12) | S07, S08 |
| ☑ | R10 | Old transfers cancelled on a room switch: client cancels; server aborts on invalidation (§6.4) | S08, S13 |
| ☑ | R11 | Downloads cannot cross rooms; another room's file ID is not retrievable (§6.1 journey, T12) | S04, S08 |
| ☑ | R12 | `ThreadPoolExecutor` with exactly 4 workers and a bounded queue of 8, from config (Q06) | S06 |
| ☑ | R13 | `BUSY` when 4 are active and 8 are queued; readable error, connection closed (§5.3, Q06, T08) | S06, S10 |
| ◐ | R14 | A slow transfer never blocks other transfers, the Swing UI or the M5 selector (§5.3, Q02) | S06, S12, S14 (S14: automated for transfers and the Swing EDT; file I/O never runs on the M5 selector by design (separate service threads); chat-during-transfers in the real app is a pending manual check (see "S14 — remaining manual acceptance checks")) |
| ☑ | R15 | Only nonempty `.pdf`/`.txt` (case-insensitive extension) (F09, §6.4) | S02, S07 |
| ☑ | R16 | Size 1..5,242,880 bytes (`limits.maxFileSizeBytes`); above it gives `TOO_LARGE`; 0 gives `INVALID_FILE` | S02, S07 |
| ☑ | R17 | Display basename ≤ 100 UTF-8 bytes; no `/`, `\`, traversal (`.`/`..`), NUL or control characters → `INVALID_FILE` (§6.4) | S02, S07 |
| ☑ | R18 | ≤ 25 completed files per room (`limits.maxFilesPerRoom`) → `ROOM_FILE_LIMIT`; safe under concurrency | S04, S07 |
| ☑ | R19 | SHA-256 (`MessageDigest`) computed while streaming; byte count and digest verified before commit (F09, Q04) | S02, S07 |
| ☑ | R20 | Upload streamed to disk without buffering the whole file in memory | S07, S10 |
| ☑ | R21 | Temporary staging bundle under `data.dir`, on the same filesystem as the catalogue | S04 |
| ☑ | R22 | Atomic publication of a complete bundle (bytes + metadata) | S04 |
| ☑ | R23 | Only complete, verified uploads become visible in FILE_LIST (Q04) | S04, S07 |
| ☑ | R24 | Storage isolated by room; paths resolved only from server-generated IDs and configured room IDs (§6.4) | S04 |
| ☑ | R25 | Committed files and metadata survive a server restart (F14) | S05, S14 |
| ☑ | R26 | Startup rebuilds the catalogue from committed bundles and discards incomplete or invalid ones (§5.3, T10) | S05 |
| ☑ | R27 | Cleanup on truncation, disconnect, digest mismatch, disk error or stale binding; catalogue stays usable (F10) | S07 |
| ☑ | R28 | Readable response for a stalled transfer or disconnected client (§5.3) | S06, S07, S10 |
| ☑ | R29 | Client verifies the byte count and SHA-256 before exposing a download (`.part` → move) (F08, Q04) | S11 |
| ☑ | R30 | Client upload returns the ID only after server commit (§5.3 interface) | S10 |
| ☑ | R31 | Client network and file I/O off the EDT; UI updates on the EDT (`invokeLater`) (AGENTS §4.3) | S12 |
| ☑ | R32 | Progress indicator in the Shared files tab; user can keep working (§2, Q09) | S12 |
| ☑ | R33 | Two parallel transfers; a 100 ms Swing timer never > 500 ms late (Q02, T07) | S12, S14 |
| ☑ | R34 | After an uncertain completion, the client refreshes the catalogue before retrying (§6.4) | S12 |
| ☑ | R35 | Server lifecycle: file service started with the others, rollback on bind failure, released on shutdown | S09 |
| ☑ | R36 | Headless CI: `--help`/`--check-config` unaffected; tests on port 0 with timeouts | all |
| ◐ | R37 | Keyboard-usable file selection, readable transfer states (Q08/Q09, T11) | S12 (S14: mnemonics Alt+R/U/D, focusable buttons and readable transfer rows implemented; keyboard-only use is a pending manual check (see "S14 — remaining manual acceptance checks")) |
| ☑ | R38 | Acceptance: T07 parallel files, T08 limits, T10 recovery (with M1), T12 stale binding (with M1/M4/M5) | S14 |
| ☑ | R39 | Interface names match the SRS: `FileClient.list(binding)`, `upload(binding, path, progress)`, `download(binding, id, target)` | S10, S11 |

---

## 4. Design decisions (resolving the audit's open questions)

**D1 — JSON schemas.**
- Every request uses `{"v":1,"id":"<non-blank>","op":"<OP>","data":{…}}`.
- Every response uses the existing `ChatProtocol` envelope: `{"v":1,"id":"<echo>","ok":true,"data":{…}}` or `{"v":1,"id":"<echo|null>","ok":false,"error":{"code":"…","message":"…"}}`.
- Following the SRS, `READY`, the receipt and the download header are **response envelopes with a `status` field**, not new `op`s.

```json
// FILE_LIST
{"v":1,"id":"l1","op":"FILE_LIST","data":{"sessionId":"s-…","roomId":"revision","revision":3}}
{"v":1,"id":"l1","ok":true,"data":{"roomId":"revision","files":[
  {"fileId":"f-3f2a…","name":"revision.pdf","size":48213,"sha256":"<64 lowercase hex>","uploadedAtEpochMs":1764590000000}]}}

// FILE_PUT
{"v":1,"id":"u1","op":"FILE_PUT","data":{"sessionId":"s-…","roomId":"revision","revision":3,
  "name":"revision.pdf","size":48213,"sha256":"<64 hex>"}}
{"v":1,"id":"u1","ok":true,"data":{"status":"READY"}}
<exactly 48213 raw bytes from client>
{"v":1,"id":"u1","ok":true,"data":{"status":"COMMITTED","file":{<file record>}}}

// FILE_GET
{"v":1,"id":"g1","op":"FILE_GET","data":{"sessionId":"s-…","roomId":"revision","revision":3,"fileId":"f-3f2a…"}}
{"v":1,"id":"g1","ok":true,"data":{"status":"SENDING","file":{<file record>}}}
<exactly file.size raw bytes from server, then server closes>
```

- **File record:** `fileId`, `name`, `size`, `sha256`, `uploadedAtEpochMs`.
  - `uploadedAtEpochMs` is an additive field for UI ordering. Clients must ignore unknown fields.
  - `roomId` is implied by the binding and not repeated per record.
- **Digests** are 64 hex characters; the server lowercases them. Non-hex or wrong length → `BAD_REQUEST`.
- **Binding fields go inside `data`** (D2), exactly as `ChatProtocol.buildSubscribeRequest` does. The server builds `new RoomBinding(...)` from them. A malformed binding (blank, or revision < 1) → `BAD_REQUEST`; a non-current binding → `STALE_BINDING`.
- **Error codes:**
  - Existing codes: `BAD_REQUEST`, `UNSUPPORTED_VERSION`, `UNSUPPORTED_OP`, `STALE_BINDING`, `TOO_LARGE`, `INVALID_FILE`, `ROOM_FILE_LIMIT`, `BUSY`.
  - **Two additive M3 codes:**
    - `FILE_NOT_FOUND`: unknown ID, a malformed ID, or an ID that belongs to another room. The reply is the same in all three cases, so it does not reveal that a file exists in another room.
    - `STORAGE_ERROR`: server disk failure; the upload is discarded.
  - **Needs team awareness, not approval:** both codes are additive and M3-only.
- **Stalled or truncated upload:**
  - If the server reaches EOF or its read timeout before receiving all `size` bytes, it makes a best-effort reply of `INVALID_FILE` ("Upload truncated or stalled after N of M bytes") and deletes the staging.
  - A wrong digest → `INVALID_FILE` ("SHA-256 mismatch").

**D2 — Binding fields** go inside `data`, matching the existing `SUBSCRIBE` convention. The client never sends a `roomId` separately from the binding: the room is always the binding's room.

**D3 — `BUSY` before any request has been read.**
- The acceptor submits each accepted socket to the pool. On `RejectedExecutionException` it does **not** reply inline; that would block accepts and risk a TCP reset from unread client data.
- Instead it hands the socket to a single daemon **busy-responder** thread with a small bounded queue (16). That thread:
  1. Sets `soTimeout` to 1 s.
  2. Tries to read one request frame to obtain its `id`.
  3. Writes `{"v":1,"id":<id or null>,"ok":false,"error":{"code":"BUSY","message":"File transfer service is busy (4 active, 8 queued); retry shortly"}}`.
  4. Calls `shutdownOutput()`, briefly drains, then closes.
- If the responder's queue is also full, the socket is closed immediately. That is an extreme flood, and the client reports "server busy or unavailable".
- Clients accept a `BUSY` error whose `id` is either their request ID or `null`.
- Because every client waits for `READY` before streaming, no file bytes are ever sent to a rejected connection.

**D4 — File ID format:** `"f-" + UUID.randomUUID()` (lowercase). Strict validation regex: `^f-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`. Only IDs that pass this check are ever used in a path.

**D5 — 25-file limit under concurrency.**
- **Soft check** before `READY`: if `committedCount(room) >= max`, reply `ROOM_FILE_LIMIT` and don't start streaming.
- **Authoritative check** inside the commit action. The commit action runs under `executeIfCurrent` (registry lock) and then takes the catalogue's own lock (order: registry → catalogue). If the room filled up in the meantime, reply `ROOM_FILE_LIMIT` and delete the staging.
- In-flight uploads are not reserved, which keeps the logic simple. A late loser gets a clean rejection.

**D6 — Room invalidation during a transfer.**
- **Required:** the binding is re-checked at commit (R08).
- **Also implemented (S08):** `FileTransferServer` registers a `BindingInvalidationListener`. It keeps a concurrent map from each active transfer's `RoomBinding` to its socket(s). On invalidation it closes the matching sockets, which aborts both uploads (staging deleted) and downloads.
  - The listener runs outside the registry lock and only closes sockets: it is cheap and never blocks.
  - This satisfies "cancel old transfers on a room switch" on the server side.
  - The client also cancels (S13).

**D7 — Storage layout and recovery.** `data.dir` is resolved to an absolute, normalized path at startup.

```text
<data.dir>/
  staging/<uploadToken>/content.bin     # partial bytes while streaming
  staging/<uploadToken>/bundle.json     # metadata, written after verification
  rooms/<roomId>/<fileId>/content.bin   # committed bundle (immutable)
  rooms/<roomId>/<fileId>/bundle.json   # {fileId, roomId, name, size, sha256, uploadedAtEpochMs}
```

- **Commit:**
  1. Write and fsync `bundle.json` inside the staging directory.
  2. `Files.move(stagingDir, rooms/<roomId>/<fileId>, ATOMIC_MOVE)`. Directory rename is atomic on the same volume (NTFS and POSIX).
  3. Insert the record into the in-memory catalogue.
  - If `ATOMIC_MOVE` throws `AtomicMoveNotSupportedException`, fail with `STORAGE_ERROR`; never fall back to a copy.
- **Recovery at startup:**
  - Delete everything under `staging/`.
  - For each `rooms/<configuredRoomId>/<dir>`: a bundle is valid only if `<dir>` matches the D4 regex, `bundle.json` parses with matching `fileId`/`roomId`, all fields are valid, and `content.bin` exists with exactly `size` bytes.
  - Move invalid bundles aside: delete them and log a warning.
  - Ignore room directories that are not in config, but keep them on disk.
  - Full re-hashing at startup is **not** required: commits were already verified and publication is atomic. Size plus metadata checks catch partial or corrupt bundles. Optional re-hash is a future flag; not planned.
- **Ordering** in FILE_LIST: ascending `uploadedAtEpochMs`, then `fileId`.
- **Room-ID safety:** room IDs come only from `config.rooms()`. Paths are resolved and then checked with `normalize().startsWith(roomsRoot)`.

**D8 — Pool shutdown.**
- `FileTransferServer.close()` is idempotent and follows the `RoomControlServer` pattern. It:
  1. Closes the listener.
  2. Calls `executor.shutdownNow()`, which returns queued `Runnable`s. Each queued task wraps a socket, so the server closes the socket of every returned task.
  3. Closes all active transfer sockets from the tracking set. This unblocks workers; their `finally` blocks delete staging data.
  4. Waits up to a bounded time for termination, stops the busy responder and joins the acceptor.

**D9 — `ServerMain` integration.**
- Start order becomes rooms → chat → **files** → discovery. Discovery stays last, so the server "announces itself after its required listeners have started" (SRS §6.3).
- Each failure path closes everything already started and returns exit code `1` with `"[studylink-server] Failed to bind TCP file-transfer service on host:port: …"`.
- A storage initialization failure, such as an uncreatable `data.dir`, also gives exit `1` with a clear message.
- Shutdown order is the reverse: discovery → files → chat → rooms.
- The banner gets `case "M3" -> "LISTENING on " + filesEndpoint`, plus listening and stopped lines.
- `ServerStarterAndSocketSmokeTest.writeTempConfigWithPorts` must point `data.dir` to `tempDir` (a minimal M1-owned test edit, reported as a blocker fix).

**D10 — Shared Files panel binding sync.**
- `StarterFrame.syncPresenceWithRoomState` already runs every 250 ms on the EDT and compares `lastObservedBinding` to `roomLifecyclePanel.currentBinding()`. Extend that same change handler to call `sharedFilesPanel.attachRoom(endpoint, binding)` or `sharedFilesPanel.detachRoom()`.
  - **No changes to `RoomLifecyclePanel` (M1).**
  - Endpoint host: the same logic as presence (`hostField` text, else `config.serverHost()`).
  - Port: `roomClient.advertisedPorts().map(AdvertisedServicePorts::filesTcp).orElse(config.filesPort())`.
- **`attachRoom` with a different binding:**
  1. Cancel all in-flight transfers of the old binding by closing their sockets. Partially downloaded `.part` files are deleted; completed downloads stay.
  2. Clear the table.
  3. Refresh the list.
- `detachRoom` cancels transfers and disables the panel.
- `dispose()` is added to `StarterFrame.cleanupRoomResources`.
- Up to 250 ms of lag is acceptable. The server also rejects or aborts stale work by itself (D6).

**Decisions that genuinely need another member's confirmation:** none block implementation. Inform:
- **M1 (group leader):** D1 schemas, the two additive error codes, the edits to `ServerMain`/`StarterFrame`/the smoke-test `data.dir`, and that the guarded action holds the registry lock only for a directory move and a map insert.
- **M5:** `ChatServerIntegrationTest` uses a fixed port.
- **All:** the README status is stale.

---

## 5. Independent local testing workflow (one Windows laptop)

### 5.1 Architecture
- One server process binds:
  - TCP 45401/45402/45403 on `server.host` (`127.0.0.1` in the example config).
  - UDP 45400 on the wildcard address.
- Each client process connects out to `127.0.0.1` and opens only ephemeral local ports, so **any number of client windows can run at once**. The team already did this for T04 (three windows).
- Each window does its own HELLO, which creates a separate session (display names must differ case-insensitively) and gets its own `RoomBinding`.
- Discovery broadcast works on loopback only partially. Use manual entry `127.0.0.1` / `45401`, which the client fills in by default from config.

### 5.2 Exact PowerShell commands (repo root)
```powershell
# Check ports (nothing should be listening before you start the server)
Get-NetTCPConnection -LocalPort 45401,45402,45403,45404 -State Listen -ErrorAction SilentlyContinue
Get-NetUDPEndpoint -LocalPort 45400 -ErrorAction SilentlyContinue

# Build (stop running StudyLink processes first, because Windows locks target\*.jar)
.\mvnw.cmd clean verify
java -jar server/target/studylink-server.jar --config config/studylink.example.properties --check-config

# Start the server (terminal 1; Ctrl+C stops it cleanly via the shutdown hook)
java -jar server/target/studylink-server.jar --config config/studylink.properties

# Start clients (each opens its own window)
Start-Process java -ArgumentList '-jar','client/target/studylink-client.jar','--config','config/studylink.properties'
Start-Process java -ArgumentList '-jar','client/target/studylink-client.jar','--config','config/studylink.properties'

# Scripted client that connects and joins automatically (the window stays open)
java "-Dstudylink.demoSteps=host=127.0.0.1,port=45401,name=Amal,connect,join=revision" -jar client/target/studylink-client.jar --config config/studylink.properties

# Find and stop StudyLink processes (only these, not the IDE's Java)
Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object CommandLine -match 'studylink-(server|client)\.jar' | Select-Object ProcessId, CommandLine
Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object CommandLine -match 'studylink-(server|client)\.jar' | ForEach-Object { Stop-Process -Id $_.ProcessId }

# Inspect persisted files (after S04+; the path is relative to the server's working directory)
Get-ChildItem -Recurse var\room-files | Select-Object FullName, Length
Get-Content var\room-files\rooms\revision\<fileId>\bundle.json

# Compare SHA-256
(Get-FileHash .\sample.pdf -Algorithm SHA256).Hash.ToLower()
(Get-FileHash var\room-files\rooms\revision\<fileId>\content.bin -Algorithm SHA256).Hash.ToLower()
```
Ctrl+C on the server runs `ServerMain`'s shutdown hook, which closes every listener. Close client windows normally; that disconnects the session and releases the name.

### 5.3 Multiple-client limitations
- Display names must be unique.
- Only one server can bind the five ports at a time. Tests use port 0, so a running server only conflicts with the M5 fixed-port test.
- UDP "Find server" on loopback is not reliable; use manual host and port instead.
- Before S12/S13 there is no Shared files tab. Use the automated tests or `jshell` (§5.4).

### 5.4 Testing without a GUI
1. **Automated integration tests (primary).**
   - Server tests create a `RoomSessionRegistry`, `registerSession` several students, `joinRoom` to get bindings, start `FileTransferServer("127.0.0.1", 0, config, registry, tempDir)`, and drive raw sockets with `FrameCodec`.
   - This covers listing, upload, download, room isolation, stale bindings (`joinRoom` again or `leaveRoom` mid-upload), concurrency (13+ parallel sockets), queue exhaustion, interruption (close the socket mid-stream) and restart (close the server and the store, construct new ones on the same `@TempDir`, list again).
2. **`jshell` against the live packaged server (manual, no new code)** once S10/S11 exist. Before then, use raw `Socket` + `FrameCodec` in the same session.
   ```powershell
   jshell --class-path client/target/studylink-client.jar
   ```
   ```java
   import lk.studylink.shared.config.*; import lk.studylink.client.rooms.*; import java.nio.file.*;
   var cfg = ConfigLoader.load(Path.of("config/studylink.properties"));
   var rc = new RoomClient(cfg);            // auto-PING keeps the session alive
   rc.connect("127.0.0.1", 45401, "Tester1");
   var b = rc.join("revision");             // real RoomBinding from the live server
   // After S10/S11: var fc = new lk.studylink.client.files.FileClient("127.0.0.1", 45403, cfg);
   // fc.list(b); fc.upload(b, Path.of("sample.pdf"), (d,t)->{}); fc.download(b, id, Path.of("out.pdf"));
   ```
   Open a second `jshell` (different name, different room) to check isolation and stale bindings (`rc.join("workshop")`, then reuse the old `b`). Exact `FileClient` signatures are fixed in S10/S11; update this snippet then.
3. **Restart check:** upload, stop the server (Ctrl+C), start it again, reconnect, join the same room, list. The file is still listed, and its `Get-FileHash` matches the original.

### 5.5 Across laptops
- **Same Wi-Fi:**
  - Copy `config/studylink.example.properties` to `config/studylink.properties` on the host. Set `server.host=<host LAN IPv4>` (and optionally `network.interface`). Clients enter that IP and port 45401, or use "Find server" if the AP doesn't block broadcast.
  - Allow inbound TCP 45401–45404 and UDP 45400 for Java in Windows Defender Firewall (Private profile), e.g. `New-NetFirewallRule -DisplayName "StudyLink TCP" -Direction Inbound -Protocol TCP -LocalPort 45401-45404 -Action Allow -Profile Private`, plus an equivalent UDP 45400 rule. Run as administrator.
  - Use a Private network profile.
- **Different locations over a private VPN** (Tailscale, ZeroTier, WireGuard):
  - Set `server.host` to the host's VPN IPv4 and open the same firewall ports on the VPN interface.
  - Clients enter the VPN IP manually. UDP broadcast discovery normally won't cross a VPN, so use manual fallback.
  - Only the localhost workflow is needed for M3 development.

---

## 6. Implementation stages

> Conventions:
> - "Narrow test" uses the per-module commands in §2.4.
> - Every stage ends with `.\mvnw.cmd clean verify` (with StudyLink processes stopped) and the §2.7 report.
> - Paths are abbreviated. `shared/…` means `shared/src/main/java/lk/studylink/shared/…`, and tests live under the matching `src/test/java`.

### S01 — Freeze the FILE_* wire contract (docs only)
1. **Objective:** replace protocol.md §3.4 with the exact schemas from D1–D4.
2. **Why:** the server and client must not be built against an ambiguous contract; this freezes it first.
3. **Prerequisites:** none.
4. **Files:**
   - `docs/architecture/protocol.md`: §3.4, plus the error-code list in §3.2 (add `FILE_NOT_FOUND`, `STORAGE_ERROR`).
   - This plan: tracker update.
5. **Responsibilities:**
   - JSON examples for every request and response, including the error cases and the `BUSY`-with-null-`id` rule.
   - Field rules: types, ranges, hex digest, ID regex.
   - Byte-boundary rules: raw bytes start only after `READY`/`SENDING`; the server closes after the GET payload.
   - Timeouts. Stalled transfer → `INVALID_FILE`.
   - A storage-layout note that the server, not the wire, owns storage.
   - Statement that unknown response fields are ignored.
6. **Excluded:** any Java code.
7. **SRS:** §6.3, §6.4, F08–F10.
8–10. **Tests:** none (docs only). Run `.\mvnw.cmd -q -pl shared test` to confirm nothing broke.
11. **Manual:** read §3.4 and confirm every D1 example is present and consistent.
12. **Commands:** `git diff --stat` (read-only).
13. **Done when:** §3.4 fully specifies all three operations, the codes are listed, and the user has the summary to forward to M1/M5.
14. **Risks:** a team member may disagree. Additive codes keep it backward-compatible.
15. **Report:** the forwardable summary of contract decisions.

**S01 outcome and clarifications (2026-12-02).** `protocol.md` §3.4.1–§3.4.10 is now the authoritative contract. Where it is more precise than D1–D4 above, **protocol.md wins**. The clarifications it adds:
- **C1 Missing or invalid request `id`:** the server closes the connection **without a response**, matching `RoomControlServer` and `ChatServer`. `id:null` is used **only** for `BUSY`. The S06 test "missing `id` → correct codes" therefore means "connection closed, no frame".
- **C2 `fileId` field:** a missing or non-string value gives `BAD_REQUEST`. A string that does not match the D4 regex gives `FILE_NOT_FOUND`, the same as an unknown ID or another room's ID.
- **C3 Name rules** (in addition to R17): at least one character must come before `.pdf`/`.txt` (`.pdf` alone is rejected). Control characters are `Character.isISOControl`. Unpaired surrogates give `INVALID_FILE`. The name is never trimmed or rewritten.
- **C4 Check order.** Envelope (`id` → `v` → `op` → `data` → known op, the same as `ChatServer`), then:
  - `FILE_PUT`: syntax (`BAD_REQUEST`) → name (`INVALID_FILE`) → size (`INVALID_FILE`/`TOO_LARGE`) → `STALE_BINDING` → soft `ROOM_FILE_LIMIT` → `READY`.
  - `FILE_GET`: syntax → `STALE_BINDING` → `FILE_NOT_FOUND` → `STORAGE_ERROR` (open failure) → `SENDING`.
- **C5 Response shapes:**
  - `FILE_LIST` success has **no** `status` field: `data = {roomId, files[]}`.
  - `READY`: `data = {status}`. `COMMITTED` and `SENDING`: `data = {status, file}`.
  - `files` is never `null`. The list is sorted by `uploadedAtEpochMs`, then `fileId`.
- **C6 Timeouts:**
  - If the 15 s inactivity timeout expires before the request frame arrives, the server closes without a response.
  - During an upload payload it gives a best-effort `INVALID_FILE` (stalled). A truncated upload also gives a best-effort `INVALID_FILE`.
  - The server MAY close a download whose reader has stalled. S08 must make sure a non-reading client cannot pin a worker forever: blocking writes have no timeout, so use a watchdog or close the socket on invalidation and at the deadline.
- **C7 Uncertain upload outcome:** no final frame after `READY` → the client reports "interrupted" and refreshes `FILE_LIST` before retrying (SRS §6.4).
- **C8 Request IDs:** clients send IDs without surrounding whitespace, so either echo convention (M1 echoes verbatim; `ChatProtocol.extractValidRequestId` trims) produces identical bytes.
- **C9 Binding layout:** flat `sessionId`/`roomId`/`revision` inside `data`, the TCP convention used by M5 `SUBSCRIBE`. Note that M2's UDP `HEARTBEAT` uses a nested `"binding"` object instead. Both conventions exist in the repository; M3 follows the TCP stream one.
- **Verification performed:**
  - All 13 JSON examples in §3.4 were parsed with Python `json`.
  - File-record field sets, `fileId` regex and hex digests were checked programmatically.
  - Every §3.4 example frame is ≤ 488 bytes, well under the 16,384-byte frame limit.
  - The §3.2 codes were preserved, with `FILE_NOT_FOUND` and `STORAGE_ERROR` added.
  - `.\mvnw.cmd -q -pl shared test` was **not** run: C: had 0 MB free and the user forbade Maven. No Java changed.

### S02 — Shared `FileRecord` + `FileTransferRules`
1. **Objective:** pure, reusable validation and model types.
2. **Why:** the server, client and tests all need the same rules.
3. **Prerequisites:** S01.
4. **Files:**
   - `shared/model/FileRecord.java`: record `(String fileId, String name, long size, String sha256, long uploadedAtEpochMs)`, validating in its compact constructor.
   - `shared/protocol/FileTransferRules.java`: final utility class.
   - `FileRecordTest`, `FileTransferRulesTest` in `shared/src/test/java/lk/studylink/shared/…`.
5. **Responsibilities** (`FileTransferRules`):
   - `validateDisplayName(String)` → `Optional<String>` error code: `INVALID_FILE` for blank, separators, `.`/`..`, NUL/control characters, > 100 UTF-8 bytes, or an extension other than `.pdf`/`.txt` (case-insensitive).
   - `validateSize(long, long max)` → `INVALID_FILE` for ≤ 0, `TOO_LARGE` for > max.
   - `isValidSha256Hex(String)`, `normalizeSha256(String)`.
   - `isValidFileId(String)`, `newFileId()`.
   - `newSha256()` → `MessageDigest`; `toHex(byte[])`.
   - `sha256Hex(Path)`, streaming with a 64 KiB buffer.
   - Constants `MAX_DISPLAY_NAME_UTF8_BYTES = 100` and `ALLOWED_EXTENSIONS`.
6. **Excluded:** JSON, sockets, disk storage.
7. **SRS:** §6.4, F09, R15–R17, R19.
8. **Unit tests:**
   - Names: boundaries at 100 and 101 bytes using multibyte (Sinhala) characters, `../a.pdf`, `a\b.txt`, `x.PDF` accepted, `x.exe` and `x` rejected.
   - Sizes: 0, 1, 5,242,880, 5,242,881.
   - Digests: known vector, `sha256("abc")` = `ba7816bf…`.
   - IDs: valid and invalid.
9–10. **Integration tests:** none.
11. **Manual:** none beyond the tests. Optionally run `FileTransferRules.sha256Hex` on a local file in jshell (`--class-path shared/target/classes;<gson jar>`) and compare with `Get-FileHash`.
12. **Commands:** `.\mvnw.cmd -o -pl shared test "-Dtest=FileRecordTest,FileTransferRulesTest*"`.
    - Use a comma: Surefire 3.5.2 rejects `A+B`.
    - The trailing `*` includes the `@Nested` classes.
    - `-o` (offline) prevents downloads while C: is nearly full.

**S02 outcome (2026-12-02).**
- **Files:**
  - `shared/model/FileRecord.java`
  - `shared/protocol/FileTransferRules.java`
  - `shared/src/test/java/lk/studylink/shared/model/FileRecordTest.java`
  - `shared/src/test/java/lk/studylink/shared/protocol/FileTransferRulesTest.java`
- **`FileRecord(String fileId, String name, long size, String sha256, long uploadedAtEpochMs)`:**
  - A record. Its compact constructor validates every component and throws NPE/IAE, following the `RoomBinding`/`ChatEvent` style.
  - It **never trims**. It requires a valid ID, a valid name, `size >= 1`, a **canonical lowercase** digest and a timestamp `>= 0`.
  - Gson 2.13 serializes it as exactly the 5 contract fields in component order. `fromJson` runs the constructor, so invalid JSON throws.
- **`FileTransferRules` (final utility class):**
  - Constants: `ERR_INVALID_FILE="INVALID_FILE"`; `ERR_TOO_LARGE` and `ERR_BAD_REQUEST`, which alias the `ChatProtocol` constants; `MAX_DISPLAY_NAME_UTF8_BYTES=100`; `ALLOWED_EXTENSIONS=List.of(".pdf",".txt")`; `SHA256_HEX_LENGTH=64`; `FILE_ID_PREFIX="f-"`; `FILE_ID_PATTERN`.
  - Name: `Optional<String> validateDisplayName(String)` throws NPE on `null`. `boolean isValidDisplayName(String)` returns `false` for `null`.
  - Size: `Optional<String> validateSize(long)` uses `ProtocolConstants.MAX_FILE_UPLOAD_BYTES`. `validateSize(long size, long maxBytes)` throws IAE if `maxBytes < 1`.
  - Digest: `boolean isValidSha256Hex(String)`, `boolean isCanonicalSha256Hex(String)`, `Optional<String> validateSha256(String)` (`null` gives `BAD_REQUEST`), and `String normalizeSha256(String)` (IAE if invalid).
  - ID: `String newFileId()` and `boolean isValidFileId(String)`.
- **Deviation from the S02 list above:**
  - `newSha256()`, `toHex(byte[])` and `sha256Hex(Path)` were **deferred** at the user's instruction: no digest computation and no file-system code in S02.
  - Add them in the first stage that needs them: S04/S07 server streaming hash, S10 client upload digest. Put them in `FileTransferRules` to avoid duplication.
13. **Done when:** all shared tests pass.
14. **Risks:** the class name may clash with a future helper. Check before creating.
15. **Report:** exact signatures.

### S03 — Shared `FileProtocol`
1. **Objective:** builders and parsers for every D1 message.
2. **Why:** a single contract implementation for both endpoints.
3. **Prerequisites:** S01, S02.
4. **Files:** `shared/protocol/FileProtocol.java` and `FileProtocolTest`.
5. **Responsibilities:**
   - Constants: `OP_FILE_LIST/PUT/GET`, `STATUS_READY/COMMITTED/SENDING`, and error codes (reuse the string values: `ERR_BAD_REQUEST`, `ERR_STALE_BINDING`, `ERR_TOO_LARGE`, `ERR_INVALID_FILE`, `ERR_ROOM_FILE_LIMIT`, `ERR_BUSY`, `ERR_FILE_NOT_FOUND`, `ERR_STORAGE_ERROR`, `ERR_UNSUPPORTED_OP`, `ERR_UNSUPPORTED_VERSION`).
   - Request builders: `buildListRequest(id, binding)`, `buildPutRequest(id, binding, name, size, sha256)`, `buildGetRequest(id, binding, fileId)`.
   - Response builders: `buildReadyResponse(id)`, `buildCommittedResponse(id, FileRecord)`, `buildSendingResponse(id, FileRecord)`, `buildListResponse(id, roomId, List<FileRecord>)`. Error envelopes delegate to `ChatProtocol.buildErrorResponse`.
   - Parsers: `parseBinding(JsonObject data)` → `RoomBinding` (throws `FrameFormatException`), `parsePutMetadata`, `parseFileRecord`, `parseFileList`, `readStatus`/`readErrorCode`.
   - Reuse `ChatProtocol`'s strict extractors and version check by delegation. Do not copy them.
6. **Excluded:** sockets and disk.
7. **SRS:** §6.3, R01, R03, R04, R06.
8. **Unit tests:**
   - Round-trip every builder and parser.
   - Malformed input: missing or wrong-typed fields, revision 0, `size` as a fractional number, bad digest.
   - Every message survives `FrameCodec.encodeFrameBytes` / `decodePayloadBytes`.
   - `null` id in a BUSY error envelope round-trips (FrameCodec preserves `JsonNull`).
9–10. **Integration tests:** none.
11. **Manual:** none (pure logic).
12. **Commands:** `.\mvnw.cmd -o -pl shared test "-Dtest=FileProtocolTest*"`, then `.\mvnw.cmd -o -pl shared verify` and `.\mvnw.cmd -o test-compile`.

**S03 outcome (2026-12-02).**
- **Files:**
  - `shared/protocol/FileProtocol.java`
  - `shared/protocol/FileProtocolException.java`
  - `shared/src/test/java/lk/studylink/shared/protocol/FileProtocolTest.java` (161 tests)
- **Design:**
  - The request parser returns a sealed `FileRequest` (`ListRequest` / `PutRequest` / `GetRequest` records).
  - It throws `FrameFormatException` when the request has no valid `id`; the server then closes without a response (C1).
  - It throws `FileProtocolException(code, requestId, message)` for every coded rejection. The server answers with `buildErrorResponse(e)`.
  - Client response parsers return typed values. They throw `FileProtocolException` when the server replied `ok:false`, and `FrameFormatException` when the response is malformed or does not match the request.
- **Deviations from the S03 list above:**
  - The plan said to reuse `ChatProtocol.extractStrictLong` and `hasSupportedProtocolVersion`. I did **not** reuse them, because both are verifiably non-exact (checked with jshell on 2026-12-02):
    - `extractStrictLong` wraps `18446744073709551617` to `1` and `2^63` to `Long.MIN_VALUE`.
    - `hasSupportedProtocolVersion` accepts `1.0000000000000001`.
  - `FileProtocol` therefore uses private exact `BigDecimal` checks.
  - An integral `size` outside the `long` range is clamped by sign, so it gives `TOO_LARGE` or `INVALID_FILE` and is never wrapped. A `revision` or record number outside the range is rejected as malformed.
  - `ChatProtocol.extractStrictString`, `buildSuccessResponse` and `buildErrorResponse` **are** reused. `ChatProtocol` itself is unchanged; this is reported to M5.
  - `parseBinding(JsonObject, String requestId)` throws `FileProtocolException(BAD_REQUEST)`, not `FrameFormatException`, so the error can be answered with the request `id`.
  - `readStatus` and `readErrorCode` were replaced by typed parsers plus the exception.
13. **Done when:** tests pass and the payloads match protocol.md §3.4 exactly.
14. **Risks:** drift from protocol.md. The tests should assert JSON text for one example of each message.
15. **Report:** the full public API.

### S04 — Server `RoomFileStore` foundation
1. **Objective:** disk storage, staging, atomic commit and the in-memory catalogue (no networking).
2. **Why:** isolates the hardest correctness logic (F09, F10) so it can be unit-tested.
3. **Prerequisites:** S02.
4. **Files:** `server/src/main/java/lk/studylink/server/files/RoomFileStore.java` (+ `StagedUpload` nested or separate class, `FileStoreException` carrying an error code), and `server/src/test/java/lk/studylink/server/files/RoomFileStoreTest.java`.
5. **Responsibilities:**
   - Constructor `(Path dataDir, List<RoomDefinition> rooms, int maxFilesPerRoom, long maxFileSizeBytes)`; creates `staging/` and `rooms/<id>/`.
   - `StagedUpload beginUpload(String roomId, String name, long size, String sha256)`: creates a unique staging directory and exposes an `OutputStream` that hashes while writing and counts bytes.
   - `StagedUpload.verify()`: checks count and digest; on failure throws `INVALID_FILE`.
   - `FileRecord commit(StagedUpload)`: under the catalogue lock, applies the authoritative 25 limit, writes `bundle.json`, does an `ATOMIC_MOVE` and inserts into the catalogue. **This is the method passed to `executeIfCurrent` in S07.**
   - `StagedUpload.discard()`: idempotent recursive delete.
   - `List<FileRecord> list(String roomId)`: an immutable snapshot, sorted (D7).
   - `Optional<StoredFile> find(String roomId, String fileId)`: checks the ID regex and room match; returns the record and the content path.
   - `int committedCount(String roomId)`.
   - Path safety (D7). `bundle.json` is written with Gson.
6. **Excluded:** startup recovery of existing bundles (S05), sockets, membership.
7. **SRS:** R02, R18, R21–R24, R27 (storage part).
8. **Unit tests** (`@TempDir`):
   - Commit, list and find.
   - Wrong digest, short byte count and over-long count rejected, with staging gone.
   - Two equal names give distinct IDs.
   - The 26th commit gives `ROOM_FILE_LIMIT` with staging deleted.
   - `find` with another room's ID → empty.
   - Malformed ID → empty.
   - Unknown room → error.
   - The committed directory contains exactly `content.bin` and `bundle.json`.
   - Concurrent commits (8 threads at the limit edge) never exceed 25.
9–10. **Integration tests:** none.
11. **Manual:** run the test, then inspect a kept temp dir by temporarily printing the path. Do not commit the print.
12. **Commands:** `.\mvnw.cmd -o -pl server -am test "-Dtest=RoomFileStoreTest*" -Dsurefire.failIfNoSpecifiedTests=false`. `-am` is required, because `shared` is not installed in `~/.m2`.

**S04 outcome (2026-12-02).**
- **Files:**
  - `server/files/RoomFileStore.java`
  - `server/files/FileStoreException.java` (`errorCode()` + message)
  - `RoomFileStoreTest` (67 tests)
  - `FileTransferRules` gains the deferred `newSha256()`, `toHex(byte[])`, `sha256Hex(Path)` and `DIGEST_BUFFER_BYTES = 65536`, with 5 new tests in `FileTransferRulesTest$Digest`.
- **API:**
  - Constructors: `RoomFileStore(StudyLinkConfig)` and `RoomFileStore(Path dataDir, List<RoomDefinition>, int maxFilesPerRoom, long maxFileSizeBytes)`, both `throws IOException`.
  - Upload: `StagedUpload beginUpload(roomId, name, size, sha256)`, then `StagedUpload.openOutputStream()` → `StagedUpload.verify()` → `FileRecord commit(StagedUpload)`; `StagedUpload.discard()` at any point.
  - Queries: `List<FileRecord> list(roomId)`, `Optional<StoredFile> find(roomId, fileId)`, `int committedCount(roomId)`.
  - `record StoredFile(FileRecord record, Path contentPath)`.
- **Deviation — verification split from commit:**
  - The S04 prompt listed digest re-computation as a commit step. Re-hashing up to 5 MiB under `executeIfCurrent` would hold the global registry lock, so the work is split.
  - `StagedUpload.verify()` runs **outside locks**: close + fsync, byte count, SHA-256 re-read from disk, `bundle.json` written + fsynced. `uploadedAtEpochMs` is taken here, immediately before publication.
  - `commit()` runs under the catalogue lock: authoritative limit, no-overwrite check, single `ATOMIC_MOVE`, catalogue insert.
  - **S07 must call `upload.verify()` before `executeIfCurrent(binding, () -> store.commit(upload))`.**
- **Room-ID safety:** `ConfigLoader` accepts any non-blank room ID, so the store rejects any ID not matching `^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$`, Windows device names (`con`, `nul`, `com1`…), and IDs that are duplicates ignoring case. The defaults `netprog`, `revision` and `workshop` pass.
- **Atomic move:** a directory `ATOMIC_MOVE` was observed working on Windows 11 / NTFS (test `hostFileSystemSupportsAtomicDirectoryMove`). An `AtomicMoveNotSupportedException` gives `STORAGE_ERROR` with no fallback.
13. **Done when:** all of the above pass on Windows.
14. **Risks:**
    - Windows `ATOMIC_MOVE` on directories: verify it in a test.
    - Open file handles block deletes on Windows. Always close streams in `finally`.
15. **Report:** the store API, the layout and the locking rule (registry → catalogue).

### S05 — `RoomFileStore` startup recovery and persistence
1. **Objective:** rebuild the catalogue from disk and discard incomplete data.
2. **Why:** F14 and T10.
3. **Prerequisites:** S04.
4. **Files:** `RoomFileStore` (a `recover()` step called from the constructor or a static `open(...)`) and `RoomFileStoreRecoveryTest`.
5. **Responsibilities:**
   - Apply the D7 recovery rules: clear `staging/`; validate each bundle (ID regex, `bundle.json` fields, `fileId`/`roomId` match, content size); delete invalid bundles; skip unknown room directories.
   - Log counts via `System.Logger`.
   - If more than 25 valid bundles exist (edited by hand), load them all but keep refusing new uploads.
6. **Excluded:** networking.
7. **SRS:** F14, R25, R26, Q04.
8. **Unit tests:**
   - Commit 2 files, open a new store instance on the same directory, and both are listed with equal records.
   - A leftover staging directory is removed.
   - A bundle missing `bundle.json`, a bundle with a truncated `content.bin`, a bundle with a mismatched `fileId`, and a junk directory name are each discarded.
   - An unknown room directory is ignored.
9–10. **Integration tests:** none.
11. **Manual:** none until S09. Then run the restart check in §5.4(3).
12. **Commands:** narrow test, then `clean verify`.
13. **Done when:** recovery tests pass.
14. **Risks:** deleting a user's data by mistake. Restrict deletion to `staging/` and to directories under configured room directories that fail validation.
15. **Report:** the recovery rules as implemented.

**S05 outcome (2026-12-02).**
- **Where recovery runs:** in the constructor, after the directories are created. `RoomFileStore.recover()` is private. The result is exposed as `public RecoveryReport recoveryReport()`, a record of `(int stagingEntriesRemoved, Map<String,Integer> recoveredPerRoom, List<String> rejected)` with a `recoveredTotal()` method. Each `rejected` entry has the form `"<roomId>/<entry>: <reason>"`, and content is never logged.
- **Staging:**
  - Every child of `staging/` is deleted; the directory itself is kept.
  - Any failure, or a non-empty `staging/` afterwards, throws an `IOException`, and startup aborts.
- **Room directories:**
  - `staging/`, `rooms/` and every configured room directory must be *real* directories: not a symlink and not another reparse point (`isOther()`, which covers Windows junctions). Otherwise startup aborts **before anything is deleted inside them**.
  - Directories of rooms that are not configured, and any other files under `data.dir`, are never visited.
- **Bundle validation.** Every child of a configured room directory is checked, in this order:
  1. its name passes `isValidFileId`;
  2. it is a real directory;
  3. `bundle.json` is a regular file of 1–16,384 bytes;
  4. `bundle.json` is strict JSON, parsed with `FrameCodec.decodePayloadBytes`: lenient syntax, trailing garbage and non-object roots are rejected;
  5. its key set is **exactly** the six fields;
  6. `roomId` is a strict string;
  7. `FileProtocol.parseFileRecord` succeeds (strict types; `FileRecord` rules for name, size ≥ 1, lowercase digest and timestamp ≥ 0);
  8. `fileId` equals the directory name, and `roomId` equals the room;
  9. `content.bin` is a regular file (not a link or reparse point) whose size equals `size`.
- **Invalid entries:**
  - They are deleted with `deleteTreeNoFollow`, which deletes links and junctions themselves and never descends into them, and checks every path with `startsWith(base)`.
  - If an invalid entry cannot be deleted, startup aborts with `"Cannot remove invalid file bundle <room>/<entry> (...)"`.
  - Stray regular files in a room directory also count as invalid entries.
- **Tolerated by design:**
  - Extra files inside a valid bundle directory are ignored, not deleted, so a `desktop.ini` or `Thumbs.db` cannot destroy a committed file.
  - Content is **not** re-hashed at startup (D7): commits were verified before publication, publication is atomic, and the exact-size check catches truncation.
  - A room above its limit keeps every valid file. `commit` already refuses when `size() >= max`.
- **Operational discard:** `StagedUpload.discard()` now uses the same no-follow deletion. It stays best-effort; leftovers are removed by the next startup.
- **Room-ID alignment (shared change):**
  - `RoomDefinition.isSafeId(String)` and `MAX_ID_LENGTH = 64` were added, and `ConfigLoader.parseRoomsCatalog` now enforces them, including case-insensitive duplicate detection. `RoomFileStore` uses the same helper.
  - The `RoomDefinition` constructor is unchanged, because the client builds `RoomDefinition`s from server responses.
  - All repository configs and tests use the default IDs, which pass.
  - This is documented in `protocol.md` §2, and still needs M1 (group leader) review.
- **Tests:**
  - `RoomFileStoreRecoveryTest`: 49 tests, 4 skipped. The skipped ones are the symlink tests, because this Windows account cannot create symlinks without Developer Mode.
  - **Windows junctions created with `mklink /J` are tested and pass:** in staging, as a bundle directory, and as a room directory.
  - Read-only-file tests prove that cleanup and delete failures abort startup.
  - `RoomIdValidationTest` (shared): 21 tests.
  - The S04 test that asserted an empty catalogue after reopening was updated to assert recovery.
### S06 — `FileTransferServer`: lifecycle, pool, BUSY, dispatch, FILE_LIST
1. **Objective:** a running TCP service with a bounded pool and FILE_LIST.
2. **Why:** establishes the connection model before the data-path operations.
3. **Prerequisites:** S03, S05.
4. **Files:** `server/files/FileTransferServer.java` and `server/files/FileTransferServerTest.java`.
5. **Responsibilities:**
   - **Constructors:** `(StudyLinkConfig, MembershipView, RoomFileStore)` and `(String bindHost, int port, StudyLinkConfig, MembershipView, RoomFileStore)`.
   - **Lifecycle:** `start()`, `isRunning()`, `boundPort()`, `boundAddress()`, idempotent `close()` (D8), and `activeTransferCount()`, all following the `RoomControlServer` style.
   - **Pool:** `new ThreadPoolExecutor(n, n, 0, ms, new ArrayBlockingQueue<>(q), daemonFactory, new AbortPolicy())` with `n` and `q` from config. Busy responder as described in D3.
   - **Per connection:**
     - Socket timeout (`FileTransferServer.IO_TIMEOUT_MS`, e.g. 15 s; package-private setter for tests).
     - Read one frame. Check the version, `id`, `op` and `data`, then parse the binding.
     - `isCurrent` → `STALE_BINDING`.
     - Dispatch by op. `FILE_PUT` and `FILE_GET` return `UNSUPPORTED_OP` for now.
     - `FILE_LIST` writes the list response.
     - Always close the socket in `finally`.
6. **Excluded:** PUT/GET bodies, the invalidation listener, `ServerMain`.
7. **SRS:** R01, R05–R07, R12–R14, R28, Q06.
8. **Unit tests:** none required beyond the integration tests.
9. **Integration tests** (port 0, `@TempDir`):
   - List an empty room. List after seeding through `RoomFileStore` commit (room isolation).
   - Stale binding after re-join. Bad version, missing `id` and unknown op → correct codes.
   - Malformed frame → connection closed.
   - **BUSY:** open 12 sockets that send nothing (4 block in `readFrame` and 8 queue); the 13th gets `BUSY` (id `null` or echoed). After the 4 blocked sockets close or time out, new requests succeed.
   - `close()` releases the port and closes the queued sockets.
10. See 9.
11. **Manual:** before S09 there is no packaged entry point, so the tests are the verification. Optionally start the server in jshell with the server JAR on the class path.
12. **Commands:** `.\mvnw.cmd -o -pl server -am test "-Dtest=FileTransferServerTest*" -Dsurefire.failIfNoSpecifiedTests=false`.
    - If a local StudyLink server is running, the full build fails only M5's fixed-port test, and the locked JAR also prevents packaging.
    - Use `.\mvnw.cmd -o test '-Dtest=!ChatServerIntegrationTest#bindsToConfiguredDefaultPort45402AndServesClient' -Dsurefire.failIfNoSpecifiedTests=false`, or stop the local server first.

**S06 outcome (2026-12-02).**
- **Files:** `server/files/FileTransferServer.java` and `FileTransferServerTest` (27 tests).
- **Constructors:**
  - `FileTransferServer(StudyLinkConfig, MembershipView, RoomFileStore)`
  - `FileTransferServer(String bindHost, int port, StudyLinkConfig, MembershipView, RoomFileStore)`
  - The constructor throws `IllegalArgumentException` if the store does not manage every configured room.
- **API:** `start()` (throws `IOException`; `IllegalStateException` if already started or closed), `isRunning()`, `boundPort()`, `boundAddress()`, `openConnectionCount()`, idempotent `close()`.
- **Constants:** `DEFAULT_IO_TIMEOUT_MS = 15000`, `BUSY_QUEUE_CAPACITY = 16`.
- **Package-private test hooks:** `setIoTimeoutMillis`, `setBusyTimeoutsMillis`, `setBusyResponderGate`, `activeWorkerCount`, `queuedConnectionCount`, `busyQueueSize`, `threadsTerminated`.
- **Threads** (all daemon):
  - acceptor `studylink-files-acceptor-<port>`;
  - workers in a `ThreadPoolExecutor(n, n, ArrayBlockingQueue(q), AbortPolicy)` named `studylink-files-worker-<port>-k`;
  - BUSY responder `studylink-files-busy-<port>`, with a queue of 16.
- **BUSY (D3, as designed):**
  - The responder reads the request with a 1 s timeout and echoes `id`, or sends `null`.
  - It writes `BUSY` ("… busy (4 active, 8 queued); retry shortly"), calls `shutdownOutput`, drains for up to 500 ms (at most 64 KiB) and closes.
  - If its queue is full, the acceptor closes the socket at once.
- **Worker order:**
  1. `SO_TIMEOUT` of 15 s.
  2. `FrameCodec.readFrame` on the raw socket stream. There is no buffering on input, so S07 can read raw bytes after the frame.
  3. `FileProtocol.parseRequest(frame, config.maxFileSizeBytes())`.
  4. `isCurrent` → `STALE_BINDING`.
  5. Dispatch:
     - `FILE_LIST`: `store.list(roomId)` → `buildListResponse`. An `IllegalArgumentException` from an unknown room becomes `STORAGE_ERROR` (host misconfiguration, logged).
     - `FILE_PUT` / `FILE_GET`: `UNSUPPORTED_OP` placeholders, sent after validation and the membership check. Neither creates staging nor touches the store.
- **Shutdown (D8):** listener closed → `shutdownNow()` (queued tasks' sockets closed) → responder interrupted and its queue closed → all tracked sockets closed → bounded waits of 3 s for the workers, the responder and the acceptor.
  - An acceptor race is handled: a socket accepted during `close()` is closed by the acceptor itself.
- **Deviation from D8:** none. **Deviation from D3:** the drain step is bounded at 500 ms and 64 KiB; D3 just said "briefly".
- **Test design:**
  - Saturation is deterministic. Silent clients park the 4 workers in `readFrame`; the test waits for the exact counters (4 active / 8 queued / 16 BUSY-queued); a latch gate holds the BUSY responder.
  - Checked behaviour: `BUSY` with echoed id; `BUSY` with null id; overflow closed with no frame; holders released and all 12 served; 0 open sockets.
  - Shutdown: 4 active + 8 queued + 3 BUSY-queued all closed in well under 10 s; threads terminated; the port refuses new connections.
13. **Done when:** all tests pass, including the deterministic BUSY test.
14. **Risks:**
    - BUSY test flakiness. Use latches and a short `IO_TIMEOUT_MS`; never use sleeps as assertions.
    - Windows connection reset. That is why the busy responder exists.
15. **Report:** constructor signatures, timeouts and test helpers (a `RawFilePeer`-style helper inside the test).

### S07 — Server FILE_PUT upload pipeline
1. **Objective:** the full upload path from D1.
2. **Why:** F09 and F10.
3. **Prerequisites:** S06.
4. **Files:** `FileTransferServer` (PUT handler) and `FileTransferServerUploadTest`.
5. **Responsibilities:**
   1. Parse the metadata, validate the name, size and digest (`FileTransferRules`), and check the binding.
   2. Soft limit check → `READY`.
   3. Copy exactly `size` bytes from the socket into `StagedUpload` in 64 KiB chunks (never buffer the whole file).
   4. EOF or timeout → `INVALID_FILE` (best effort), then discard.
   5. `verify()`.
   6. `membership.executeIfCurrent(binding, () -> store.commit(staged))`. If empty → `STALE_BINDING` and discard. `FileStoreException` → its code (`ROOM_FILE_LIMIT`/`STORAGE_ERROR`).
   7. Send `COMMITTED`. Every failure path discards staging in `finally`.
6. **Excluded:** GET and the invalidation listener.
7. **SRS:** R03, R08, R09, R15–R20, R23, R27, R28; T08 server side.
8–10. **Integration tests:**
   - Upload a TXT and a PDF and verify the listed records.
   - The 5 MiB boundary (exactly the max) is accepted; max + 1 → `TOO_LARGE` before `READY`.
   - Empty → `INVALID_FILE`. Bad extension/name → `INVALID_FILE`.
   - Wrong digest → `INVALID_FILE` and not listed.
   - Client closes mid-stream → not listed and the staging directory is empty.
   - Re-join a different room mid-stream (before the last byte) → `STALE_BINDING`, not listed in either room.
   - Equal names → two IDs.
   - 26th upload → `ROOM_FILE_LIMIT`.
   - Two parallel uploads both commit.
11. **Manual:** tests only until S09/S10.
12. **Commands:** `.\mvnw.cmd -o -pl server -am test "-Dtest=FileTransferServerUploadTest*,FileTransferServerTest*" -Dsurefire.failIfNoSpecifiedTests=false`, then `.\mvnw.cmd -o verify`.
13. **Done when:** all pass, and the staging directory is empty after every test.
14. **Risks:** the commit's duration under the registry lock. Assert it is just a move plus an insert.
15. **Report:** the exact error-message texts used.

**S07 outcome (2026-12-02).**
- **Files:**
  - `FileTransferServer`: `handlePut`, `receiveRawBytes`, `storeError`, `trySend`, `COPY_BUFFER_BYTES = 65536`, and the package-private `setStagedOutputDecorator` test seam.
  - `FileTransferServerUploadTest` (29 tests).
  - `FileTransferServerTest`: the PUT half of the S06 placeholder test was removed, because PUT is now real; the GET half and its "store unchanged" assertion are kept.
- **Flow:**
  1. Parse, then `isCurrent` (S06).
  2. Soft limit check `committedCount >= maxFilesPerRoom` → `ROOM_FILE_LIMIT`.
  3. `beginUpload`. A `FileStoreException` is mapped to its code. These checks send no `READY`, and nothing is staged for a limit error.
  4. Send and flush `READY`.
  5. Copy exactly `size` bytes from the **unbuffered** socket stream in 64 KiB chunks; nothing is read past `size`.
  6. `verify()` runs outside locks.
  7. `membership.executeIfCurrent(binding, () -> store.commit(upload))`; `E` is inferred as `FileStoreException`.
  8. An empty result → `STALE_BINDING` ("Room binding changed before the upload could be published"). `FileStoreException` → its code. Success → `COMMITTED`.
  9. `upload.discard()` always runs in `finally`.
- **Error texts:**

  | Situation | Response |
  |---|---|
  | EOF before `size` | `INVALID_FILE` "Upload truncated after N of M bytes" |
  | Socket timeout | `INVALID_FILE` "Upload truncated or stalled after N of M bytes" |
  | Other socket read failure | No response (connection unusable) |
  | Staging write or close failure | `STORAGE_ERROR` "Could not write the upload to storage" |
  | `verify()` failure | The store's code and text ("Upload truncated after…", "Upload exceeded…", "SHA-256 mismatch") |
  | Any other `STORAGE_ERROR` from the store | Generic "The host could not store the file; try again later" (the store's text may contain host paths; it is logged instead) |

  Error frames after `READY` are best-effort (`trySend`).
- **Deviation / addition:** after a disk write failure, the server **keeps reading and discarding** the remaining declared bytes, still bounded by `size` and the per-read timeout, before replying `STORAGE_ERROR`. Otherwise closing with unread data causes a TCP reset that can destroy the error frame on Windows. There is no deviation from D5 or D7. D6 (abort on invalidation during streaming) remains S08; until then, invalidation is caught at the guarded commit.
- **Deterministic tests:** a test-only `GatedMembership` (a `MembershipView` that delegates to the real registry) parks `executeIfCurrent` calls, which happen only after the bytes are received and verified.
  - Membership-change tests (switch, re-join the same room, leave, close session) → `STALE_BINDING`, nothing published, staging empty.
  - The 24-file race releases two verified uploads together → exactly one `COMMITTED` and one `ROOM_FILE_LIMIT`, 25 files and 25 directories.
  - No production hook is needed except the stream decorator, which simulates disk failures.

### S08 — Server FILE_GET + invalidation abort
1. **Objective:** streamed verified downloads, and cancellation of transfers on a room change.
2. **Why:** F08, T12 and §6.4.
3. **Prerequisites:** S07.
4. **Files:** `FileTransferServer` (GET handler, active-transfer registry, `BindingInvalidationListener` registered in `start()` and removed in `close()`) and `FileTransferServerDownloadTest`.
5. **Responsibilities:**
   - **GET:** validate the binding. `store.find(binding.roomId(), fileId)` → `FILE_NOT_FOUND`. Send the `SENDING` header, stream `content.bin` in 64 KiB chunks, flush and close.
   - **Active transfers:** register each PUT and GET socket under its `RoomBinding`. The listener closes the matching sockets (D6).
6. **Excluded:** `ServerMain` and the client.
7. **SRS:** R04, R10, R11, F08.
8–10. **Integration tests:**
   - Upload, then download from a different student in the same room: bytes and digest match.
   - A student in another room using that ID → `FILE_NOT_FOUND`.
   - Unknown or malformed ID → `FILE_NOT_FOUND`.
   - Stale binding → `STALE_BINDING`.
   - Invalidation during a slow upload (the client sends half, then the server-side `joinRoom` switch) → socket closed and nothing committed.
   - Invalidation during a download → socket closed.
   - Listener removed after `close()`.
11. **Manual:** tests only until S09/S10.
12. **Commands:** narrow test, then `clean verify`.
13. **Done when:** all pass, and the server side of T12 is demonstrated in tests.
14. **Risks:** listener callbacks race with normal completion. Closing an already-finished socket must be harmless.
15. **Report:** the public API of `FileTransferServer`.


**S08 outcome (2026-12-02).**
- **Files:**
  - `FileTransferServer`: `handleGet`; `registerTransfer`, `unregisterTransfer`, `onBindingInvalidated`; the watchdog methods; `FILE_NOT_FOUND_MESSAGE`; and the package-private seam `setDownloadOutputDecorator` plus diagnostic counters.
  - `FileTransferServerDownloadTest` (18 tests).
  - `FileTransferServerTest`: the GET placeholder test now asserts a real download.
  - `FileTransferServerUploadTest`: the membership-change test was extended (see below).
- **`FILE_GET`:**
  1. A malformed, unknown or other-room ID gets one identical `FILE_NOT_FOUND` "No such file in this room". An unknown room in the store gives `STORAGE_ERROR`.
  2. The content is opened **before** `SENDING`. Failure gives `STORAGE_ERROR` "The host could not read the file; try again later", with no paths.
  3. `SENDING` is flushed, then exactly `size` bytes are streamed in 64 KiB chunks through `downloadOutputDecorator.apply(socket.getOutputStream())`, then flushed.
  4. After `SENDING`, any failure (read error, early EOF of the stored file, cancellation, watchdog, shutdown) only closes the connection; no frame is appended.
- **Cancellation (D6):**
  - Active transfers are tracked in a `ConcurrentHashMap<RoomBinding, Set<Socket>>`. `compute` adds to the binding's set; `computeIfPresent` removes the socket and drops the set atomically once it is empty. `FILE_LIST` is never tracked.
  - Sequence: initial `isCurrent` → register → **re-check `isCurrent`** (stale → best-effort `STALE_BINDING`, no `READY`/`SENDING`) → dispatch → unregister in `finally`.
  - Why no invalidation can be missed: the registry changes state under its lock and then notifies listeners after unlocking. Registration happens-before the re-check, so either the re-check sees the binding as stale, or the listener (ordered after the change) sees the registered socket.
  - The listener is added once in `start()` (guarded by an `AtomicBoolean`) and removed in `close()`. It only closes sockets of the exact invalidated binding, catching exceptions per socket. It runs on the invalidating thread, outside the registry lock.
  - Workers then fail their read or write and clean up (upload `discard()`, download stream closed).
  - The final `executeIfCurrent(binding, () -> store.commit(upload))` guard is unchanged and still mandatory.
- **Watchdog:**
  - One daemon `ScheduledExecutorService` thread, `studylink-files-watchdog-<port>`, with a fixed-delay sweep every `clamp(ioTimeoutMs/4, 10..1000)` ms.
  - Each active download maps its socket to an `AtomicLong` of the `System.nanoTime()` of its last successful write. The entry is created before `SENDING`, updated after `SENDING` and after every chunk, and removed in `finally`.
  - A download with no progress for `ioTimeoutMs` (default 15 s) is removed and its socket closed, which unblocks the write. `remove(key, value)` avoids racing with a completion.
  - No per-download tasks exist. A failing sweep is caught, so the periodic task never dies. The executor is shut down and awaited in `close()`, and `threadsTerminated()` includes it.
- **Behaviour change for S07's tests:** when a binding is invalidated during an upload, the listener now closes the connection, so the client sees the connection end without a `STALE_BINDING` frame (allowed by §3.4.6). The S07 test now runs every scenario twice:
  - with the real listener: no frame, cancellation counted;
  - `/guard-only`, with listener registration withheld: the commit-time guard alone still gives `STALE_BINDING`.
  - Both: nothing published and staging empty.
- **Test seams and limits:**
  - `setDownloadOutputDecorator`, package-private with the identity as default, simulates a reader that stopped reading: the write gate parks payload writes on an interruptible latch. Stalls and cancellation are therefore deterministic, independent of socket buffer sizes.
  - `realBlockedWriteIsReleasedByTheWatchdog` (5 MiB, client receive buffer 4 KiB, no seam) self-skips when the OS buffers absorb the whole file. It ran and passed in some runs and skipped in others on this machine.
  - A test-only race (asserting the cancellation counter before the worker-thread listener had incremented it) was fixed with `waitUntil`. No production change was needed.
### S09 — `ServerMain` integration
1. **Objective:** the packaged server serves 45403.
2. **Why:** makes the server JAR usable for end-to-end checks.
3. **Prerequisites:** S08.
4. **Files:**
   - `server/…/ServerMain.java`: create the store (resolve `config.dataDir()` against the working directory), start order (D9), rollback, shutdown hook, banner.
   - `server/src/test/…/ServerStarterAndSocketSmokeTest.java`: set `data.dir` to the temp directory, add a files-port-occupied rollback test and a files-service liveness check. This is an M1-owned test, a minimal edit justified as a blocker fix.
5. **Responsibilities:** as in D9. Print `[studylink-server] TCP file-transfer service listening on host:port (data: <absolute path>)`.
6. **Excluded:** client code, `FeatureServiceSpec` text changes (optional), README.
7. **SRS:** R35, F14 (runtime).
8–10. **Tests:**
    - The smoke test starts `ServerMain` and does `FILE_LIST` on the files port (empty list, using a binding from `RoomClient`-style raw HELLO/JOIN frames already present in the test helpers).
    - An occupied files port → exit 1 and all other ports released.
11. **Manual:**
    1. Run `clean verify`.
    2. Start the server JAR. The banner shows `M3 files | LISTENING on 127.0.0.1:45403`.
    3. `Get-NetTCPConnection -LocalPort 45403 -State Listen` shows the server's PID.
    4. `var\room-files\staging` and `var\room-files\rooms\{netprog,revision,workshop}` exist.
    5. Ctrl+C prints the stopped lines, and port 45403 is free afterwards.
    6. jshell: connect, join, and send a raw `FILE_LIST` via `FrameCodec` → `ok:true`.
12. **Commands:** `.\mvnw.cmd -pl server -am test -Dtest=ServerStarterAndSocketSmokeTest -Dsurefire.failIfNoSpecifiedTests=false`, then `clean verify` and the four `--help`/`--check-config` commands.
13. **Done when:** all of the above pass.
14. **Risks:** `ServerStarterAndSocketSmokeTest` is M1's file. Keep the edit minimal and report it.
15. **Report:** the forwardable note for M1.

**S09 outcome (2026-12-02).**
- **Files:**
  - `server/ServerMain.java`: start order, rollback, shutdown, banner and recovery summary.
  - `server/src/test/.../ServerStarterAndSocketSmokeTest.java` (M1-owned; minimal edit, see below).
- **Start order** (D9, as implemented):
  1. Rooms (`RoomControlServer.start`).
  2. Chat (`ChatServer.start`).
  3. `new RoomFileStore(config)` (recovery) → `new FileTransferServer(config, registry, store)` → `start()`.
  4. Discovery (`DiscoveryServer.start`).
  - The store is created **after** the rooms and chat ports are bound, so a duplicate launch (for example with the rooms port occupied) fails before its recovery can clear a running server's staging.
- **Rollback:**
  - A store failure (`IOException` / `IllegalArgumentException`) closes chat and rooms. It prints `[studylink-server] Failed to initialize file storage in <absolute data.dir>: <message> (cause: …)` and exits with code 1.
  - A files bind failure closes files, chat and rooms. It prints `Failed to bind TCP file-transfer service on host:port: …` and exits with code 1.
  - A discovery failure closes discovery, then files, chat and rooms.
  - Discovery is never started after an earlier failure, and no banner is printed.
- **Shutdown** (the hook and the normal `finally` path, both idempotent): discovery → files (which also removes its invalidation listener) → chat → rooms.
  - It prints `TCP file-transfer service stopped (host:port).`
- **Banner:**
  - `Durable data dir` shows the store's absolute root.
  - M3 row: `M3 files | port <config> | … | LISTENING on <host>:<bound port>`.
  - `[studylink-server] TCP file-transfer service listening on <host>:<bound port> (data: <absolute path>)`.
  - `[studylink-server] File store recovery: N file(s) recovered {room=n,…}, M invalid bundle(s) removed, K incomplete upload(s) cleared` (counts only; per-bundle reasons are in the store's WARNING log).
- **Ports:** `FileTransferServer(config, …)` binds `server.host:port.files`. The default (45403) is unchanged. `HELLO` still advertises `config.filesPort()`, which the smoke test asserts.
- **Smoke-test edit (M1-owned file):**
  - `writeTempConfigWithPorts` now writes a per-config absolute `data.dir` under `@TempDir` (previously `var/room-files`, relative to the working directory).
  - The subprocess test asserts the M3 listening line and banner row, a TCP connect, and `FILE_LIST`.
  - The in-process test does HELLO/JOIN → `FILE_LIST` (and checks the advertised `filesTcp`), checks the `@TempDir` data layout, the stopped line, port release, no surviving `studylink-files-*` threads, and that no `var/` was created.
  - Two new tests: files port occupied → exit code 1, rooms and chat released, discovery UDP port never bound; `data.dir` is a regular file → exit code 1 with the root cause shown, all ports free, the file untouched.
- **Known notes:**
  - Two server processes configured with the same `data.dir` **and** different ports would both run recovery on one directory. A data-dir lock file would prevent that (future M3 hardening; not added because S09 must not change `RoomFileStore`).
  - The store's own INFO recovery log line duplicates the banner summary on stderr.

### S10 — Client `FileClient`: core, list, upload
1. **Objective:** the client network layer for list and upload.
2. **Why:** the UI needs a tested blocking API.
3. **Prerequisites:** S03, S08 (server complete).
4. **Files:**
   - `client/files/FileClient.java`, `client/files/FileTransferException.java` (carries an optional error code, `isBusy()`), `client/files/TransferProgressListener.java` (`void onProgress(long transferred, long total)`), `client/files/TransferCancellation.java` (holds the socket; `cancel()` closes it; `isCancelled()`).
   - `client/src/test/…/files/FileClientUploadTest.java`, which uses the real `FileTransferServer` via the test-scope dependency.
5. **Responsibilities:**
   - Constructor `FileClient(String host, int port, int connectTimeoutMs, int ioTimeoutMs)`, plus a convenience constructor `FileClient(String host, int port, StudyLinkConfig)`.
   - `List<FileRecord> list(RoomBinding)`.
   - `FileRecord upload(RoomBinding, Path, TransferProgressListener)` and an overload with `TransferCancellation`:
     1. Validate the name and size locally.
     2. Pre-compute the SHA-256 by streaming the file.
     3. PUT, wait for `READY`, stream the bytes with progress, and read `COMMITTED`.
     4. Return the record only after commit.
   - Map error envelopes to `FileTransferException(code)`. A BUSY with a `null` id counts as BUSY.
   - Fresh socket per call, bounded timeouts, always closed.
6. **Excluded:** download (S11), Swing.
7. **SRS:** R03, R05, R13, R20, R28, R30, R39.
8–10. **Integration tests:**
    - Upload, then list.
    - BUSY surfaced as `isBusy()` (saturate the server with held sockets).
    - Stale binding → exception code.
    - Over-size file rejected locally.
    - Progress callbacks are monotonic and end at the total.
    - Cancellation mid-upload → exception, and the server lists nothing.
11. **Manual:**
    1. Build and start the server JAR.
    2. In jshell (§5.4): `rc.connect`, `var b = rc.join("revision")`, `var fc = new FileClient("127.0.0.1", 45403, cfg)`, `fc.upload(b, Path.of("C:/path/sample.pdf"), (d,t)->System.out.println(d+"/"+t))`, then `fc.list(b)`.
    3. Check `var\room-files\rooms\revision\<fileId>\` and compare `Get-FileHash`.
12. **Commands:** `.\mvnw.cmd -pl client -am test -Dtest=FileClientUploadTest -Dsurefire.failIfNoSpecifiedTests=false`, then `clean verify`.
13. **Done when:** tests pass and the manual jshell upload is visible on disk with a matching hash.
14. **Risks:** client timeouts versus server queue waits. The `ioTimeoutMs` default must exceed the expected queue wait (e.g. 30 s).
15. **Report:** the exact API and the updated jshell snippet.

**S10 outcome (2026-12-02).**
- **Files** (all in `client/files`):
  - `FileClient.java`
  - `FileTransferException.java`
  - `TransferProgressListener.java`
  - `TransferCancellation.java`
  - Tests: `FileClientTest` (38, scripted loopback server) and `FileClientIntegrationTest` (6, real `FileTransferServer` / `RoomFileStore` / `RoomSessionRegistry` / `RoomControlServer` + `RoomClient`).
- **API:**
  - Construction:
    - `new FileClient(String host, int port, StudyLinkConfig config)`, with no room tracking.
    - `new FileClient(host, port, config, Supplier<Optional<RoomBinding>> currentBinding)`.
    - **`FileClient.forRoomClient(RoomClient, StudyLinkConfig)`**: the control connection's host, the `HELLO`-advertised `filesTcp` (otherwise `config.filesPort()`), and `roomClient::currentBinding`. It throws `IllegalStateException` if the room client is not connected.
  - Operations:
    - `List<FileRecord> list(RoomBinding)`, returning an immutable list.
    - `FileRecord upload(RoomBinding, Path)`.
    - `upload(binding, path, TransferProgressListener)`.
    - `upload(binding, path, TransferProgressListener, TransferCancellation)`.
  - Accessors: `host()`, `port()`, `maxFileSizeBytes()`.
  - Constants: `DEFAULT_CONNECT_TIMEOUT_MS = 3000` (from `RoomClient`), `DEFAULT_FIRST_RESPONSE_TIMEOUT_MS = 60000` (allows for queueing), `DEFAULT_IO_TIMEOUT_MS = 30000` (per read after `READY` and while waiting for `COMMITTED`), `TRANSFER_BUFFER_BYTES = 65536`.
- **Errors:** `FileTransferException(Kind, errorCode, message, cause, outcomeUncertain)`.
  - `Kind` is one of `LOCAL_VALIDATION`, `SERVER_REJECTED`, `PROTOCOL_VIOLATION`, `CONNECTION_FAILED`, `BINDING_CHANGED`, `SOURCE_CHANGED`, `CANCELLED`.
  - `errorCode()` is an `Optional` protocol code. Also `isBusy()` and `isOutcomeUncertain()`.
  - Messages never contain local absolute paths.
- **Upload:**
  1. Local checks: `Files.isRegularFile` (it follows links: the user chose the file, and it is only read), then `validateDisplayName` on the file name, `validateSize(size, config.maxFileSizeBytes())`, a streamed `sha256Hex`, and a size re-check.
  2. Binding check (supplier).
  3. Connect (3 s), then send `FILE_PUT` and flush.
  4. Read `READY` on the unbuffered stream (60 s). A rejection means no byte is sent.
  5. Stream exactly `size` bytes in 64 KiB chunks, with progress.
     - A short source file → `SOURCE_CHANGED`, socket closed without flushing.
     - A longer file is never read past `size`.
     - A write failure → read one error frame within a 2 s grace period → `SERVER_REJECTED`, or `CONNECTION_FAILED` / `BINDING_CHANGED` / `CANCELLED`.
  6. Read `COMMITTED` (30 s). A loss here → `outcomeUncertain = true` ("Refresh the file list before trying again"), and there is **never an automatic retry**.
  7. The receipt must match the name, size and digest, or `PROTOCOL_VIOLATION` (uncertain).
  8. Re-check the binding → `BINDING_CHANGED` if the user left the room.
- **List:** binding check → `FILE_LIST` → `parseListResponse` (strict) → reject a different `roomId` → binding re-check → return.
- **How S12 should use it:**
  - Create the client with `FileClient.forRoomClient(roomClient, config)` once per connection.
  - Run `list` / `upload` on a background executor, never on the EDT.
  - Marshal `TransferProgressListener` callbacks with `invokeLater`.
  - Keep one `TransferCancellation` per transfer and call `cancel()` on room switch, leave or dispose.
  - On `isOutcomeUncertain()`, refresh the list before offering a retry; on `isBusy()`, offer a retry after a short wait.

### S11 — Client verified download
1. **Objective:** `FileRecord download(RoomBinding, String fileId, Path target, TransferProgressListener[, TransferCancellation])`.
2. **Why:** F08 and Q04.
3. **Prerequisites:** S10.
4. **Files:** `FileClient` and `FileClientDownloadTest`.
5. **Responsibilities:**
   1. GET and read `SENDING` (validate the record).
   2. Stream exactly `size` bytes to `target + ".part"` in the same directory while hashing.
   3. On count or digest mismatch, EOF or cancellation, delete the `.part` and throw.
   4. On success, `Files.move(part, target, REPLACE_EXISTING, ATOMIC_MOVE)` (fall back to non-atomic if unsupported) and return the record.
6. **Excluded:** Swing.
7. **SRS:** R04, R29, R39, F08.
8–10. **Integration tests:**
    - Download matches the source digest.
    - Cross-room → `FILE_NOT_FOUND`.
    - A tampered `content.bin` on the server (test modifies the bytes after commit) → client throws a digest mismatch and leaves no target or `.part`.
    - Cancellation leaves no `.part`.
    - Two parallel downloads both succeed.
11. **Manual:** in jshell, download the S10 file to `$env:USERPROFILE\Downloads\copy.pdf`, compare `Get-FileHash` with the original, and open the PDF.
12. **Commands:** narrow test, then `clean verify`.
13. **Done when:** all pass and the manual hash matches.
14. **Risks:** Windows file locks if the target is open in a viewer. Report a readable error.
15. **Report:** the API.

**S11 outcome (2026-12-02).**
- **API:**
  - `FileRecord download(RoomBinding binding, String fileId, Path target)`
  - `download(binding, fileId, target, TransferProgressListener, TransferCancellation)`
  - Additive `FileTransferException.Kind.LOCAL_STORAGE_FAILED`, for local disk write or publish failures.
- **Flow:**
  1. Local checks, before any connection: the target's parent exists and is a directory; the target does not exist (`NOFOLLOW_LINKS`); the `fileId` is well-formed.
  2. Cancellation check, then binding check.
  3. Connect, send `FILE_GET`, read the header on the unbuffered stream and run `parseSendingResponse`. The record's `fileId` must equal the requested one and its size must be ≤ `maxFileSizeBytes`.
  4. `Files.createTempFile(parent, ".studylink-download-", ".part")`, then `setSoTimeout(ioTimeoutMs)`.
  5. Read exactly `size` bytes in 64 KiB chunks into a `FileChannel`, hashing on the way, with progress from 0 to the total. `force(true)`, then close. Nothing is read beyond `size`.
  6. Compare the SHA-256, then re-check cancellation and the binding.
  7. Publish.
  8. The `.part` file is deleted in `finally` on every path.
- **Publication:**
  - Primary: **`Files.createLink(target, part)`**. Both `link(2)` and Windows `CreateHardLink` fail atomically if the target exists, and the complete file appears in one step.
  - Fallback, only where hard links are unsupported (for example FAT32): `Files.move(part, target)` **without** `REPLACE_EXISTING`. On Windows that is `MoveFileEx` without the replace flag (atomic and non-replacing); on POSIX the JDK checks then renames (a tiny window).
  - `ATOMIC_MOVE` is deliberately **not** used: on Windows it maps to `MoveFileEx(MOVEFILE_REPLACE_EXISTING)` and on POSIX to `rename(2)`, and both replace an existing target.
- **Errors:**
  - Before or at the header: `SERVER_REJECTED` (`FILE_NOT_FOUND` / `STALE_BINDING` / `BUSY` / `STORAGE_ERROR` …) or `PROTOCOL_VIOLATION` (malformed header, wrong id or status, invalid record, other `fileId`, oversize).
  - Early EOF, timeout or reset: `CONNECTION_FAILED`, or `BINDING_CHANGED` / `CANCELLED` via `failureAfter`.
  - Digest mismatch: `PROTOCOL_VIOLATION`.
  - Existing destination: `LOCAL_VALIDATION`, before connecting or at publication. The newcomer is never touched.
  - Disk failure: `LOCAL_STORAGE_FAILED`.
  - **Download failures are never outcome-uncertain,** and there is never an automatic retry.
- **Untested path:** `LOCAL_STORAGE_FAILED` for disk write or fsync errors and the non-hard-link fallback are not exercised by tests. That would need a full disk or a FAT32 volume.


### S12 — Swing `SharedFilesPanel` (standalone)
1. **Objective:** the Shared files tab component.
2. **Why:** R31–R34 and R37.
3. **Prerequisites:** S11.
4. **Files:** `client/src/main/java/lk/studylink/client/ui/SharedFilesPanel.java` and `client/src/test/…/ui/SharedFilesPanelTest.java`.
5. **Responsibilities:**
   - **Components:** a table (Name, Size, SHA-256 short form, File ID), Refresh, Upload… (`JFileChooser` filtered to `.pdf`/`.txt`) and Download… (`JFileChooser` save dialog).
   - **Transfer area:** one row per transfer, with a `JProgressBar`, a status label and a Cancel button.
   - **Status banner:** for BUSY, stale binding, limits, digest mismatch and disconnect.
   - **Public API:** `attachRoom(String host, int port, RoomBinding)`, `detachRoom()`, `dispose()`.
   - **Threading:** a bounded executor (2–4 threads) for I/O. Progress is coalesced and applied with `invokeLater`.
   - **Behaviour:** auto-refresh after a commit or an uncertain failure (R34). Keyboard mnemonics and focus order.
   - **Test seams:** package-private for tests, e.g. methods to start an upload or download without a dialog.
6. **Excluded:** `StarterFrame` wiring and room-switch sync (S13).
7. **SRS:** R31–R34, R37, Q02, Q09.
8–10. **Tests** (headless, real `FileTransferServer` on port 0, no frame shown):
    - Attach → list on the EDT.
    - Upload through the seam → table updated, network work off the EDT and UI work on the EDT (same `recordThread` technique as `RoomLifecyclePanelTest`).
    - BUSY → banner text.
    - Two parallel transfers while a 100 ms Swing `Timer` measures lateness ≤ 500 ms.
    - `detachRoom()` cancels an in-flight transfer.
11. **Manual:** none in the full app yet. Optionally show the panel in jshell inside a `JFrame` attached to a jshell `RoomClient` binding.
12. **Commands:** `.\mvnw.cmd -pl client -am test -Dtest=SharedFilesPanelTest -Dsurefire.failIfNoSpecifiedTests=false`, then `clean verify`.
13. **Done when:** tests pass headless.
14. **Risks:** headless `JFileChooser` throws `HeadlessException`. Use the seams in tests and keep dialogs only in action handlers.
15. **Report:** the public API and the seams.

**S12 outcome (2026-12-02).**
- **Files:**
  - `client/ui/SharedFilesPanel.java` (new).
  - `client/files/FileClient.java`: additive `list(RoomBinding, TransferCancellation)`; `list(RoomBinding)` delegates to it.
  - Tests: `SharedFilesPanelTest` (12, headless: real `FileTransferServer` and scripted fake servers; no frame, no `JFileChooser`) and `FileClientTest$ListFiles.aWaitingListCanBeCancelledFromAnotherThread`.
- **Public API (for S13):**
  - `new SharedFilesPanel()`
  - `attachRoom(FileClient, RoomBinding)` and `attachRoom(FileClient, RoomBinding, String roomTitle)`.
    - The **same binding** only refreshes and swaps in the new client; running transfers continue.
    - A **different binding** cancels every transfer and listing of the old room, starts a new generation and loads the new list.
  - `detachRoom()`: cancels everything, clears the panel and disables actions.
  - `CompletableFuture<Void> refresh()`
  - `dispose()`: idempotent; cancels everything and calls `shutdownNow()` on both executors.
  - The panel never creates a `RoomClient` or joins rooms.
- **Package-private seams:**
  - Transfers: `startUpload(Path)` and `startDownload(FileRecord, Path)` return futures that complete after the outcome is shown on the EDT.
  - Readers: `listedFiles`, `statusText`, `titleText`, `emptyStateShown`, the button accessors, `table`, `transferSnapshot`, `cancelNewestTransfer`, `lastNetworkWorkRanOffEdt`, `lastUiUpdateRanOnEdt`, `awaitExecutorsTerminated`.
  - Static `describe(FileTransferException)` and `humanSize`.
- **Threading:**
  - Listing runs on 1 daemon thread; transfers run on 2 daemon threads (`TRANSFER_THREADS`, Q02). Both pools let idle threads time out after 30 s.
  - Every Swing change happens on the EDT. Progress is coalesced to at most one pending `invokeLater` per transfer.
  - An `AtomicLong` generation plus a refresh sequence discard stale results.
  - Each refresh has its own `TransferCancellation`, so a newer refresh, a room change, detach or dispose cancels listings still in flight. Without this, a stuck listing blocked the list thread and `dispose()`; that was found by the S12 tests.
- **UX:**
  - Table (Name, Size, Uploaded, short SHA-256); card states for table / empty / detached; buttons Refresh (R), Upload… (U), Download… (D).
  - The `JFileChooser` for uploads is filtered to `.pdf`/`.txt`. The download save dialog re-asks if the name exists; it never overwrites.
  - Each transfer row has a progress bar, a status line and Cancel (then Clear).
  - The status line shows friendly messages, never stack traces. Successful uploads and uncertain-outcome warnings stay visible after the automatic refresh (R34).
- **Measured Q02:** two parallel 5 MB uploads, maximum lateness of a 100 ms Swing timer = 0 ms (headless JVM, loopback).


### S13 — `StarterFrame` integration + room binding lifecycle
1. **Objective:** the tab appears in the app and follows room changes.
2. **Why:** the end-to-end UI and the client side of §6.4.
3. **Prerequisites:** S09, S12.
4. **Files:**
   - `client/…/ui/StarterFrame.java` (M1 window shell; minimal edit):
     - Construct `SharedFilesPanel`.
     - Add a "Shared Files (M3)" tab.
     - Extend the existing 250 ms sync (D10) to attach or detach the panel.
     - Dispose it in `cleanupRoomResources`.
     - Optional accessor `sharedFilesPanel()`.
   - `client/src/main/resources/studylink-ui.properties`: banner text, only if needed.
   - `client/src/test/…/ui/StarterFrameFilesIntegrationTest.java`, only if a headless-safe approach exists. Otherwise test the sync logic through a package-private helper.
5. **Responsibilities:** as in D10. Do not touch `RoomLifecyclePanel`.
6. **Excluded:** new demo steps in `DesktopMain` (optional; only with a reason), and changes to any other member's panels.
7. **SRS:** R10 (client), R31, R32.
8–10. **Tests:**
    - Sync helper: binding A → attach(A); A → B cancels transfers and re-attaches; B → null detaches.
    - Existing `RoomLifecyclePanelTest` and `DiscoveryAndPresencePanelTest` still pass.
11. **Manual (one laptop):**
    1. Start the server and two client windows (`Amal` and `Kasun`), both joined to `revision`.
    2. Amal uploads `sample.pdf`. Progress shows, and chat keeps working.
    3. Kasun clicks Refresh and sees the file, downloads it, and the `Get-FileHash` values match.
    4. Kasun switches to `workshop`: the list empties and Amal's file is not visible.
    5. Amal starts a large upload (about 5 MB) and switches room mid-transfer: the transfer shows "cancelled" and the file is not listed after rejoining `revision`.
    6. Close both windows. Restart the server, rejoin, and the file is still listed.
12. **Commands:** `clean verify`, plus the manual steps.
13. **Done when:** the manual scenario passes and all tests are green.
14. **Risks:** `StarterFrame` is M1's file. Keep the edit small and report it.
15. **Report:** the forwardable note for M1.

**S13 outcome (2026-12-02).**
- **Files:**
  - New `client/ui/SharedFilesRoomSync.java`: package-private coordinator, headless-testable.
  - `client/ui/StarterFrame.java`: the tab, one call in the existing timer, `dispose` in cleanup, and accessors `sharedFilesPanel()` (public) plus `sharedFilesSync()` / `tabTitles()` (package-private).
  - `client/ui/SharedFilesPanel.java`: package-private `attachedBinding()` only.
  - Test: `SharedFilesRoomSyncTest` (6).
  - No change to `RoomLifecyclePanel`, `RoomClient`, chat, discovery, the server or the protocol.
- **Panel and tab:** one `SharedFilesPanel` per `StarterFrame`, created in the constructor and added as the tab **"Shared Files"** right after the existing room/discovery/chat tab.
- **Sync:** the **existing** 250 ms `presenceSyncTimer` (EDT) now also calls `sharedFilesSync.sync()` after the presence sync. There is no new timer or listener. The timer returns early once cleanup has started.
  - The visible binding is `roomLifecyclePanel.isConnectedInUi() ? roomLifecyclePanel.currentBinding() : Optional.empty()`.
  - Only a **change** from the last binding seen acts:
    - a non-null binding → `attachRoom(FileClient.forRoomClient(roomClient, config), binding, displayName)`, where `displayName` comes from `roomLifecyclePanel.listedRooms()` (falling back to the room ID);
    - `null` (leave, disconnect or lost session) → `detachRoom()`.
  - A room switch is a different binding, so the panel cancels the old room's transfers and listings and discards stale results (S12).
  - If `forRoomClient` throws because the control connection already closed, nothing is attached; the next tick retries once the room panel catches up.
  - The panel is never disposed by sync.
- **Endpoint:** `FileClient.forRoomClient` uses the `RoomClient`'s control host and the `HELLO`-advertised `filesTcp`, falling back to `config.filesPort()`. Tests prove the advertised (ephemeral) files port is the one used.
- **Cleanup:** `StarterFrame.cleanupRoomResources()` (guarded by an `AtomicBoolean`, run from `dispose()` and the window listeners) now ends its `finally` chain with `sharedFilesPanel.dispose()`. That cancels transfers and listings and stops both executors. It is idempotent.
- **Tests (`SharedFilesRoomSyncTest`):**
  1. Join → attach with the room's display name, and `FILE_LIST` reaches the advertised port; 5 repeated syncs → still 1 attach and 0 detaches.
  2. Switch → re-attach with the new binding and title; an upload lands in the new room.
  3. Leave → exactly one detach and no old files visible; rejoin reuses the panel; disconnect → detach and actions disabled.
  4. Lost session (room server closed) → detach once the room panel shows Disconnected.
  5. A binding without a live connection never attaches.
  6. **A real `StarterFrame`** (guarded by `assumeFalse(isHeadless())`, as in `RoomLifecyclePanelTest`): exactly one "Shared Files" tab; the timer attaches, follows a switch and detaches on leave; disposing twice stops the panel's threads.
- **Limitations:**
  - Up to 250 ms lag between a room change in the room panel and the tab following it. The server already rejects or aborts stale transfers (S08), and the client re-checks bindings (S10/S11).
  - The tab title is a plain label, with no badge for active transfers.


### S14 — Acceptance tests, evidence and docs
1. **Objective:** prove T07, T08, T10 and T12 (the M3 parts) and update the status docs.
2. **Why:** SRS completion criteria (§4 workload agreement and §7).
3. **Prerequisites:** S13.
4. **Files:**
   - Server-side `FileAcceptanceTest` (T08/T10/T12 scenarios, restart via a new store and server on the same `@TempDir`).
   - Client-side `FileParallelTransferAcceptanceTest` (T07 with the Q02 timer).
   - `docs/testing/T07-T08-T10-T12-files.md`: evidence in the existing evidence-file format (commit, OS, JDK, observed results, manual GUI observations).
   - `docs/testing/test-plan.md`: T07/T08 status rows.
   - The M3 rows of the `README.md` status.
   - Optionally `FeatureServiceSpec` status text: shared, so flag it.
   - This plan and `CLAUDE.md`.
5. **Responsibilities:** automate everything automatable. Record the manual run from §5 and the S13 steps.
6. **Excluded:** M4 note parts of T12. M1 expiry parts of T10 are already covered by M1; only reference them.
7. **SRS:** R25, R33, R38; Q02, Q04, Q06.
8–10. **Tests:** as listed in 4.
11. **Manual:** the full S13 scenario plus the restart, captured in the evidence document.
12. **Commands:** `clean verify` and the four JAR checks.
13. **Done when:** all M3 requirements in §3 are checked with evidence references.
14. **Risks:** timing-sensitive tests. Use generous bounds and latches.
15. **Report:** the final requirement-to-evidence map and the items for the group leader.

---

**S14 outcome (2026-12-02).**
- **Tests added:** `client/src/test/.../files/FileSharingAcceptanceTest.java` (4). It runs the SRS M3 journeys end to end, real `FileClient` against the real server, store and registry:
  - **T07:** an upload and a download provably overlapping (latch); both digests verified; listing correct.
  - **T08:** 5 MiB accepted, +1 and `.exe` rejected, duplicate names get distinct IDs, a digest mismatch is rejected, only verified files are listed, staging is empty.
  - **T10:** a completed upload, an interrupted one and planted crash staging; restart with a new registry and store on the same `data.dir`; staging cleared, old sessions `STALE_BINDING`, the rejoined student lists and downloads exactly the completed file.
  - **T12:** a room switch during an upload commits nothing in either room; stale `FILE_LIST`/`FILE_GET`/`FILE_PUT` are rejected; the fresh binding works and gets `FILE_NOT_FOUND` for the old room's ID.
  - Nothing else was duplicated: the rest of the map reuses the S02–S13 tests (see the evidence document §1.1).
- **No production code changed in S14.** The review of S01–S13 against the source found no defect needing a fix.
  - The plan's planned test-class names (`FileAcceptanceTest`, `FileParallelTransferAcceptanceTest`) were consolidated into `FileSharingAcceptanceTest`, plus the existing Q02 timer test in `SharedFilesPanelTest`.
- **Documentation:**
  - New `docs/testing/T07-T08-T10-T12-file-sharing.md`: evidence, automated vs user-reported manual results, skips and why, outstanding items.
  - `docs/testing/test-plan.md`: M3 status of T07/T08/T10/T12 plus a link.
  - `README.md`: M3 rows of the status table, and new §7.1 "Using Shared Files (M3)" (run, use, verify, limits, storage/restart, errors, tests).
  - `docs/architecture/protocol.md`: the stale header status line only; the §3.4 contract is unchanged.
  - `CLAUDE.md` §F.
- **Verification** (`.\mvnw.cmd -o verify`, no filters, no running StudyLink process):
  - shared 362/0/0/0;
  - server 243 run, 0 failures, 0 errors, 4 skipped (`RoomFileStoreRecoveryTest$LinksAndJunctions` symlink cases: no Windows symlink privilege). The real-blocked-write watchdog test ran this time;
  - client 133/0/0/0;
  - JARs rebuilt; both `--check-config` OK.
- **Manual GUI checks reported by the M3 owner after S13** (all passed):
  - one tab, detached before join;
  - join attaches;
  - A uploads and B sees it;
  - B downloads with a matching SHA-256;
  - no overwrite;
  - a room switch updates the list;
  - leave/disconnect detaches.
- **Requirements:** R01–R39 ticked, except R14 and R37, which are partially verified (◐; manual parts in §8).

**S14 — remaining manual acceptance checks (not yet reported):**
1. **T07 with chat:** two clients in one room; start a ~5 MB upload in A and a download in B at the same time, while sending chat messages. Chat stays responsive, and both transfers finish with matching SHA-256.
2. **T10 with the packaged server:** upload a file, Ctrl+C the server, start it again (banner: `File store recovery: 1 file(s) recovered …`), reconnect, rejoin and download it. Hashes match.
3. **Cancel in the real window:** start a large upload, press Cancel; the row shows "Cancelled" and the file is not listed. Repeat for a download; no file or `.part` remains in the chosen folder.
4. **Keyboard only:** reach the Shared Files tab, use Alt+R / Alt+U / Alt+D and the file dialogs without a mouse.
5. **Two laptops (Q08/T11):** host firewall allows TCP 45403; a client on another laptop lists, uploads and downloads.


## 7. Items to communicate to other members
- **M1 / group leader:**
  - The FILE_* contract (S01) and the additive codes `FILE_NOT_FOUND` and `STORAGE_ERROR`.
  - The planned minimal edits to `ServerMain` (S09), `ServerStarterAndSocketSmokeTest` `data.dir` (S09) and `StarterFrame` (S13).
  - `executeIfCurrent` will hold the registry lock only for an atomic directory move plus a map insert.
- **M5:** `ChatServerIntegrationTest.bindsToConfiguredDefaultPort45402AndServesClient` uses fixed port 45402 and fails whenever a local server is running (this goes against the AGENTS.md ephemeral-port rule).
- **M1 / group leader (still outstanding at S14):** review of the shared room-ID rule (`RoomDefinition.isSafeId` enforced by `ConfigLoader`, `protocol.md` §2). No approval is recorded in the repository.
- **Team:** the README "Current capabilities" table was stale for M2 (S14 updated only the M3 rows and now defers M2/M4 status to their owners). CONTRIBUTING names the M3 branch `feat/file-transfers`; the current branch is `feature/concurrent-file-transfers`.
