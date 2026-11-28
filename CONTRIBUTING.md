# Contributing to PocketHost

Thank you for helping. This file explains how the repository is organised, how to build and test
it, and what a change needs before it can be merged.

## Ground rules

- PocketHost is licensed under the Apache License 2.0. By contributing, you agree that your
  contribution is licensed under the same terms (section 5 of the license).
- Be honest about Android's limits. Do not add features that only work on rooted devices, depend on
  a paid service, or promise background behaviour Android does not guarantee. Document what is
  guaranteed, best-effort or unavailable (see [docs/LIFECYCLE.md](docs/LIFECYCLE.md)).
- Secure by default. New network exposure must require the per-project access token. Secrets must
  never reach logs, events, notifications or backups unless the user opts in.
- Report security issues privately, as described in [SECURITY.md](SECURITY.md).

## Repository layout

| Path | What it contains |
|---|---|
| `core/` | Pure Kotlin/JVM logic: lifecycle state machine, supervisor, manifest, gateway, tunnel protocol, Telegram connector, job engine, crypto, backup format. No Android dependency, so it is unit-tested on the host. |
| `app/` | The Android app: Compose UI, foreground service, SQLCipher store, Keystore, Python runtime, process backend, networking. |
| `app/src/main/cpp/` | The native launcher (`libpocketpython.so`). |
| `app/src/main/assets/guard/` | The Python filesystem guard (`sitecustomize.py`). |
| `app/src/debug/` | Debug-only lifecycle test receiver. |
| `app/src/androidTest/` | Instrumented tests that run real Python processes on a device or emulator. |
| `relay/` | The reference relay server and its CLI. |
| `scripts/` | Runtime staging, background Gradle helper, screenshot and lifecycle scripts. |
| `docs/` | Architecture, feasibility, threat model, lifecycle, testing and reference documents. |

Read [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) before changing anything structural.

## Building and testing

Full instructions are in [docs/BUILDING.md](docs/BUILDING.md). In short:

```sh
python scripts/stage_runtime.py --abis x86_64,arm64-v8a   # once, downloads and verifies CPython
./gradlew :core:test :relay:test                           # host tests
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest  # APKs
```

Device tests are run with `adb shell am instrument` as described in
[docs/TESTING.md](docs/TESTING.md).

## What a pull request needs

1. A clear description of the problem and the change.
2. Tests:
   - Logic in `core/` needs JVM unit tests (`core/src/test`).
   - Behaviour that depends on Android, real processes or the filesystem needs an instrumented
     test in `app/src/androidTest`, or a written explanation of why one is not possible.
3. The commands you ran and their results. Say which tests you did not run. Never describe a test
   as passing unless you ran it.
4. Documentation updates when behaviour, the manifest format, the relay protocol or a security
   property changes. The relay protocol is versioned: an incompatible change needs a new protocol
   version (see [docs/RELAY_PROTOCOL.md](docs/RELAY_PROTOCOL.md)).
5. No new dependency without a reason. Prefer the platform and the libraries already in
   `gradle/libs.versions.toml`. A new dependency must be Apache-2.0 compatible and added to
   [NOTICE](NOTICE) if it ships in the APK.

## Code style

- Kotlin official code style (`kotlin.code.style=official`), four-space indentation.
- Keep `core/` free of Android imports.
- Prefer small, explicit classes over frameworks. The project deliberately avoids annotation
  processing (no Room, no KSP).
- Never follow symbolic links when walking or deleting project trees; use the helpers in
  `app/src/main/kotlin/dev/pockethost/project/FileOps.kt`. Volumes are symlinked into deployments.
- Comments explain why, and must stay true. If you change behaviour, fix the comment.
- User-facing text is plain and specific: say what happened and what the user can do.

## Adding a runtime

Runtimes plug in through `RuntimeProvider` and `ExecutionBackend` in
`core/src/main/kotlin/dev/pockethost/core/runtime/`. See the "Extension points" section of
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) and [docs/RUNTIMES.md](docs/RUNTIMES.md). Executables
must be packaged in the APK's native library directory, because Android does not allow an app to
execute files it wrote to its data directory.
