# Threat model

This document describes what PocketHost 0.1.0 protects, against whom, how, and what it does not
protect. It covers the Android app, the `core` library it uses, the reference relay, and the
embedded Python runtime. Where a control was verified by a test, the test is named; results are in
[TESTING.md](TESTING.md). Unfixed problems are listed in [KNOWN_ISSUES.md](KNOWN_ISSUES.md).

PocketHost has not had an independent security review.

## 1. System summary

- PocketHost is an unrooted Android app. Each project's workload is a separate Linux process
  started from the app (the embedded CPython 3.14.10 interpreter). All workloads and the app share
  one Linux user ID, because Android gives an app no way to create more users.
- The app's data (projects, deployments, volumes, the encrypted database, wrapped keys) lives in
  its private storage under `/data/user/0/dev.pockethost/`.
- A workload listens on a loopback port (127.0.0.1). PocketHost can expose it further through an
  authenticated HTTPS gateway on the Wi-Fi or VPN address (LAN), or through an outbound tunnel to a
  relay server the user runs (Public).
- Telegram bots (several per project if needed) are driven by PocketHost, which keeps each bot's
  token and forwards updates to the workload over loopback.

## 2. Assets

| Asset | Where it lives | Why it matters |
|---|---|---|
| Secret values (API keys, bot tokens) | Encrypted database, AES-256-GCM per value | Their disclosure gives access to third-party accounts. |
| Access tokens for LAN and public exposure | Stored as reserved secrets (`ph.gateway.token`) | They control who can reach hosted services. |
| Relay device token, Git token | Reserved system secrets | They let someone connect to the user's relay or private repositories. |
| Project source, deployments, volume data | Files in app-private storage | User code and user data. |
| Database (projects, env vars, logs, events, jobs, Telegram state) | `databases/pockethost.db`, SQLCipher | Configuration and history. |
| Database and secrets keys | `files/keys/db.dek`, `files/keys/secrets.dek`, wrapped by a Keystore key | Whoever can unwrap them can read the database and secrets. |
| Backup files | Wherever the user saves them | They can contain all project data and, if the user opts in, secrets. |
| Data exports | Wherever the user saves them | A plain, unencrypted ZIP of one volume. |
| Availability of hosted services | Running processes | Users rely on bots and APIs staying up. |

## 3. Trust boundaries

1. **Device user and screen lock.** Whoever can use the unlocked phone controls PocketHost.
2. **Android app sandbox.** Other apps run under other user IDs and cannot read PocketHost's files.
3. **PocketHost and its workloads.** Workloads are separate processes but share the app's user ID.
   A workload is trusted only as far as the code it runs.
4. **Between workloads.** Only the Python filesystem guard separates projects. It is not a
   security boundary.
5. **Device and network.** Loopback is reachable by every app on the phone; the LAN gateway and
   the relay tunnel cross into networks the user does not control.
6. **Phone and relay.** The relay is operated by the user but runs on a server that can be
   attacked separately.

## 4. Adversaries considered

- A thief or someone with brief physical access to the phone.
- Another app installed on the same phone, without root.
- An attacker on the same Wi-Fi network, or on the network path (hostile hotspot, compromised
  router, DNS spoofing).
- An internet attacker who finds a public service URL.
- A malicious or compromised Python package, or a malicious project imported by the user.
- A crafted data archive, database file or `.env` file the user imports, or a download altered on
  the way.
- An attacker who compromises the relay server.
- An attacker who obtains a backup file.

Not considered: an attacker with root or kernel code execution on the phone (see section 5.8), a
compromised Android system image, hardware attacks on the secure element, and the user acting
against their own interest.

## 5. Threats

Each subsection lists the threat, what PocketHost does about it, what remains, and what the user
can do.

### 5.1 Device theft

**Threat.** The phone is lost or stolen. The attacker wants project data, secrets, tokens, or
access to the services the phone hosts.

**What PocketHost does.**

- All PocketHost data is in Android's credential-encrypted storage. Before the first unlock after
  a boot, it cannot be read, and PocketHost does not run (Android sends `BOOT_COMPLETED` only
  after the user unlocks).
- The database is encrypted with SQLCipher using a random 32-byte key (`db.dek`). Secret values
  have a second layer: AES-256-GCM under a separate key (`secrets.dek`), with the project ID and
  secret name as associated data, so a value cannot be moved to another project or name. Both
  keys are wrapped by an AES-256-GCM key (`pockethost.master.kek.v1`) generated inside the Android
  Keystore. The Keystore key cannot be exported and is hardware-backed on devices with a TEE or
  StrongBox; the Diagnostics screen shows which. Verified by `SecurityAndStorageTest` (database
  file has no SQLite header and no plaintext, wrong key is rejected, secrets are slot-bound).
- Android backup and device-to-device transfer are disabled (`allowBackup="false"` and data
  extraction rules that exclude everything), so app data is not copied to cloud backups.
- Secret values cannot be displayed in the UI after they are saved, only replaced.

**What remains.**

- The Keystore key is deliberately not bound to user authentication, because PocketHost must
  decrypt while hosting with the screen locked. A thief who gets the phone while it is locked but
  was unlocked since boot does not get the data without an exploit or an authorised USB debugging
  connection, but hosted services keep running and stay reachable.
- With the phone unlocked, the attacker can do everything the user can: read access tokens, read
  plain environment variables, change sharing, and export a backup that includes secrets under a
  passphrase the attacker chooses. PocketHost has no app lock.

**What you can do.** Use a strong screen lock and a short screen timeout. Keep USB debugging off
on a phone that hosts anything important. Use Find My Device to wipe a lost phone. Rotate access
tokens, relay device tokens and third-party secrets after a loss.

### 5.2 Malicious applications on the same phone

**Threat.** Another installed app tries to read PocketHost's data, call its services, or trick it
into actions.

**What PocketHost does.**

- Android's sandbox keeps other apps out of PocketHost's private storage, its database and its
  Keystore keys.
- Exported components are minimal: the launcher activity, and a boot receiver that only acts on
  `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED`, which only the system can send. The hosting service
  is not exported. The debug-only lifecycle receiver exists only in debug builds and requires
  `android.permission.DUMP`, which only the shell and the system hold.
- The app's own HTTP clients refuse cleartext traffic except to loopback, and trust only the
  system certificate store, not user-installed CAs.

**What remains.**

- Any app on the phone can connect to a workload's loopback port (127.0.0.1:8100 and up) without
  credentials. Android does not restrict loopback connections between apps. The access token
  protects only the LAN gateway and the relay path.
- The LAN gateway listens on the phone's Wi-Fi or VPN address, so local apps can reach it too, but
  they need the access token like anyone else.
- Copying an access token puts it on the clipboard, where a keyboard or the foreground app can
  read it. An accessibility service with screen access can read a token while it is shown.

**What you can do.** Treat loopback services as reachable by every app on the phone: add your own
authentication to anything sensitive, even if it is not shared. Do not install untrusted apps on
a phone that hosts services. Avoid granting accessibility access to apps you do not trust.

### 5.3 Compromised dependencies

**Threat.** A Python package installed into a project (or a project imported from an untrusted
source) contains malicious code. Or a build-time dependency of PocketHost itself is compromised.

**What PocketHost does.**

- Each project gets its own dependency directory (`deps/<key>`), installed with
  `pip install --target`; there is no shared `site-packages` that one project's packages could
  modify for others. pip runs with `-P` and with the bundled pip wheel first on the module path,
  so project files cannot replace pip's own modules during the install.
- pip and the workload run under the Python filesystem guard. It refuses access to PocketHost's
  private directory except the project's own tree, makes the shared interpreter and CA bundle
  read-only, blocks other processes' `/proc/<pid>/environ` and memory, and checks paths passed to
  `sqlite3.connect`. Verified by `EndToEndTest.guard_blocks_access_to_other_projects_and_app_secrets`.
- pip verifies TLS against an exported copy of the system CA store (`SSL_CERT_FILE`, `PIP_CERT`),
  which excludes user-installed CAs.
- The embedded CPython release is pinned by SHA-256 in `scripts/stage_runtime.py`, and the Gradle
  distribution by SHA-256 in the wrapper properties. Gradle repositories are restricted by group
  (Google Maven serves only `com.android`, `com.google` and `androidx` groups).

**What remains.**

- The guard is defence in depth, not a sandbox. Code in a project can bypass it with a native
  extension, `ctypes`, or by starting another program (for example `subprocess.run(["cat", path])`
  with a binary from `/system/bin`). Such code can then read and change other projects' files and
  read their secrets from their environment. It still cannot read the encrypted database without
  the Keystore key, but it runs as the same user ID as PocketHost, so it could ask the Keystore to
  unwrap the keys if it implements that itself.
- A malicious package always has the project's own secrets, files and network access.
- Gradle dependency verification metadata is not configured, so a compromised artifact in a Maven
  repository with the pinned version would not be detected by checksum.

**What you can do.** Run only code you trust. Pin dependency versions and hashes in
`requirements.txt` (`pip install --require-hashes` format). Host untrusted experiments on a
separate phone. Keep secrets per project and give each project only the secrets it needs.

### 5.4 Compromised networking

**Threat.** An attacker on the Wi-Fi network or the network path intercepts or alters traffic:
a hostile hotspot, a compromised router, DNS spoofing, or a TLS interception proxy.

**What PocketHost does.**

- Every remote connection made by the app (Telegram Bot API, relay tunnel, Git hosts) uses TLS with
  certificate and host-name verification against the system CA store. User-installed CAs are not
  trusted by the app or by the Python CA bundle, which defeats interception proxies that rely on
  installing a CA. Cleartext HTTP from the app is blocked except to loopback.
- The relay URL must use `wss://` (plain `ws://` is accepted only for 127.0.0.1 or localhost); the
  URL is parsed and URLs with user information, queries or fragments are rejected.
- LAN exposure uses HTTPS with an EC key generated in the Android Keystore
  (`pockethost.gateway.tls.v1`). The certificate's SHA-256 fingerprint is shown in the app so
  clients can check it. Verified by `SubsystemsDeviceTest.lan_gateway_serves_tls_with_a_keystore_key_and_enforces_the_token`.
- Network state is reported honestly: the app shows "Online" only when Android has validated
  internet access, and reports captive portals and networks without internet separately.

**What remains.**

- The LAN certificate is self-signed. A client that accepts it without checking the fingerprint
  can be intercepted by someone on the same network, and the access token it sends can be stolen.
- Workload processes make their own network connections. PocketHost does not restrict where a
  workload connects or whether it uses TLS.

**What you can do.** Check the certificate fingerprint the first time a client connects over the
LAN. Prefer a VPN such as Tailscale or WireGuard for access from other devices. Use TLS in your
own workloads' outbound connections.

### 5.5 Exposed service ports

**Threat.** A hosted service becomes reachable by people who should not reach it, through the LAN
gateway, the relay, or loopback. Attackers then brute-force credentials, exploit the service, or
overload the phone.

**What PocketHost does.**

- Services are local-only by default. LAN and Public sharing are explicit per-project choices.
- Every non-local request needs the project's access token: 24 random bytes, presented as a
  Bearer token, as the password of HTTP Basic authentication (so a browser can log in), or in an
  `X-PocketHost-Token` header. Tokens are compared in constant time and removed before the request
  reaches the workload. There is no token-free mode. Rotating a token revokes the old one at once,
  including on open listeners and tunnel streams. Verified on the JVM by `GatewayTest` (including
  `replacing the token takes effect on a running listener`) and on the device by the LAN gateway
  test above.
- Each client address is limited to 20 requests per second (burst 40) and is locked out for
  5 minutes after 10 failed tokens within 60 seconds.
- The gateway parses only the request head, limits it to 32 KB and 100 headers, refuses requests
  with both `Content-Length` and `Transfer-Encoding` (a request smuggling defence), replaces
  `X-Forwarded-*` headers sent by LAN clients, and accepts at most 64 concurrent connections per
  listener. It binds only to the Wi-Fi and VPN addresses, never to all interfaces.
- The relay authenticates phones with device tokens (32 random bytes) and stores only their
  SHA-256 hashes. It rate-limits public clients (50 requests per second, burst 100), locks out
  addresses that present wrong device tokens, caps public connections at 512, and requires HELLO
  within 10 seconds of a tunnel connection. A service is reachable through the relay only while
  the phone announces it.

**What remains.**

- Loopback ports are open to other apps (section 5.2).
- Behind the gateway, the workload is as secure as its own code. The token protects the door, not
  the application.
- The relay operator, or an attacker who controls the relay server, sees public traffic in plain
  text after TLS termination, including the access tokens public clients send. A compromised relay
  can steal those tokens and serve false responses. It cannot reach unannounced services, the LAN
  gateway, or anything else on the phone.
- Rate limits are per client address. Many addresses, or many clients behind one address, are not
  distinguished.

**What you can do.** Share only what needs sharing. Rotate the access token if it may have
leaked. Keep the relay server patched and restrict who can log in to it. Put your own
authentication in services that handle sensitive data.

### 5.6 Leaked environment variables and secrets

**Threat.** Secret values end up somewhere they can be read: logs, events, notifications, crash
output, backups, other processes, or the screen.

**What PocketHost does.**

- Secrets are stored encrypted (section 5.1) and injected only into their own project's workload.
  Reserved credentials such as Telegram bot tokens and the gateway token are never injected. The
  workload learns only each enabled bot's id, username and delivery path
  (`POCKETHOST_TELEGRAM_BOTS`).
- Every log line from a workload is checked for each of the project's secret values, including
  reserved ones, and matches are replaced with a marker before the line is shown or stored. Lines
  are redacted before they are truncated. Verified by
  `EndToEndTest.secrets_are_injected_but_never_logged` (the value is absent from live logs, stored
  logs and events).
- A workload's environment is built from scratch; it never inherits PocketHost's own environment.
  Variables that would break the interpreter or the guard cannot be overridden by a project.
- The diagnostics report and notifications contain no secret values. Backups exclude secrets
  unless the user ticks "Include secrets".
- The guard blocks reading another process's `/proc/<pid>/environ`.

**What remains.**

- Redaction matches exact values only. A workload that prints a secret transformed (encoded,
  split, reversed) is not caught.
- Plain environment variables are not secrets: they are shown in the UI, included in backups, and
  protected only by the database encryption.
- Processes a workload starts inherit its environment. Native code can read other processes'
  environments despite the guard (section 5.3).

**What you can do.** Put credentials in secrets, not environment variables. Do not log
credentials. Give each project only the secrets it uses.

### 5.7 Application crashes

**Threat.** A workload crashes or misbehaves, or PocketHost itself is killed, leaving services
down, data corrupt, or processes running untracked.

**What PocketHost does.**

- Each workload is a separate process, so a crash affects only that project. The restart policy
  restarts it with exponential back-off and stops after the configured number of retries, marking
  it failed with the reason. Verified by `EndToEndTest.crashing_workload_is_restarted_by_policy`
  and the lifecycle run (a `kill -9` of the workload was restarted).
- A stop signals the workload's whole process group, so processes it started stop too. Verified by
  `EndToEndTest.stopping_a_workload_also_stops_the_processes_it_started`.
- Memory and run-time limits stop a runaway workload (see "Resources at runtime" in
  [MANIFEST.md](MANIFEST.md)), and admission control refuses new starts when memory, battery or
  temperature are outside the active resource profile.
- If PocketHost is killed, Android kills its workloads with it. On the next start PocketHost
  reconciles the database (every workload row records the process session that wrote it), kills
  any surviving process it can prove is its own (PID and command line), and records why the
  previous session ended. Verified by the lifecycle run (force-stop, then reopen:
  `recoveredOnStartup=1`).
- Deployments are immutable snapshots with a checksum file; activation is one database update;
  durable jobs use leases and recover after a crash (`SubsystemsDeviceTest`). Writes of
  configuration files go through a temporary file and an atomic rename.
- Replacing a volume's data (an import, a snapshot restore, or undoing a failed migration) writes
  an intent file and then does two renames. The next start finishes or undoes an interrupted
  switch before any workload starts, and keeps both copies if it cannot tell which is right.
  Verified by `DirectorySwapTest` (JVM, a crash after each step) and
  `DataImportDeviceTest.an_interrupted_switch_is_repaired_at_startup` (device). Both simulate
  the crash inside the process; a real process kill during a switch was not tested.

**What remains.**

- When PocketHost's process dies, every workload stops until hosting resumes (when the user opens
  the app, or at boot if enabled).
- The last half second of log lines can be lost if PocketHost is killed.
- See [KNOWN_ISSUES.md](KNOWN_ISSUES.md) for concurrency issues found by review.

### 5.8 Device rooting

**Threat.** The phone is rooted, by the user or by malware, and root-level code reads or changes
PocketHost's data.

**What PocketHost does.** Nothing beyond the controls above. PocketHost does not use root, does
not detect root, and does not use Google Play Integrity or similar services.

**What remains.** Root defeats the app sandbox. Root-level code can read all of PocketHost's files,
attach to its processes, and use its Keystore keys on the device (hardware-backed keys cannot be
copied off the device, but they can be used there). It can therefore read the database, secrets
and volumes, and impersonate PocketHost to the relay.

**What you can do.** Do not host anything sensitive on a rooted phone, or on a phone with an
unlocked bootloader, unless you accept that every root-capable app has full access.

## 6. Other threats

### 6.1 Stolen backup file

Backups are encrypted with AES-256-GCM in 64 KB chunks under a random key. That key is wrapped
with a key derived from the user's passphrase with PBKDF2-HMAC-SHA256 (600,000 iterations and a
random salt). File names and contents are inside the encryption; the format header (magic,
version, iteration count) is not. Secrets are excluded unless the user opts in. A stolen backup is
as strong as its passphrase. Restoring never overwrites existing projects; it creates new ones.
Verified by `SubsystemsDeviceTest.encrypted_backup_round_trips_files_env_and_opt_in_secrets` and
the JVM `BackupFormatTest`.

### 6.2 A malicious project in the same PocketHost

Because all projects share a user ID (section 5.3), a malicious project with native code can read
and change other projects' files and environments. Keep untrusted code out of a PocketHost that
also hosts something you care about.

### 6.3 Tampered APK

PocketHost has no update channel of its own. Install it only from a source you trust and check the
signing certificate. Android refuses updates signed with a different key.

### 6.4 Imported data and exports

**Threat.** A data archive is crafted to write outside the volume (absolute paths, `..`, links
pointing at other projects or at PocketHost's keys), to fill the phone's storage (a decompression
bomb), or to crash PocketHost with a malformed database. A download is altered on the way. A
`.env` file overrides variables PocketHost relies on. An exported ZIP is read by someone else.

**What PocketHost does.**

- Imports are extracted into a staging directory beside the volumes, never into the volume. The
  live data changes only after the user has reviewed the result and confirmed.
- An entry with an absolute path, a `..` segment, a NUL character, or a name longer than 255 bytes
  rejects the whole archive. Links, hard links and device files are skipped and never created.
  Extraction stops at 200,000 entries, and at a size limit computed from free storage (free space,
  minus 256 MB kept for the phone, minus room for a snapshot of the current data), counted on the
  extracted bytes. Verified by `ArchiveExtractorTest` (JVM) and
  `DataImportDeviceTest.tar_gz_from_pythons_tarfile_imports_and_links_are_skipped_or_rejected`
  (device, with archives written by Python's `tarfile`).
- SQLite files found in the import are checked with `PRAGMA integrity_check` in a separate
  embedded-Python process, so a hostile file can crash only that process. A damaged database blocks
  the import. Verified by `DataImportDeviceTest.a_damaged_database_blocks_the_import_and_leaves_data_untouched`.
- A URL import accepts `https://` only (plain `http://` only to 127.0.0.1 or localhost), rejects
  URLs with a user name or password, verifies TLS against the system CA store, and, if the user
  gives a SHA-256, deletes a download that does not match. It follows a redirect only from https
  to https; a redirect to plain http is refused, and an import from 127.0.0.1 follows no redirect
  at all. Verified on the device against a local HTTP server only
  (`url_download_is_checked_against_its_sha256`,
  `url_import_does_not_follow_a_redirect_away_from_the_device`), and on the JVM by
  `ResumableDownloaderTest`. No test has an https server, so the JVM test checks the scheme rule
  with an http-to-https redirect, which OkHttp treats the same way as https to http.
- A `.env` import never sets `PORT`, `PORT_*`, `POCKETHOST_*`, `PYTHONHOME` or `LD_LIBRARY_PATH`,
  leaves machine paths such as `PATH` and `HOME` unticked, suggests secrets by name and for URLs
  that contain a password, and does not expand `${...}`. A name ends up as a variable or a secret,
  never both. Values are never written to events. Verified by `EnvFileTest` (JVM) and
  `DataImportDeviceTest.env_file_import_classifies_and_never_keeps_both_kinds`.
- Every import takes a snapshot of the previous data first, so it can be undone.

**What remains.**

- PocketHost does not look inside the files beyond the SQLite check. If a workload loads untrusted
  data in a dangerous way (for example Python `pickle` files), an imported file can attack that
  workload. The SQLite check proves that a database is readable and consistent, not that its
  schema or contents are what the app expects.
- Without a SHA-256, a URL import trusts whatever the server sends over valid TLS.
- Secret suggestions for `.env` files are a heuristic. A credential with an ordinary name is
  suggested as a plain variable; the review dialog shows each choice so the user can change it.
- An export is a plain ZIP. Anyone who gets the file can read the data. The export dialog says so.

**What you can do.** Import data from sources you trust, and give a SHA-256 for downloads when you
have one. Check the secret choices in the `.env` review. Use encrypted backups, not exports, for
copies that leave your control, and delete exported ZIPs when you no longer need them.

## 7. Controls and verification

| Control | Where | Verified by |
|---|---|---|
| Encrypted database, wrapped keys | `security/SecurityManager.kt`, `KeystoreKeyManager.kt`, `data/PocketDatabase.kt` | `SecurityAndStorageTest` (device) |
| Slot-bound secret encryption | `security/SecretStore.kt` | `SecurityAndStorageTest` (device) |
| Secret redaction in logs and events | `core/.../crypto/SecretRedactor.kt`, `WorkloadController.kt` | `EndToEndTest.secrets_are_injected_but_never_logged` (device) |
| Filesystem guard | `assets/guard/sitecustomize.py`, `runtime/PythonRuntimeProvider.kt` | `EndToEndTest.guard_blocks_access_to_other_projects_and_app_secrets` (device) |
| Gateway authentication, rate limit, lockout, smuggling defence | `core/.../gateway/` | `GatewayTest` (JVM), `SubsystemsDeviceTest` LAN test (device) |
| Token rotation revokes immediately | `GatewayPolicy.kt`, `NetworkManager.kt` | `GatewayTest` (JVM) |
| LAN TLS with a Keystore key | `network/NetworkManager.kt` | `SubsystemsDeviceTest` LAN test (device) |
| Relay device authentication, routing, limits | `relay/` | `RelayIntegrationTest`, `RelayCliTest` (JVM, loopback only) |
| Encrypted backups | `core/.../backup/`, `storage/BackupManager.kt` | `BackupFormatTest` (JVM), `SubsystemsDeviceTest` (device) |
| Crash isolation, restart, process-group stop | `core/.../supervisor/`, `runtime/NativeProcessBackend.kt`, `cpp/launcher.c` | `WorkloadControllerTest` (JVM), `EndToEndTest` (device), lifecycle run |
| Recovery after PocketHost is killed | `supervisor/Supervisor.kt` | Lifecycle run (device) |
| Safe archive extraction and size limits | `core/.../dataimport/ArchiveExtractor.kt`, `TarReader.kt` | `ArchiveExtractorTest` (JVM), `DataImportDeviceTest` (device) |
| SQLite check in a separate process | `storage/SqliteChecker.kt` | `DataImportDeviceTest` (device) |
| Crash-safe data switch | `core/.../dataimport/DirectorySwap.kt`, `storage/DataImporter.kt` | `DirectorySwapTest` (JVM), `DataImportDeviceTest` (device, simulated crash) |
| URL import rules | `storage/DataImporter.kt`, `core/.../transfer/ResumableDownloader.kt` | `DataImportDeviceTest` (device, local server only), `ResumableDownloaderTest` (JVM) |
| `.env` import rules | `core/.../dataimport/EnvFile.kt`, `project/ProjectManager.kt` | `EnvFileTest` (JVM), `DataImportDeviceTest` (device) |

Not verified: anything over the real internet (relay with a public certificate, Telegram API, PyPI),
LAN access from a second device, VPN interfaces, physical arm64 devices, and Android versions
other than API 35. See [TESTING.md](TESTING.md).
