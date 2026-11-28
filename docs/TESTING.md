# Testing

This document lists every test that was run for PocketHost 0.1.0, the results, the failures seen
along the way, and what was not tested. A test is reported as passing only if it was executed and
passed. Raw outputs of the device runs are in `test-results/`.

## Summary

The final build is from 2026-11-28 and includes data import. Its device suite ran twice in a row
(`test-results/device-run3/` and `device-run4/`) with the same result.

| Suite | Where it ran | Tests | Result (final build, 2026-11-28) |
|---|---|---|---|
| `:core:test` (24 classes) | JVM on the build host | 216 | 216 passed |
| `:relay:test` (2 classes) | JVM on the build host, over loopback | 12 | 12 passed |
| `PythonExecTest` | Android emulator | 4 | 4 passed |
| `SecurityAndStorageTest` | Android emulator | 5 | 5 passed (one failure in an earlier run that day, see "Failures") |
| `EndToEndTest` | Android emulator | 9 | 9 passed |
| `SubsystemsDeviceTest` | Android emulator | 5 | 5 passed |
| `DataImportDeviceTest` | Android emulator | 13 | 13 passed |
| `UiFlowTest` | Android emulator | 1 | 1 passed (failed once on 2026-11-27, see "Failures") |
| Data screens, by hand | Android emulator | 1 pass | Import from the real file picker, review, import into a running app, undo (see "Data screens") |
| Lifecycle script (`scripts/lifecycle.ps1`) | Android emulator | 13 steps | Run 3 on the 2026-11-27 build: every step behaved as expected and every HTTP check returned 200. Not run again on the 2026-11-28 build. |

`HealthProbeTest` and `TelegramConnectorTest` gained tests on 2026-11-28 in work separate from
data import (changes to the health probe, and multi-bot Telegram support); they are counted above.

## Environment

- Build host: Windows 11, Intel Core i5-1235U, 7.7 GB RAM, JDK 21 (Temurin 21.0.10), Gradle 9.9.2,
  AGP 9.5.3, Kotlin 2.4.21.
- Device: Android Emulator, AVD "Pixel_8", Android 15 (API 35), x86_64, Google Play system image,
  2 GB RAM, 2 cores, no window, SwiftShader graphics. The emulator's network reported a cellular
  connection that was slow and unreliable.
- App: debug build of 0.1.0 with both ABIs staged (APK 95.9 MB on 2026-11-28, 95.2 MB the day
  before). Only the x86_64 interpreter could run on this emulator.
- No physical phone was available.

## JVM tests

Run with `./gradlew :core:test :relay:test`. They use fakes for time, processes and networks, and
real sockets on loopback for the gateway, tunnel and relay.

| Class | Tests | What it covers |
|---|---|---|
| `WorkloadStateMachineTest` | 12 | Every legal and illegal workload state transition. |
| `RestartControllerTest` | 6 | Restart decisions, back-off, retry budget, refill after stable running. |
| `WorkloadControllerTest` | 15 | Start, stop, crash restart, crash loop, health degradation and recovery, memory and run-time limits, pause and resume, duplicate start, and the start-state race described below. |
| `HealthProbeTest` | 8 | HTTP and TCP probes against real sockets, including reading a response body to the end; log level classification and truncation. |
| `ManifestParserTest` | 18 | Parsing, strict unknown-key rejection, every validation error and warning, including `migrate`. |
| `ArchiveExtractorTest` | 11 | ZIP and tar extraction into staging: GNU, pax and plain ustar archives written by Python's `tarfile`; links and pipes skipped; `..` and absolute paths rejecting the whole archive; size and entry limits; truncated archives; unwrapping a lone folder named like the volume; single files under a safe name. |
| `DirectorySwapTest` | 8 | The crash-safe data switch: a simulated crash after each step recovers to all old or all new data, both copies are kept when it cannot tell, an intent file pointing outside the project is ignored, abandoned staging is deleted, and the merge helper. |
| `EnvFileTest` | 8 | `.env` parsing (quotes, multi-line values, `export`, comments, Windows line endings, byte order mark), blocked and off-by-default names, secret suggestions, literal `${...}`, binary input refused. |
| `SqliteFilesTest` | 1 | Databases found by their header, `-wal` and `-journal` files noticed, `-shm` files removed. |
| `LogModelTest` | 6 | Log ring buffer and classification. |
| `CryptoTest` | 11 | AES-GCM, key wrapping, PBKDF2, streaming encryption, secret redaction. |
| `BackupFormatTest` | 7 | Backup encryption, tamper detection, wrong passphrase, secrets opt-in. |
| `GatewayTest` | 16 | Token schemes, stripping, rate limit, lockout, smuggling defence, 502 and 503, header limits, forged forwarding headers, token replacement on a running listener, a client pausing longer than the header timeout, pipelined requests. |
| `TunnelMuxTest` | 6 | Frame codec, stream multiplexing, flow-control windows, resets. |
| `TelegramConnectorTest` | 11 | Offset handling, persist-then-acknowledge, duplicates, 401, 409, 429 with `retry_after`, reconnect on network change, and per-bot delivery tags and idempotency keys (fake API). |
| `JobEngineTest` | 11 | Durable jobs: leases, retries, idempotency keys, dead letters, crash recovery. |
| `JobProcessorLogicTest` | 13 | Retry and failure classification for job outcomes. |
| `RetryPolicyTest` | 6 | Back-off with jitter and `Retry-After`. |
| `CircuitBreakerTest` | 4 | Circuit breaker states (the class is not used by the app yet). |
| `FailureCategoryTest` | 4 | Error classification. |
| `AdmissionControlTest` | 8 | Resource profile limits: workload count, memory, battery, temperature. |
| `ResumableDownloadPlanTest` | 9 | Range and If-Range decisions for resumed downloads. |
| `ResumableDownloaderTest` | 9 | Interrupted and resumed downloads against a local server, checksum verification, atomic rename; the strict client used by data imports refuses a redirect that changes scheme (without requesting the target) and follows one that keeps it, and with redirects off refuses all. |
| `GitSourceTest` | 8 | Repository URL parsing and archive URLs for GitHub, GitLab, Gitea and Bitbucket (no network). |
| `RelayIntegrationTest` | 10 | Public client to relay to OkHttp tunnel client to gateway to workload and back: authentication on the phone, end-to-end URL verification, 1.5 MB and 900 KB bodies under flow control, offline device (502) and unknown route (404), bad device token, reconnect after a relay restart, 12 concurrent requests, host-name routing to a service root with `--` in its name, trusted-proxy address selection, and the HELLO timeout. |
| `RelayCliTest` | 2 | Command-line option and devices-file validation. |

## Device tests

Instrumented tests in `app/src/androidTest`. They run inside the real app on the emulator, with
real Python processes, the encrypted database and the real filesystem layout. Run them with
`scripts/device-tests.ps1`, or with `am instrument` as shown in [BUILDING.md](BUILDING.md).

`PythonExecTest`:

- `prints_and_reports_version`: the interpreter starts as a child process, prints, and reports a
  3.14 version.
- `loads_native_extension_modules`: `ssl`, `sqlite3`, `hashlib`, `json`, `zlib`, `lzma` and
  `ctypes` import, and OpenSSL and SQLite report their versions.
- `can_write_and_read_project_files`: file I/O in a project directory.
- `serves_a_local_http_request`: a Python HTTP server answers a request on loopback.

`SecurityAndStorageTest`:

- `keystore_wraps_and_unwraps`, `security_manager_reports_status_and_persists_keys`: Keystore key
  wrapping and key persistence.
- `database_file_is_encrypted_on_disk`: the database file has no SQLite header and no plaintext.
- `wrong_key_cannot_open_database`.
- `secrets_round_trip_and_are_slot_bound`: a secret encrypted for one project and name cannot be
  decrypted as another.

`EndToEndTest`:

- `http_api_deploys_serves_and_persists_across_restart`: deploy the HTTP API template, serve
  requests, stop, start, and keep the visit counter in the volume; the deployment passes its
  checksum verification.
- `duplicate_start_is_prevented`.
- `crashing_workload_is_restarted_by_policy`: exit code 3, restarted once, then runs.
- `secrets_are_injected_but_never_logged`: the secret reaches the process; it is absent from live
  logs, stored logs and events, and a redaction marker appears instead.
- `guard_blocks_access_to_other_projects_and_app_secrets`: the filesystem guard blocks reading
  another project's file, listing PocketHost's key directory, reading its database, writing into
  the shared standard library, appending to the guard file, reading the parent process's
  `/proc/<pid>/environ`, and creating a SQLite database in another project; reading the standard
  library, reading the process's own environment and writing its own volume still work.
- `pause_freezes_and_resume_continues_a_real_process`: SIGSTOP puts the process in state `T` in
  `/proc`, SIGCONT resumes it, and it serves requests again.
- `failed_deploy_rolls_back_automatically`: a deploy that never becomes healthy is marked failed,
  the previous version is active and running again, and a restore offer for the data snapshot
  taken before the deploy is recorded.
- `dependencies_install_with_pip_and_are_importable`: pip from the bundled wheel installs a local
  wheel named in `requirements.txt` (with `--no-index`, so no internet) into the deployment's
  dependency directory under the filesystem guard, and the workload imports it from there.
- `stopping_a_workload_also_stops_the_processes_it_started`: a workload starts a child Python
  process; stopping the workload ends the child too.

`SubsystemsDeviceTest`:

- `lan_gateway_serves_tls_with_a_keystore_key_and_enforces_the_token`: the gateway serves HTTPS
  with the Keystore certificate (checked by fingerprint), refuses requests without the token and
  forwards requests with it.
- `encrypted_backup_round_trips_files_env_and_opt_in_secrets`: export and restore into a new
  project, with and without secrets.
- `data_snapshot_restores_previous_contents_and_keeps_a_safety_copy`.
- `durable_jobs_on_the_encrypted_database_dedupe_retry_and_recover`.
- `telegram_template_bot_handles_an_update_and_returns_a_reply`: the Telegram template workload
  receives an update over loopback and returns a `sendMessage` reply. No request goes to Telegram.

`DataImportDeviceTest` drives `DataImporter`, `ProjectManager` and `Operations` directly, with
real files, the embedded Python and running workloads. It does not use the file or folder
pickers or the import screens.

- `replace_checks_sqlite_switches_a_running_app_and_undo_restores`: a ZIP with a SQLite database
  made by Android's SQLite is staged while the HTTP API template runs; the check passes, the live
  volume is untouched until the commit, Replace removes files that were not imported, the app is
  running again afterwards, and Undo import brings back the previous files.
- `merge_keeps_other_files_and_overwrites_matching_ones`.
- `a_damaged_database_blocks_the_import_and_leaves_data_untouched`: the commit is refused, and
  cancelling removes the staging folder.
- `imported_files_are_never_run_and_the_check_leaves_nothing_in_the_import`: an archive with
  `json.py` and `sqlite3.py` next to a database; neither file runs during the SQLite check, and
  nothing but the imported files ends up in the volume.
- `a_database_copied_while_open_is_flagged_and_its_wal_is_applied`: a database copied with its
  `-wal` and `-shm` files while open gets a warning; after the import the `-shm` file is gone and
  the rows that were only in the `-wal` file are in the database.
- `tar_gz_from_pythons_tarfile_imports_and_links_are_skipped_or_rejected`: archives written on the
  device by Python's `tarfile`; a symbolic link is skipped, an entry named `../evil.txt` rejects
  the archive and nothing is written outside the volume.
- `url_download_is_checked_against_its_sha256`: a download from a local HTTP server on 127.0.0.1
  is refused with a wrong SHA-256 and accepted with the right one.
- `url_import_does_not_follow_a_redirect_away_from_the_device`: a local server that answers with
  a redirect to `http://example.com` gets the import refused, and the volume stays empty.
- `a_project_zip_with_a_data_folder_puts_it_in_the_volume`: the `data/` folder of an imported
  project goes into the `data` volume instead of the source, and the deployment sees it.
- `env_file_import_classifies_and_never_keeps_both_kinds`: `PORT` is blocked, a token and a
  database URL with a password become secrets, a plain variable with the same name as a new
  secret is removed, and the token's value does not appear in events.
- `export_writes_a_plain_zip_of_the_volume`.
- `migrate_runs_before_the_new_version_and_a_failure_restores_the_data`: with a running app, a
  `migrate:` script changes the data before v2 starts; a failing script in v3 has its change
  undone, v2 stays active, and the app runs again.
- `an_interrupted_switch_is_repaired_at_startup`: a switch stopped after the old data was moved
  aside (simulated by throwing an `Error` in the process) is finished by the startup repair.

`UiFlowTest`:

- `create_deploy_host_and_inspect_a_service_through_the_ui`: through the Compose UI, create an
  HTTP API project, deploy it, start it (accepting the Hosting Mode prompt), wait for Running, open
  Logs and Config, then visit Home, Storage, Activity, Settings and Diagnostics (which runs the
  interpreter self-test). It saves 12 screenshots (`screenshots/ui/01-home.png` to
  `12-diagnostics.png`).

## Lifecycle checks

`scripts/lifecycle.ps1` drives the debug-only `DebugCommandReceiver` over adb while the app runs
normally (instrumentation would end the app process when a test finishes, which defeats these
checks). It records what happened to a hosted HTTP service after each event. Three runs:

| Run | Build | Steps | Outcome | Raw output |
|---|---|---|---|---|
| 1 (06:09) | Earlier build of the same day | 10, including reboot | All steps as expected. After the reboot, hosting resumed about 7 minutes after boot, after the script's 2-minute window had closed; a later status check showed the workload running. | `test-results/lifecycle-run1-with-reboot.txt` |
| 2 (10:14) | Final | 12, no reboot | Service, restarts and recovery as expected. 5 of 9 HTTP checks returned 200; the 4 that failed (steps 2, 9, 10 and 12) ran right after a (re)start, while the workload was still starting, and could not connect. The script then got an HTTP check that retries for up to a minute. | `test-results/lifecycle-run2-no-reboot.txt` |
| 3 (10:21) | Final | 13, including reboot | All steps as expected; all 10 HTTP checks returned 200 (one needed a second attempt, after the reboot). | `test-results/lifecycle-run3-with-reboot.txt` |

The steps are: start requested from the background (refused by Android, as expected); open the
app; Home and clear Recents; `am kill`; screen off and forced Doze; memory-trim signal; `kill -9`
of the workload; stop from the active-apps control (`cmd activity stop-app`); reopen; app update
with `adb install -r`; force-stop; reopen; reboot. [LIFECYCLE.md](LIFECYCLE.md) explains each
result.

## Data screens

The import screens have no automated UI test. On 2026-11-28 they were checked once by hand on the
emulator, with adb taps and screenshots (`screenshots/data-01-card.png` to
`data-09-review-fixed-label.png`), using the HTTP API template while it was running:

1. The Data card, the "Moving an app?" guide and the import source dialog rendered. The guide's
   "Full guide" link was hidden, as expected for a build without `pockethost.docsUrl`.
2. A ZIP pushed to the emulator's Downloads folder (a SQLite database made by Python on the build
   host, plus a text file) was picked in Android's file picker. The review dialog showed 2 files
   and "app.db: integrity check passed".
3. Import with Replace showed its progress steps, restarted the app, and the Data card then showed
   "Last import" with "Undo import" and the snapshot taken before the import.
4. Undo import, after its confirmation, emptied the volume again and kept a safety snapshot.

This found one bug: the review dialog named the source by the picker's document ID
(`msf:1000000035`) instead of the file name. It was fixed, and a second pass showed
`existing-data.zip`. The folder picker, URL import, export and `.env` import were not tried
through the screens. The final build changed two things after this pass (the wording of the last
point in the guide, and how URL downloads follow redirects); neither was checked again by hand.

## Failures and how they were handled

These happened on 2026-11-28 and are reported as they occurred:

1. **The data-import suite did not start (environment).** On a freshly cold-booted emulator,
   `DataImportDeviceTest` failed twice before running any test: Android logged that the app
   process "failed to complete startup" and killed it as a background ANR. After the emulator
   had settled and both APKs were compiled ahead of time with `cmd package compile -m speed -f`,
   it started normally, and every later run did too.
2. **Test code bug.** JUnit refused the new class because its `@After` method returned a value
   ("Method cleanup() should be void"). Fixed in the test.
3. **Imported files could run as Python code (real bug, fixed).** Found by reading the code, not
   by a test: the SQLite check ran Python with the import's staging folder as its working
   directory, so a file named like a standard module in the import (for example `json.py`) would
   have run, without the filesystem guard. Each database import also left an empty `.tmp` folder
   in the volume. A check with Python 3.13 on the build host confirmed that `python -c` imports
   `json.py` from the working directory and that `-P` prevents it. The check now runs in an empty
   scratch folder with `-P`. `imported_files_are_never_run_and_the_check_leaves_nothing_in_the_import`
   covers it; it was written after the fix and was not run against the old code.
4. **Wrong file name in the review dialog (real bug, fixed).** Found by the manual pass above.
5. **`SecurityAndStorageTest` failed once (test design bug, fixed).** In one full run,
   `secrets_round_trip_and_are_slot_bound` failed with "file is not a database". Three tests in
   this class deleted and recreated PocketHost's own database file while the app, running in the
   same process, had it open. The most likely explanation is that the app reopened the file with
   its own key between the test's delete and its open; this was not proven. Those tests also wiped
   the app's projects on every run. They now use their own database file (`security-test.db`),
   and the class passed in every full run after that change.
6. **URL import followed redirects to plain http (real bug, fixed).** Found by an independent
   review of the code against the docs, not by a test: the downloader's HTTP client followed a
   redirect from https to http, so "https only" held only for the URL the user typed. Data
   imports now use a client that follows redirects only within the same scheme, and none for
   loopback http. Covered by three new `ResumableDownloaderTest` cases and
   `url_import_does_not_follow_a_redirect_away_from_the_device`.
7. **Relay tests failed on Linux (real bug, fixed).** The first GitHub Actions run (Ubuntu) failed
   in `:relay:test`, although every test passed on Windows. `Relay.close()` returned while the
   accept thread still held the port: on Linux, closing a server socket that another thread is
   blocked on only marks it closed until that thread wakes, so restarting a relay on the same
   port failed with "Address already in use". A standalone check showed 231 of 300 immediate
   rebinds failing on Linux and none on Windows. `close()` now waits for the accept thread. All
   228 JVM tests then passed on Linux (Ubuntu under WSL 2, JDK 21.0.13).

These happened during the final test session on 2026-11-27 and are reported as they occurred.

1. **Process-group test hung (real bug, fixed).** The first run of
   `stopping_a_workload_also_stops_the_processes_it_started` did not finish. The child process the
   workload started with `sys.executable` was itself the PocketHost launcher, which made itself a
   new process-group leader, so the stop signal for the workload's group missed it. The supervisor
   then waited without a limit for the output pipes that the surviving child kept open. The child
   was killed by hand to let the run continue; that run is not counted as a pass. Fix: the
   launcher creates a process group only when the supervisor asks for it through an environment
   variable that it removes before Python starts, and the supervisor waits at most 3 seconds for
   output after the process exits. The test then passed on its own in the next run.
2. **UI test idling timeout (intermittent).** In the first run, `UiFlowTest` failed with
   `IdlingResourceTimeoutException: Wait for [Compose-Espresso link] to become idle timed out`
   while the "New project" sheet was open. The emulator was low on memory at the time (the system
   log shows the low-memory killer stopping other apps). No UI code changed before the next run,
   where the test passed. It is treated as an intermittent failure on this emulator, not as fixed.
3. **Two test classes did not start.** In the second run, `PythonExecTest` and
   `SecurityAndStorageTest` failed before running any test with "Process ... failed to attach":
   the app process did not start in time right after the APKs were installed, while the emulator
   was short of memory. Both were run again without reinstalling and all 9 tests passed.

Bugs found earlier by these tests and fixed during development include: SQLCipher query arguments
not being spread (varargs), pause silently killing the process when the PID was unknown, cleartext
HTTP to loopback being blocked, rate limiting keyed by address and port instead of address,
forwarding headers being stripped on tunnel streams, a Telegram network-change race, a start race
when turning on Hosting Mode from the start prompt, symlink-following deletes, and an IPv6
loopback bind in a test.

Code review on the same day found further problems that are now covered by new tests: a deploy
could see the previous run's STOPPED state and roll back a healthy version
(`WorkloadControllerTest`), rotating an access token did not revoke the old token on open
listeners (`GatewayTest`), quiet LAN clients were cut off after 10 seconds (`GatewayTest`), the
shared runtime and the guard file were writable by workloads, other processes' environments and
SQLite files were reachable (`EndToEndTest` guard test), relay host routing hid service root pages
and could be confused by `--` in names, a client could choose its address behind a trusted proxy,
and tunnels that never sent HELLO were kept open (`RelayIntegrationTest`), and the manifest
validator accepted several unsafe values (`ManifestParserTest`). Problems found by review that are
not fixed are listed in [KNOWN_ISSUES.md](KNOWN_ISSUES.md).

## Not tested

These were not executed, so nothing in the documentation should be read as a claim that they
work:

- **Physical phones**, including any arm64-v8a device. The arm64 interpreter is packaged and its
  libraries are 16 KB aligned, but it never ran.
- **Android versions other than 15 (API 35).** The app declares support for Android 10 and later.
- **Real internet services:** pip installing from PyPI (only an offline install from a local wheel
  was tested), the Telegram Bot API (only a local stand-in), Git archive downloads from real hosts,
  and the relay on a public server with a CA-issued certificate. The tunnel was never run from the
  emulator to a relay.
- **LAN access from a second device**, and gateway addresses on VPN interfaces (Tailscale,
  WireGuard).
- **Network changes on the device**: toggling Wi-Fi or mobile data, airplane mode, captive portals.
  The reconnect logic for Telegram and the tunnel is covered only by JVM tests with fake networks.
- **Interrupted uploads**: PocketHost has no upload feature (imports read files the user picks on
  the phone). Interrupted and resumed downloads are covered by JVM tests against a local server.
- **Manufacturer battery managers** (for example on Samsung, Xiaomi or Huawei phones).
- **Thermal throttling and low battery** on a device. The admission logic is covered by JVM tests.
- **Long-running operation** over hours or days, and battery use.
- **Release builds and R8 minification.** A release APK was built and signed once with a
  throwaway key, but never installed or run. R8 was never enabled.
- **Most of the GitHub Actions workflow** (`.github/workflows/build.yml`). Its first run staged
  the runtime and ran the JVM tests, which failed on Linux (failure 7 above). The debug APK build
  and the signed release job had not run on GitHub when this was recorded.
- **Restoring a backup on a different device** (a round trip on one device was tested).
- **Load and abuse testing** of the gateway and the relay beyond the unit tests.
- **Accessibility, tablets, landscape layouts and languages other than English.**
- **Parts of data import:** the folder picker; URL import from a real https server (only a plain
  HTTP server on 127.0.0.1, which only loopback may use); export, `.env` import and the restore
  offer through the screens; large imports (the largest test import was a few kilobytes); an
  import that runs out of storage; a real process kill during a data switch (only simulated);
  `migrate:` with a real framework such as Django or Alembic (only a small script); and real
  application data from another server. The lifecycle script was not run on the build with data
  import.
