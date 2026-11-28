# PocketHost architecture

This document describes how PocketHost is built: the modules, the components of the Android app, the main runtime flows, the on-device storage and key layout, and the design decisions behind them. It describes the code in this repository as it is. For the product overview, see [../README.md](../README.md).

Related documents:

| Document | Topic |
|---|---|
| [MANIFEST.md](MANIFEST.md) | The `pockethost.yaml` manifest |
| [RUNTIMES.md](RUNTIMES.md) | The embedded Python runtime |
| [LIFECYCLE.md](LIFECYCLE.md) | Behaviour under Android lifecycle events |
| [RELAY.md](RELAY.md) | Running the reference relay |
| [RELAY_PROTOCOL.md](RELAY_PROTOCOL.md) | The tunnel protocol between the phone and the relay |
| [THREAT_MODEL.md](THREAT_MODEL.md) | Security analysis |
| [FEASIBILITY.md](FEASIBILITY.md) | What an unrooted phone allows |
| [BUILDING.md](BUILDING.md) | Building the app, the runtime assets and the relay |
| [TESTING.md](TESTING.md) | Tests and how to run them |
| [KNOWN_ISSUES.md](KNOWN_ISSUES.md) | Known problems in the current code |

## 1. Goals and constraints

PocketHost turns an unrooted Android phone into a host for user projects: HTTP services, bots and background workers. These constraints shape the design:

- **No root.** Everything runs inside the app sandbox. A workload is an ordinary child process of the app (`NativeProcessBackend`).
- **No paid or remote compute.** Workloads run only on the phone. The optional relay forwards bytes for public access and never runs code (`Relay`, `relay/build.gradle.kts`).
- **Android background limits.** Without a foreground service, Android may freeze or kill the app process and its child processes. Workloads therefore run only while Hosting Mode keeps a foreground service running (`HostingController`). Durable jobs that come due while the process is not alive run through WorkManager, which Doze and App Standby can defer (`JobWakeWorker`). Android 12 and later may also kill app child processes when more than 32 exist device-wide; `Diagnostics` reports this limit.
- **One Linux UID for all projects.** An unrooted app cannot create users, so every workload runs as PocketHost's UID. Projects are separated by process, directory, environment and a Python audit hook (`assets/guard/sitecustomize.py`). This separation is not a security boundary.
- **W^X.** An unrooted app can execute files from only a few locations. PocketHost uses `nativeLibraryDir`: the Python launcher is an executable named `libpocketpython.so`, packaged in `jniLibs` and extracted at install time (`useLegacyPackaging = true` in `app/build.gradle.kts`).
- **16 KB pages.** The launcher is linked with `-Wl,-z,max-page-size=16384` (`app/src/main/cpp/CMakeLists.txt`). The bundled CPython libraries already have 16 KB-aligned LOAD segments.

## 2. Modules

`settings.gradle.kts` includes three modules.

| Module | Gradle plugins | Depends on | Role |
|---|---|---|---|
| `:core` | Kotlin JVM, kotlinx.serialization | kotlinx-coroutines-core, kotlinx-serialization-json, kaml, OkHttp | Platform-independent logic, unit-tested on the host JVM |
| `:app` | Android application, Compose compiler, kotlinx.serialization | `:core`, AndroidX (core, lifecycle, activity, navigation, WorkManager), Compose Material 3, SQLCipher for Android, OkHttp | The Android app |
| `:relay` | Kotlin JVM, `application` | `:core` | Reference relay server, distributed as `pockethost-relay` (main class `dev.pockethost.relay.MainKt`) |

```mermaid
graph LR
    app[":app<br/>Android app"] --> core[":core<br/>pure Kotlin/JVM"]
    relay[":relay<br/>JVM relay server"] --> core
```

Dependencies point only towards `:core`. `:core` applies the Kotlin JVM plugin and has no Android dependency, so the same classes run in host tests, in the app and in the relay. `:app` and `:relay` do not depend on each other. Both sides of the tunnel use the same framing (`FrameCodec`, `TunnelMux`), HTTP head parser (`HttpHead`) and rate limiter (`ClientGuard`) from `:core`.

Packages of `:core` (`dev.pockethost.core.*`):

| Package | Main types |
|---|---|
| `lifecycle` | `WorkloadState`, `WorkloadEvent`, `WorkloadStateMachine`, `RestartController` |
| `supervisor` | `WorkloadController`, `LaunchPlan`, `WorkloadSnapshot`, `SocketHealthProbe`, `LogClassifier` |
| `runtime` | `RuntimeProvider`, `ExecutionBackend`, `ProcessHandle`, `ExecSpec`, `LaunchContext` |
| `manifest` | `Manifest`, `ManifestParser`, `ManifestValidator` |
| `resource` | `AdmissionControl`, `ResourceLimits`, `ResourceSnapshot` |
| `reliability` | `JobEngine`, `JobStore`, `JobRecord`, `JobProcessorLogic`, `RetryPolicy`, `FailureCategory` |
| `gateway` | `GatewayHandler`, `GatewayServer`, `HttpHead`, `TokenAuthenticator`, `ClientGuard` |
| `tunnel` | `FrameCodec`, `TunnelMux`, `TunnelStream`, `TunnelClient`, `ProbeRegistry` |
| `telegram` | `TelegramApi`, `TelegramConnector`, `TelegramDelivery`, `TelegramKeys` |
| `crypto` | `AesGcmAead`, `KeyWrapper`, `PassphraseKeyWrapper`, `DekFactory`, `Pbkdf2`, `StreamVault`, `SecretRedactor` |
| `backup` | `BackupFormat` |
| `git`, `transfer` | `GitSource`, `ResumableDownloader`, `ResumableDownloadPlan` |
| `log`, `util` | `LogEntry`, `LogRingBuffer`, `Clock`, `IdGenerator` |

App build settings (`app/build.gradle.kts`): `minSdk` 29, `targetSdk` 36, `compileSdk` 37 (minor 1), ABIs `arm64-v8a` and `x86_64`, NDK 26.1.10909125, CMake 3.22.1, JVM 17 bytecode. R8 is off for release builds. `app/proguard-rules.pro` holds keep rules for SQLCipher and kotlinx.serialization for anyone who turns R8 on; no build or test uses them. The standard-library asset (`*.phz`) is stored uncompressed in the APK. See [BUILDING.md](BUILDING.md).

## 3. Components of `:app`

### 3.1 Wiring

`AppGraph` is the composition root. `PocketHostApp.onCreate` builds it on `Dispatchers.IO`. The `graph` property is `by lazy`, so a service or receiver that reaches it first blocks until the database is open. `PocketHostUi` shows a progress indicator until `PocketHostApp.ready` is true, and a startup error screen if `startupError` is set.

Fields in construction order, with their constructor inputs:

| Field | Class | Constructed from |
|---|---|---|
| `security` | `SecurityManager` | context |
| `database` | `PocketDatabase` | context, `security.databaseKey()` |
| `store` | `Store` | `database` |
| `events` | `EventLog` | `store` |
| `logs` | `LogStore` | `store`, IO scope |
| `paths` | `ProjectPaths` | context |
| `secrets` | `SecretStore` | `store`, `security.secretsAead()` |
| `systemSecrets` | `SystemSecrets` | `store`, `security.secretsAead()` |
| `backend` | `NativeProcessBackend` | IO scope, `cacheDir/run` |
| `python` | `PythonRuntimeProvider` | context, `backend` |
| `device` | `DeviceMonitor` | context |
| `connectivity` | `ConnectivityMonitor` | context |
| `projects` | `ProjectManager` | `store`, `paths`, `secrets`, `events` |
| `deployments` | `DeploymentManager` | `store`, `paths`, `projects`, `python`, `logs`, `events` |
| `supervisor` | `Supervisor` | context, `store`, `paths`, `deployments`, `python`, `backend`, `secrets`, `logs`, `events`, `device`, default scope |
| `jobs` | `Jobs` | context, `store`, `events`, `connectivity`, IO scope |
| `telegram` | `TelegramManager` | `store`, `secrets`, `deployments`, `jobs`, `events`, `connectivity`, IO scope |
| `network` | `NetworkManager` | `store`, `secrets`, `systemSecrets`, `deployments`, `supervisor`, `connectivity`, `events`, IO scope |
| `backups` | `BackupManager` | `store`, `paths`, `projects`, `secrets`, `events` |
| `snapshots` | `VolumeSnapshots` | `paths`, `supervisor`, `events` |
| `git` | `GitImporter` | `cacheDir/downloads` |
| `hosting` | `HostingController` | context, `store`, `supervisor`, `connectivity`, `events`, `network`, `telegram`, `jobs` |
| `locks` | `ProjectLocks` | none |
| `dataRecords` | `DataRecords` | `store` |
| `dataImports` | `DataImporter` | context, `store`, `paths`, `projects`, `deployments`, `supervisor`, `snapshots`, a `SqliteChecker` (`python`, `backend`), `device`, `events`, `locks`, `hosting`, `dataRecords`, IO scope, `cache/downloads` |
| `operations` | `Operations` | `store`, `deployments`, `supervisor`, `hosting`, `events`, `network`, `snapshots`, `dataRecords`, `paths`, `device`, `locks` |

After construction, `AppGraph.init` runs these steps in order, before anything can start a workload:

1. `security.ensureReady()` creates or loads the Keystore key-encryption key.
2. `telegram.registerJobs()` registers the `telegram.deliver` and `telegram.reply` job types. This must happen before the job engine is built.
3. `deployments.reconcileInterrupted()` marks deployments left in BUILDING as INTERRUPTED and deletes their files.
4. `supervisor.reconcileAfterRestart()` reconciles workload rows written by an earlier process (section 4.5). Its result is kept in `recoveredOnStartup`.
5. `jobs.recoverIfNeeded()` reclaims jobs left RUNNING and prunes finished jobs older than 3 days.
6. `projects.purgeExpired()` permanently deletes projects that have been in the trash for more than 7 days.
7. `telegram.pruneProcessed()` deletes processed-update records older than 3 days.
8. `connectivity.start()` registers the default-network callback.
9. `jobs.start()` starts the job dispatcher, which runs whenever the process is alive.

### 3.2 Component responsibilities

**Operations** (`Operations.kt`). Owns the user actions that span subsystems: `deploy` (with automatic rollback), `start`, `stop`, `restart`, `pause`, `resume` and `rollback`. `start` and `restart` return `Outcome.NeedsHosting` when Hosting Mode is off, and both start the foreground service when Hosting Mode is on but the service is not running. The UI calls `Operations` instead of the supervisor or the deployment manager. Depends on `Store`, `DeploymentManager`, `Supervisor`, `HostingController` and `EventLog`.

**SecurityManager and KeystoreKeyManager** (`security/`). Own the at-rest key hierarchy (section 7). `KeystoreKeyManager` implements the `:core` `KeyWrapper` interface with an AndroidKeyStore key. `SecurityManager` creates, wraps, stores and caches the data-encryption keys.

**PocketDatabase and Store** (`data/`). `PocketDatabase` is a SQLCipher `SQLiteOpenHelper` that creates the schema (section 6.2). `Store` is a hand-written, synchronous data-access class over it, with one method per query and a `tx {}` helper for transactions. There is no Room and no annotation processing.

**EventLog** (`observability/EventLog.kt`). Writes the user-visible activity timeline to the `events` table, mirrors each event to logcat under the tag `PocketHost/Event`, and increments `version: StateFlow<Long>` so screens can refresh.

**LogStore** (`observability/LogStore.kt`). Holds per-project logs: a `LogRingBuffer` of 2,000 lines for the live view, and a queue that is written to the `logs` table every 500 ms (section 4.11).

**ProjectPaths** (`project/ProjectPaths.kt`). Defines the on-disk layout of projects (section 6.1). Every path segment must match `^[A-Za-z0-9_.-]{1,80}$`.

**ProjectManager** (`project/`). Creates projects from templates (`Templates`), ZIP files (`ZipImporter`), folders (`DocumentTreeImporter`) and Git archives. It trashes, restores and purges projects, edits source files, environment variables and secrets, and picks loopback ports for templates starting at 8100. It depends on `Store`, `ProjectPaths`, `SecretStore` and `EventLog`. Its tree operations come from `FileOps`, which never follows symlinks.

**SecretStore and SystemSecrets** (`security/`). `SecretStore` encrypts per-project secret values into the `secrets` table. Names that start with `ph.` are reserved for PocketHost's own credentials (`ph.gateway.token`, `ph.telegram.token[.<bot>]`) and are never injected into a workload. `SystemSecrets` stores device-wide credentials (`relay.token`, `git.token`) encrypted in the `settings` table.

**NativeProcessBackend** (`runtime/`). The only `ExecutionBackend`. It starts each process with `ProcessBuilder`, replaces the environment entirely, determines the child PID, pumps stdout and stderr, and signals the launcher's process group with `Os.kill(-pid, sig)`, falling back to `android.os.Process.sendSignal` for the PID alone. It kills the rest of the group when the main process exits (section 4.3).

**PythonRuntimeProvider** (`runtime/`). The only `RuntimeProvider`. `PythonInstallation` verifies and extracts the standard library, `PythonEnv` builds the interpreter environment, `PythonCommand` turns the manifest into interpreter arguments, and `CaBundle` exports the trusted CA certificates. The provider also installs dependencies with pip and computes dependency keys. See [RUNTIMES.md](RUNTIMES.md).

**DeviceMonitor** (`resource/`). Reads memory, battery, thermal status and free storage through public Android APIs, and reads `/proc/<pid>/status` and `/proc/<pid>/cmdline` of processes the app owns. It implements `ProcessMetrics` for the memory limit.

**ConnectivityMonitor** (`network/`). Publishes `state: StateFlow<State>` from the default-network callback: reachability (ONLINE only when Android has validated internet access), transport, metered flag, the LAN IPv4 address (Wi-Fi or Ethernet only), the first VPN IPv4 address, and a `generation` counter that increments when the default network changes. The Telegram connector, the tunnel client and the job engine use it to reconnect or resume.

**DeploymentManager** (`deploy/`). Builds immutable deployments, activates them, verifies their checksums, reconciles interrupted builds and prunes old ones (section 4.2). Builds of one project are serialized by a `Mutex`.

**Supervisor** (`supervisor/`). Runs every project's workload through one `WorkloadController` per project. It applies admission control and port-conflict checks, builds the launch plan (command, environment, secrets, redactor), persists each state change with the process epoch, and reconciles rows written by earlier processes. It exposes `snapshots: StateFlow<Map<String, WorkloadSnapshot>>`.

**Jobs, SqlJobStore and JobWakeWorker** (`jobs/`). `Jobs` builds the `:core` `JobEngine` over `SqlJobStore` (the `jobs` table) after subsystems have registered their job types. `JobWakeWorker` is a WorkManager worker that runs due jobs when the process would otherwise not be alive.

**TelegramManager** (`telegram/`). Runs one `TelegramConnector` per enabled *bot* (a project may have several) while Hosting Mode is on, owns the bot tokens, and registers the delivery and reply job types (section 4.9).

**NetworkManager** (`network/`). Applies each project's exposure: TLS `GatewayServer` listeners for the local network, a `TunnelClient` to the relay for public access, per-project access tokens and the gateway certificate (section 4.8). Listeners and the tunnel exist only between `start()` and `stop()`, that is, while Hosting Mode runs. It exposes the `services` and `tunnelStatus` StateFlows.

**BackupManager and VolumeSnapshots** (`storage/`). Create and restore passphrase-encrypted `.phbackup` files and on-device snapshots of volumes (section 4.10).

**GitImporter** (`project/GitImporter.kt`). Downloads a repository snapshot through the host's archive API (section 4.1).

**HostingController, HostingService and BootReceiver** (`service/`). `HostingController` owns the Hosting Mode state and its settings. `HostingService` is the `specialUse` foreground service. `BootReceiver` resumes Hosting Mode after a reboot when Hosting Mode was on and Start on boot is enabled, and after an app update whenever Hosting Mode was on (sections 4.4 and 4.6).

**Diagnostics** (`diagnostics/`). Builds a self-test report on request: runtime discovery and an interpreter run that imports `ssl`, `sqlite3`, `hashlib`, `socket` and `json`, free space and `PRAGMA integrity_check`, Keystore and SQLCipher status, network state, background-execution settings, workload states, dead-lettered jobs and recent crash events. `AppViewModel.diagnostics()` creates it with the graph; it is not a field of `AppGraph`.

**UI** (`ui/`). `MainActivity` hosts the Compose tree `PocketHostUi`, backed by `AppViewModel`, `ProjectViewModel` and `EditorViewModel` (section 10).

## 4. Key flows

### 4.1 Create or import a project

Every way of creating a project ends in `ProjectManager.createWith(name, kind, ref, populate)`:

1. `validateName` requires `^[a-z0-9]([a-z0-9-]{0,38}[a-z0-9])?$` and a name that no other live project uses. The unique index `idx_projects_name_live` enforces the same rule in the database.
2. A new id (`prj_` plus a time-ordered random string from `IdGenerator`) is chosen, and `populate` writes the files into `files/projects/<id>/source/`.
3. If `populate` throws, the project directory is deleted. The message of an `ImportRejected` exception is shown to the user.
4. `volumes/` and `home/` are created, and a `projects` row is inserted with `runtime = "python"`, `exposure = LOCAL`, and `desired_running` and `auto_start` off.
5. The event `project_created` is recorded.

The sources differ in how they fill `source/`:

- **Template.** `createFromTemplate` renders `http-api`, `telegram-bot`, `worker` or `blank` from `Templates`, replacing `{{NAME}}` and `{{PORT}}`. The port is the first one from 8100 that no project's source manifest declares. Templates use only the Python standard library. `source_ref` holds the template id.
- **ZIP archive.** `importZip` passes the file chosen in the system picker to `ZipImporter.extract`. It rejects absolute paths and `..` segments and caps the archive at 20,000 entries, 200 MiB per file and 512 MiB in total. It extracts into a staging directory, strips a single top-level folder (ignoring `__MACOSX`), and copies the result with `FileOps.copyTree`. `copyTree` copies regular files only and skips `.git`, `__pycache__`, `.venv`, `venv`, `node_modules`, `.mypy_cache`, `.pytest_cache` and `.tmp`.
- **Folder.** `importFolder` copies a Storage Access Framework tree once with `DocumentTreeImporter` (at most 20,000 files and 32 levels). PocketHost does not keep a persistent grant and runs only its private copy.
- **Git snapshot.** `AppViewModel.importGit` runs these steps:
  1. `GitSource.parse` accepts `https://` URLs and `git@host:owner/repo` for GitHub, GitLab (including self-managed hosts whose name contains "gitlab"), Gitea, Forgejo, Codeberg and Bitbucket. It rejects `http://`.
  2. For Gitea-style hosts without an explicit ref, `GitImporter` reads the default branch from the repository API.
  3. `GitSource.archiveUrl` builds the host's ZIP archive URL, for example `https://api.github.com/repos/<owner>/<repo>/zipball/<ref>`.
  4. `ResumableDownloader` downloads the archive to `cache/downloads/git-<hash>.zip`. It resumes with `Range` and `If-Range`, caps the size at 512 MiB, and moves the finished file into place atomically. `GitImporter` retries retryable failures, up to 4 attempts. If a Git access token is saved (`SystemSecrets` name `git.token`), it is sent in the host's header format (`GitSource.authHeaders`).
  5. `ProjectManager.importGitArchive` extracts the archive with `ZipImporter`, and the archive file is deleted. `source_kind` is `GIT`, and `source_ref` is the URL plus `" @ <ref>"` when a ref was resolved. No Git history is imported.

For ZIP, folder and Git imports, `ensureManifest` writes a minimal `pockethost.yaml` (`name`, `runtime: python`, `entrypoint`) when the source has none but contains `main.py`, `app.py`, `bot.py`, `server.py` or `run.py`. If it has neither, the import is rejected.

"Pull latest from Git" (`ProjectViewModel.pullFromGit`) downloads a new snapshot of the same URL and ref. `ProjectManager.replaceSourceFromArchive` extracts it into `source.incoming`, keeps the current `pockethost.yaml` if the archive has none, and swaps the directories by rename through `source.previous`. Deployments do not change until the next deploy.

### 4.2 Deploy

`Operations.deploy(projectId)` runs while holding the project's lock in `ProjectLocks` (shared with data imports, restores and rollbacks; a second operation is refused at once with "Wait until a deploy finishes"). It runs these steps:

1. It records the active deployment id and whether the workload is running (`Supervisor.isActive`).
2. `DeploymentManager.build` runs on `Dispatchers.IO` while holding the project's `Mutex`:
   1. It reads `source/pockethost.yaml` and parses it with `ManifestParser`, which rejects unknown keys and runs `ManifestValidator`. An invalid manifest fails the build before any row is written. See [MANIFEST.md](MANIFEST.md).
   2. It inserts a `deployments` row with a new id (`dep_` prefix), the next version number, status BUILDING and the manifest text.
   3. **Immutable snapshot.** It copies `source/` into `deployments/<deploymentId>/app/` with `FileOps.copyTree`, leaving out the folders at volume paths (compared after `ManifestValidator.normalizeVolumePath`), because they are data.
   4. **Volumes.** For each manifest volume it creates `volumes/<name>/`. If the source still has a non-empty folder at the volume path and the volume is empty, that folder seeds the volume; if the volume already has data, a WARN line in the deploy log suggests Import data. The path in the snapshot is then a symlink to `volumes/<name>/`. `volumes/data/` always exists.
   5. **CHECKSUMS.sha256.** It writes the SHA-256 of every regular file in `app/` (symlinks excluded) to `deployments/<deploymentId>/CHECKSUMS.sha256`, one `<sha256>  <path>` line per file, through a temporary file and an atomic rename. A digest over the whole list is stored as `source_checksum`.
   6. **Dependencies shared by key.** `PythonRuntimeProvider.dependencyKey` hashes the Python version, the ABI, the requirements file and the sorted inline packages into a 16-character key. If `deps/<key>/.complete` exists, the installed set is reused. Otherwise `libpocketpython.so -P -m pip install --target deps/<key>.tmp ...` runs through the same execution backend and filesystem guard as a workload, with the bundled pip wheel ahead of the project's files on `PYTHONPATH`, and the result is renamed to `deps/<key>` and marked complete. Deployments with the same key share one install. A pip failure fails the build.
   7. **Read-only code.** `FileOps.makeReadOnly` clears the write permission of every regular file in `app/`. This guards against accidental overwrites only. It is not a security boundary: directories stay writable, and the workload owns the files and can restore the bit.
   8. The row becomes READY and `deploy_built` is recorded. On any exception the row becomes FAILED with the reason, the deployment directory is deleted, and `deploy_failed` is recorded.
3. **Migration** (only if the manifest has `migrate:`), inside `Supervisor.withStartsHeld`, so nothing can start the project meanwhile: the workload is stopped if it was running; `VolumeSnapshots.create` snapshots all volumes (refused if the volumes' size plus 256 MB is not free); `Supervisor.runOneOff` runs the command with the new deployment's code and the same environment, secrets, guard and volumes as the workload, logging with the prefix `[migrate]`, for at most 15 minutes. On failure, the snapshot is restored, the new deployment is marked FAILED, the previous one stays active and is started again if it was running, and `migrate_failed` is recorded. See [MANIFEST.md](MANIFEST.md#migrations-on-deploy).
4. **Data snapshot without a migration.** If the workload is running, a snapshot of all volumes is taken (the workload is paused for the copy). If there is no room, the deploy continues without one and records `deploy_no_snapshot`.
5. `DeploymentManager.activate` points `projects.active_deployment_id` at the new deployment. It accepts only READY deployments of the same project.
6. If the workload was not running, old deployments are pruned and the deploy ends. No health check runs in this case.
7. If the workload was running, it is restarted (after a migration: started) on the new deployment. `Supervisor.awaitSettled` then waits up to `health.gracePeriodSeconds * 1000 + 45000` ms for RUNNING, DEGRADED, FAILED, RETRY_WAIT or STOPPED. `WorkloadController.start` leaves the resting state before it returns (section 5), so the wait cannot mistake the previous run's STOPPED state for the result of the new version.
8. **Health-gated activation.** Only RUNNING counts as success. Old deployments are then pruned and any earlier restore offer is cleared.
9. **Automatic rollback of the code, offered rollback of the data.** For any other result, the new deployment is marked FAILED, the previously active deployment is activated again, the workload is restarted on it, and `deploy_rolled_back` is recorded. The data snapshot from step 3 or 4 is saved as a restore offer (`DataRecords`), which the Overview tab shows with "Restore data" and "Keep current data". Data is never restored automatically after a health failure, because that would discard writes made in the meantime. If there was no previous deployment, the deploy reports failure and the new deployment stays active.

`DeploymentManager.prune` keeps the active deployment and the five newest READY deployments, never removes a BUILDING one, and deletes `deps/` directories that no remaining deployment references. `DeploymentManager.verify` (menu item "Verify integrity") recomputes the checksums and lists missing, modified and unexpected files. A manual rollback from the project's Deploys tab calls `Operations.rollback`, which activates the chosen READY deployment and restarts the workload if it is running.

### 4.3 Start and supervise a workload

`Operations.start` returns `NeedsHosting` if Hosting Mode is off. If Hosting Mode is on but the service is not running, it starts the service. It then calls `Supervisor.start(projectId, profile)` with the resource profile chosen in Settings. `Operations.restart` follows the same rules before it calls `Supervisor.restart`.

1. **Preconditions.** The project must exist, must not be in the trash, and must have an active deployment with a valid manifest. If the project's controller already has an active run, the result is `AlreadyRunning`.
2. **Admission control by resource profile.** `AdmissionControl.canStart` compares a `DeviceMonitor` snapshot with the limits of the profile. A refusal is returned to the UI and recorded as `start_refused`.

   | Profile | Max workloads | Min free memory | Min battery when unplugged | Highest thermal status that allows a start |
   |---|---|---|---|---|
   | `BATTERY_SAVER` | 1 | 400 MB | 30% | LIGHT |
   | `BALANCED` (default) | 3 | 250 MB | 15% | MODERATE |
   | `PERFORMANCE` | 6 | 150 MB | 5% | SEVERE |

   Android's `lowMemory` flag refuses a start in every profile. The workload count includes workloads waiting to restart.
3. **Port conflicts.** The start is refused if a declared port is also declared by another project whose workload is active or waiting to restart. Ports opened by other apps are not checked.
4. **Single controller.** `controllers.getOrPut(projectId)` returns the project's only `WorkloadController`. `desired_running` is set. `WorkloadController.start` moves the workload to PREPARING before it returns, then launches the run loop with `Supervisor.buildPlan` as its preparation step.
5. **Environment and secret injection.** `buildPlan` prepares the runtime and builds the environment in this order, later entries winning: manifest `env`; variables set in the UI; secrets that the manifest declares; every other non-reserved secret (only if its name is still unused); `PORT` (first declared port) and `PORT_<NAME>` for each port; `POCKETHOST_DATA_DIR` (the first volume, or `data`) and `POCKETHOST_VOLUME_<NAME>` for each volume; `POCKETHOST_PROJECT` (manifest name) and `POCKETHOST_DEPLOYMENT`. Reserved `ph.*` secrets are never added. The plan's `SecretRedactor` holds all of the project's secret values, reserved ones included.
6. **Interpreter environment.** `PythonEnv.base` adds `PYTHONUNBUFFERED`, `PYTHONUTF8`, `PYTHONDONTWRITEBYTECODE`, `PYTHONNOUSERSITE`, `LANG`, `LC_ALL`, `HOME`, `TMPDIR`, `PATH=/system/bin` and, when the CA bundle exists, `SSL_CERT_FILE`, `REQUESTS_CA_BUNDLE` and `PIP_CERT`. The project environment is layered on top. `PYTHONPATH` is, in order: the guard directory, the project's own `PYTHONPATH`, the dependency directory, the working directory. `POCKETHOST_FS_PROTECT`, `POCKETHOST_FS_ALLOW` and `POCKETHOST_FS_READONLY` configure the filesystem guard. `PYTHONHOME` and `LD_LIBRARY_PATH` are set last. Project values for these five variables and for `POCKETHOST_LIBPYTHON` are ignored. The guard (`sitecustomize.py`, first on the path) installs a PEP 578 audit hook. Inside `<dataDir>` it allows reads and writes only under the project's own root and the working, dependency, home and temporary directories. The interpreter home and `files/runtime/` can be read but not written, and every other path inside `<dataDir>` is refused. The hook also refuses another process's `/proc/<pid>/environ`, `mem`, `pagemap` and `auxv`, and checks the database path of `sqlite3.connect`. Native code, `ctypes`, starting another program, and the interpreter options `-S` and `-I` bypass it ([RUNTIMES.md](RUNTIMES.md#filesystem-guard)).
7. **Command.** `PythonCommand.resolve` splits `start` on whitespace and drops a leading `python`, `python3`, `python3.14` or `py`. Without `start`, it runs `entrypoint` as a script (`*.py` or a path) or as `-m <module>`, followed by `args`.
8. **Launcher exec.** `NativeProcessBackend.launch` starts `<nativeLibraryDir>/libpocketpython.so` with `ProcessBuilder` in `deployments/<deploymentId>/app/`. The environment is cleared and replaced by the plan's, plus `POCKETHOST_PIDFILE` and `POCKETHOST_PROCESS_GROUP=1`. The launcher (`launcher.c`) calls `setpgid(0, 0)` to lead a new process group when `POCKETHOST_PROCESS_GROUP` is `1`, removes that variable (so a nested launcher started by the workload, for example through `sys.executable`, stays in its parent's group), writes its PID to the pidfile, removes that variable too, loads `libpython3.14.so` with `dlopen(RTLD_NOW | RTLD_GLOBAL)` and calls `Py_BytesMain`. The backend takes the PID from `Process.pid()` (by reflection), from `Process.toString()`, or from the pidfile (polled for up to 3 s). Without a PID, only SIGTERM and SIGKILL can be delivered.
9. **Log pumping and redaction.** Stdout and stderr are read line by line into a channel of 256 lines. `WorkloadController` replaces every secret value of 6 or more characters with `███REDACTED███` and then truncates the line to 8,192 characters, so a cut can never leave part of a secret visible. It assigns a level with `LogClassifier` (level prefixes, JSON `level`/`severity`/`levelname` fields, error markers on stderr), and appends the entry to `LogStore`.
10. **Health checks.** With `health.type: none` or no health port, the workload becomes RUNNING if its process is alive 1.5 s after launch. With `http` or `tcp`, `SocketHealthProbe` connects to `127.0.0.1:<port>` over a raw socket (HTTP passes on 2xx or 3xx) every 500 ms for up to `gracePeriodSeconds + 30` s. A pass moves STARTING to RUNNING; no pass moves it to DEGRADED. After that the probe runs every `intervalSeconds`. `unhealthyThreshold` consecutive failures move RUNNING to DEGRADED, and one success moves DEGRADED back to RUNNING. Probes are skipped while PAUSED.
11. **RSS memory limit.** Every 10 s the controller reads `VmRSS` of the launcher process. Three consecutive samples above `resources.memoryMb` terminate the workload and record `memory_limit`. Processes that the workload starts are not measured, although termination reaches them (step 13).
12. **Max runtime.** If `resources.maxRuntimeSeconds` is above 0, the workload is terminated (step 13) when that time has passed. The exit then goes through the restart policy like any other exit.
13. **Termination.** `terminate` sends SIGTERM to the launcher's process group and SIGKILL after 10 s. Because the launcher leads its own group, the signals also reach the processes the workload started, unless a process has moved to another group or session. If signalling the group fails, the backend signals the launcher PID alone. When the main process has exited, and at the end of `terminate`, the remaining members of the group get SIGKILL. After the main process exits, the controller waits at most 3 seconds (`Timing.outputDrainMillis`) for stdout and stderr to close, then stops reading and logs a warning, so a process that escaped the group and keeps the pipes open cannot make a stop or restart hang.
14. **Restart with back-off.** `RestartController` applies `restart.policy` (`never`, `on-failure`, `always`). The delay before restart n is `backoffBaseSeconds * 2^(n-1)`, capped at `backoffMaxSeconds`, with equal jitter (half fixed, half random). An exit with code 0 that the policy does not restart ends in STOPPED. A non-zero exit under `never` ends in FAILED (`crashed`). An exit after `maxRetries` restarts have been used ends in FAILED (`crash_loop`). Otherwise the workload waits in RETRY_WAIT (`restart_scheduled`) and then starts again. A process that could not be launched counts as exit code 127. After 60 s of continuous health the restart budget is reset.
15. **Pause and resume (SIGSTOP/SIGCONT).** `Operations.pause` sends SIGSTOP to the process group of a RUNNING or DEGRADED workload and moves it to PAUSED; the processes keep their memory and sockets. `resume` sends SIGCONT to the group and returns the workload to RUNNING. Stopping a paused workload sends SIGCONT before SIGTERM. Pausing needs a known PID.
16. **Stop.** `Operations.stop` clears `desired_running`. `WorkloadController.stop` returns after the launcher process has exited and the run loop has ended.

### 4.4 Hosting Mode

1. The user turns Hosting Mode on from the Home card, from Settings, or from the prompt that follows `NeedsHosting`. On Android 13 and later the UI requests `POST_NOTIFICATIONS` without waiting for the answer.
2. `HostingController.enable` stores `hosting.enabled = true`, records `hosting_on`, and calls `startForegroundService`.
3. `HostingService.onStartCommand` calls `startForeground` at once, with `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` on API 34 and later. The manifest declares `foregroundServiceType="specialUse"` with a `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` explanation.
4. On the service's coroutine scope it gets the graph, and stops itself if `hosting.enabled` is false (the system recreated a service the user had turned off). It acquires a partial wake lock (`PocketHost:hosting`, no timeout) unless `hosting.keepCpuAwake` is `false`, starts the notification updater, and calls `HostingController.onServiceStarted()`. It returns `START_STICKY`.
5. `onServiceStarted` sets `serviceRunning`, starts connectivity monitoring and the job dispatcher, starts every project with `desired_running` or `auto_start` and an active deployment, then calls `NetworkManager.start()` and `TelegramManager.startAll()`.
6. The notification (channel `hosting`, low importance, id 1001) is rebuilt from `Supervisor.snapshots` and `ConnectivityMonitor.state`, debounced by 500 ms. It counts serving workloads, lists those that are active, waiting to restart or failed, and has a "Stop hosting" action (`dev.pockethost.action.STOP_HOSTING`). Tapping it opens `MainActivity`.
7. `HostingController.disable` stores `hosting.enabled = false`, stops the Telegram connectors, the network exposure and all workloads (keeping `desired_running`), stops the service, and records `hosting_off`.
8. `HostingService.onDestroy` releases the wake lock and calls `onServiceStopped`, which stops Telegram and network exposure. If Hosting Mode is still enabled at that point, it records `hosting_interrupted`.

The UI shows the stored intent (`enabled`) and the actual service state (`serviceRunning`) separately. What runs only while Hosting Mode is on:

| Activity | Started by | Stopped by |
|---|---|---|
| Workloads | `Operations.start` and `restart` (both refuse without Hosting Mode, and both start the service if it is not running); `onServiceStarted` | `disable`, through `Supervisor.stopAll` |
| LAN gateway listeners and the relay tunnel | `NetworkManager.start` in `onServiceStarted` | `NetworkManager.stop` in `disable` and `onServiceStopped` |
| Telegram long polling | `TelegramManager.startAll` in `onServiceStarted` | `stopAll` in `disable` and `onServiceStopped` |
| Partial wake lock | `HostingService`, when Keep CPU awake is on | `HostingService.onDestroy` |

The job dispatcher, connectivity monitoring, log flushing and the UI run whenever the process is alive. Network exposure and Telegram polling also check Hosting Mode themselves: `NetworkManager.apply()` does nothing unless it runs between `start()` and `stop()`, and `TelegramManager` polls only between `startAll()` and `stopAll()`, which set and clear a flag. Settings changed while Hosting Mode is off are only stored and take effect when it starts.

### 4.5 Crash recovery after PocketHost is killed

1. Every `WorkloadSnapshot` change is written to the `workloads` table together with `Supervisor.epoch`, a random UUID created once per PocketHost process.
2. A new process runs `Supervisor.reconcileAfterRestart()` in `AppGraph.init`, before any workload can start.
3. Each row with a different epoch whose state is active or RETRY_WAIT belongs to a process that no longer exists. If the row has a PID and `/proc/<pid>/cmdline` contains `libpocketpython.so`, the process is killed with `android.os.Process.killProcess` and `orphan_killed` is recorded. Checking the command line as well as the PID guards against PID reuse.
4. The row is rewritten to STOPPED with the note "Stopped because the previous PocketHost session ended", followed by the exit reason when one is known.
5. `lastExitReason()` reads `ActivityManager.getHistoricalProcessExitReasons(packageName, 0, 1)` on API 30 and later. It maps `ApplicationExitInfo.reason` to plain text (low memory, crash, ANR, stopped by the user, frozen, package updated, terminated by signal N, and so on) plus a timestamp. `ApplicationExitInfo.description` is never shown, because it is internal system text.
6. `session_recovered` is recorded. `recoveredOnStartup` drives the "Workloads were interrupted" card on the Home screen.
7. Rows in a resting state seed `Supervisor.snapshots`, so the UI shows the last-known state.
8. The same `AppGraph.init` marks BUILDING deployments INTERRUPTED and reclaims RUNNING jobs (section 4.7).
9. Workloads come back when Hosting Mode starts again: when Android recreates the sticky service, when the UI opens (`AppViewModel.reconcileHostingOnForeground` calls `enable()` if Hosting Mode is enabled but the service is not running), or at boot.

### 4.6 Boot and app update

`BootReceiver` is exported and receives `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED`. It calls `goAsync()` and continues on `Dispatchers.IO`:

1. It gets the graph, which opens the database and runs the crash recovery of section 4.5.
2. If Hosting Mode is off, it records a `boot` event and stops.
3. For `BOOT_COMPLETED`, if `hosting.startOnBoot` is off, it records a `boot` event and stops. `MY_PACKAGE_REPLACED` does not check this setting.
4. Otherwise it calls `HostingService.start`. If Android refuses the foreground-service start, it records a warning that asks the user to open PocketHost.

Both broadcasts allow an app to start a foreground service from the background. Android does not deliver them to an app that was force-stopped, so nothing runs after a force-stop until the user opens PocketHost (`BootReceiver` KDoc). See [LIFECYCLE.md](LIFECYCLE.md).

### 4.7 Durable jobs

`JobEngine` (in `:core`) is a durable queue whose source of truth is the `jobs` table, accessed through `SqlJobStore`. `Jobs` owns the engine; `JobWakeWorker` is the WorkManager backstop. The only registered job types are `telegram.deliver` and `telegram.reply`.

1. `submit(projectId, type, payload, idempotencyKey, idempotent, delayMillis)` inserts a row with `INSERT OR IGNORE`. `jobs.idempotency_key` is unique, so a second submission with the same key enqueues nothing.
2. The dispatcher started by `JobEngine.start()` loops: it calls `runDue()`, then waits until the next job is due (between 50 ms and 60 s) or until `wake()` is called.
3. `runDue` takes up to 100 due jobs in PENDING or RETRY_WAIT, skips network-bound types while `ConnectivityMonitor` is not ONLINE, and runs at most 2 jobs at a time.
4. Each job is leased with `compareAndLease`, an `UPDATE ... WHERE id = ? AND status = ?`, so only one worker can run it. A lease lasts 5 minutes.
5. The handler runs under the job type's timeout. `JobProcessorLogic` decides the next status: success gives SUCCEEDED; TRANSIENT and RATE_LIMITED failures give RETRY_WAIT with a `RetryPolicy` delay (a server `Retry-After` is the minimum); INDETERMINATE retries only if the job is idempotent; PERMANENT, AUTH, or no attempts left give DEAD_LETTER. A timeout or an exception counts as TRANSIENT for an idempotent job and INDETERMINATE otherwise.
6. After each pass, `Jobs` enqueues `JobWakeWorker` as unique work `pockethost-job-wake` with policy REPLACE, an initial delay up to the next due time, and a CONNECTED network constraint when any registered type needs the network. The worker builds the graph and calls `runDue()`. WorkManager timing is best effort.
7. Crash recovery: `recoverAfterRestart` force-expires the lease of every RUNNING job and sends it through the failure path. A non-idempotent job therefore goes to DEAD_LETTER instead of running twice.
8. The Activity screen lists DEAD_LETTER and RETRY_WAIT jobs with "Retry now" (`retryNow`) and "Cancel" (`cancel`).
9. SUCCEEDED and CANCELLED jobs older than 3 days are deleted at startup.

### 4.8 Networking

#### Exposure levels

Each project has an `exposure` column, set from the Sharing card.

| Level | `exposure` | What listens | Authentication |
|---|---|---|---|
| This device | `LOCAL` (default) | PocketHost opens no listener. The workload listens on its own port; the templates bind `127.0.0.1`. | None |
| Local network | `LAN` | A TLS `GatewayServer` on the Wi-Fi or Ethernet IPv4 address and on the VPN IPv4 address, port `gateway_port` (the first port from 9443 not assigned to another project) | Access token |
| Public | `PUBLIC` | Nothing on the phone. `TunnelClient` keeps an outbound WebSocket to the relay. | Access token, checked on the phone |

Every other app on the phone can reach loopback ports; the Overview tab says so.

`NetworkManager.apply()` reconciles listeners and the tunnel with the stored settings. It does nothing unless Hosting Mode is active, that is, between `NetworkManager.start()` and `stop()`, so a settings change made while hosting is off never opens a listener. It is called by `start`, by a collector that reacts to LAN or VPN address changes, by `setExposure`, by `AppViewModel.setRelay` while the service runs, and by `AppViewModel.clearRelay`. `stop()` cancels the address collector and the tunnel status collector. A deploy does not call `apply()`, so a LAN or Public project that gets its first active deployment while hosting runs is exposed only at the next call ([KNOWN_ISSUES.md](KNOWN_ISSUES.md)).

#### Local network (HTTPS gateway)

- `apply()` binds one `GatewayServer` per address, never the wildcard address, and rebuilds the listeners when the addresses or the port change. A listener whose addresses and port are unchanged is kept. All listeners and tunnel streams of a project share one `GatewayHandler`, created on first use and kept for the life of the process.
- TLS: `tlsFactory()` creates, once, an EC key pair in the AndroidKeyStore under the alias `pockethost.gateway.tls.v1`, with a self-signed certificate (`CN=PocketHost device gateway`, valid for 10 years). The private key does not leave the Keystore. `certificateFingerprint()` returns the SHA-256 of the certificate, and the Sharing card shows it so the user can compare it with the browser's warning.
- Access token: `accessToken` creates 24 random bytes (unpadded base64url) on first use and stores them as the reserved secret `ph.gateway.token`. `rotateToken` stores a new value and calls `TokenAuthenticator.replace` on the project's shared handler (`GatewayHandler.auth`), so open LAN listeners and tunnel streams refuse the old token from the next request on. An exchange that was authenticated before the rotation continues. There is no token-free mode: every LAN or Public project requires its access token.

#### Public (relay tunnel)

- Settings: `relay.url` and the device token (`SystemSecrets` name `relay.token`). `validateRelayUrl` parses the URL and requires the scheme `wss` (or `ws` to `127.0.0.1` or `localhost`, for local testing), a host, no user name or password, a path that ends with `/v1/tunnel`, and no query or fragment. Public exposure is refused in the UI until both are set.
- `TunnelClient` connects with `Authorization: Bearer <device token>` and `X-PocketHost-Protocol: 1`. On every connection attempt it reads the current set of public services and sends in HELLO the names of the PUBLIC projects that have an active deployment. It receives READY with the public URL of each accepted service.
- For each stream the relay opens, `TunnelClient.serveStream` runs the project's `GatewayHandler` on a new thread with `trustForwarded = true`. The relay's `X-Forwarded-*` headers are trusted because TLS authenticates the relay that the phone connected to; the device token authenticates the phone to the relay.
- It reconnects with jittered back-off from 1 s to 60 s, and at once when `ConnectivityMonitor.generation` changes. HTTP 401 or 403 from the relay sets AUTH_FAILED and stops reconnecting.
- Verification: after READY, the phone checks every accepted service separately. It requests `<public URL>/.well-known/pockethost-probe/<nonce>` through the internet, and `ProbeRegistry.respond` answers it when it arrives through the tunnel. `Status.verifiedServices` lists the services whose nonce came back, and `Status.verified` is true only when all did. Results that arrive after their session has ended, or after a newer session has started, are discarded. The Sharing card shows a project as verified only if its name is in `verifiedServices`.
- `apply()` builds a new `TunnelClient` when none exists, or when the relay URL or device token differs from the values the current client was built with. This also retries after AUTH_FAILED. Otherwise it calls `refresh()`, which reconnects and sends a new HELLO, only when the set of public service names has changed.
- The relay (`:relay`) authenticates phones by the SHA-256 of their device token, routes public requests by path (`/d/<device>/<service>/...`) or by host name (`<service>--<device>.<suffix>`), adds `X-Forwarded-*` headers, limits each client address to 50 requests per second (burst 100) with tunnel upgrades included, locks an address out for 5 minutes after 10 unknown device tokens within 60 s, accepts at most 512 concurrent connections, and drops phones that are silent for 90 s. It does not authenticate public users; the phone does. See [RELAY.md](RELAY.md) and [RELAY_PROTOCOL.md](RELAY_PROTOCOL.md).

#### Gateway request path

`GatewayHandler.handle` serves both LAN connections and tunnel streams, because it works on any pair of input and output streams:

1. **Parse.** `HttpHead.read` parses only the request head: at most 32 KiB and 100 headers, with a strict request line and header syntax. It rejects a request that has both `Content-Length` and `Transfer-Encoding`, or conflicting or invalid `Content-Length` values (400). A LAN client that sends no complete head within 10 s gets 408. Once the head is read, `GatewayServer` sets the socket timeout to 0 through the `afterHead` callback of `handle`, so the 10 s limit covers only the head and a client that quietly waits for a slow response is not cut off.
2. **Rate limit.** `ClientGuard.admit` allows 20 requests per second with a burst of 40 per client IP address (429 with `Retry-After: 1`). Ten failed sign-ins within 60 s lock that address out for 5 minutes (429 with `Retry-After: 300`). The key is the IP address without the port. One `ClientGuard` is shared by all of a phone's services.
3. **Probe.** The local responder answers tunnel verification probes.
4. **Authentication.** `TokenAuthenticator` accepts `X-PocketHost-Token: <token>`, `Authorization: Bearer <token>`, or `Authorization: Basic` with the token as the password, and compares in constant time (`MessageDigest.isEqual`). A missing credential gets 401 with `WWW-Authenticate: Basic realm="PocketHost: <name>"`; a wrong one gets 401 and counts as a failure. `TokenAuthenticator.replace` changes the accepted token for every listener and tunnel stream that shares the handler.
5. **Upstream.** The target is `127.0.0.1:<first declared port>`, and only while the workload is RUNNING or DEGRADED. Otherwise the answer is 503 with `Retry-After: 5`. If connecting fails (5 s timeout), the answer is 502.
6. **Header stripping.** The gateway removes the hop-by-hop headers (`Connection`, `Keep-Alive`, `Proxy-Connection`, `Proxy-Authenticate`, `Proxy-Authorization`, `TE`, `Trailer`, and `Upgrade` unless the request is an upgrade) and the header that carried the credential, so the token never reaches the workload. From peers other than the relay it also removes all `X-Forwarded-*` headers and adds its own `X-Forwarded-For`, `X-Forwarded-Proto` and `X-Forwarded-Host`. Tunnel streams keep the relay's values.
7. **`Connection: close` upstream.** The gateway adds `Connection: close` (or `Connection: Upgrade` for a WebSocket upgrade), so a well-behaved upstream sees one request per authenticated connection. If an upstream ignores the header, further requests pipelined on the same client connection pass through as raw bytes without a new check. They can only come from a client that already presented a valid token on that connection.
8. **Pipe.** Bytes are copied in both directions, client to upstream on a helper thread. In that direction a read timeout is ignored, a clean end of the client's data half-closes the upstream connection, and any other read error resets it (SO_LINGER 0, then close), so a truncated request body never looks complete to the workload. The upstream socket has a 5-minute idle timeout, which bounds every exchange: it ends when the upstream closes its connection or sends nothing for 5 minutes.

`GatewayServer` accepts at most 64 concurrent connections per listener and answers 503 beyond that.

### 4.9 Telegram connector

1. **Add a bot.** The user adds a bot token in the project's Telegram card. `TelegramManager.addBot` checks its shape (`^\d{5,16}:[A-Za-z0-9_-]{30,64}$`), calls `getMe`, derives a stable bot id from the username, and stores the token as the reserved secret `ph.telegram.token` (the first/migrated bot) or `ph.telegram.token.<bot>`. A project may hold several bots. PocketHost owns the tokens: `Supervisor.buildPlan` never injects `ph.*` secrets, and every token is in the log redactor. `TelegramApi` removes the token from every error message and has no logging interceptor.
2. **Enable.** Each bot is a `telegram_bots` row (`bot_id`, `username`, `enabled`, `delivery_path`, default `/telegram`). A newly added bot is enabled, and while Hosting Mode is on a `TelegramConnector` starts for it at once. While Hosting Mode is off only the setting is saved, because polling acknowledges updates to Telegram and they would expire undelivered while the bot cannot run.
3. **Long polling.** The connector calls `getUpdates(offset, timeout = 50)` with a 65 s read timeout.
4. **Persist, then acknowledge.** For each update, in `update_id` order, the connector first hands it to the `UpdateSink`, which submits a `telegram.deliver` job with the idempotency key `tg:<projectId>:<botId>:<update_id>` (the bot id is in the key because each bot has its own update-id sequence). Then `Store.markTelegramUpdate` inserts `(project_id, bot_id, update_id)` into `telegram_processed` and raises that bot's `telegram_bots.update_offset` to `update_id + 1` in one transaction.
5. **Dedupe.** A crash between the two writes makes Telegram send the update again. The job's idempotency key and the `telegram_processed` row suppress the duplicate, which the status counts as `duplicatesSuppressed`.
6. **Polling errors.** HTTP 401 or an AUTH failure sets AUTH_FAILED and stops polling. 409 (another poller or a webhook owns the bot) sets CONFLICT and retries after 30 s. A `retry_after` value is waited out. Other failures back off with full jitter up to 60 s, cut short when the network generation changes. While offline, the connector waits for a network change and checks again at least every 60 s.
7. **Webhook-style local POST.** The `telegram.deliver` job (12 attempts, back-off from 2 s to 5 min, 45 s timeout, idempotent) calls `TelegramDelivery.deliver`. It POSTs the update JSON to `http://127.0.0.1:<first declared port><delivery_path>` with the headers `X-PocketHost-Delivery-Id: <update_id>` and `X-PocketHost-Bot: <bot_id>` (so a workload serving several bots on one path can tell them apart). A refused connection, an I/O error, 5xx and 429 are TRANSIENT. Other non-2xx answers are PERMANENT.
8. **Reply method in JSON.** If the handler answers 2xx with a JSON object that has a `method` field, the other fields become the call's parameters, as in a Telegram webhook response. A `telegram.reply` job is submitted with the key `tg-reply:<projectId>:<botId>:<update_id>` and `idempotent = false`, so a retried delivery cannot enqueue a second reply.
9. **Non-idempotent safety.** The `telegram.reply` job (6 attempts, back-off from 1 s to 60 s, 30 s timeout, needs the network) calls `TelegramApi.callMethod` with the token of the bot that received the update. A transport error that happened before the request left the phone (unknown host, refused connection, no route, TLS handshake failure) stays TRANSIENT and is retried. Any other transport error becomes INDETERMINATE, which dead-letters the reply instead of risking a duplicate message. A rate limit is retried after Telegram's `retry_after`. A reply interrupted by a crash is also dead-lettered when its lease is reclaimed.

`HostingController.onServiceStarted` calls `TelegramManager.startAll`, which sets the manager's hosting flag and starts all enabled connectors. `disable` and `onServiceStopped` call `stopAll`, which clears the flag, stops the connectors and cancels their status collectors. `TelegramManager.addBot` and `setBotEnabled(projectId, botId, true)` start that bot's connector at once only while that flag is set. The `telegram-bot` template contains a matching handler that reads the `X-PocketHost-Bot` header and `POCKETHOST_TELEGRAM_BOTS`.

### 4.10 Backups and volume snapshots

**Backups** (`BackupManager`, file format `BackupFormat`):

1. On the Storage screen, the user enters a passphrase twice (at least 10 characters and at least 4 different characters), optionally ticks "Include secrets", and picks a destination file. The suggested name is `pockethost-<date>.phbackup`.
2. `BackupManager.create` writes, for every project not in the trash, `projects/<id>/source/...` and `projects/<id>/volumes/...` (regular files only; symlinks are not followed). It ends with `backup.json`, which holds the SHA-256 of every file and, per project, its name, runtime, `auto_start`, environment variables and, only when the user opted in, its secrets. Reserved `ph.*` secrets are never exported.
3. The ZIP stream is encrypted as described in section 7.
4. `BackupManager.restore` decrypts the file, extracts it into `cache/restore/restore-<n>/` with path checks, and verifies every listed checksum. It then creates each project as a new project (`createWith(..., SourceKind.ZIP, "backup")`), renamed with a `-restored` suffix if the name is taken. It copies volumes, environment variables and secrets, sets `auto_start`, and sets `exposure` to `LOCAL`. Existing projects are never overwritten.
5. Deployments, Telegram settings and access tokens are not in a backup. Restored projects must be deployed before they run.

**Volume snapshots** (`VolumeSnapshots`):

1. `create` pauses the workload with SIGSTOP if it is RUNNING, writes all of `volumes/`, or one volume when a name is given, to `files/projects/<id>/snapshots/<millis>-<random>.zip` with a first `.pockethost-scope` entry (`volume=` and `auto=`), a `.pockethost-checksums` entry and an optional `.note` file, and then resumes the workload. Snapshots PocketHost takes on its own (before an import, a deploy or a restore) are marked automatic; only the newest 3 of those are kept.
2. `verify` recomputes each file's SHA-256 and compares it with the recorded value.
3. `restore` requires the workload to be stopped and the snapshot to verify. It takes a safety snapshot of what it will replace, extracts into a staging directory, and switches it in with `DirectorySwap` (section 4.12): only the one volume for a single-volume snapshot, otherwise all of `volumes/`. The UI calls it through `DataImporter.restoreSnapshot`, which stops a running workload first and starts it again afterwards.
4. PocketHost does not encrypt snapshots. They rely on Android file-based encryption and the app sandbox, like all project files.

### 4.11 Logs and events

- **Logs.** Workload output (`STDOUT`, `STDERR`), supervisor messages (`SYSTEM`) and build output including pip and `migrate:` (`DEPLOY`) go to `LogStore.append`. Each line enters the ring buffer (2,000 lines per project) and a pending queue. A loop writes the queue every 500 ms, in one transaction per project and deployment. After every 500 written lines, the project is pruned to its newest 5,000 rows.
- **Live view.** `LogStore.recent` reloads the newest lines from the database after a restart. `changes(projectId)` increments on every append, and the Logs tab samples it every 250 ms.
- **Events.** `EventLog.record` writes a row (project id, time, level, kind, message) to `events` and the same text to logcat. The table is pruned to 5,000 rows every 200 events. Kinds include `workload_start`, `restart_scheduled`, `crashed`, `crash_loop`, `unhealthy`, `memory_limit`, `deploy_built`, `deploy_rolled_back`, `deploy_no_snapshot`, `migrate_ok`, `migrate_failed`, `data_imported`, `data_exported`, `data_recovered`, `data_routed`, `data_not_routed`, `env_imported`, `orphan_killed`, `session_recovered`, `hosting_on`, `boot`, and `job_<type>` for job failures.
- Secret values are masked in workload logs. Event messages are descriptions written by PocketHost code.

### 4.12 Data import and export

`DataImporter` (`storage/`) brings existing data into a volume in two phases, so nothing changes before the user has seen what will happen. The building blocks are in `:core` (`dataimport/`) and are unit-tested on the JVM.

1. **Stage** (`stage`). The source is a document from the system picker, a folder (Storage Access Framework tree), an `https://` URL (downloaded with `ResumableDownloader`, retried, resumable, optionally SHA-256 checked) or a local file. `ArchiveExtractor.open` identifies ZIP, tar, tar.gz or a single file by its first bytes. `ArchiveExtractor.extract` writes into `files/projects/<id>/.data-staging/import-<random>/`: entry paths are normalised and any absolute path or `..` rejects the archive, links and device files are skipped and listed, and the byte cap is the free storage minus `RESERVE_BYTES` (256 MB) minus the current volume's size (room for the snapshot). `TarReader` parses ustar, pax and GNU long names and verifies header checksums. A lone top-level folder named like the volume is unwrapped.
2. **Check.** `SqliteFiles.scan` finds databases by header, flags non-empty `-wal` and `-journal` sidecars and removes `-shm` files. `SqliteChecker` runs `PRAGMA integrity_check` on each database in a separate embedded-Python process (the same SQLite the workload uses). That process runs in an empty scratch folder beside the staging directory, with `-P`, and gets the database paths as arguments, so no imported file can be imported as a Python module and nothing is left in the import. Opening a database read-write applies a `-wal` file that came with it. A failed check is an error that blocks the import; a timeout is a warning. The result is shown in the review dialog.
3. **Commit** (`commit`, under `ProjectLocks` and `Supervisor.withStartsHeld`). Stop the workload if it is active, take a single-volume automatic snapshot, for Merge fill the staging directory with the current files it does not have (`Trees.fillMissing`, hard links where allowed, copies otherwise), then `DirectorySwap.replace(volume, staging)`. The import is recorded (`DataRecords.ImportRecord`, settings key `data.lastImport.<projectId>`) with the snapshot id, which is the Undo import. The workload is started again and `awaitSettled` reports whether it became healthy. Any failure before the switch deletes the staging directory and leaves the volume as it was.
4. **Undo** restores the pre-import snapshot through the same stop, restore, start sequence.
5. **Export** (`export`, `exportTo`) writes one volume as a plain ZIP to a document the user chooses, pausing a RUNNING workload during the copy. It is not encrypted; the dialog says so.

`DirectorySwap` (`:core`) makes every data switch crash-safe. It writes an intent file (`.data-staging/<id>.swap`, paths relative to the project root, fsynced) before moving the current directory to `.data-staging/replaced-<id>` and the staged directory into place. `DataImporter.recoverInterrupted` runs in `AppGraph` before anything can start a workload: for each intent it finishes the switch, or discards a switch that had not started, from which of the three directories exist; if both old and new data exist next to a non-empty target, it keeps all of them and records an event instead of guessing. It then deletes unreferenced leftovers. Paths read from an intent file must stay inside the project.

When a project is created, `ProjectManager.routeVolumeFolders` moves non-empty source folders at declared volume paths into the (empty) volumes. "Pull latest from Git" does the same only for empty volumes while the workload is stopped, and otherwise leaves the folders out and reports it.

`.env` files are parsed by `EnvFile` (`:core`), reviewed in the Config tab, and applied by `ProjectManager.applyEnvImport`, which stores each chosen entry as either an environment variable or a secret and removes an existing entry of the other kind with the same name. One summary event is recorded; values never appear in events.

## 5. Workload state machine

`WorkloadStateMachine.reduce(state, event)` is the only source of legal transitions. It returns `Moved` or `Rejected`, and `WorkloadController.apply` changes the state only on `Moved`. States, from `WorkloadState.kt`:

| State | Meaning | `isActive` |
|---|---|---|
| CREATED | A record exists but nothing has been prepared | no |
| PREPARING | The runtime and launch plan are being prepared | yes |
| STARTING | The process is launched but not yet healthy | yes |
| RUNNING | The process is up and passing health checks, or has none | yes |
| DEGRADED | The process is up but failing its health check | yes |
| PAUSED | The process is frozen with SIGSTOP | yes |
| STOPPING | A stop was requested and the process is being terminated | yes |
| STOPPED | Not running; a clean resting state | no |
| FAILED | Stopped because of an error; no automatic retry | no |
| RETRY_WAIT | Exited; the restart policy scheduled another attempt | no |

Legal transitions:

| From | Event, then next state |
|---|---|
| CREATED | Deploy: PREPARING. StopRequested: STOPPED. |
| PREPARING | PrepareSucceeded: STARTING. PrepareFailed: FAILED. StopRequested: STOPPING. |
| STARTING | Started: RUNNING. HealthDegraded: DEGRADED. ProcessExitedWillRetry: RETRY_WAIT. ProcessExitedFatal: FAILED. ProcessCompleted: STOPPED. StopRequested: STOPPING. |
| RUNNING | HealthDegraded: DEGRADED. PauseRequested: PAUSED. ProcessExitedWillRetry: RETRY_WAIT. ProcessExitedFatal: FAILED. ProcessCompleted: STOPPED. StopRequested: STOPPING. |
| DEGRADED | HealthRecovered: RUNNING. PauseRequested: PAUSED. ProcessExitedWillRetry: RETRY_WAIT. ProcessExitedFatal: FAILED. ProcessCompleted: STOPPED. StopRequested: STOPPING. |
| PAUSED | ResumeRequested: RUNNING. StopRequested: STOPPING. ProcessExitedWillRetry: RETRY_WAIT. ProcessExitedFatal: FAILED. ProcessCompleted: STOPPED. |
| STOPPING | Stopped, ProcessExitedFatal, ProcessExitedWillRetry or ProcessCompleted: STOPPED. |
| RETRY_WAIT | RetryTimerFired: STARTING. MaxRetriesExceeded: FAILED. StopRequested: STOPPED. |
| STOPPED | Deploy: PREPARING. StartRequested: STARTING. |
| FAILED | Deploy: PREPARING. StartRequested: STARTING. StopRequested: STOPPED. |

```mermaid
stateDiagram-v2
    [*] --> STOPPED: new WorkloadController
    CREATED --> PREPARING: Deploy
    CREATED --> STOPPED: StopRequested
    STOPPED --> PREPARING: Deploy
    STOPPED --> STARTING: StartRequested
    FAILED --> PREPARING: Deploy
    FAILED --> STARTING: StartRequested
    FAILED --> STOPPED: StopRequested
    PREPARING --> STARTING: PrepareSucceeded
    PREPARING --> FAILED: PrepareFailed
    PREPARING --> STOPPING: StopRequested
    STARTING --> RUNNING: Started
    STARTING --> DEGRADED: HealthDegraded
    STARTING --> RETRY_WAIT: ProcessExitedWillRetry
    STARTING --> FAILED: ProcessExitedFatal
    STARTING --> STOPPED: ProcessCompleted
    STARTING --> STOPPING: StopRequested
    RUNNING --> DEGRADED: HealthDegraded
    RUNNING --> PAUSED: PauseRequested
    RUNNING --> RETRY_WAIT: ProcessExitedWillRetry
    RUNNING --> FAILED: ProcessExitedFatal
    RUNNING --> STOPPED: ProcessCompleted
    RUNNING --> STOPPING: StopRequested
    DEGRADED --> RUNNING: HealthRecovered
    DEGRADED --> PAUSED: PauseRequested
    DEGRADED --> RETRY_WAIT: ProcessExitedWillRetry
    DEGRADED --> FAILED: ProcessExitedFatal
    DEGRADED --> STOPPED: ProcessCompleted
    DEGRADED --> STOPPING: StopRequested
    PAUSED --> RUNNING: ResumeRequested
    PAUSED --> RETRY_WAIT: ProcessExitedWillRetry
    PAUSED --> FAILED: ProcessExitedFatal
    PAUSED --> STOPPED: ProcessCompleted
    PAUSED --> STOPPING: StopRequested
    STOPPING --> STOPPED: Stopped, ProcessExitedFatal, ProcessExitedWillRetry, ProcessCompleted
    RETRY_WAIT --> STARTING: RetryTimerFired
    RETRY_WAIT --> FAILED: MaxRetriesExceeded
    RETRY_WAIT --> STOPPED: StopRequested
```

How `WorkloadController` drives the machine:

- A new controller starts in STOPPED. `start` applies the first transition synchronously, under the controller's lock, before it launches the run loop and returns: Deploy, which moves STOPPED or FAILED to PREPARING, or StartRequested (to STARTING) from a state where Deploy is not legal. A caller that waits for the run to settle, such as a deploy deciding on rollback, therefore never sees the previous run's resting state. The preparation step ends with PrepareSucceeded or PrepareFailed.
- The health loop applies Started, HealthDegraded and HealthRecovered (section 4.3).
- On exit, `RestartController` decides: ProcessCompleted for a clean exit that is not restarted, ProcessExitedWillRetry followed by RetryTimerFired after the back-off, and ProcessExitedFatal for a failure under `never` or when the restart budget is used up.
- `stop` applies StopRequested and, once the run loop has ended, Stopped. `pause` and `resume` apply PauseRequested and ResumeRequested.
- The controller never assigns CREATED and never emits MaxRetriesExceeded; both are defined in `:core` but unused by the app.
- Admission control and port checks treat RETRY_WAIT like an active state. The gateway routes traffic only in RUNNING and DEGRADED (`isServing`).

## 6. Storage

### 6.1 On-device layout

All data lives in the app's private storage. `<dataDir>` is `applicationInfo.dataDir`, which is also the root that the filesystem guard protects.

```text
<dataDir>/
  files/
    keys/
      db.dek                              Keystore-wrapped SQLCipher key
      secrets.dek                         Keystore-wrapped secrets key
    projects/<projectId>/                 ProjectPaths.root
      source/                             editable working copy
      deployments/<deploymentId>/
        app/                              working directory; files read-only; volume symlinks
        CHECKSUMS.sha256                  integrity manifest
      deps/<depsKey>/                     pip --target install, with a .complete marker
      volumes/<name>/                     persistent data; volumes/data always exists
      home/                               $HOME of the workload
      snapshots/<millis>-<n>.zip          volume snapshots, with optional .note files
    runtimes/python-3.14.10/<abi>/        PYTHONHOME: lib/python3.14/ and the .staged marker (read-only to workloads)
    runtime/                              read-only to workloads
      guard/sitecustomize.py              filesystem guard, refreshed from the APK asset
      ca-bundle.pem                       exported CA certificates
  databases/pockethost.db                 SQLCipher database
  cache/
    projects/<projectId>/tmp/             $TMPDIR of the workload (the OS may clear it)
    run/<uuid>.pid                        launcher pidfiles, deleted after reading
    downloads/git-<hash>.zip              Git archives (.part and .part.json while downloading)
    restore/restore-<n>/                  backup restore staging
    diag/                                 working directory of the diagnostics self-test
<nativeLibraryDir>/                       libpocketpython.so, libpython3.14.so, libpython3.so,
                                          libcrypto_python.so, libssl_python.so,
                                          libsqlite3_python.so, libsqlcipher.so
```

Short-lived siblings appear during operations and are removed afterwards: `source.import`, `source.incoming`, `source.previous`, `deps/<key>.tmp` and `runtimes/python-3.14.10/<abi>.tmp`. Data imports and restores stage in `files/projects/<id>/.data-staging/` (`import-*`, `restore-*`, `replaced-*`, `check-*` scratch folders for the SQLite check, and `*.swap` intent files), which the startup recovery cleans up (section 4.12).

The APK carries `assets/python/runtime.json` (Python version, and per ABI the asset name, its SHA-256 and the library list), `assets/python/python-<abi>.phz` (the trimmed standard library, including `lib-dynload` and the bundled pip wheel) and `assets/guard/sitecustomize.py`. `PythonInstallation.ensurePrepared` checks the asset's SHA-256 against `runtime.json`, extracts it into a temporary directory, renames it into place, and writes the hash to `.staged` so the next launch skips extraction. `scripts/stage_runtime.py` produces these assets and the `jniLibs` from the python.org release. It gives every zip entry fixed metadata (the timestamp of the archive member and permissions 0644). Its docstring states that re-running it under the same host Python version, and therefore the same zlib, produces byte-identical assets. Both ABIs are staged in this workspace.

Android Auto Backup and device transfer are disabled (`allowBackup="false"` and `data_extraction_rules.xml`), because the data-encryption keys are bound to this device's Keystore.

### 6.2 Database schema

`PocketDatabase` creates schema version 1 (`SCHEMA_V1`). `onUpgrade` has no migrations yet. `onConfigure` turns on `PRAGMA foreign_keys`.

| Table | Key | Purpose |
|---|---|---|
| `projects` | `id` | One row per project: name, runtime, `source_kind`, `source_ref`, `active_deployment_id`, `desired_running`, `auto_start`, `exposure`, `gateway_port`, timestamps, and `deleted_at` (set while in the trash). The unique index `idx_projects_name_live` covers names of projects not in the trash. |
| `deployments` | `id`; unique (`project_id`, `version`) | Versioned builds: status (BUILDING, READY, FAILED, INTERRUPTED), manifest text, `source_checksum`, `deps_key`, message, timestamps |
| `env_vars` | (`project_id`, `name`) | Environment variables set in the UI |
| `secrets` | (`project_id`, `name`) | AES-GCM ciphertext of secret values, including the reserved `ph.*` credentials |
| `workloads` | `project_id` | Last-known workload state, PID, deployment, restart count, last exit code and error, start time, and `epoch` |
| `jobs` | `id`; unique `idempotency_key` | The durable job queue, with an index on (`status`, `available_at`) |
| `events` | `id` (autoincrement) | The activity timeline, with an index on `at` |
| `logs` | `id` (autoincrement) | Persisted log lines, with an index on (`project_id`, `id`) |
| `settings` | `key` | Key-value settings and encrypted system secrets |
| `telegram_bots` | (`project_id`, `bot_id`) | Per-bot connector config and status: `username`, `enabled`, `delivery_path`, `update_offset`, `status`, `status_detail` |
| `telegram_processed` | (`project_id`, `bot_id`, `update_id`) | Update ids already processed per bot, for duplicate suppression |

`deployments`, `env_vars`, `secrets`, `workloads` and `telegram_bots` reference `projects(id)` with `ON DELETE CASCADE`. `Store.purgeProject` deletes the project's `logs`, `events`, `jobs` and `telegram_processed` rows explicitly, in the same transaction.

### 6.3 Settings keys

| Key | Owner | Value |
|---|---|---|
| `hosting.enabled` | `HostingController` | `true` or `false`: the user's Hosting Mode choice |
| `hosting.startOnBoot` | `HostingController` | `true` to resume Hosting Mode after `BOOT_COMPLETED` (default off) |
| `hosting.keepCpuAwake` | `HostingController` | The wake lock is held unless the value is `false` (default on) |
| `resources.profile` | `HostingController` | `BATTERY_SAVER`, `BALANCED` (default) or `PERFORMANCE` |
| `relay.url` | `NetworkManager` | The relay WebSocket URL; empty when removed |
| `secret.system.relay.token` | `SystemSecrets` | Base64 of the AES-GCM ciphertext of the relay device token |
| `secret.system.git.token` | `SystemSecrets` | Base64 of the AES-GCM ciphertext of the Git access token |
| `data.lastImport.<projectId>` | `DataRecords` | JSON: the last data import (volume, pre-import snapshot id, time, counts, mode, source); empty after undo |
| `data.restoreOffer.<projectId>` | `DataRecords` | JSON: the snapshot taken before a deploy that was rolled back, offered for restore; empty when dismissed or after a healthy deploy |

## 7. Keys and encryption

```text
AndroidKeyStore AES-256-GCM key "pockethost.master.kek.v1" (KEK; non-exportable; no user authentication)
  wraps files/keys/db.dek       (32 random bytes) -> SQLCipher raw key x'<hex>' -> databases/pockethost.db
  wraps files/keys/secrets.dek  (32 random bytes) -> AesGcmAead -> secrets.ciphertext, settings secret.system.*

AndroidKeyStore EC key "pockethost.gateway.tls.v1" -> self-signed certificate of the LAN gateway

Backup passphrase -> PBKDF2-HMAC-SHA256 (600,000 iterations, 16-byte salt) -> wraps a random per-backup DEK -> StreamVault
```

- **KEK.** `KeystoreKeyManager` generates an AES-256 key in the AndroidKeyStore under the alias `pockethost.master.kek.v1`, for encryption and decryption in GCM mode without padding. It is not bound to user authentication, because PocketHost must decrypt while it hosts in the background with the screen locked. `hardwareBacked` reports whether the key is in secure hardware (`KeyInfo.securityLevel` on API 31 and later, `isInsideSecureHardware` before), and Diagnostics shows the result.
- **Wrapped DEKs.** `SecurityManager.loadOrCreateDek` creates a 32-byte key with `DekFactory`, wraps it with the KEK into `ivLen (1 byte) | iv | ciphertext and tag`, and writes `files/keys/db.dek` or `files/keys/secrets.dek` through a temporary file and a rename. Cleartext DEKs exist only in memory, cached by `SecurityManager`.
- **SQLCipher raw key.** `PocketDatabase` passes the database DEK as `x'<64 hex digits>'`. This raw-key form skips SQLCipher's own password-based key derivation, because the key is already random. Diagnostics reads `PRAGMA cipher_version` to confirm the database is SQLCipher.
- **Secret AAD binding.** `SecretStore` encrypts each value with `AesGcmAead` (AES-256-GCM, 12-byte random nonce, 128-bit tag, stored as nonce, ciphertext and tag) under the secrets DEK. The associated data is `secret|<projectId>|<name>`, so a ciphertext copied to another project or another name fails authentication. `SystemSecrets` uses the associated data `system-secret|<name>`. Environment variables in `env_vars` are not encrypted with this key; the database encryption covers them.
- **Backup key derivation.** `BackupFormat.write` creates a random DEK per backup. `PassphraseKeyWrapper` derives a key from the passphrase with PBKDF2-HMAC-SHA256 (600,000 iterations by default, 16-byte random salt) and wraps the DEK with AES-GCM, using `pockethost-backup-v1` as associated data. The file header is `"PHBK" | version 1 | iterations (u32) | wrapped key length (u16) | wrapped key`. A reader accepts 100,000 to 50,000,000 iterations.
- **Backup stream.** `StreamVault` encrypts the ZIP in 64 KiB chunks: header `"PHV1" | version | flags | 8-byte nonce prefix`, then chunks of `length (u32) | isFinal (u8) | GCM ciphertext and tag`. Each nonce is the prefix plus a 32-bit chunk counter, and each chunk's associated data is the 64-bit counter plus the final flag. Reordering, dropping, duplicating or truncating chunks therefore fails authentication. A wrong passphrase raises `WrongPassphraseException`. The DEK array is zeroed after use.
- **Not encrypted by PocketHost.** Project sources, deployments, dependencies, volumes, volume snapshots and the runtime rely on Android file-based encryption and the app sandbox. Diagnostics states this in its "Project files" check.
- **Relay device tokens.** The relay's devices file stores only the SHA-256 of each device token. The phone stores the token itself as a system secret.

The security analysis, including what these measures do not protect against, is in [THREAT_MODEL.md](THREAT_MODEL.md).

## 8. Concurrency and threading

### 8.1 Coroutine scopes

| Scope | Definition | Used by |
|---|---|---|
| `AppGraph.scope` | `SupervisorJob() + Dispatchers.Default` plus a logging `CoroutineExceptionHandler` | `Supervisor` and every `WorkloadController` run loop with its log, health, memory and runtime-limit coroutines |
| `AppGraph.ioScope` (private) | `SupervisorJob() + Dispatchers.IO` plus the same handler | `NativeProcessBackend` output pumps, the `LogStore` flush loop, the `JobEngine` dispatcher and its jobs, `TelegramManager` and each `TelegramConnector`, `NetworkManager` collectors and the `TunnelClient` loop |
| `PocketHostApp.startupScope` | `SupervisorJob() + Dispatchers.IO` | Building `AppGraph` |
| `HostingService.scope` | `SupervisorJob() + Dispatchers.Default`, cancelled in `onDestroy` | Start-command work and the notification updater |
| Receiver scopes | `CoroutineScope(Dispatchers.IO)` after `goAsync()` | `BootReceiver`, `DebugCommandReceiver` |
| `viewModelScope` | Launches with `Dispatchers.IO` for reads and actions | `AppViewModel`, `ProjectViewModel`, `EditorViewModel` |
| WorkManager | `CoroutineWorker` | `JobWakeWorker` |

Plain threads are used where blocking stream code is simpler:

- Each `GatewayServer` has an accept thread and a cached pool of daemon threads. Each proxied connection uses a pool thread plus a helper thread for the client-to-upstream direction.
- `TunnelClient.serveStream` runs each tunnel stream on its own daemon thread, because `GatewayHandler.handle` blocks.
- OkHttp runs its own threads for the tunnel WebSocket and for asynchronous calls (`Call.await()`).
- The relay uses an accept thread, a cached worker pool, a ticker thread and one helper thread per proxied connection. The ticker only schedules liveness work: pings and session drops run on the worker pool.

### 8.2 Where blocking I/O happens

- `Store` methods are synchronous SQLCipher calls on the caller's thread. Most callers are on `Dispatchers.IO`: `Supervisor.start`, `DeploymentManager.build`, `LogStore.flush`, job handlers and ViewModel actions. The `WorkloadController` listener callbacks are the exception: `Supervisor` writes each snapshot (`upsertWorkload`) and each event synchronously on the controller's `Dispatchers.Default` thread. The snapshot of the first transition is written on the thread that called `start`, which is `Dispatchers.IO` in `Supervisor.start`.
- `ProcessHandle.awaitExit` waits in `Process.waitFor()` on `Dispatchers.IO`, and two IO coroutines read each process's pipes. Each running workload therefore holds about three IO threads.
- `SocketHealthProbe.check` switches to `Dispatchers.IO`.
- `TelegramDelivery.deliver`, `GitImporter` and `ResumableDownloader` use blocking OkHttp `execute()` calls inside IO coroutines. `TelegramApi` uses OkHttp's asynchronous API through `Call.await()`.
- ViewModel refreshes and actions run on `Dispatchers.IO`. Two small reads run on the main thread: `AppViewModel.settings()`, which `SettingsScreen` calls during composition, and `AppViewModel.validateName`, which the name prompt calls on each edit. They read the `settings` and `projects` tables.

### 8.3 Mutual exclusion

- **One controller per project.** `Supervisor` keeps controllers in a `ConcurrentHashMap` and creates them with `getOrPut`, so a project has at most one `WorkloadController`. `WorkloadController.start` checks `runJob?.isActive` inside `synchronized(lock)` and returns false if a run exists. This check is what prevents duplicate instances of a project. All state changes go through `apply()` under the same lock. Listener callbacks run outside it, except for the first transition, which `start` applies while it still holds the lock.
- `DeploymentManager.build` holds a per-project `Mutex`.
- `NetworkManager.start`, `stop` and `apply`, `PythonInstallation.ensurePrepared`, the `SecurityManager` key accessors, `PythonRuntimeProvider.guardDir` and `LogStore.flush` are `@Synchronized`.
- The map StateFlows in `Supervisor` (`snapshots`), `TelegramManager` (`statuses`) and `NetworkManager` (`services`) are changed with the atomic `MutableStateFlow.update {}` wherever an entry is added to the current map, so concurrent updates cannot lose an entry. `NetworkManager.apply` and `stop` replace the whole `services` map.
- `JobEngine` keeps an in-process set of jobs in flight, leases each job with a compare-and-set `UPDATE` in the database, and limits concurrency with a `Semaphore(2)`.
- `JobEngine.start`, `TelegramConnector.start` and `TunnelClient.start` do nothing if their loop is already active.

## 9. Extension points

Two interfaces in `:core` separate the orchestration code from the runtime and from the process mechanism. Each has exactly one implementation today: `PythonRuntimeProvider` and `NativeProcessBackend`. No other runtime and no other execution backend is implemented. The `ExecutionBackend` KDoc names isolated services and the Android Virtualization Framework as possible future backends; neither exists in the code.

`RuntimeProvider` (`core/.../runtime/RuntimeProvider.kt`):

```kotlin
interface RuntimeProvider {
    val runtimeId: String
    val displayName: String

    suspend fun discover(): RuntimeStatus
    suspend fun prepare(log: RuntimeLog = RuntimeLog { }): RuntimeDescriptor
    suspend fun installDependencies(context: LaunchContext, log: RuntimeLog = RuntimeLog { }): DependencyResult
    fun buildExecSpec(descriptor: RuntimeDescriptor, context: LaunchContext): ExecSpec
}
```

`ExecutionBackend` and `ProcessHandle` (`core/.../runtime/ExecutionBackend.kt`):

```kotlin
interface ExecutionBackend {
    val id: String
    val isolationDescription: String

    fun isAvailable(): Boolean
    suspend fun launch(spec: ExecSpec): ProcessHandle
}

interface ProcessHandle {
    val pid: Long
    val isAlive: Boolean
    val output: Flow<OutputLine>

    suspend fun awaitExit(): Int
    fun signal(signal: PosixSignal): Boolean
    suspend fun terminate(graceMillis: Long = 10_000)
}
```

`ExecSpec` carries `executablePath`, `args`, `workingDir`, the complete `env` and `redirectErrorStream`. `LaunchContext` carries the manifest, working directory, dependency directory, resolved environment, `homeDir`, `tmpDir` and `allowedPaths`. `WorkloadController` depends only on `ExecutionBackend` and `ProcessHandle`.

### Adding a Node.js runtime (not implemented)

A Node.js runtime would need a `RuntimeProvider` that implements the four methods: an ABI check in `discover`, extraction of any bundled files in `prepare`, a per-project package install in `installDependencies`, and the command line and environment in `buildExecSpec`. The current code also assumes Python in these places, which would have to change:

1. `ManifestValidator.KNOWN_RUNTIMES` is `setOf("python")`, so any other `runtime` value is rejected.
2. `DeploymentManager` and `Supervisor` take the concrete `PythonRuntimeProvider` as a constructor parameter, and `AppGraph` builds only that provider. Nothing selects a provider by `manifest.runtime`.
3. `DeploymentManager.build` calls `PythonRuntimeProvider.dependencyKey`, which is not part of `RuntimeProvider`.
4. `ProjectManager.createWith` stores `runtime = "python"`, `ensureManifest` infers Python entry points, and every template is a Python project.
5. `Supervisor.reconcileAfterRestart` recognizes orphaned processes by `libpocketpython.so` in `/proc/<pid>/cmdline`.
6. The filesystem guard is a Python audit hook, and `PythonEnv` sets Python-specific variables (`PYTHONPATH`, `PYTHONHOME`, `SSL_CERT_FILE`, `PIP_CERT`).
7. The executable must ship in `jniLibs/<abi>/` under a `lib*.so` name so that it is extracted to `nativeLibraryDir`, and must be linked for 16 KB pages, for `arm64-v8a` and `x86_64`.

### Adding a WASM runtime (not implemented)

A WASM engine shipped as a standalone executable would fit the same model: a `RuntimeProvider` builds its command line, and `NativeProcessBackend` runs it as a child process from `nativeLibraryDir`. The points above apply unchanged. An engine embedded in PocketHost's own process would instead need a new `ExecutionBackend`, because `ProcessHandle` and its callers assume a PID and POSIX signals: pause and resume use SIGSTOP and SIGCONT, termination signals the process group that the PID leads, the memory limit reads `/proc/<pid>/status`, and crash recovery reads `/proc/<pid>/cmdline`.

## 10. UI structure

The UI is a single activity (`MainActivity`) with a Jetpack Compose tree (`PocketHostUi`) and Navigation Compose.

### 10.1 Destinations

| Route | Screen | Reached from |
|---|---|---|
| `home` | `HomeScreen`: Hosting Mode card, interrupted-workloads card, running services, device resources, recent activity | Bottom bar "Home" (start destination) |
| `projects` | `ProjectsScreen`: project list and the "New project" sheet (templates; import from ZIP, folder or Git) | Bottom bar "Projects" |
| `deploys` | `DeploymentsScreen`: the 100 most recent deployments of all projects, under the note "Every deploy is an immutable, checksummed snapshot. If the project is running, PocketHost restarts it on the new version and rolls back automatically when that version does not become healthy." | Bottom bar "Deploys" |
| `storage` | `StorageScreen`: backups, storage use per project, trash with restore and "Delete forever" | Bottom bar "Storage" |
| `activity` | `ActivityScreen`: jobs needing attention and the event timeline | Bottom bar "Activity" |
| `settings` | `SettingsScreen`: Hosting Mode, Start on boot, Keep CPU awake, battery optimisation, resource profile, relay and Git token, runtime and security notes | Settings icon on Home |
| `diagnostics` | `DiagnosticsScreen`: the `Diagnostics` report | Settings |
| `project/{id}` | `ProjectDetailScreen` | Any project row |
| `editor/{id}?path={path}` | `EditorScreen` | Project Files tab or Config tab |

`ProjectDetailScreen` has primary controls (Deploy, Start or Stop, Redeploy, Pause, Restart, Resume), a menu ("Pull latest from Git", "Connect a Telegram bot", "Verify integrity", "Move to trash") and five tabs:

- **Overview:** the restore offer after a rolled-back deploy ("Restore data" or "Keep current data", `RestoreOfferCard`), status (PID, uptime, memory against the limit, restarts, next attempt, last exit and error), loopback endpoints, the Sharing card (exposure, LAN URLs, certificate fingerprint, public URL and verification, access token with show, copy and rotate), the Telegram card, the Data card, the data snapshots card, and the active configuration with the "Start with Hosting Mode" (`auto_start`) switch. The Data card (`ui/screens/DataPanels.kt`) lists each volume with its size, and offers Import data (file, folder or URL), Export, Undo import after an import, and "Moving an app?", a short guide whose "Full guide" link appears only when the build sets `pockethost.docsUrl`. An import opens a progress dialog, then a review dialog (counts, top-level names, database checks, notes, warnings and errors, Replace or Merge) before anything changes.
- **Logs:** the live log with All, Warnings, Errors and System filters.
- **Deploys:** the project's deployment history; tapping a READY deployment that is not active offers a rollback.
- **Config:** `pockethost.yaml` validity and warnings, environment variables with "Import .env" and "Paste" (both open a review dialog where each entry is ticked as a variable or a secret), and secret names (values are never shown).
- **Files:** the source files, with create, delete and edit.

`EditorScreen` edits one source file. `EditorViewModel.save` refuses to save a `pockethost.yaml` that does not parse.

### 10.2 ViewModels and state

Screens observe StateFlows of immutable snapshots with `collectAsState()`. A few screens also load one-off data on `Dispatchers.IO` (`storageUsage`, `failedJobs`, `relaySettings`, `diagnostics`).

- **`AppViewModel`** (shared by all top-level screens). It combines `HostingController.enabled`, `HostingController.serviceRunning`, `Supervisor.snapshots`, `ConnectivityMonitor.state` and `EventLog.version`. On every emission it rebuilds `home: StateFlow<HomeState>` (projects with their snapshot, active version and first port; network; events; recovered count) and `deployments` on `Dispatchers.IO`. A separate loop samples memory, battery and storage every 5 s. `messages` (a SharedFlow) feeds the app-wide snackbar, `busy` holds keys such as `deploy:<id>` to disable buttons, and `hostingPrompt` opens the "Turn on Hosting Mode?" dialog when an action returns `NeedsHosting`.
- **`ProjectViewModel`** (one per project, keyed `project-<id>`). It combines `Supervisor.snapshots` and `EventLog.version` and rebuilds `state` (project, snapshot, deployments, active and source manifests, environment variables, secret names, files). `logs` follows `LogStore.changes(projectId)`, sampled every 250 ms. It passes through `NetworkManager.services`, `NetworkManager.tunnelStatus` and `TelegramManager.statuses`, and keeps its own `telegramBots` and `snapshots` flows. For data it keeps `data` (volumes, last import, restore offer), `importState` (from `DataImporter.states`) and `envReview`, and forwards `DataImporter.results` as messages. Its messages are forwarded to the app-wide snackbar.
- **`EditorViewModel`** (keyed `edit-<id>-<path>`) holds the file content and a save status.

Actions go through `Operations` (deploy, start, stop, restart, pause, resume, rollback) or the owning manager (projects, network, Telegram, backups, snapshots, jobs), always on `Dispatchers.IO`.

## 11. Debug-only components

`app/src/debug/` exists only in debug builds and adds `DebugCommandReceiver`.

- **Why it exists.** Lifecycle tests must observe the app while it runs normally. Instrumentation kills the app process when it finishes, which defeats tests of force-stop, Doze and reboot. The receiver lets `adb` drive the running app instead.
- **Protection.** The receiver is exported for the action `dev.pockethost.debug.CMD` and requires `android.permission.DUMP`, which the adb shell holds and ordinary apps cannot obtain.
- **Commands** (`--es cmd <name>`):
  - `setup` creates the project `lifecycle-probe` from the `http-api` template if it does not exist, deploys and activates it, turns on `auto_start`, `desired_running` and Start on boot, enables Hosting Mode, and waits up to 30 s for RUNNING.
  - `status` logs Hosting Mode and service state, the workload's state, PID, restarts and last error, `recoveredOnStartup`, the last exit reason and recent events.
  - `http` requests `/healthz` on the project's first port.
  - `cleanup` turns Hosting Mode off, trashes and purges the project, and turns Start on boot off.
- **Output.** Results go to logcat under `PocketHost/Debug` as `RESULT <cmd> ...`.
- `scripts/lifecycle.ps1` uses these commands to check behaviour when the UI closes, after a background kill, in Doze, under memory pressure, after a workload crash, after a force-stop and after a reboot. See [TESTING.md](TESTING.md) and [LIFECYCLE.md](LIFECYCLE.md).

## 12. Design decisions

| Decision | Chosen | Rejected | Reason |
|---|---|---|---|
| Runtime and process model | The official CPython 3.14.10 Android build from python.org, pinned by SHA-256 in `stage_runtime.py`, run as a child process through the `libpocketpython.so` launcher | nodejs-mobile; Chaquopy; a Termux/proot userland; embedding the interpreter in PocketHost's process; isolated services; the Android Virtualization Framework | nodejs-mobile is Node 18, which is end of life. PocketHost ships the unmodified python.org package and everything it executes inside its own APK. In-process embedding has no signal isolation, while a child process has its own PID, signals, exit code and pipes, which supervision, SIGSTOP pause and crash isolation need (`launcher.c`). Isolated services are compute-only. AVF is available only to privileged apps. |
| Data layer | SQLCipher for Android used directly through `SQLiteOpenHelper`, with a hand-written `Store` | Room with KSP | No annotation processing, so there is no KSP version-compatibility risk on AGP 9. |
| SQLCipher key form | A random 32-byte key passed as a raw key `x'<hex>'` | A passphrase run through SQLCipher's key derivation | The key is already uniformly random, so key derivation adds cost and nothing else (`PocketDatabase` KDoc). |
| KEK protection | AndroidKeyStore AES key not bound to user authentication | A key that requires the user to unlock | PocketHost must decrypt while hosting in the background with the screen locked (`KeystoreKeyManager` KDoc). |
| Foreground service type | `specialUse`, with a declared subtype explanation | `dataSync` | Long-lived user workloads fit none of the predefined types, and `dataSync` is capped at 6 hours a day on Android 15 and later (`HostingService` KDoc). |
| Git import | Download one snapshot through the host's archive API (`GitSource`, `ResumableDownloader`) | JGit; a custom smart-HTTP clone | One resumable HTTPS download and no Git implementation in the app. History is not imported, and servers without an archive API are not supported. |
| Relay server | A minimal RFC 6455 server (`WsConnection`) over plain sockets in `:relay` | Ktor | The relay faces the internet, so it is kept small: binary messages, ping, pong and close only, masked client frames, control frames unfragmented and at most 125 bytes, a 256 KiB message cap, and failing closed on anything else. |
| Telegram tokens | PocketHost keeps each bot's token (`ph.telegram.token[.<bot>]`), polls Telegram and performs reply calls | Giving a token to the workload | No token enters the workload's environment (only each bot's id, username and path, via `POCKETHOST_TELEGRAM_BOTS`), and every Bot API call goes through PocketHost's retry rules for non-idempotent calls. |
| LAN transport | HTTPS with a self-signed certificate whose key is in the AndroidKeyStore; the user checks the SHA-256 fingerprint shown in the app | Plain HTTP on the local network | The access token and the traffic are encrypted on the LAN, and no public CA issues certificates for private addresses. |
| CA trust for workloads | Export `AndroidCAStore` to `files/runtime/ca-bundle.pem` and set `SSL_CERT_FILE`; user-installed CAs excluded | `SSL_CERT_DIR` on `/system/etc/security/cacerts` | Android names its CA files with OpenSSL's legacy subject hash, which current OpenSSL does not look up. The keystore also includes CA updates from the Conscrypt module. A user-added inspection CA does not silently become trusted by workloads (`CaBundle` KDoc). |
| File tree operations | `java.nio` `walkFileTree`, which does not follow symlinks (`FileOps`) | Kotlin `File.deleteRecursively` and other link-following walks | Volumes are symlinked into deployments. A walk that followed links would delete volume data when an old deployment is pruned. |
| Health probe transport | Raw loopback sockets (`SocketHealthProbe`) | The platform HTTP stack | A raw socket is not subject to Android's cleartext policy, has no connection pooling to confuse results, and lets every phase use the manifest's timeout. |
| Background job durability | The `jobs` table as the source of truth, with WorkManager only as a wake-up | WorkManager as the queue | WorkManager work can be deferred by Doze and App Standby and runs for about 10 minutes at most. The table keeps leases, idempotency keys and dead letters across process death. |
| Crash reconciliation | Workload rows stamped with a per-process epoch; orphans killed only after a PID and command-line match | Trusting persisted RUNNING rows | After PocketHost is killed, stale rows would otherwise claim workloads that no longer run, and a bare PID could have been reused by another process. |
