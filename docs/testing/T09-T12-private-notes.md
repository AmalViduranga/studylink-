# T09 / T12 Private Notes (M4) Verification Evidence

### Test Evidence: T09, T12 (private-note part) — Private notes to the host over TLS 1.3

- **Commit SHA:** branch `feat/private-notes-tls`, HEAD `0a5f66f` (*feat(notes): add demo TLS setup script for private notes*). The Maven run in §1 was made on `eb2bbfb` plus the M6 files in `tools/`, which were then committed as `0a5f66f`. That commit changed only `tools/`, so the Java code and tests are the ones in `0a5f66f`.
- **Run classification:**
  - **(A)** Automated unit, integration and Swing tests in the repository, executed by the M4 coding assistant.
  - **(B)** Manual checks on the packaged applications, reported by the M4 owner (see §3).
  - These are reported separately. No screenshots or terminal transcripts are claimed for (B).
- **Tester / Owner:** `M4` (Private Notes over TLS)
- **Date:** `2026-12-02`
- **Environment:**
  - Windows 11 x86_64 (Windows PowerShell 5.1).
  - OpenJDK `21.0.13.1` LTS (Temurin).
  - Maven `3.9.11` through `.\mvnw.cmd -o` (offline).
  - (A): IPv4 loopback with ephemeral test ports; test TLS stores are generated in temporary folders. (B): one laptop.
- **Requirements covered:** `F11`, `F12`, `Q03` (note part), `Q05`.
- **Outcome:** **PASS** for every automated M4 check. User-reported manual checks passed. See §4 for what remains unverified.

---

## 1. Automated verification (executed)

Command, run from the repository root with no StudyLink process running:

```powershell
.\mvnw.cmd -o clean verify
```

Observed result: **BUILD SUCCESS**, no compiler warnings.

| Module | Tests run | Failures | Errors | Skipped |
| :--- | ---: | ---: | ---: | ---: |
| `studylink-shared` | 626 | 0 | 0 | 0 |
| `studylink-server` | 331 | 0 | 0 | 4 |
| `studylink-client` | 214 | 0 | 0 | 0 |

The 4 skipped server tests are M3's symbolic-link cases in `RoomFileStoreRecoveryTest$LinksAndJunctions` (no Windows Developer Mode). No M4 test was skipped.

### 1.1 M4 test classes in this run

| Module | Test class | Tests | What it proves |
| :--- | :--- | ---: | :--- |
| shared | `NoteProtocolTest` | 219 | `PRIVATE_NOTE` request parsing in the `protocol.md` §3.5 check order, response builders, receipt parsing, ID formats, the 2,048-byte UTF-8 text rule, no text in `toString()` |
| shared | `NoteReceiptTest` | 45 | Receipt record: exact components, no text field, strict validation, metadata-only `toString()` |
| server | `ServerTlsContextsTest` | 12 | Keystore checks: missing file, missing or wrong password (never echoed), truststore instead of keystore, two keys, mismatched or expired certificate, TLS 1.3 only |
| server | `PrivateNoteServiceTest` | 9 | Invalid TLS material leaves only private notes unavailable with the port unbound; a bind failure is reported |
| server | `PrivateNoteServerTest` | 22 | TLS 1.3 only (TLS 1.2 and plaintext clients rejected), receipt without text, idempotent retry, inbox limit, stale binding including a room switch inside the commit guard, no remote list/read, note text absent from logs |
| server | `HostInboxTest` | 15 | `(sessionId, requestId)` idempotency, 100 notes per room, random unique note IDs, concurrent retries create one note |
| server | `HostInboxCommandsTest` | 14 | `help`, `list` (metadata only, never text or session/request IDs) and `read`, safe display of note text |
| server | `HostInboxConsoleTest` | 11 | Console starts only on a verified terminal and only while notes run; a note sent over TLS is listed without text and read only on the terminal |
| server | `ServerMainPrivateNotesTest` | 5 | Real `ServerMain`: TLS 1.3 service with valid material; other services keep working without it; occupied notes port aborts startup; note text absent from output and files |
| client | `ClientTlsContextsTest` | 8 | Truststore checks: missing file, missing or wrong password, no certificates, a host keystore with a private key is never used |
| client | `PendingNoteTest` | 12 | Local text rules, a new request ID per note, no text in `toString()` |
| client | `PrivateNoteClientTest` | 8 | Delivery over verified TLS 1.3, retry returns the original receipt, stale binding, full inbox, untrusted certificate rejected before any note is sent |
| client | `PrivateNoteClientFailureTest` | 21 | TLS 1.2 server, expired certificate, trusted certificate for another host, exact host string checked, plaintext server never receives the note, uncertain outcomes, text never in logs |
| client | `PrivateNoteClientRoomIntegrationTest` | 3 | Uses the room connection's host and `HELLO` port; a room switch makes old notes stale; the typed hostname is the one verified |
| client | `PrivateNotePanelTest` | 21 | Swing dialog: UTF-8 byte counter, sending off the EDT, retry of the identical note, room-switch warnings, text never in labels or logs |
| client | `PrivateNoteBarTest` | 8 | The **Private note to host…** button follows join/switch/leave/disconnect; real TLS delivery to the host inbox; untrusted host and missing password reported |

Total: 433 M4 tests, 0 failures, 0 skipped.

### 1.2 One-off checks of the demo TLS script (assistant, not committed)

- A throwaway PowerShell test script ran `tools/prepare-demo-tls.ps1` through 36 cases: input validation, generation, reruns with and without `-Force`, default paths, and the password rules with a stand-in `Read-Host`. Result: 36/36 passed.
- A throwaway Java harness ran 50 checks with 0 failures, using the real `studylink-server.jar` and the existing client classes.
  - **Store contents:** EC P-256 key, the expected SANs, `digitalSignature` and `serverAuth` key usage, validity period and fingerprint; the truststore holds only the host certificate.
  - **Connections:** notes were accepted via `127.0.0.1` and `localhost`. `HOST_NOT_VERIFIED` was returned for the untrusted demo store, for a truststore from another run, and for `127.0.0.2` (not in the SANs).
- These scripts are not in the repository, so these results cannot be re-run from it.

## 2. SRS acceptance scenarios (automated)

| SRS test | Scenario | Observed |
| :--- | :--- | :--- |
| **T09** Delivery | A synthetic note is sent over TLS 1.3 and the receipt is checked (`PrivateNoteClientTest`, `PrivateNoteBarTest`, `ServerMainPrivateNotesTest`). | PASS. TLS 1.3 negotiated; the receipt has the note ID and no text; one inbox entry. |
| **T09** Retry | The same `PendingNote` (same `requestId`) is sent again, including after a lost answer and concurrently (8 TLS clients at once; 16 threads on the inbox) (`PrivateNoteClientTest`, `PrivateNoteClientFailureTest`, `PrivateNoteServerTest`, `HostInboxTest`). | PASS. The original receipt is returned and exactly one note is stored. |
| **T09** Untrusted certificate | The host's certificate is not in the client's truststore (`PrivateNoteClientTest`, `PrivateNoteBarTest`). | PASS. `HOST_NOT_VERIFIED`; the inbox stays empty; the text is kept for retry. |
| **T09** Mismatched hostname/IP | A trusted certificate whose SANs do not list the host string used, by IP and by name (`PrivateNoteClientFailureTest`, `PrivateNoteClientRoomIntegrationTest`). | PASS. `HOST_NOT_VERIFIED`; the server receives no request. |
| **T09** No weaker transport | TLS 1.2-only and plaintext peers on both sides (`PrivateNoteServerTest`, `PrivateNoteClientFailureTest`). | PASS. The handshake fails and no note is accepted or sent. |
| **T09** Note text privacy | A marker phrase is sent as note text (`PrivateNoteServerTest`, `ServerMainPrivateNotesTest`, `PrivateNoteClientFailureTest`, `PrivateNotePanelTest`). | PASS. The phrase is absent from server and client logs, server output, the server's files (data folder, stores, configuration) and UI labels. |
| **T12** Stale binding (note part) | An old binding after a room switch, a forged binding, and a room switch inside the commit guard (`PrivateNoteServerTest`, `PrivateNoteClientTest`, `PrivateNoteClientRoomIntegrationTest`). | PASS. `STALE_BINDING` or a local `BINDING_CHANGED`; nothing is stored; a fresh binding works. |
| **T12** Host inbox not readable by students | List or read requests sent to the notes port (`PrivateNoteServerTest`). | PASS. `UNSUPPORTED_OP`; replies contain no stored text or note ID. |

## 3. Manual verification (reported by the M4 owner, not executed by the assistant)

These were reported on 2026-12-02 for the packaged server and client on **one laptop**, in separate PowerShell windows, following [tools/README.md](../../tools/README.md) §3 and §5. All passed:

1. A private note sent from the client was delivered to the host over TLS 1.3.
2. In the server window, `list` showed the note and `read <noteId>` showed its text.
3. With the server using an untrusted certificate, the client refused to send the note.

## 4. Not yet verified, or verified elsewhere

| Item | Status |
| :--- | :--- |
| Retry with the same `requestId` in the real window | Automated (§2); not reported manually. |
| Mismatched hostname/IP with the packaged apps (`server.host=127.0.0.2`, [tools/README.md](../../tools/README.md) §5) | Automated (§2) and in the one-off harness (§1.2); not reported manually. |
| Note text absent from public chat traffic (T09) | Not captured. Notes travel only on the TLS port (`45404`), and no M4 code writes to chat, files or presence. Logs and server files are checked automatically (§2). |
| Two laptops over classroom Wi-Fi (Q08/T11) | Not run. Needs inbound TCP `45404` and a certificate whose SANs list the host's LAN IP ([tools/README.md](../../tools/README.md) §6). |
| Keyboard-only use of the note dialog (Q09/T11) | Not manually verified. |
| Stale binding (T12) in the real window | Automated only. |
| Chat part of T12 | Belongs to M5. |
