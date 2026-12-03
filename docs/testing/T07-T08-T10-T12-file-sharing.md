# T07 / T08 / T10 / T12 Shared Files (M3) Verification Evidence

### Test Evidence: T07, T08, T10, T12 (file parts) — Concurrent room file sharing

- **Commit SHA:** branch `feature/concurrent-file-transfers`, HEAD `9e198a5` (*feat(files): integrate Shared Files tab into StarterFrame (M3 S13)*), plus uncommitted S14 work: `FileSharingAcceptanceTest` and the documentation updates.
- **Run classification:**
  - **(A)** Automated acceptance, integration and unit tests, executed by the M3 coding assistant.
  - **(B)** Manual checks on the packaged applications, reported by the M3 owner (see §3).
  - These are reported separately. No screenshots or terminal transcripts are claimed for (B).
- **Tester / Owner:** `M3` (Concurrent Room File Sharing)
- **Date:** `2026-12-02`
- **Environment:**
  - Windows 11 x86_64 (PowerShell).
  - OpenJDK `21.0.12.1` LTS (Temurin).
  - Maven `3.9.11` through `.\mvnw.cmd -o` (offline).
  - IPv4 loopback with ephemeral test ports; desktop display present (`GraphicsEnvironment.isHeadless() == false`).
- **Requirements covered:** `F08`, `F09`, `F10`, `F14` (file part), `Q02`, `Q03` (file part), `Q04`, `Q06` (file pool).
- **Outcome:** **PASS** for every automated M3 check. User-reported manual checks passed. See §4 for the parts that remain manual or belong to other members.

---

## 1. Automated verification (executed)

Command, run from the repository root with no StudyLink process running and ports 45400–45404 free:

```powershell
.\mvnw.cmd -o verify
```

Observed result: **BUILD SUCCESS**.

| Module | Tests run | Failures | Errors | Skipped |
| :--- | ---: | ---: | ---: | ---: |
| `studylink-shared` | 362 | 0 | 0 | 0 |
| `studylink-server` | 243 | 0 | 0 | 4 |
| `studylink-client` | 133 | 0 | 0 | 0 |

- **The 4 skipped server tests** are the symbolic-link cases in `RoomFileStoreRecoveryTest$LinksAndJunctions`. Creating symlinks on Windows needs Developer Mode or administrator rights, which this account lacks, so each test skips itself through a JUnit assumption. The equivalent **Windows junction** cases ran and passed.
- **`FileTransferServerDownloadTest$Watchdog.realBlockedWriteIsReleasedByTheWatchdog`** ran (not skipped) in this run. It skips itself only when the operating system buffers absorb the whole 5 MiB file. The deterministic watchdog test covers the same behaviour in every run.
- Both packaged JARs were rebuilt by this run, and `--check-config` returned `"status":"OK"` for each:

```powershell
java -jar server/target/studylink-server.jar --config config/studylink.example.properties --check-config
java -jar client/target/studylink-client.jar --config config/studylink.example.properties --check-config
```

### 1.1 M3 test classes in this run

| Module | Test class | Tests | What it proves |
| :--- | :--- | ---: | :--- |
| shared | `FileRecordTest` | 21 | Five-field record, strict validation, exact Gson field names |
| shared | `FileTransferRulesTest` | 98 | Name rules (UTF-8 100 bytes, `.pdf`/`.txt`, separators, control characters, surrogates), size, SHA-256 format, `f-<uuid>` IDs, streaming digest |
| shared | `FileProtocolTest` | 161 | Every FILE_* request and response against the exact `protocol.md` §3.4 text; check order; exact numbers; `BUSY` with a null id |
| shared | `RoomIdValidationTest` | 21 | Safe room IDs and case-insensitive duplicates rejected in config (see §5) |
| server | `RoomFileStoreTest` | 67 | Staging, verify outside locks, `ATOMIC_MOVE` publication (NTFS checked), 25-file limit under concurrency, room isolation |
| server | `RoomFileStoreRecoveryTest` | 49 (4 skipped) | Restart recovery: staging cleared, 29 kinds of invalid bundle removed, junctions never followed, rooms over the limit kept |
| server | `FileTransferServerTest` | 27 | Lifecycle, 4 workers + 8 queued, deterministic `BUSY` (id echoed or null), malformed input, timeouts, shutdown |
| server | `FileTransferServerUploadTest` | 33 | `FILE_PUT`: `READY` order, 5 MiB boundary, failures before and after `READY`, room change before commit, the 24→25 commit race |
| server | `FileTransferServerDownloadTest` | 18 | `FILE_GET`, identical `FILE_NOT_FOUND` across rooms, cancellation on binding invalidation, stalled-reader watchdog, shutdown |
| server | `ServerStarterAndSocketSmokeTest` | 7 | `ServerMain` start order (files before discovery), `FILE_LIST` through a real `HELLO`/`JOIN`, rollback on an occupied files port or an unusable `data.dir` (test file owned by M1; minimal M3 edit) |
| client | `FileClientTest` | 58 | Scripted-protocol list, upload and download: exact byte order, malformed replies, uncertain outcomes never retried, `.part` cleanup, no overwrite, cancellation |
| client | `FileClientIntegrationTest` | 10 | The client against the real server: upload/list/download, `BUSY`, stale binding, real room switch, `forRoomClient` endpoint |
| client | `FileSharingAcceptanceTest` | 4 | **The SRS journeys end to end: T07, T08, T10, T12** (§2) |
| client | `SharedFilesPanelTest` | 12 | Swing panel: listing and empty state, upload, download, `BUSY` message, uncertain warning, cancel, detach, room change, Q02 timer |
| client | `SharedFilesRoomSyncTest` | 6 | Tab follows join, switch, leave, disconnect and lost session; a real `StarterFrame` has exactly one Shared Files tab and disposes it |

## 2. SRS acceptance journeys (automated, `FileSharingAcceptanceTest`)

| SRS test | Scenario run end to end | Observed |
| :--- | :--- | :--- |
| **T07** Parallel files | An upload (4 MB) and a download (4 MB) are forced to be in flight at the same moment (each waits on a latch until the other has moved bytes). Both SHA-256 values are compared with the sources, and the listing is checked in the room and from another room. | PASS. Both digests match; the other room's listing is empty. The Q02 Swing timer is measured separately in `SharedFilesPanelTest.twoParallelTransfersKeepTheEdtResponsive`: two parallel 5 MB uploads, maximum lateness of a 100 ms timer = 0 ms (headless JVM, loopback). |
| **T08** Transfer limits | Exactly 5,242,880 bytes accepted end to end. 5,242,881 bytes (`TOO_LARGE`) and `.exe` (`INVALID_FILE`) are rejected by the client before connecting; the server enforces the same limits independently (`FileTransferServerUploadTest$FailuresBeforeReady`). Two equal display names get distinct IDs; a source altered after hashing gives the server's digest check (`INVALID_FILE`); only verified files are listed; staging is empty. | PASS. The queue-full `BUSY` and mid-upload drop parts of T08 are in `FileTransferServerTest$Saturation` and `FileTransferServerUploadTest$FailuresAfterReady`. |
| **T10** Recovery (M3 part) | One upload completes, another is interrupted, and a crash leftover is planted in staging. The host is restarted (new registry, new store on the same `data.dir`). | PASS. Staging is cleared at startup; old sessions get `STALE_BINDING`; after rejoining, the list shows exactly the completed file; it downloads byte-identical; new uploads work. The 20-second control-expiry part of T10 belongs to M1 (`RoomClientTest`). |
| **T12** Stale binding (file parts) | A room switch during a 5 MB upload, then reuse of the old binding for `FILE_LIST`, `FILE_GET` and `FILE_PUT`. | PASS. The upload reports `BINDING_CHANGED` and nothing is committed in either room. All three stale operations get `STALE_BINDING`. The fresh binding sees only its own room, gets `FILE_NOT_FOUND` for the old room's file ID, and can upload. The chat and private-note parts of T12 belong to M5 and M4. |

## 3. Manual verification (reported by the M3 owner, not executed by the assistant)

These were reported after S13 for the packaged server and **two client windows** on one laptop. All passed:

1. The **Shared Files** tab appears exactly once and is detached (actions disabled) before joining a room.
2. Joining a room attaches the panel and shows that room's files.
3. Client A uploaded a file; client B saw it after joining the same room.
4. Client B downloaded the file; its SHA-256 matched the original (`Get-FileHash`).
5. An existing destination file was not overwritten.
6. Switching rooms updated the panel to the new room's files.
7. Leaving or disconnecting detached the panel and disabled its actions.

## 4. Not yet verified, or verified elsewhere

| Item | Status |
| :--- | :--- |
| T07 "while chatting": chat stays responsive during two transfers in the real app | Manual check outstanding (see "S14 — remaining manual acceptance checks" in `M3_IMPLEMENTATION_PLAN.md`). Chat itself is M5. |
| T10 restart with the **packaged** server (stop, restart, rejoin, download) | Automated at component level (§2); manual packaged run outstanding. |
| Cancel button and the uncertain-outcome warning in the real window | Covered headlessly by `SharedFilesPanelTest`; not reported manually. |
| `BUSY` seen from the GUI | Covered by tests; hard to trigger by hand (needs 13 simultaneous connections). |
| Two laptops over classroom Wi-Fi (Q08/T11) | Not run. Requires firewall TCP 45403 (README §8). |
| Keyboard-only use of the tab (mnemonics Alt+R / Alt+U / Alt+D) | Implemented; not manually verified. |
| Symlink recovery tests on Windows | Skipped here (no Developer Mode); expected to run on Linux CI. |

## 5. Outstanding integration dependency

- **Safe room IDs (M1 review pending).** S05 added `RoomDefinition.isSafeId` and made `ConfigLoader` reject unsafe room IDs and IDs that differ only in letter case. This is documented in `docs/architecture/protocol.md` §2.
- The repository contains **no record of M1/group-leader review or approval**. The only commit touching `ConfigLoader`/`RoomDefinition` after project setup is M3's `e5ce7ea`.
- The default rooms (`netprog`, `revision`, `workshop`) are unaffected.
