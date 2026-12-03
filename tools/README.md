# StudyLink Tooling & TLS Certificate Handoff (`tools/`)

## Ownership and Current Status

- **Owner:** Member 4 (`M4` — Private notes over TLS 1.3, port `45404`)
- **Primary reviewer:** Member 2 (`M2` — Discovery and manual endpoint naming alignment)
- **Current status:** `tools/prepare-demo-tls.ps1` is implemented. It generates the local demo TLS material with the JDK 21 `keytool`. No generated store, certificate or password is ever committed.

> **Phase-0 note:** The starter configuration check (`--check-config`) validates `tls.serverStore` and `tls.clientTrustStore` path settings **before** any PKCS12 files exist on disk. Teammates working on `M1`, `M2`, `M3` and `M5` can build, test and run `--check-config` without generating TLS material first. Without valid TLS material the server keeps every other service running and reports private notes (`M4`) as `UNAVAILABLE`.

---

## TLS Material (SRS Section 4.1, 5.4, F11, F12, Q05)

Only the private-note service (`TCP 45404`) uses TLS 1.3 via JSSE (`SSLContext`, `SSLServerSocket`, `SSLSocket`). Public room control, discovery, NIO chat and study file transfers run over standard TCP/UDP on the classroom IPv4 LAN.

| Artefact | Path written by the script | Machine | Contents | Password variable |
| :--- | :--- | :--- | :--- | :--- |
| Host keystore | `server/local/host.p12` | Host only | One EC P-256 private key and its self-signed certificate. The certificate's Subject Alternative Names (SANs) list the host's addresses and names. | `STUDYLINK_KEYSTORE_PASSWORD` |
| Client truststore | `client/local/host-trust.p12` | Every client, including a test client on the host | Only the host's public certificate. It never contains a private key, and the client refuses a file that does. | `STUDYLINK_TRUSTSTORE_PASSWORD` |
| Untrusted demo keystore (optional) | `server/local/untrusted-host.p12` | Host only | A second, unrelated identity with the same SANs. Its certificate is never put into the truststore. Used to demonstrate certificate rejection (`T09`). | `STUDYLINK_KEYSTORE_PASSWORD` |

All three paths are ignored by Git (the `local/` and `*.p12` rules in `.gitignore`).

---

## 1. Generate the stores

From the repository root, in Windows PowerShell:

```powershell
powershell -ExecutionPolicy Bypass -File tools\prepare-demo-tls.ps1 -WithUntrustedDemoStore
```

`-ExecutionPolicy Bypass` applies only to that one PowerShell process. The script needs JDK 21: it uses `%JAVA_HOME%\bin\keytool.exe`, or `keytool` on `PATH`.

**What it does:**
1. **Builds the SAN list** and prints it with the source of each entry:
   - always `DNS:localhost` and `IP:127.0.0.1`;
   - the IPv4 address of every network adapter that is up (loopback `127.x` and link-local `169.254.x` are skipped; virtual adapters such as VirtualBox or Hyper-V are included);
   - every `-IpAddress` and `-DnsName` value.
2. **Asks for two passwords**, each typed twice and never shown. Both must be at least 8 characters, and they must be different, because the truststore password is shared with students.
3. **Generates the stores into temporary files** with `keytool`:
   - an EC P-256 key and a `SHA256withECDSA` certificate;
   - `KeyUsage=digitalSignature` (critical) and `ExtendedKeyUsage=serverAuth`;
   - validity starting one day early (to tolerate slightly wrong laptop clocks) and ending `-ValidityDays` days from now (default 90).
4. **Moves them into place** only if every step succeeded.
5. **Prints** the store paths, the certificate's expiry, its **SHA-256 fingerprint**, the configuration lines and the launch commands.

**Options:**
- `-IpAddress 192.168.1.50,10.0.0.5`: add IPv4 addresses, such as the one students will type.
- `-DnsName myhost`: add host names. This only helps if the student laptops can resolve the name; IP addresses are more reliable.
- `-SkipLanDetection`: leave out the detected adapter addresses and use only `localhost`, `127.0.0.1` and your `-IpAddress`/`-DnsName` values. Use this to exclude virtual adapters.
- `-WithUntrustedDemoStore`: also create `server/local/untrusted-host.p12`. It uses the keystore password.
- `-Force`: regenerate and replace existing stores. Without it, the script stops and changes nothing if any store it would write already exists.
- `-ValidityDays 30`: certificate lifetime, from 1 to 365 days (default 90).
- `-PasswordsFromEnvironment`: read both passwords from `STUDYLINK_KEYSTORE_PASSWORD` and `STUDYLINK_TRUSTSTORE_PASSWORD` instead of prompting, for example when regenerating in a window where both are already set.
- `-ServerStore`, `-ClientTrustStore`, `-UntrustedStore`: other output paths.

**Password safety:**
- Passwords reach `keytool` only through an environment variable of the `keytool` process (`-storepass:env`).
- They are never printed, logged, written to a file or placed on a command line.
- `keytool` runs with its input closed, so it can never stop and wait at a hidden prompt.

**Running it again:**
- **Without `-Force`:** existing stores are never overwritten.
- **With `-Force`:** the script regenerates every store it writes. The old files are replaced only after all new ones were created successfully. No backups are kept, because extra copies of a private key are a risk. Each regeneration creates a new certificate, so **copy the new `host-trust.p12` to every student laptop afterwards**.
- **Adding the untrusted store later:** run the script with `-Force -WithUntrustedDemoStore`.

---

## 2. Point the configuration at the stores

The server and the client resolve store paths against the folder they are **started from**, so start both jars from the repository root. In `config/studylink.properties` (if it does not exist, copy `config/studylink.example.properties`; the copy is ignored by Git), set:

```properties
tls.serverStore=server/local/host.p12
tls.clientTrustStore=client/local/host-trust.p12
```

Use forward slashes: a backslash is an escape character in `.properties` files. For other computers to connect, also set `server.host` to the host's LAN address (README section 8).

---

## 3. Launch with the passwords (two PowerShell windows)

The commands below read each password without showing it. The variable exists only in that PowerShell window.

**Server window** (repository root):

```powershell
$env:STUDYLINK_KEYSTORE_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host -AsSecureString 'Keystore password')).Password
java -jar server\target\studylink-server.jar
```

The banner must show `M4 notes ... LISTENING on <host>:45404 (TLSv1.3)`. If it shows `UNAVAILABLE: ...`, the reason names the problem (store not found, wrong password, expired certificate…). The other services keep running.

**Client window** (repository root):

```powershell
$env:STUDYLINK_TRUSTSTORE_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host -AsSecureString 'Truststore password')).Password
java -jar client\target\studylink-client.jar
```

**Never use `setx` for these passwords:** it stores them permanently, in plain text, in the user's environment.

---

## 4. Student laptops

1. Copy **only** `client\local\host-trust.p12` into the student's `client\local\` folder. **Never copy `host.p12`.**
2. Give the students the truststore password separately, for example spoken in class, not in the same message as the file.
3. Have each student compare the fingerprint with the one the host's script printed:

   ```powershell
   $env:STUDYLINK_TRUSTSTORE_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host -AsSecureString 'Truststore password')).Password
   keytool -list -v -keystore client\local\host-trust.p12 -storepass:env STUDYLINK_TRUSTSTORE_PASSWORD
   ```

   The `SHA256:` line must equal the host's fingerprint.

The client verifies the host's certificate against this truststore **only** (never the JVM `cacerts`). It also checks the certificate's SANs against the exact address or name the student connected to (endpoint identification `HTTPS`), before any note is sent.

---

## 5. Demonstrations

### Host inbox console
- **Where:** the console runs in the server window when the server is started directly in an interactive PowerShell window (not redirected or piped). It prints `Host inbox console ready: type 'help', 'list' or 'read <noteId>'. Note text appears only on this terminal.`
- **Commands:** at the `inbox>` prompt, use:
  - `help`
  - `list`: every note's ID, room, sender label, time and size, **never the text**
  - `list netprog`: one room
  - `read <noteId>`: show one note's text
- **What it never shows:** session IDs, request IDs or display names.
- **Storage:** notes stay in memory only and disappear when the server stops.

### Certificate rejection (untrusted host)
Requires `-WithUntrustedDemoStore`.
1. Stop the server. In `config/studylink.properties`, set `tls.serverStore=server/local/untrusted-host.p12`.
2. Start the server with the same keystore password. The banner still shows `M4 ... LISTENING ... (TLSv1.3)`, because the untrusted identity is valid; it is simply not in the students' truststore.
3. In the client, reconnect, join a room and send a private note. It is refused with "The host's identity could not be verified over TLS 1.3 … The note was not sent.", and nothing reaches the host (no new note appears in `list`).
4. Set `tls.serverStore` back to `server/local/host.p12` and restart the server.

### Name/address mismatch (optional, on one computer)
1. Set `server.host=127.0.0.2` and restart the server. Windows accepts every `127.x` loopback address.
2. In the client, connect to `127.0.0.2`.
3. The room connection works, but a private note is refused with the same "could not be verified" message, because `127.0.0.2` is not in the certificate's SANs.
4. Set `server.host` back afterwards.

---

## 6. LAN limitations and troubleshooting

- **The host's address changed:** the certificate only names the addresses present when it was generated. If the host's IP changes (DHCP, another network), notes fail with "could not be verified". Run the script again with `-Force` and copy the new `host-trust.p12` to the students. A phone hotspot or a router with a fixed address avoids this.
- **Other laptops cannot connect at all:** allow Java through Windows Defender Firewall on **Private** networks (a Public network profile blocks incoming connections). Many campus Wi-Fi networks also isolate clients from each other, and a hotspot avoids that.
- **Too many SANs:** VirtualBox or Hyper-V adapters add harmless extra addresses. Use `-SkipLanDetection -IpAddress <LAN IP>` to list exactly what you want.
- **Certificate expired:** the server shows `M4 ... UNAVAILABLE: host certificate ... expired`. Regenerate with `-Force`.
- **"running scripts is disabled on this system":** start the script with `powershell -ExecutionPolicy Bypass -File ...` as shown above.

---

## Security & Git Hygiene Rules

- **Never commit** `local/`, `*.p12`, `*.pfx`, `*.jks`, `*.key`, `*.pem`, `*.cer`, `*.crt`, or real passwords to Git. `.gitignore` excludes these paths, and the script writes only inside the ignored `local/` folders.
- **Never store passwords** in `config/studylink.example.properties`, `config/studylink.properties`, scripts or batch files. Supply them at runtime via `STUDYLINK_KEYSTORE_PASSWORD` (host) and `STUDYLINK_TRUSTSTORE_PASSWORD` (client).
- **Keep `host.p12` on the host:** never send it to students, into chat or to a shared drive. Distribute only `host-trust.p12`.
- See [../config/studylink.example.properties](../config/studylink.example.properties) and [../docs/architecture/protocol.md](../docs/architecture/protocol.md) for the configured paths and TLS 1.3 handshake requirements.
