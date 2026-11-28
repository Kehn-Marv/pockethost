# PocketHost

PocketHost turns an ordinary, unrooted Android phone into a small self-hosting platform. You give it
a project (Python code plus a `pockethost.yaml` manifest); it deploys the project as an immutable
snapshot, runs it as a supervised process, restarts it when it crashes, keeps its data in
persistent volumes and its credentials in encrypted secrets, and can share it on your local network
or, through a relay you run, on the internet. Everything runs on the phone. There is no paid or
remote compute service behind it.

It takes the main ideas of platforms like Fly.io (a manifest, deploys with health checks and
rollback, volumes, secrets, restart policies, a public URL) and fits them to what Android allows an
app to do.

**Status: version 0.1.0.** The app builds and its automated tests pass on the Android emulator
(API 35, x86_64). It has not been tested on a physical phone, over the real internet, or on other
Android versions, and it is not bug-free. Read [docs/TESTING.md](docs/TESTING.md) for exactly what
was tested and [docs/KNOWN_ISSUES.md](docs/KNOWN_ISSUES.md) for known problems.

## What it does

- **Runs Python workloads.** Embedded official CPython 3.14.10, one real process per project, with
  pip for pure-Python packages.
- **Deploys safely.** Every deploy is a checksummed, read-only snapshot. A running project is
  restarted on the new version and rolled back automatically if it does not become healthy.
- **Supervises.** Restart policies with back-off, HTTP and TCP health checks, crash-loop
  detection, memory and run-time limits, pause and resume.
- **Keeps running in the background** while Hosting Mode is on, using a foreground service with a
  permanent notification. It can resume after a reboot if you allow it.
- **Stores data and secrets.** Persistent volumes, an encrypted database, secrets encrypted with a
  key protected by the Android Keystore, volume snapshots, a 7-day trash, and passphrase-encrypted
  backups you can move to another phone.
- **Shares services.** Loopback only by default; an HTTPS gateway with a per-project access token
  on Wi-Fi or a VPN; and public URLs through a self-hosted relay over an outbound tunnel.
- **Runs several Telegram bots per project** without giving any bot token to your code: PocketHost
  long-polls Telegram for each bot, delivers updates to your workload over loopback (tagged with the
  bot they belong to), and sends replies with the right bot's token.
- **Imports projects** from templates, ZIP files, folders, or a snapshot of a Git repository on
  GitHub, GitLab, Gitea, Forgejo or Bitbucket.
- **Brings existing data in.** Files and SQLite databases go into a volume from a ZIP, tar.gz,
  folder or HTTPS URL. You review the import first, damaged databases are refused, and a snapshot
  makes it undoable. It also imports `.env` files, runs a `migrate:` command on deploy, and exports
  a volume as a ZIP. [docs/MIGRATING.md](docs/MIGRATING.md) covers moving an existing app,
  including apps that use PostgreSQL, MySQL or Redis.

## What it does not do

- **No Docker or containers.** Android does not give apps the kernel features containers need.
- **No root, and no root-only features.** Ports below 1024 and custom Linux users are unavailable.
  All projects share one Linux user ID, so isolation between projects is limited.
- **No public access without a relay.** Phones on mobile networks cannot accept inbound
  connections. You need a small server with a public address to run the relay.
- **No Node.js or WebAssembly runtime yet.** The runtime interfaces allow them; they are not built.
- **No survival of uninstall, "Clear storage" or factory reset.** Android deletes app data then.
  Use backups.
- **No hosting while Hosting Mode is off, or after a force-stop** until you open the app again.

[docs/FEASIBILITY.md](docs/FEASIBILITY.md) classifies each capability, and
[docs/LIFECYCLE.md](docs/LIFECYCLE.md) lists which behaviours are guaranteed, best-effort or
unavailable.

## Requirements

- Android 10 (API 29) or newer.
- A 64-bit ARM phone (arm64-v8a) or an x86_64 emulator. 32-bit devices are not supported.
- About 140 MB of storage for the app itself (measured on the emulator: 112 MB for the installed
  package and its native libraries, 25 MB for the extracted Python runtime), plus space for
  projects and their dependencies.

## Download

APKs are built by GitHub Actions, not stored in the repository.

- **Releases:** signed APKs, with their SHA-256, are attached to the
  [GitHub releases](../../releases). Use these on a phone you rely on: updates install over each
  other because they share one signing key.
- **Test builds:** every push to `main` builds a debug APK, kept for 30 days under the run's
  Artifacts in the [Actions](../../actions) tab (it downloads as a ZIP that contains the APK).
  They share one debug key, so each installs over the previous one. A debug build cannot update
  a release build or the other way round: switching means uninstalling, which deletes
  PocketHost's data.

## Quick start

Build from source (full instructions in [docs/BUILDING.md](docs/BUILDING.md)):

```sh
python scripts/stage_runtime.py --abis x86_64,arm64-v8a   # downloads and verifies CPython
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Then on the phone:

1. Open PocketHost, go to **Projects**, tap **New** and pick the **HTTP API** template.
2. Open the project and tap **Deploy**, then **Start**. PocketHost asks to turn on Hosting Mode.
3. The project shows **Running** and its local URL, for example `http://127.0.0.1:8100/`.
4. To reach it from another device, set **Sharing** to **Local network** and use the HTTPS URL
   and access token shown there.

## A manifest

This is the manifest of the HTTP API template:

```yaml
name: my-api
runtime: python
entrypoint: main.py
ports:
  - name: http
    port: 8100
volumes:
  - name: data
    path: data
health:
  type: http
  path: /healthz
  port: http
  intervalSeconds: 30
  timeoutSeconds: 5
restart:
  policy: on-failure
  maxRetries: 10
resources:
  memoryMb: 128
```

The workload reads its port from `$PORT` and writes persistent data under
`$POCKETHOST_DATA_DIR`. The full format is in [docs/MANIFEST.md](docs/MANIFEST.md).

## Documentation

| Document | Contents |
|---|---|
| [docs/FEASIBILITY.md](docs/FEASIBILITY.md) | What unrooted Android allows, capability by capability, and what PocketHost implements |
| [docs/LIFECYCLE.md](docs/LIFECYCLE.md) | Guaranteed, best-effort and unavailable behaviours, with measured results |
| [docs/THREAT_MODEL.md](docs/THREAT_MODEL.md) | Assets, adversaries, threats and controls |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | Modules, components, flows, storage layout and design decisions |
| [docs/MANIFEST.md](docs/MANIFEST.md) | `pockethost.yaml` reference |
| [docs/MIGRATING.md](docs/MIGRATING.md) | Moving an existing app and its data to PocketHost |
| [docs/RUNTIMES.md](docs/RUNTIMES.md) | Python runtime compatibility and how runtimes plug in |
| [docs/RELAY.md](docs/RELAY.md) | Running the relay for public URLs |
| [docs/RELAY_PROTOCOL.md](docs/RELAY_PROTOCOL.md) | Tunnel wire protocol, version 1 |
| [docs/BUILDING.md](docs/BUILDING.md) | Build instructions and developer setup |
| [docs/TESTING.md](docs/TESTING.md) | Tests that were run, their results, and what was not tested |
| [docs/KNOWN_ISSUES.md](docs/KNOWN_ISSUES.md) | Known problems and limitations |
| [CONTRIBUTING.md](CONTRIBUTING.md) | How to contribute |
| [SECURITY.md](SECURITY.md) | How to report a vulnerability |

## License

PocketHost is licensed under the [Apache License 2.0](LICENSE). Third-party components bundled in
the app are listed in [NOTICE](NOTICE).
