# Feasibility on unrooted Android

PocketHost aims to bring the main ideas of a platform like Fly.io (deploy an app from a manifest,
keep it running, give it storage, secrets, health checks and a public URL) to a single unrooted
Android phone. This document states, capability by capability, what Android allows an ordinary app
to do, what PocketHost 0.1.0 implements, and how that was checked.

## How to read the table

**Feasibility** says what is possible for any unrooted app on stock Android, using these
categories:

- **Fully supported**: works without special conditions.
- **Supported with limitations**: works, with restrictions the user must know about.
- **Experimental**: works in some conditions; not dependable.
- **Unsupported without root or specialised hardware**: an ordinary app cannot do it.
- **Requires external infrastructure**: needs a machine or service outside the phone.

**PocketHost 0.1.0** says whether it is implemented and how it was verified:

- *Verified on device*: an automated test or the lifecycle script exercised it on the Android
  emulator (Pixel 8 profile, API 35, x86_64). No physical phone was used.
- *Verified on JVM*: covered by host unit or integration tests only.
- *Not verified*: implemented, but no test exercised it end to end.
- *Not implemented*.

Test names and results are in [TESTING.md](TESTING.md).

## Capability table

| Capability | Feasibility | PocketHost 0.1.0 | Notes |
|---|---|---|---|
| Local HTTP services | Fully supported | Verified on device | Workloads bind to 127.0.0.1 on ports from 8100 up. Ports below 1024 need root. Any app on the phone can connect to a loopback port; see [THREAT_MODEL.md](THREAT_MODEL.md). |
| Persistent storage | Supported with limitations | Verified on device | Volumes live in app-private storage and survive workload restarts, PocketHost restarts, reboots and app updates. Android deletes them on uninstall, "Clear storage" and factory reset; no app can prevent that. PocketHost adds a 7-day trash, volume snapshots and encrypted backups. Storage is limited by the phone's free space. |
| Python execution | Supported with limitations | Verified on device | Official CPython 3.14.10 Android build, arm64-v8a and x86_64 only. Pure-Python packages install with pip. Packages with C extensions need wheels built for Android; there is no compiler on the phone. Verified on x86_64 only. See [RUNTIMES.md](RUNTIMES.md). |
| JavaScript execution | Supported with limitations | Not implemented | Possible by embedding an engine (for example QuickJS, or nodejs-mobile, whose newest release is Node 18, which is end of life). The executable must ship inside the APK, because Android does not let apps execute files they write. The `RuntimeProvider` interface is ready for it. |
| WASM execution | Supported with limitations | Not implemented | Possible with an embedded interpreter or JIT runtime shipped in the APK. Not started. |
| Docker-compatible containers | Unsupported without root or specialised hardware | Not implemented | Containers need kernel namespaces, cgroups and mounts, which Android does not give apps. The Android Virtualization Framework can run full VMs on some devices, but only for privileged system apps. User-space emulation (proot) is not Docker and is slow. PocketHost runs native processes instead and does not promise Docker compatibility. |
| Public internet ingress | Requires external infrastructure | Verified on JVM | Mobile networks put phones behind carrier-grade NAT and firewalls, so inbound connections are generally impossible. PocketHost opens an outbound tunnel to a relay server that the user runs on a machine with a public address. Tested over loopback in `RelayIntegrationTest`; never tested over the internet. See [RELAY.md](RELAY.md). |
| Background execution | Supported with limitations | Verified on device | Workloads run only while Hosting Mode's foreground service is running, which shows a permanent notification. On the emulator it survived closing the UI, removal from Recents, `am kill`, Doze and a memory-trim signal. It does not survive a force-stop. Some manufacturers' battery managers kill foreground services anyway; not tested. See [LIFECYCLE.md](LIFECYCLE.md). |
| Process supervision | Supported with limitations | Verified on device | Restart policies with exponential back-off, health checks, crash-loop detection, pause and resume (SIGSTOP and SIGCONT), and stopping the whole process group. Supervision exists only while PocketHost's own process is alive; if Android kills PocketHost, its workloads die with it and come back when hosting resumes. Memory limits are enforced by sampling, not by the kernel. |
| LAN access | Supported with limitations | Verified on device (loopback only) | An HTTPS gateway with a per-project access token listens on the Wi-Fi address. Guest networks with client isolation block it. The certificate is self-signed, so browsers warn until the user checks the fingerprint. Tested on the device over TLS to 127.0.0.1, not from a second device. |
| Private network access (VPN) | Supported with limitations | Not verified | If a VPN app such as Tailscale or WireGuard is active, the gateway also listens on its address. Android allows one active VPN at a time. |
| Durable background jobs | Supported with limitations | Verified on device | Jobs (for example Telegram deliveries) are stored in the encrypted database with leases, retries and dead-lettering. While Hosting Mode is on they run immediately. When it is off, a WorkManager job wakes the queue, which Android may defer (Doze, App Standby). |
| Scheduled workloads (cron) | Supported with limitations | Not implemented | Android allows inexact periodic work (WorkManager, at least 15-minute periods) or timers inside a running foreground service. The manifest has no schedule field yet; a workload can run its own timer. |
| Telegram bots | Supported with limitations | Verified on device (with a local stand-in for Telegram) | Long polling only, so it needs internet and Hosting Mode. A project can have several bots, each polled separately. The tokens stay in PocketHost; the workload receives updates over loopback, tagged with the bot they belong to, and answers with a Bot API method. The device test uses one bot; several bots are covered by JVM tests only. The real Telegram API was not used in tests. |
| Secrets | Fully supported | Verified on device | AES-256-GCM per value under a key wrapped by the Android Keystore; injected as environment variables; masked in logs. |
| Encrypted backups | Fully supported | Verified on device | Passphrase-based, portable between devices. Restores create new projects. Secrets only if the user opts in. |
| Git import | Supported with limitations | Verified on JVM (URL handling only) | Imports a snapshot through the host's archive download (GitHub, GitLab, Gitea and Forgejo, Bitbucket). No history, no push, no submodules. Downloading from real hosts was not tested. |
| Deploys with rollback | Fully supported | Verified on device | Immutable, checksummed snapshots; a running project is restarted on the new version and rolled back automatically if it does not become healthy. A deploy restarts the workload, so there is a short outage. |
| Zero-downtime (blue/green) deploys | Supported with limitations | Not implemented | Possible by starting the new version on another port and switching the gateway; not built. |
| Custom domains and public TLS certificates | Requires external infrastructure | Not implemented in the app | Handled on the relay side (DNS and a certificate for the relay host, or a reverse proxy in front of it). |
| Importing existing data | Supported with limitations | Verified on device | Files and SQLite databases go into a volume from a ZIP, tar.gz, single file, folder or https URL. The user reviews the import first, SQLite files get an integrity check, a snapshot makes it undoable, and an interrupted switch is repaired at the next start (tested with a simulated crash only). It needs free storage for the new data plus a snapshot of the old. Device tests drive the import engine directly; the file picker, review and undo screens were checked once by hand; the folder picker and a real https download were not tested. See [MIGRATING.md](MIGRATING.md). |
| Server databases (PostgreSQL, MySQL, Redis) | Supported with limitations | Not implemented | These would need native binaries shipped inside the APK. SQLite works today through Python's `sqlite3` module. An app that uses a server database can keep it on another machine (its URL stored as a secret) or convert its data to SQLite; [MIGRATING.md](MIGRATING.md) describes both. |
| Running arbitrary native executables from a project | Unsupported without root or specialised hardware | Not implemented | Since Android 10, apps cannot execute files from their writable storage. Only executables packaged in the APK can run. Python C extensions are libraries, not executables, and do load. |
| Autoscaling, multiple regions, multiple machines | Requires external infrastructure | Not implemented | One phone is one machine. |
| Metrics | Supported with limitations | Partly implemented | Logs, events, state history and per-workload resident memory are shown. CPU usage per workload and request metrics are not shown. |

## How Fly.io concepts map to PocketHost

| Fly.io | PocketHost |
|---|---|
| `fly.toml` | `pockethost.yaml` ([MANIFEST.md](MANIFEST.md)) |
| Machine | Workload: one supervised process per project |
| `fly deploy` | Deploy: immutable snapshot, dependency install, health-gated activation with automatic rollback |
| `release_command` | `migrate:`: runs with the new code after a data snapshot; a failure restores the data and keeps the previous version |
| Volumes | Volumes in app-private storage, with snapshots and encrypted backups |
| `fly ssh sftp` and `fly ssh console` for moving data | Import data into a volume (with review and undo), and export a volume as a ZIP |
| Secrets | Secrets, encrypted with a Keystore-wrapped key |
| Health checks | HTTP or TCP health checks with grace period and threshold |
| Restart policy | `never`, `on-failure`, `always`, with back-off and a retry budget |
| Anycast edge and public URL | The user's own relay and an outbound tunnel |
| Private networking (WireGuard) | LAN gateway on Wi-Fi and VPN addresses |
| Logs | Live and stored logs per project, with secret masking |
| Regions, autoscaling, scale to zero | Not available: one phone |
| Managed Postgres and Redis | Not available; SQLite in a volume |

## Constraints that shaped the design

- **No root.** No namespaces, cgroups, mounts, extra Linux users or privileged ports. All
  workloads share PocketHost's user ID, so isolation between projects is limited
  ([THREAT_MODEL.md](THREAT_MODEL.md)).
- **W^X for executables.** An app can execute only files that Android installed from its APK
  (`nativeLibraryDir`). The Python interpreter is started through a small launcher packaged as
  `libpocketpython.so` for that reason.
- **Background limits.** Without a foreground service, Android freezes or kills a cached app's
  processes within minutes. PocketHost therefore runs workloads only in Hosting Mode, with a
  visible notification, and says so in the UI. The `specialUse` foreground service type is used
  because `dataSync` is limited to 6 hours a day on Android 15 and later.
- **Starting from the background.** Android does not let an app start a foreground service from
  the background except in listed situations, such as after a reboot or an app update. Hosting
  starts when the user turns it on, or at boot if the user enabled "Start on boot". The lifecycle
  run confirmed that a start requested from an adb broadcast while the app was in the background
  was refused.
- **No paid or remote compute.** Everything runs on the phone. The only optional external piece is
  the relay, which forwards traffic and runs on any small machine the user controls.

## Research notes

- The official CPython Android packages on python.org (3.14.10, `aarch64-linux-android` and
  `x86_64-linux-android`) are embeddable builds without a `python` executable. Their shared
  libraries are 16 KB page aligned, which Android 15 and later require on devices with 16 KB
  pages. The standard library's extension modules link only to libraries shipped in the package or
  present on Android (`libc`, `libm`, `libdl`, `libz`, `liblog`).
- nodejs-mobile's latest release embeds Node 18.20.4, which reached end of life in April 2025, so
  it was not adopted as a JavaScript runtime.
- Chaquopy (a Python SDK for Android) was not used, to avoid coupling the build to its Gradle
  plugin. Termux-style user lands were not used because they depend on executing files from app
  storage, which newer Android versions restrict for apps targeting API 29 and later.
