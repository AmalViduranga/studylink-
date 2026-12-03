# StudyLink Verification and Acceptance Test Plan

- **Baseline reference:** [StudyLink Project Report and SRS](../report/StudyLink_Project_Report_and_SRS.pdf) (Sections 6, 7, and 7.1)
- **Current status:** Phase-0 bootstrap verification is **implemented and passing**. SRS acceptance tests `T01`–`T12` are tracked per feature owner (`M1`–`M5`) in the Status column of §2: some `M3` and `M4` scenarios have passed (see the updates below), and the remaining scenarios and parts are still `PENDING`.
- **M3 (Shared Files) update, 2026-12-02:** the `M3` parts of `T07`, `T08`, `T10` and `T12` pass in automated tests. Evidence, including user-reported manual GUI checks: [T07-T08-T10-T12-file-sharing.md](T07-T08-T10-T12-file-sharing.md).
- **M4 (Private Notes) update, 2026-12-02:** the `M4` parts of `T09` and `T12` pass in automated tests. Delivery, the host inbox `list`/`read` and untrusted-certificate rejection were also checked manually on one laptop. Evidence: [T09-T12-private-notes.md](T09-T12-private-notes.md).
- **Final integration verification update, 2026-12-03 (`fix/finalize-dev-integration`):** verified on starting `origin/dev` SHA `0666d712bc00b9bc9de596857553be16a4a2c780` plus uncommitted integration fixes on `fix/finalize-dev-integration` (see §5). Automated JUnit suite (`1,180` tests run, `0` failures, `0` errors; `4` Windows symlink skips in desktop mode, `8` skips in headless mode) and loopback packaged-JAR runs (`studylink-server.jar` + `studylink-client.jar`) passed for `T01` (loopback), `T02`, `T03`, `T04`, `T05`, `T06` (`500/500` deliveries, `p95 = 4.163 ms`), `T07`, `T08`, `T09`, `T10`, and `T12`. Physical two-laptop LAN runs (`T01` classroom LAN, `T11` second-laptop connection and manual keyboard-only walkthrough) remain unverified because no second laptop was available.

---

## 1. Phase-0 Bootstrap Tests (Implemented & Verified Now)

These automated JUnit Jupiter 5.13.4 tests run headlessly on every `./mvnw clean verify` (and in `.github/workflows/verify.yml`):

| Test Suite | Module | Purpose | Current Status |
| :--- | :--- | :--- | :--- |
| `lk.studylink.shared.ConfigLoaderTest` | `shared` | Validates loading `config/studylink.example.properties`, SRS defaults (`127.0.0.1`, ports `45400`–`45404`, `data.dir=var/room-files`, `tls.serverStore=local/host.p12`, `tls.clientTrustStore=local/host-trust.p12`), pre-TLS path checks, Gson non-secret JSON summary, CLI flag parsing, and rejection of missing files, missing keys, invalid/out-of-range/duplicate ports, and bad TLS/room values. | **PASS** |
| `lk.studylink.server.ServerStarterAndSocketSmokeTest` | `server` | Validates `ServerMain` headless `--help`, `--check-config` JSON output, nonzero exit on missing/invalid config, clean starter launch reporting planned listeners, plus a **bounded loopback TCP and UDP socket smoke test** using ephemeral ports (`0`) to confirm the Java 21 networking test environment (separate from the graded StudyLink protocol). | **PASS** |
| `lk.studylink.client.ClientStarterCliTest` | `client` | Validates `DesktopMain` headless `--help`, `--check-config` JSON output with Gson, and nonzero exit on missing/invalid configuration files without requiring an active display. | **PASS** |

---

## 2. SRS Acceptance Tests `T01`–`T12` (Planned — Results Pending)

All functional requirements (`F01`–`F14`) and quality requirements (`Q01`–`Q09`) from SRS Sections 6 and 7 are verified by tests `T01`–`T12`. Results remain `PENDING` until the corresponding feature branches are merged and measured on the release commit.

| Test ID | Owner(s) | Covers (SRS) | Procedure & Expected Evidence (SRS Section 7 / 7.1) | Status |
| :--- | :--- | :--- | :--- | :--- |
| **T01** Discovery | `M2` | `F01`, `F02`, `Q07` | Start host and discover it from a second laptop. Repeat with a duplicate reply, a wrong nonce, and an unanswered search. Record one valid listing, a 3-second timeout, and a successful manual connection fallback. | **PASS (automated & loopback packaged Swing)** — loopback discovery (`network.interface=loopback`), wrong-nonce/duplicate filtering, 3 s timeout, and manual fallback verified ([evidence](T01-T03-discovery-presence.md), §5). **Physical two-laptop LAN:** `PENDING`. |
| **T02** Room lifecycle | `M1` | `F03`, `F04`, `F13`, `Q03` | Connect two names, reject a case-equivalent duplicate and an empty name, and verify the three predefined rooms (`netprog`, `revision`, `workshop`). Join, switch, and leave. Confirm at most one active room, incremented revision, and name release after a clean close. | **PASS (automated & loopback packaged Swing)** — verified on `a5a27dd` ([evidence](T02-room-lifecycle.md)) and re-verified on `0666d71` + uncommitted fixes (§5). |
| **T03** Presence | `M2` | `F05`, `Q07` | Pause one member's UDP heartbeat while TCP remains open. Verify that the roster removes the silent member within 12 seconds. Resume heartbeats and verify the entry returns. Inject an older sequence roster response and verify it is ignored. | **PASS (automated & loopback packaged Swing)** — lease expiry/resume, stale-sequence rejection, delayed stale-binding heartbeat non-eviction, and active-host pinning verified ([evidence](T01-T03-discovery-presence.md), §5). **Physical two-laptop LAN:** `PENDING`. |
| **T04** Room chat | `M5`, `M1` | `F04`, `F06`, `F07`, `F13`, `Q03` | Place students A and B in `Network Programming` and C in `Exam Revision`. Send a message, then switch B's room and send again. Record intended recipients and zero cross-room messages in the unrelated room. Reject empty or oversized (`> 2 KiB`) texts. | **PASS (automated & loopback packaged Swing)** — verified on `feat/rooms-chat-integration` ([evidence](T04-room-chat.md)) and re-verified with Amal/Kasun/Priya packaged Swing windows on `0666d71` + uncommitted fixes (§5). |
| **T05** Stream bounds | `M5`, `M2` | `F06`, `F07`, `Q06` | Split a chat frame across socket writes, send two frames in one write, and supply an excessive length prefix (`> 16,384` bytes). Stop one peer from reading until its pending outbound queue exceeds `64 KiB`; verify slow peer disconnect while other clients continue chatting. Confirm an oversized UDP packet (`> 1,200` bytes) is ignored. | **PASS (automated)** — NIO framing, `64 KiB` slow-client eviction (`ChatServerIntegrationTest`) and `1,201`-byte UDP drop (`DiscoveryProtocolTest`, `DiscoveryTest`) verified on `0666d71` + uncommitted fixes (§5). |
| **T06** Group load | `M5` | `F06`, `Q01` | Run 10 live clients across two rooms and send 100 messages spread over 60 seconds. Measure send-to-echo latency per sender on one monotonic clock. Verify 95th percentile latency `<= 1.0 s` and 100% of intended deliveries accounted for. | **PASS (loopback packaged server)** — 10 clients, 2 rooms, 100 distinct messages over `59.406 s`, `500/500` recipient deliveries (`0` cross-room leaks), sender-to-echo `p95 = 4.163 ms` (`<= 1,000 ms`, §5). |
| **T07** Parallel files | `M3` | `F08`, `F09`, `Q02`, `Q04` | Run two simultaneous PDF/TXT transfers while chatting and using the Shared files tab. Compare source and downloaded SHA-256 digests. Record 100 ms Swing timer dispatch delays (`<= 500 ms` late), transfer progress updates, and file listing in the active room. | **PASS (automated & loopback packaged Swing)** — prior `M3` automated evidence ([evidence](T07-T08-T10-T12-file-sharing.md)) plus live packaged-server overlapping 3 MiB PDF + 2 MiB TXT uploads during live chat, SHA-256 match, and 100 ms Swing timer `0 ms` max lateness (§5). |
| **T08** Transfer limits | `M3` | `F08`, `F09`, `F10`, `Q04`, `Q06` | Test files at `5 MiB` and `5 MiB + 1 byte`, a bad SHA-256 digest, a prohibited filename/extension, and two equal display filenames. Drop a client mid-upload and fill the worker pool (`4` workers + `8` queued). Verify clean rejection or `BUSY`, distinct server IDs for valid duplicate names, and zero partial files in the catalogue. | `M3` **PASS (automated)** — including deterministic `BUSY` saturation (`SharedFilesPanelTest.busyServerIsExplained` passed 10/10 repeated runs and in full desktop build; [evidence](T07-T08-T10-T12-file-sharing.md), §5). |
| **T09** Private note | `M4` | `F11`, `F12`, `Q05` | Send a synthetic private note over TLS 1.3 and retry with the same `requestId`. Confirm a single host inbox entry and matching receipt. Repeat against an untrusted certificate and a trusted certificate for a mismatched hostname/IP; both must fail before sending the note. Verify the note phrase is absent from public traffic, durable files, and normal logs. | `M4` **PASS (automated & loopback packaged JARs)** — prior evidence ([evidence](T09-T12-private-notes.md)) plus packaged TLS 1.3 delivery, idempotent retry, `HostInbox` metadata-only `list` & exact `read`, untrusted-host rejection, and TLS-absent degradation verified on `0666d71` + uncommitted fixes (§5). **Two-laptop LAN run:** `PENDING`. |
| **T10** Recovery | `M1`, `M3` | `F10`, `F13`, `F14`, `Q04`, `Q07` | Complete one upload and interrupt another. Stop control pings without closing a test connection and observe session expiry by 21 seconds (`20 s` + `1 s` tick). Restart the server. Verify the completed file survives in `var/room-files`, the partial file is discarded, transient state (sessions, presence, chat, notes) is cleared, and clients can rejoin. | **PASS (automated & loopback packaged server)** — `M1` 20 s control expiry (`RoomClientTest`, `20.178 s` observed) + `M3` automated evidence ([evidence](T07-T08-T10-T12-file-sharing.md)) + packaged `studylink-server.jar` restart on shared temp `data.dir` recovering both completed files, clearing partial/staging entries, and serving verified SHA-256 downloads (§5). |
| **T11** Fresh setup | All owners | `F02`, `Q08`, `Q09` | Build from a clean clone using `./mvnw clean verify` on JDK 21 and start both packaged JARs. Connect from a second team laptop using the written README instructions. Using only the keyboard, join a room, send a message, and select a file. Verify readable text labels for connected, disconnected, transfer progress, and private-note error states. | **PARTIAL (`PENDING` for second laptop & manual keyboard walkthrough)** — JDK 21 wrapper build, packaged JAR launch, and readable status labels verified locally on one Windows 11 laptop (§5); physical second-laptop classroom LAN connection and hands-on keyboard-only walkthrough remain unverified. |
| **T12** Stale binding | `M1` with `M3`–`M5` | `F04`, `F07`–`F13`, `Q03` | Switch rooms during an active upload. Attempt to reuse the old `RoomBinding` for chat, file list/download, a new upload, and a private note. Confirm `STALE_BINDING` rejection and zero old-room commits, receipts, or leaked events. Confirm student clients cannot list or read the host inbox, and a fresh binding works. | **PASS (automated across `M1`, `M2`, `M3`, `M4`, `M5`)** — `M3` file parts ([M3 evidence](T07-T08-T10-T12-file-sharing.md)), `M4` note part ([M4 evidence](T09-T12-private-notes.md)), `M5` chat stale-binding rejection (`ChatServerIntegrationTest`), and `M2` delayed stale-heartbeat non-eviction (`PresenceRegistryTest`, §5). |

---

## 3. Requirement Traceability Matrix (SRS Section 6 & 7)

- **Functional requirements (`F01`–`F14`):**
  - `F01` (UDP broadcast discovery, 3 s deduplicated list) -> `T01`
  - `F02` (Manual host/port entry & readable failure) -> `T01`, `T11`
  - `F03` (Display name validation & duplicate rejection) -> `T02`
  - `F04` (Three rooms, one active room per session, fresh revision) -> `T02`, `T04`, `T12`
  - `F05` (Unicast heartbeat online roster, expiry, TCP unaffected by UDP loss) -> `T03`
  - `F06` (Live room chat `<= 2 KiB` UTF-8 echoed with metadata) -> `T04`, `T05`, `T06`
  - `F07` (Room chat isolation & discarding stale subscription events) -> `T04`, `T05`, `T12`
  - `F08` (Room file listing & SHA-256 verified download) -> `T07`, `T08`, `T12`
  - `F09` (PDF/TXT upload `<= 5 MiB`, unique server ID, atomic publication) -> `T07`, `T08`, `T12`
  - `F10` (Cleanup of truncated/mismatched/revoked-binding uploads) -> `T08`, `T10`, `T12`
  - `F11` (Private note `<= 2 KiB` over TLS 1.3 with trust & SAN hostname/IP check) -> `T09`, `T12`
  - `F12` (Host note receipt, idempotent retry by `requestId`, local-only inbox read) -> `T09`, `T12`
  - `F13` (Leave/close/timeout releases name & invalidates bindings; reconnect creates new session) -> `T02`, `T04`, `T10`, `T12`
  - `F14` (Server restart preserves completed room files & clears transient state) -> `T10`
- **Quality requirements (`Q01`–`Q09`):**
  - `Q01` (10 clients, 100 messages / 60 s, p95 send-to-echo `<= 1 s`) -> `T06`
  - `Q02` (Swing responsiveness during 2 parallel transfers; 100 ms timer `<= 500 ms` late) -> `T07`
  - `Q03` (Zero stale-binding operations or cross-room deliveries) -> `T02`, `T04`, `T12`
  - `Q04` (100% SHA-256 download match; zero partial files before/after restart) -> `T07`, `T08`, `T10`
  - `Q05` (Reject untrusted issuer & mismatched SAN; note body absent from public logs/files) -> `T09`
  - `Q06` (Frame bounds `1..16,384` B, UDP `<= 1,200` B, file pool `4+8`, slow client `64 KiB`) -> `T05`, `T08`
  - `Q07` (Manual fallback `<= 3 s`, hide silent member `<= 12 s`, expire control session `<= 21 s`) -> `T01`, `T03`, `T10`
  - `Q08` (Clean checkout builds both runnable JARs via wrapper on JDK 21; second laptop connects) -> `T11` (build portion verified in Phase 0)
  - `Q09` (Keyboard navigation & visible text labels for connection, progress, and error states) -> `T11`

---

## 4. Evidence Record Template (For Feature PRs & Final Release)

Save measured test reports, sanitized logs, or screenshots under `docs/testing/` using the template below (SRS Section 7):

```markdown
### Test Evidence: Txx - <Test Name>
- **Commit SHA:** <git-rev>
- **Tester / Owner:** Mx (<Name>)
- **Date:** YYYY-MM-DD
- **Environment:** <OS versions>, <JDK 21 version>, <Network / Wi-Fi / Loopback setup>
- **Requirements Covered:** Fxx, Qxx
- **Procedure Run:** <Commands or steps executed>
- **Expected Result:** <From SRS Table 7 / 7.1>
- **Observed Result & Metrics:** <Measured latency / digests / log excerpt>
- **Outcome:** PASS / FAIL
```

---

## 5. Final Integration Verification Record (`2026-12-03`, Loopback & Automated)

- **Tested Build:** Starting `origin/dev` SHA `0666d712bc00b9bc9de596857553be16a4a2c780` plus uncommitted integration fixes on local branch `fix/finalize-dev-integration` (`PresenceRegistry.java`, `StarterFrame.java`, `PresenceRosterPanel.java`, `DiscoveryConnectionPanel.java`, `studylink-ui.properties`, `FileTransferServer.java`, `RoomControlServer.java`, and their corresponding regression tests).
- **Environment:** Windows 11 x86_64 (PowerShell 5.1), OpenJDK `21.0.13` LTS (`Temurin-21.0.13+9`), Maven `3.9.11` (`.\mvnw.cmd`), IPv4 loopback (`127.0.0.1`), active desktop display (`GraphicsEnvironment.isHeadless() == false`) plus separate headless verification (`-Djava.awt.headless=true`). Temporary data directories, synthetic files, and temporary PKCS12 TLS material were kept outside the repository.
- **Automated Build & Test Runs:**
  - **Desktop-enabled (`.\mvnw.cmd clean verify`):** `BUILD SUCCESS` — `studylink-shared`: `626` run (`0` fail, `0` err, `0` skip); `studylink-server`: `334` run (`0` fail, `0` err, `4` skipped Windows symlink tests in `RoomFileStoreRecoveryTest$LinksAndJunctions` due to missing Developer Mode/admin privilege; junction tests passed); `studylink-client`: `220` run (`0` fail, `0` err, `0` skip; `SharedFilesPanelTest` passed `12/12` in `0.582 s`). Total: `1,180` run, `0` failures, `0` errors, `4` skipped.
  - **Headless (`.\mvnw.cmd test "-DargLine=-Djava.awt.headless=true"`):** `BUILD SUCCESS` — `1,180` run, `0` failures, `0` errors, `8` skipped (`4` Windows symlink tests + `4` `assumeFalse(GraphicsEnvironment.isHeadless())` `StarterFrame` tests).
  - **Packaged JAR CLI checks:** `studylink-server.jar` and `studylink-client.jar` both exited `0` for `--help` and `--config config/studylink.example.properties --check-config` (`"status":"OK"`).
- **Scripted Packaged-App Loopback Observations (`server/target/studylink-server.jar` + `client/target/studylink-client.jar`):**
  - **Lifecycle, Discovery & Presence (`T01`–`T03`):** Loopback interface selected automatically on startup (`Software Loopback Interface 1 [loopback_0] (127.0.0.1)`), discovered `127.0.0.1:45401`; duplicate `"amal"` rejected (`NAME_IN_USE`); window close released `"Amal"` for immediate reconnect with a new `sessionId`; delayed stale `netprog` UDP heartbeat did not evict Kasun's active `revision` presence (`revisionRoster=[Kasun, Priya]`, `netprogRoster=[Amal]`); applying manual endpoint `192.0.2.1:45499` while connected kept room control and presence on `127.0.0.1`, and a subsequent reconnect used the newly applied endpoint.
  - **Room Chat Isolation (`T04`):** With Amal & Kasun in `netprog` and Priya in `revision`: `[PKG-MSG-1]_Amal_netprog_before_Kasun_switch` reached Amal and Kasun only; after Kasun switched to `revision` (`rev 2`), `[PKG-MSG-2]_Amal_netprog_after_Kasun_switch` reached Amal only; `[PKG-MSG-3]_Priya_revision_after_Kasun_switch` reached Priya and Kasun only.
  - **Overlapping Files, Chat & Restart Recovery (`T07`, `T10`):** Overlapping 3 MiB `lecture-pack.pdf` (`SHA-256: 340aaa36...d581264`) and 2 MiB `study-notes.txt` (`SHA-256: 61183f2c...72d931a7`) uploaded cleanly while `[OVERLAP-CHAT]_during_two_file_transfers` was delivered and a `100 ms` Swing timer recorded `0 ms` max lateness; an interrupted upload (`interrupted-draft.pdf`) was excluded; after restarting `studylink-server.jar` on the same temporary `data.dir` with a planted staging leftover, recovery reported `2 file(s) recovered {workshop=0, revision=0, netprog=2}, 0 invalid bundle(s) removed, 1 incomplete upload cleared` and reconnected downloads matched both source SHA-256 digests.
  - **Private Notes & TLS 1.3 (`T09`):** Verified TLS 1.3 delivery returned receipt `n-a2d95bbda6d4` (idempotent retry returned the same ID; note marker absent from public chats and server logs); `HostInbox` check (`n-c06a1d24d233`) confirmed metadata-only `list` and exact `read`; untrusted host certificate rejected with `HOST_NOT_VERIFIED` (`outcomeUncertain=false`, `0` accepted notes); with TLS material absent, M1/M2/M3/M5 remained usable and Overview tab accurately reported `Implemented (TLS 1.3 client truststore missing; host listener checked on send)` vs `Implemented (TLS 1.3 truststore ready; host listener verified on send)` when configured.
  - **T06 Loopback Load Measurement (`Q01`):** `10` live clients across `2` rooms (`netprog`, `revision`), `100` distinct messages spread over `59,406 ms`: `500/500` expected recipient deliveries accounted for (`0` cross-room leaks, `100/100` echoes), sender-to-echo latency `min = 0.684 ms`, `p50 = 2.060 ms`, **`p95 = 4.163 ms`** (`<= 1,000 ms`), `max = 8.275 ms`.
- **Remaining Unverified Acceptance Items:**
  - Physical two-laptop classroom LAN run (`T01` LAN broadcast discovery across Wi-Fi/hotspot, `T03` two-laptop pause/resume, `T09` two-laptop TLS with LAN IP SAN, `T11` second-laptop connection per README).
  - Hands-on keyboard-only desktop walkthrough (`T11` / `Q09`) and interactive server terminal `HostInboxConsole` session (`T09` interactive `System.console()`).
  - Windows symbolic-link recovery cases (`4` skipped tests in `RoomFileStoreRecoveryTest$LinksAndJunctions` require Developer Mode or administrator privilege; covered by junction tests on Windows and full symlink tests on Linux CI).
