# T01 & T03 Discovery, Presence & UDP Bounds Verification Evidence (`M2` on `feat/discovery-udp`)

### Test Evidence: T01, T03, T05-UDP — UDP Discovery, Unicast Presence & Datagram Bounds
- **Commit Base:** `dev` at `b53aba4` (*Merge pull request #19 from AmalViduranga/feat/rooms-chat-integration*)
- **Feature Branch:** `feat/discovery-udp`
- **Tester / Owner:** `M2` (Discovery & Presence — `UDP 45400`)
- **Date:** `2026-11-29`
- **Environment:** Windows 11 x86_64 (Windows PowerShell), Oracle JDK `21.0.12`, Apache Maven `3.9.11` via `.\mvnw.cmd`, IPv4 loopback (`127.0.0.1`, ephemeral UDP ports).
- **Requirements Covered:** `F01`, `F02`, `F05`, `Q06` (UDP `<= 1,200` B), `Q07` (3 s discovery fallback, 10 s lease / `<= 12 s` hide)

---

### 1. Automated Headless Verification (Loopback + Ephemeral Ports — `PASS`)
1. **Shared Protocol Bounds (`lk.studylink.shared.protocol.DiscoveryProtocolTest` — 5 tests):**
   - Verified `1,200`-byte `DISCOVER` packet is accepted and `1,201`-byte packet is rejected (`Q06`, `T05` UDP part).
   - Verified unknown `"v"` (`2`) and malformed JSON are rejected without throwing.
   - Verified `ROSTER` encoding caps serialized JSON at `<= 1,200` bytes.
2. **Discovery (`lk.studylink.client.discovery.DiscoveryTest` — 4 tests):**
   - `T01` Normal: directed loopback `DISCOVER` to `DiscoveryServer` returns `Endpoint("127.0.0.1", 45401)` derived from packet sender address + `controlPort`.
   - `T01` Failure: filters wrong `nonce`, wrong `"v"`, oversize `1,201`-byte `OFFER`, and deduplicates multiple `OFFER`s by `serverId`.
   - `T01` Timeout: unanswered `DISCOVER` returns empty list within the discovery window (`>= 300 ms`, `< 3,000 ms`).
   - `T05` UDP Server Resilience: `DiscoveryServer` ignores a `1,201`-byte packet and immediately serves the subsequent valid `DISCOVER`.
3. **Presence (`lk.studylink.server.discovery.PresenceRegistryTest` — 2 tests, `lk.studylink.client.discovery.PresenceClientTest` — 4 tests):**
   - `T03` Fake-Clock Lease Expiry & Recovery: with injectable monotonic `nanoClock`, silent member expires after `10,500 ms` (`> 10,000 ms` lease, within `12,000 ms` hide target) and returns on resumed `HEARTBEAT`.
   - `T03` Stale Binding & Out-of-Order Sequence: switched `RoomBinding` revision and lower/equal `seq` are rejected.
   - `T03` Real `RoomSessionRegistry` + `DiscoveryServer` + `PresenceClient`: `HEARTBEAT` receives `ROSTER` containing active member; injected older `seq` `ROSTER` is ignored; `start()` twice + `stop()` lifecycle leaves zero dangling tasks; pause + resume uses strictly increasing `seq`; missing `ROSTER` triggers `onPresenceUnavailable`.
4. **Swing UI & EDT (`lk.studylink.client.ui.DiscoveryAndPresencePanelTest` — 3 tests):**
   - Manual fallback validation (blank host / invalid port shows `"Connection failed: ..."`, valid input fires `Consumer<Endpoint>`).
   - `PresenceRosterPanel` attaches to `RoomBinding`, renders `PresenceEntry`, and detaches cleanly on the EDT.
   - `Pause Presence` / `Resume Presence` toggle sets `"Presence paused (demo)"`, stops UDP heartbeats without touching TCP/chat, and resumes cleanly.

---

### 2. Physical Two-Laptop Verification (`UNRUN` — Template for Live Classroom Run)
> **Status:** `UNRUN` in headless CI. Complete the table below on two physical laptops connected to the classroom IPv4 LAN before the release PR (`dev -> main`).

| Field | Value |
| :--- | :--- |
| **Commit SHA** | `<git rev-parse HEAD>` |
| **Tester (M2)** | `<Name>` |
| **Date** | `YYYY-MM-DD` |
| **Host OS & JDK** | `<e.g. Windows 11, JDK 21.0.12>` |
| **Client OS & JDK** | `<e.g. Windows 11 / Ubuntu 24.04, JDK 21>` |
| **Network Setup** | `<Classroom Wi-Fi / Hotspot / Wired LAN + Host IPv4>` |
| **Steps Executed** | `1. Allow UDP 45400 & TCP 45401-45404 on host. 2. Run Find Server on Laptop 2. 3. Test manual fallback. 4. Join netprog on both laptops and run Pause Presence demo.` |
| **Expected Result** | `Host discovered within 3 s; manual fallback connects; paused client disappears within 12 s while TCP chat stays live; resumes on click.` |
| **Observed Result** | `<Record actual observations>` |
| **Timestamps / Recording** | `<Filename or HH:MM:SS timestamps for discovery, expiry <= 12 s, and resume>` |
| **Outcome** | `UNRUN` (`PASS` / `FAIL`) |

---

### 3. Manual Steps for the Pause-Presence Demo (Two Clients)
1. Ensure **Client A** and **Client B** are both joined to the same room (e.g. `Network Programming (netprog)`), and both appear in `Online Room Members (UDP Presence — M2)`.
2. On **Client A**, click **Pause Presence** (or press `Alt+P`):
   - **Client A**'s roster status label immediately changes to `Presence paused (demo)`, and the button label changes to `Resume Presence`.
   - **Client A**'s TCP room session (`Connected`) and NIO live chat remain fully usable — send a chat message from **Client A** to prove TCP chat continues.
3. Watch **Client B**'s `Online Room Members` list for up to `12 seconds`:
   - Within `10–12 seconds` (`10 s` lease + `2 s` sweep), **Client A** disappears from **Client B**'s roster and `Online members: 1` is shown.
4. On **Client A**, click **Resume Presence** (`Alt+P`):
   - **Client A** restarts UDP heartbeats with the active `RoomBinding` and a fresh increasing `seq`.
   - Within `3 seconds`, **Client A** reappears in **Client B**'s roster (`Online members: 2`), and **Client A**'s button returns to `Pause Presence`.

---

### 4. One-Machine Smoke Test Checklist (`127.0.0.1` Loopback)
Use this checklist to verify the packaged JARs locally on a single Windows laptop:

1. **Start Host Server:**
   ```powershell
   java -jar server/target/studylink-server.jar --config config/studylink.example.properties
   ```
   - **Expected console output:** `LISTENING on 0.0.0.0:45400` (`M2`), `127.0.0.1:45401` (`M1`), `127.0.0.1:45402` (`M5`).
2. **Start Client 1 and Client 2** (in two separate PowerShell terminals):
   ```powershell
   java -jar client/target/studylink-client.jar --config config/studylink.example.properties
   ```
3. **Discover or Apply Manual Endpoint (on both clients):**
   - Click **Find Server** (`Alt+F`) -> status shows `Searching...`, then `Found 1 server(s). Press Use Selected or Enter.` (or click **Apply Manual** with `127.0.0.1` and `45401` -> status shows `Selected manual endpoint 127.0.0.1:45401.`).
   - Click **Use Selected** (`Alt+U`) -> `Server Host` and `Control Port` populate.
4. **Connect & Join Same Room:**
   - Enter `Amal` on Client 1 and `Kasun` on Client 2; click **Connect** -> `Connection State` shows `Connected`.
   - Select `Network Programming` on both and click **Join / Switch Room** -> `Active Room` shows `Network Programming (netprog) - Revision 1`.
5. **Verify Online Roster:**
   - Both `Online Room Members` panels show `Amal` and `Kasun`, with status label `Online members: 2`.
6. **Pause Presence & Observe 12 s Expiry:**
   - On Client 2 (`Kasun`), click **Pause Presence** -> Client 2 shows `Presence paused (demo)` and button `Resume Presence`.
   - Send a chat message from Client 2 -> message still appears in Client 1 and Client 2's chat transcripts (TCP/NIO unaffected).
   - Within `12 seconds`, Client 1's roster removes `Kasun` and shows `Online members: 1`.
7. **Resume Presence:**
   - On Client 2, click **Resume Presence** -> within `3 seconds`, both clients show `Online members: 2` (`Amal`, `Kasun`) and Client 2 button returns to `Pause Presence`.
8. **Leave Room & Verify Roster Clears:**
   - Click **Leave Room** on Client 2 -> Client 2's roster clears and shows `Outside all rooms`; `Pause Presence` button is disabled.
