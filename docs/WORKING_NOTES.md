# PocketHost working notes (historical build log, not user docs)

> These notes were written while PocketHost 0.1.0 was being built and are kept as a record of how
> decisions were reached. Several early plans below were replaced during development. The current
> design is in [ARCHITECTURE.md](ARCHITECTURE.md), test results are in [TESTING.md](TESTING.md),
> and open problems are in [KNOWN_ISSUES.md](KNOWN_ISSUES.md).
>
> Superseded plans in this file:
> - Process spawning by JNI fork/exec with `setsid` was replaced by `ProcessBuilder` and the
>   `libpocketpython.so` launcher (which creates a process group when asked).
> - Room with KSP was replaced by direct SQLCipher access without annotation processing.
> - A smart-HTTP shallow Git clone was replaced by archive snapshot downloads.
> - A separate `:tunnel` module and a Ktor-based relay were replaced by the tunnel code in `:core`
>   and a dependency-light relay with its own minimal WebSocket server.
> - `compileSdk`/`targetSdk` 36 became `compileSdk` 37 (minor 1) with `targetSdk` 36.
>
> Final state (2026-11-27): JVM 192 tests (core 180, relay 12) and device 24 tests (5 classes)
> passed on the API 35 emulator; lifecycle run 3 passed all 13 steps. See TESTING.md for the
> failures seen along the way.
>
> Final state (2026-11-28, with data import): JVM 228 tests (core 216, relay 12) and device
> 37 tests (6 classes) passed on the API 35 emulator, twice in a row; the data screens were checked
> once by hand. The lifecycle script was not run again. Plan and design: MIGRATING.md, and
> ARCHITECTURE.md sections 4.10 and 4.12.

## Environment (verified)
- Windows 11, i5-1235U, 7.7 GB RAM. JDK 21 (Temurin). Git, Python 3.13, Node available on host.
- Android SDK: %LOCALAPPDATA%\Android\Sdk. Platforms android-34, android-36.1. Build tools 34/36.1/37.
  NDK 26.1.10909125, CMake 3.22.1. No cmdline-tools.
- AVD Pixel_8 (API 35, x86_64, google_apis_playstore, 2 GB RAM). System image android-37.0 ps16k also present (no AVD).
- WHPX acceleration usable. No physical device attached.
- Network: dl.google.com, Maven Central, services.gradle.org, python.org reachable.
- Date context: python.org lists Python 3.14.10 / 3.15.2 (Oct 2026). nodejs-mobile latest = Node 18.20.4 (EOL).

## Key decisions (draft, to be confirmed by research)
1. Primary runtime: CPython 3.14 official Android embeddable package (python.org, aarch64 + x86_64).
   - Stdlib (incl. lib-dynload) shipped in assets, extracted to app-private storage (official CPython docs approach).
   - libpython + lib*_python.so in jniLibs.
   - Own NDK launcher executable `libpocketpython.so` (main -> Py_BytesMain) in jniLibs, exec'd from
     nativeLibraryDir (W^X-compliant; same technique as Syncthing-Android). Gives real processes:
     pid, signals, exit codes, stdout/stderr pipes, working sys.executable (pip/subprocess work).
   - Needs useLegacyPackaging=true so native libs are extracted to disk.
2. ExecutionBackend: NativeProcessBackend via JNI fork/exec from a dedicated long-lived spawner thread
   (PR_SET_PDEATHSIG is per-thread), setsid, reset signal mask, close fds>=3, chdir, execve.
   Future backends: AppProcessSlotBackend (android:process slots), IsolatedProcess (compute-only), AVF (privileged only).
3. Hosting Mode = foreground service type `specialUse`. Workloads run only while Hosting Mode is on.
   Builds/scheduled tasks outside hosting -> WorkManager (best effort, <10 min).
   Cached-app freezer would freeze child processes without FGS -> no "session-only" mode.
4. DB: Room + SQLCipher (net.zetetic:sqlcipher-android). Passphrase = random 32B wrapped by Keystore AES-GCM KEK.
5. Secrets: AES-256-GCM with per-purpose DEK wrapped by Keystore KEK; AAD = projectId|name; log redaction.
6. Backups: chunked AES-256-GCM (STREAM-like nonce: prefix|counter|last), PBKDF2-HMAC-SHA256 600k from user passphrase.
   Secrets excluded by default.
7. Networking: Local (127.0.0.1:PORT), LAN/private gateway (TLS w/ Keystore self-signed cert, bearer/basic token,
   rate limits, strips auth header), private network = bind gateway to existing VPN iface (Tailscale/WireGuard app),
   public = outbound WebSocket tunnel to self-hosted relay (documented protocol; reference relay in :relay JVM module).
8. Telegram connector (Kotlin): long polling, offset + durable queue dedupe by update_id, delivers to workload
   via local HTTP POST; workload replies with webhook-style JSON method -> PocketHost calls Bot API (token never
   given to workload). Non-idempotent reply calls not retried on ambiguous failures. Webhook only when relay verified.
9. Reliability: persistent job table, leases, backoff+jitter, Retry-After, circuit breaker, failure categories,
   dead letter, idempotency keys, resumable downloads (Range/If-Range/sha256/atomic rename), crash reconciliation
   with ApplicationExitInfo (API 30+).
10. Git import: minimal smart-HTTP shallow clone (protocol v2 + v0 fallback) instead of JGit (Android compat/size).
11. Modules: :core (pure Kotlin JVM, testable on host), :tunnel (protocol), :relay (JVM Ktor app), :app (Android).
12. minSdk 29, target/compile 36. ABIs arm64-v8a + x86_64 only (CPython official support).
13. Isolation honesty: same Linux UID for all projects. Per-project dirs/env/process + Python audit-hook guard
    rails (NOT a security boundary). Loopback ports reachable by other apps on device.

## Verified facts
- Versions (Nov 2026): AGP 9.5.3 stable (9.6 alpha), Gradle 9.9.2, Kotlin 2.4.21, KSP 2.3.14, Compose BOM 2026.11.01,
  Room 2.8.5, WorkManager 2.12.0, Navigation 2.10.2, Lifecycle 2.11.1, Activity 1.13.0, Core 1.19.1,
  coroutines 1.11.0, serialization 1.13.0, OkHttp 5.5.1, SQLCipher-android 4.20.0, kaml 0.104.0, Ktor 3.6.2.
- AGP 9: built-in Kotlin (do NOT apply kotlin-android), new DSL, kapt incompatible -> KSP. jvmTarget defaults from compileOptions.
- CPython 3.14.10 Android packages (python.org/ftp/python/3.14.10/):
  - aarch64 sha256 423c80b957330cf0ebb92b9b20f2294c292144a441bdb0ceb8c69d14928e569b (23,027,305 B)
  - x86_64  sha256 6ebda1fc3f28efc5861cad397254e8ce5d81ba4f83a3cb6a0c124c3826a0e14c (23,407,800 B)
  - Contents: prefix/lib/libpython3.14.so, lib{crypto,ssl,sqlite3}_python.so, prefix/include/python3.14,
    prefix/lib/python3.14 (stdlib 54.6 MB; test/ = 32.8 MB), lib-dynload/*.cpython-314-<arch>-linux-android.so,
    ensurepip/_bundled/pip-26.2.2-py3-none-any.whl. No python executable. Symlinks present (tar on Windows fails on them).
  - ELF LOAD alignment 0x4000 => already 16 KB page compatible.
  - _android_support.init_streams only redirects to logcat when sys.executable is empty -> our launcher keeps real fds.
- Official docs (docs.python.org/3/using/android.html): jniLibs = libpython*.so + lib*_python.so; stdlib in assets,
  extracted to filesystem; start via C/JNI. Confirms dlopen of lib-dynload from app data dir is the supported path.

## Refined decisions after build validation
- Build JDK: compile with installed JDK 21, target JVM 17 bytecode (no toolchain pin; auto-provision not configured).
- Data layer: DIRECT SQLCipher (net.zetetic:sqlcipher-android 4.20.0, pulls androidx.sqlite:sqlite 2.7.0).
  NO Room, NO KSP -> removes annotation-processor version risk on AGP 9. Hand-written DAO over SupportSQLiteDatabase.
- compileSdk/targetSdk = 36 (android-36.1 installed; androidx.sqlite 2.7.0 needs modern compileSdk). minSdk 29.
- Gradle repo filtering: google() restricted to com.android/com.google/androidx; everything else Maven Central.
- Gradle 9.9.2 dist pre-seeded into wrapper cache (dir hash 97064c5p4ehinw82kldqczj5t) due to 10s wrapper timeout on 132MB.

## Python execution design (FINALIZED)
- Launcher libpocketpython.so (C, CMake/NDK): main() dlopen("libpython3.14.so", RTLD_NOW|RTLD_GLOBAL),
  dlsym Py_BytesMain, return py(argc,argv). => native build has ZERO dependency on the Python package.
  Behaves exactly like the `python` executable; sys.executable set from argv[0] so pip/subprocess re-exec works.
- jniLibs/<abi>/: libpython3.14.so, libpython3.so, libcrypto_python.so, libssl_python.so, libsqlite3_python.so
  + the launcher. (named lib*.so so APK extracts them to nativeLibraryDir and they're executable there.)
- assets: python3.14 stdlib INCLUDING lib-dynload/*.so (names don't match lib*.so so can't live in jniLibs).
  Extracted at first run to filesDir/runtimes/python-3.14.10/<abi>/. PYTHONHOME points there.
- Parent (NativeProcessBackend) sets env: PYTHONHOME, LD_LIBRARY_PATH=nativeLibraryDir, PYTHONPATH includes
  per-project site dir, PYTHONDONTWRITEBYTECODE optional, plus project env/secrets. chdir to project work dir.
- Per-project isolation (honest, module-level not security): work dir + `pip install --target site` + PYTHONPATH.
- ABIs: arm64-v8a (real phones) + x86_64 (emulator, lets us actually run Python in instrumented tests).
- Gradle task downloads+verifies both python.org tarballs (sha256 recorded), stages jniLibs + trimmed stdlib asset
  zip (drop test/ 32MB, idlelib, tkinter, turtledemo). Checked in? No - fetched at build into build/ + app/src/main/jniLibs
  generated. Cache in ~/.pockethost-build-cache already has the tarballs.

## Progress log
- [x] Environment inventory
- [x] Research: versions, Python package, AGP9 built-in Kotlin, SQLCipher deps, Python Android docs
- [x] Toolchain validated: :core:test green (Gradle 9.9.2, Kotlin 2.4.21 -> JVM17, 10 tests pass)
- [ ] Full :core domain + tests
- [x] :app skeleton assembles debug APK (73MB). AGP 9.5.3, compileSdk=37 compileSdkMinor=1 (android-37.1
      auto-downloaded), targetSdk 36, minSdk 29. Native launcher libpocketpython.so packaged for both ABIs
      (executable-named-.so trick works). SQLCipher libsqlcipher.so packaged.
      Newest AndroidX needs compileSdk 37.1 - that's why the minor level.
- Python link facts: ALL lib-dynload NEEDED use .so-suffixed sonames (libpython3.14.so, libssl_python.so,
  libcrypto_python.so, libsqlite3_python.so) -> all can live in jniLibs, NO versioned-soname shim needed.
  System NEEDED: libm/libz/libdl/libc/liblog (all on Android). libsqlite3.so.0 symlink in package is NOT needed.
- [x] EMULATOR PROOF (API 35 x86_64): PythonExecTest 3/4 pass on first real run:
      prints_and_reports_version, loads_native_extension_modules (ssl/sqlite3/hashlib/lzma/ctypes),
      can_write_and_read_project_files. HTTP test failed only on Android cleartext policy for the
      in-app test client -> add network_security_config allowing cleartext ONLY to 127.0.0.1/localhost.
- Test running recipe (AGP connectedAndroidTest says "Unknown API Level" for the AVD -> bypass it):
    gradlew :app:assembleDebug :app:assembleDebugAndroidTest   (run in BACKGROUND + poll .done marker;
      long foreground gradle calls get interrupted by the tool)
    adb install -r -t app/build/outputs/apk/debug/app-debug.apk
    adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
    adb shell am instrument -w -r -e class <fqcn> dev.pockethost.test/androidx.test.runner.AndroidJUnitRunner
- Emulator boot: emulator -avd Pixel_8 -no-snapshot -no-boot-anim -no-window -gpu swiftshader_indirect -no-audio (background)
- Process.pid() missing from compile stubs -> read reflectively.
- [x] PythonExecTest 4/4 GREEN after network_security_config (cleartext to 127.0.0.1/localhost only).
      Local HTTP server serving a real request PROVEN on device. Core execution risk fully retired.
- SQLCipher API: use net.zetetic.database.sqlcipher.SQLiteDatabase.openOrCreateDatabase(File, byte[] key, factory, errorHandler)
  and SQLiteOpenHelper(context, name, byte[] password, factory, version, minimumSupportedVersion, errorHandler, hook, enableWAL).
  Cursor API is android.database.Cursor; rawQuery(sql, Object...) / execSQL / compileStatement / insert via SQLiteStatement.
- [x] SecurityAndStorageTest 5/5 GREEN on device: keystore wrap/unwrap, DB file encrypted (no SQLite header,
      no plaintext values), wrong key rejected, secret AAD slot-binding, keys persist across instances.
- GOTCHA: SQLCipher rawQuery(String, Object...) is Java varargs -> MUST spread (*args). Store.q() helper does it.
- Core lifecycle extended: ProcessCompleted (clean exit -> STOPPED), STARTING+HealthDegraded -> DEGRADED,
  PAUSED state (SIGSTOP/SIGCONT) with PauseRequested/ResumeRequested. PosixSignal gains SIGSTOP(19)/SIGCONT(18).
- [x] core WorkloadController + 14 JVM tests (fake backend, virtual time). core total: 109 tests, 13 suites, 0 fail.
- [x] App orchestration: Store, SecretStore, ProjectManager (templates http-api/telegram-bot/worker/blank, zip/SAF
      import, trash+7d recovery, purge), DeploymentManager (immutable snapshot, volumes symlinked+seeded,
      CHECKSUMS.sha256, shared deps by key, read-only code, verify, prune, INTERRUPTED reconcile),
      Supervisor (admission, port conflicts, env/secret injection, redaction, epoch, orphan kill, ApplicationExitInfo),
      HostingController, HostingService (specialUse FGS, live notification, wake lock), BootReceiver, Operations
      (deploy w/ health-gated AUTO-ROLLBACK), LogStore (ring + batched encrypted DB), EventLog, DeviceMonitor,
      ConnectivityMonitor, CaBundle (AndroidCAStore -> PEM, SSL_CERT_FILE), FS guard (sitecustomize audit hook).
- [x] EndToEndTest 7/7 GREEN on device: deploy+serve+persist+verify, duplicate prevention, crash restart,
      secrets never in logs/db/events, FS guard blocks other project+keys+DB, real SIGSTOP ('T' in /proc)
      + SIGCONT, failed deploy auto-rollback.
- BUG FOUND+FIXED by e2e: Process.pid() unavailable -> pause silently became destroy(). Launcher now writes
  POCKETHOST_PIDFILE; backend resolves pid via API / toString / pidfile; non-deliverable signals return false.
- GOTCHA: FileOps uses java.nio walkFileTree (NO symlink following) - deleting a deployment must not delete
  symlinked volume contents. Kotlin deleteRecursively would follow links. Never use it on project trees.
- [x] Compose UI written + compiles: shell/nav (Home, Projects, Deploys, Storage, Activity + Settings, Diagnostics,
      ProjectDetail[Overview/Logs/Deploys/Config/Files], Editor), design system (Components.kt), AppViewModel,
      ProjectViewModel, EditorViewModel, Diagnostics (real interpreter self-test). First screenshot rendered Home OK.
- UI FIX: ApplicationExitInfo.description is internal debug text ("[INVALID START] killedByAm") -> never shown.
  "Previous session" card only shown when workloads were actually interrupted.
- HOST CONSTRAINT: 7.7GB RAM; emulator + gradle exhausts it (0.4GB free -> adb hangs, launcher ANR).
  => Develop JVM-testable parts with emulator OFF; boot emulator only for device test sessions
     (stop gradle daemons first: gradlew --stop). Emulator flags: -memory 1536 -cores 2.
- EMULATOR NETWORK: Pixel_8 AVD netsim Wi-Fi never got carrier (wlan0 NO-CARRIER, "Active default network: none").
  All device tests use loopback, so unaffected. Internet-dependent checks (pip from PyPI, real Telegram) must be
  JVM/host tests or documented as not executed on device.
- Screenshots: scripts/shot.ps1 (uses /data/local/tmp; /sdcard not writable right after boot).
- [x] core JobEngine (durable, lease CAS, recover, retryNow/cancel, offline-aware, wake) + 11 tests.
- [x] core Telegram: TelegramApi (token redaction, categorised errors, mayHaveReachedServer), TelegramConnector
      (persist-then-ack, dedupe, 401 stop, 409 conflict, 429 retry_after, network-change reconnect),
      TelegramDelivery (webhook-style local POST, reply via Bot API, non-idempotent safety) + 9 tests (fake API).
- [x] core Gateway: HttpHead (smuggling defence, limits), TokenAuthenticator (constant-time, Bearer/Basic/X-PocketHost-Token,
      strips credential), ClientGuard (token bucket + lockout, keyed by IP only), GatewayServer + 14 tests.
- [x] core Tunnel protocol (FrameCodec, TunnelMux credit flow control, TunnelStream) + TunnelClient (OkHttp WS,
      probe-verified public URL, reconnect) + 6 mux tests.
- [x] :relay module: RFC6455 server subset, Relay (device token hashes, path + host routing, liveness pings,
      bounded connections), Main CLI (new-device, serve, optional PKCS12 TLS) + 7 integration tests.
- BUG FIXED: rate limit/lockout keyed by ip:port -> every connection a new client. Now IP only.
- BUG FIXED: gateway stripped relay's X-Forwarded-* -> trustForwarded only for tunnel streams; LAN forgeries replaced.
- JVM TOTAL: 156 tests (core 149, relay 7), 0 failures.
- [ ] NEXT: app wiring - SqlJobStore + JobEngine + WorkManager wake; Telegram wiring + UI; NetworkManager (LAN TLS
      gateway via AndroidKeyStore EC cert, relay client, system secrets) + UI; backups/snapshots; git import; docs;
      final device session (instrumented + adb lifecycle + screenshots).
- [ ] :tunnel + :relay
- [ ] docs
- [ ] assemble APK + instrumented tests on emulator
