# Known issues and limitations

This list covers problems that are known and not fixed in PocketHost 0.1.0, and features a reader
might expect that do not exist. Platform limits that no app can avoid (for example, no Docker
without root) are explained in [FEASIBILITY.md](FEASIBILITY.md) and [LIFECYCLE.md](LIFECYCLE.md).
Security-relevant limits are analysed in [THREAT_MODEL.md](THREAT_MODEL.md).

PocketHost is not bug-free. Many of the items below were found by code review and have not been
observed in a test run; they are listed so nobody relies on the behaviour.

## Behaviour

| Area | Issue | Effect |
|---|---|---|
| Storage | `Store.updateProject` writes every column from a copy read earlier. Two concurrent changes to the same project (for example a start setting "should be running" while the user changes the sharing level) can lose one of them. | A setting can silently revert. The window is short; not observed in tests. |
| Deploys | Deploying a project that is not running activates the new version without a health check, because nothing is started. | A broken version is only noticed at the next start. |
| Deploys | A deploy of a running project without `migrate:` pauses the workload while its volumes are copied for the pre-deploy snapshot. Exporting a running project's volume pauses it for the whole export too. | Requests wait during the copy; a large volume makes the pause long. |
| Deploys | When a `migrate:` command succeeds but the new version then fails its health check, the code is rolled back and the data is not. | The previous version runs against migrated data until the user taps "Restore data" on the Overview tab. |
| Data | PocketHost keeps only the newest 3 snapshots it takes on its own (before imports, restores, migrations and deploys of a running project). | After three more such operations, "Undo import" or the restore offer disappears because its snapshot was deleted. Snapshots the user takes are kept until deleted. |
| Data | Merge works per file: a file present in both places is replaced by the imported one. Folders are combined, but the contents of files and databases are never merged. | Merging two copies of a database keeps only the imported copy. |
| Data | A SQLite database copied while its app had it open, without its `-wal` file, lacks the latest writes, and nothing can detect that. Only a `-wal` or `-journal` file that came with the database is reported. | Recent changes can be missing. [MIGRATING.md](MIGRATING.md) explains how to copy a database safely. |
| Data | Databases are recognised by the SQLite file header, so encrypted databases (for example SQLCipher) are imported as ordinary files without a check. | A damaged encrypted database is not reported. |
| Data | If an interrupted switch leaves old data, new data and a non-empty volume, PocketHost keeps all of them and records a `data_recovered` event at every start. There is no screen to choose between them. | The extra copies use storage until the project is deleted. Not observed; it needs a crash at a precise moment plus a change to the volume before the next start. |
| Resources | The memory limit (`resources.memoryMb`) samples the resident memory of the workload's main process only. Child processes are not counted. There is no CPU limit and no per-workload CPU measurement. | A workload can exceed its limit through child processes. |
| Resources | `AdmissionControl.shouldShedLoad` exists but is not called. When the phone overheats or runs short of memory, running workloads are not stopped by PocketHost; only new starts are refused. Android's own throttling and memory killer still apply. | Heavy workloads keep running on a hot phone. |
| Manifest | `resources.profile` and `runtimeVersion` are accepted but not applied; the validator warns about them. | The device-wide profile and Python 3.14.10 always apply. |
| Secrets | A secret named in the manifest's `secrets` list but never given a value is dropped without a warning. Secrets set in the UI but not listed in the manifest are injected anyway, so the list is documentation, not an allow-list. | A missing secret only shows up as an application error. |
| Snapshots | A volume snapshot pauses the workload only if it is in the RUNNING state. A DEGRADED workload is copied while it runs. | The snapshot of a degraded workload may be inconsistent. |
| Logs | Log lines are kept in memory and written to the encrypted database in batches twice a second. Lines not yet written are lost if PocketHost itself is killed. | Up to about half a second of the most recent output can be missing after a crash. |
| Recovery message | The reason shown for the end of the previous session is Android's most recent `ApplicationExitInfo` record. A reboot leaves no record of its own, and records written shortly before a reboot may not survive it, so after a reboot the message can name an older event (observed in lifecycle run 3). | The "previous session ended" text and the Diagnostics entry can be wrong after a reboot. |
| Telegram | Only long polling is implemented. Comments in `TelegramApi` and `TelegramConnector` mention webhooks, but `setWebhook` and `deleteWebhook` are never called. | Bots need PocketHost to poll; there is no webhook mode. |
| Tunnel | After the relay rejects the device token, the phone retries only when the relay URL or device token changes, or when Hosting Mode is restarted. Saving the same values again does not retry. | Fixing a token on the relay side needs a Hosting Mode restart on the phone. |
| Tunnel | An ERROR frame's message is replaced in the status by the close reason that follows it, and a protocol version mismatch makes the client retry forever instead of stopping. | Less precise error messages; harmless retries. |
| Relay | Socket writes have no timeout. A public client that stops reading holds a relay worker thread until the connection closes. Liveness pings no longer block on such a client. | Thread use under slow-reader attacks; bounded by `maxPublicConnections` (512). |
| Relay | Tunnel-level PING and PONG frames are answered but never sent; liveness uses WebSocket pings. The `X-PocketHost-Protocol` header and the HELLO `client` field are not read by the relay. | None today; documented for other implementations. |
| Gateway | Upstream is asked to close after each response. If a workload ignores `Connection: close`, further requests pipelined on the same client connection pass through without being re-checked; they come from a client that already presented a valid token. | Rate limiting and header rewriting apply to the first request on a connection only. |
| Gateway | Gateway traffic counters (`NetworkManager.trafficFor`) are collected but not shown in the UI. | No per-service traffic numbers. |
| Downloads | `ResumableDownloader.cleanup` is never called, so partial downloads in `cache/downloads` are not removed by the app. This includes interrupted data imports from a URL, which are kept so that importing the same URL again resumes. Android may clear the cache directory. | Stale partial files can use cache space. |
| UI | Two places read the database on the main thread (`vm.settings()` on the Settings screen and project-name validation while typing). | Possible jank on slow storage. |
| UI | The editor uses a deprecated Compose `BasicTextField` overload and the project sheet a deprecated `rememberModalBottomSheetState`; the build prints deprecation warnings. | None today. |

## Isolation and security limits

These are design limits of an unrooted app, explained in [THREAT_MODEL.md](THREAT_MODEL.md):

- All projects run under PocketHost's single Linux user ID. The Python filesystem guard is defence
  in depth. Native extensions, ctypes, another program started with `subprocess` or `os.system`,
  or starting the interpreter with `-S` or `-I` bypass it.
- Loopback ports (127.0.0.1) of running workloads can be reached by any app on the phone. The
  access token protects only LAN and public exposure.
- Plain environment variables are stored in the encrypted database but, unlike secrets, have no
  second encryption layer.
- There is no app lock. Anyone who can use the unlocked phone can open PocketHost and see access
  tokens (secret values cannot be displayed, only replaced).

## Code that exists but is not used

These are kept for planned work or as tested building blocks. None of them affects behaviour:
`CircuitBreaker` (unit-tested, not wired), the `MaxRetriesExceeded` workload event (giving up uses
`ProcessExitedFatal`), the `CREATED` workload state (a new controller starts in `STOPPED`),
`RestartController.reset`, `DeploymentManager.previousReady`, `JobWakeWorker.cancel`,
`SourceKind.BLANK`, `LogSource.RUNTIME` and `LogSource.NETWORK`, `LogRotation`,
`DeviceMonitor.isDeviceIdle` and `cpuTicks`, `ProjectViewModel.refreshSnapshots`,
`ExecutionBackend.isAvailable`, `RuntimeDescriptor.baseEnv`, `ManifestParser.encode` (only
called from an unused `ProjectManager.writeManifest`), `DataImporter.lastMessage`, and
`SqliteChecker.lastSqliteVersion` (recorded but not shown).

## Build and supply chain

- R8 minification is off. `app/proguard-rules.pro` is untested.
- Gradle dependency verification (`gradle/verification-metadata.xml`) is not set up. Dependency
  versions are pinned in the version catalog and repositories are restricted by group, but
  artifact checksums are not verified. The Python runtime and the Gradle distribution are
  verified by pinned SHA-256 values.
- The staged runtime includes CPython's own test extension modules (`_testcapi` and similar,
  about 1 MB). They are harmless but unnecessary.
