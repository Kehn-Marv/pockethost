# Lifecycle: what is guaranteed, best-effort or unavailable

Android decides when an app may run in the background, and it can stop an app at any time. This
document states which PocketHost behaviours are guaranteed, which are best-effort, and which are
unavailable, and gives the results measured on the Android emulator (Pixel 8 profile, Android 15,
API 35, x86_64). No physical phone was tested; manufacturers' own battery managers can behave
differently. Test details are in [TESTING.md](TESTING.md).

## Definitions

- **Guaranteed**: PocketHost's own code ensures it, under the stated condition. It can still fail
  through a bug; see [KNOWN_ISSUES.md](KNOWN_ISSUES.md).
- **Best-effort**: PocketHost does what Android allows, but Android, the manufacturer or the user
  can prevent it, and there is no way to promise it.
- **Unavailable**: Android does not allow it for an unrooted app, or PocketHost does not do it.

## How Hosting Mode works

Workloads run only while **Hosting Mode** is on, because only a foreground service keeps an app's
process (and therefore the child processes that run the workloads) alive and unfrozen in the
background.

- Turning Hosting Mode on starts a foreground service of type `specialUse` with a permanent
  notification that lists what is running and has a **Stop hosting** action. The type
  `specialUse` is used because `dataSync` is limited to 6 hours a day on Android 15 and later.
- While the service runs, PocketHost holds a partial wake lock so the CPU keeps running with the
  screen off. The **Keep CPU awake** setting (on by default) controls it.
- When the service starts, PocketHost starts every project marked to run, then opens LAN listeners,
  the relay tunnel and Telegram polling. When Hosting Mode is turned off, all of them stop.
- **Start on boot** (off by default) lets PocketHost resume hosting after a reboot.
- PocketHost can ask Android to exempt it from battery optimisation, only when the user taps
  **Allow** in Settings.

## Summary

| Behaviour | Class | Condition |
|---|---|---|
| At most one running instance per project | Guaranteed | |
| A crashed workload is restarted according to its restart policy, with back-off, until its retry budget is used; then it is marked failed with the reason | Guaranteed | While PocketHost's process is alive and Hosting Mode is on |
| Stopping a workload ends its whole process group (SIGTERM, then SIGKILL after 10 seconds) | Guaranteed | Processes that leave the group (for example with `setsid`) are not reached |
| Nothing runs while Hosting Mode is off | Guaranteed | |
| After PocketHost restarts, no workload is shown as running from the previous session, and any surviving process PocketHost can prove is its own is killed | Guaranteed | |
| Volume data persists across workload restarts, deploys, PocketHost restarts, reboots and app updates | Guaranteed | Not across uninstall, "Clear storage" or factory reset |
| A deploy of a running project that does not become healthy is rolled back | Guaranteed | The project must be running when it is deployed. The code is rolled back, the data is not; PocketHost offers to restore the data from the snapshot taken before the deploy |
| A failed `migrate:` command leaves the data as it was and the previous version active | Guaranteed | The snapshot before the migration needs free storage; without it the deploy is refused |
| A data import or restore interrupted by PocketHost being killed ends with all of the old data or all of the new data, never a mix | Guaranteed | Repaired at the next PocketHost start, before any workload starts. Tested with a simulated crash, not a real kill |
| Durable jobs (Telegram deliveries and replies) survive a PocketHost crash and are retried | Guaranteed | Jobs run only when PocketHost runs; see below |
| Hosting keeps running with the UI closed, the app removed from Recents, the screen off, in Doze, and under memory pressure | Best-effort | Measured on the emulator; manufacturers' battery managers may still stop it |
| Hosting resumes after a reboot | Best-effort | Start on boot must be on; on a phone with a screen lock, only after the first unlock |
| Hosting resumes after an app update | Best-effort | Hosting Mode was on before the update |
| Deferred jobs run while Hosting Mode is off | Best-effort | Through WorkManager; Android may delay them |
| Hosting continues after a force-stop, or after "Stop" in Android's active-apps list | Unavailable | Resumes when the user opens PocketHost |
| Hosting starts without a user action (other than boot or update) | Unavailable | Android refuses background starts of foreground services |
| Data survives uninstall, "Clear storage" or factory reset | Unavailable | Use encrypted backups |
| Running while the phone is off, or uptime promises of any kind | Unavailable | |

## Measured behaviour

The lifecycle script (`scripts/lifecycle.ps1`) deploys the HTTP API template as the project
`lifecycle-probe`, then applies each event and checks whether the service still answers
`GET /healthz` on 127.0.0.1. Three runs on 2026-11-27:

- **Run 1** (06:09, earlier build, with reboot): `test-results/lifecycle-run1-with-reboot.txt`.
- **Run 2** (10:14, final build, no reboot): `test-results/lifecycle-run2-no-reboot.txt`. Its HTTP
  checks right after a restart ran while the workload was still starting and failed to connect;
  the script was then changed to retry for up to a minute.
- **Run 3** (10:21, final build, with reboot): `test-results/lifecycle-run3-with-reboot.txt`. Every
  HTTP check returned 200.

| Event | What PocketHost does | Result (run 3 unless noted) | Class |
|---|---|---|---|
| Hosting requested from an adb broadcast while the app is in the background | Saves the setting and tries to start the service | Android refused to start the foreground service; nothing ran until the app was opened (runs 1 to 3) | Unavailable |
| User opens PocketHost with Hosting Mode on | Starts the service and the workload | Service running, workload answered 200 | Guaranteed once started |
| Home button, then all tasks removed from Recents | Nothing; the service keeps the process alive | Same worker PID, 200 | Best-effort |
| `am kill` (kills processes Android considers safe to kill) | Nothing | Same worker PID, 200 | Best-effort |
| Screen off and forced deep Doze for 15 seconds | Wake lock held | Same worker PID, 200 | Best-effort |
| Memory pressure signal (`send-trim-memory RUNNING_CRITICAL`) | Nothing | 200. A real low-memory kill of the hosting process was not simulated. | Best-effort |
| Workload killed with `kill -9` (a crash) | Restart policy | Restarted once (exit code 137, SIGKILL), new PID, 200 | Guaranteed |
| "Stop" in Android's active-apps list (`cmd activity stop-app`, the same action as the Task Manager button) | Android stops the app, its service and its workloads | Workers gone, service stopped. On reopen: previous session recovered, workload running, 200 | Unavailable to prevent; recovery on reopen |
| App update while hosting (`adb install -r`) | `MY_PACKAGE_REPLACED` resumes hosting | Workload restarted with a new PID, event "PocketHost was updated; Hosting Mode resumed", 200 | Best-effort |
| Force-stop | Android stops everything and delivers no broadcasts until the app is opened | Workers gone, service stopped. On reopen: recovered, 200 | Unavailable to prevent; recovery on reopen |
| Reboot with Hosting Mode and Start on boot on | `BOOT_COMPLETED` resumes hosting | Resumed. The worker started about 270 seconds of system uptime after the reboot, roughly 3 minutes after the boot screen appeared; 200. In run 1 it resumed only about 7 minutes after boot. | Best-effort |

The boot delay comes from when Android delivers `BOOT_COMPLETED` on this slow emulator, not from
PocketHost. On a phone with a PIN, pattern or password, the broadcast arrives only after the user
unlocks the phone for the first time after the reboot, and PocketHost's data is unreadable until
then (it is in credential-encrypted storage).

Not measured: reboots with Start on boot off (PocketHost logs that it did not resume), a real
low-memory kill of the hosting process (the service is `START_STICKY`, so Android may recreate it,
and PocketHost then resumes only if Hosting Mode is still on), manufacturer battery managers, and
behaviour over many hours.

## Workload supervision

These hold while PocketHost's process is alive and Hosting Mode is on:

- A workload's state is one of `CREATED`, `PREPARING`, `STARTING`, `RUNNING`, `DEGRADED`, `PAUSED`,
  `STOPPING`, `STOPPED`, `FAILED` and `RETRY_WAIT` ([ARCHITECTURE.md](ARCHITECTURE.md) has the
  transitions).
- With a health check, a workload is `RUNNING` after its first passing check and `DEGRADED` after
  the configured number of consecutive failures; it returns to `RUNNING` when checks pass again.
  Without a health check, a process that stays alive for 1.5 seconds is `RUNNING`.
- The restart policy (`never`, `on-failure`, `always`) decides what happens when the process
  exits. Back-off grows exponentially from `backoffBaseSeconds` to `backoffMaxSeconds`. After
  `maxRetries` restarts without a stable period, the workload is `FAILED`.
- Admission control refuses a start when the active resource profile's limits on concurrent
  workloads, free memory, battery level or temperature are exceeded, and says which limit.
  Running workloads are not stopped when conditions get worse; see
  [KNOWN_ISSUES.md](KNOWN_ISSUES.md).
- Pause sends SIGSTOP to the workload's process group and keeps its memory and sockets; resume
  sends SIGCONT.

If PocketHost's own process dies, Android kills the workloads with it: they belong to the app's
control group (cgroup), which Android kills as a whole. The force-stop and stop-app steps above
confirmed that no worker process survived.

After PocketHost restarts, the reason shown for the end of the previous session comes from
Android's `ApplicationExitInfo`. After a reboot that record can be out of date: in run 3 it named a
stop from 10:18 although the session had ended with the reboot at about 10:29 (see
[KNOWN_ISSUES.md](KNOWN_ISSUES.md)).

## Data changes

Importing data, restoring a snapshot, and undoing an import replace a volume's contents while the
project may be running. PocketHost then:

1. holds the project so that Hosting Mode, a boot or the user cannot start it meanwhile;
2. stops the workload if it is running (a paused process would keep its old database handles);
3. takes a snapshot of the current data, so the change can be undone;
4. switches the data in with an intent file and two renames;
5. starts the workload again if it was running, and reports whether it became healthy.

If PocketHost is killed during step 4, the next start finishes or undoes the switch before any
workload starts and logs a `data_recovered` event. Only one of these operations, or a deploy, runs
for a project at a time; a second one is refused with a message instead of waiting.

A deploy with `migrate:` stops a running project, takes a snapshot, runs the command with the new
code, and only then activates the new version and starts it. The project is down while the
command runs (at most 15 minutes). A deploy without `migrate:` of a running project takes a
snapshot first, during which the workload is paused, not stopped.

## Jobs and Telegram outside Hosting Mode

- Durable jobs run immediately while Hosting Mode is on. When it is off, the earliest pending job
  is handed to WorkManager, which runs under Android's normal background rules: Doze and App
  Standby can delay it, and one run lasts at most about 10 minutes.
- Telegram is polled only while Hosting Mode is on. While it is off, Telegram keeps undelivered
  updates on its servers; the Bot API documentation says they are kept for at most 24 hours, so
  messages sent to a bot while hosting is off for longer can be lost.

## Network and connection states

PocketHost reports the network as Android sees it and never claims more:

| State requested | How PocketHost shows it |
|---|---|
| Online | Home: "Online · wifi" (or cellular, ethernet, vpn). Shown only when Android has validated internet access on the default network. |
| Offline | Home: "Offline · services still reachable on this device". Also "Sign-in required (captive portal)" and "Connected, no internet" when a network exists but internet access is not validated. |
| Connecting | Relay: "Connecting to the relay…". Telegram: "Connecting…". |
| Reconnecting | Relay: "Reconnecting to the relay: <reason>". Telegram, on each bot's row: "Reconnecting (<n> failures): <reason>", or "Waiting for the network" while offline. Both reconnect at once when the default network changes. |
| Relay connected | Settings: "Connected", then "Connected and verified" once a request sent to the public URL came back through the tunnel. Project: "Reachable from the internet (verified end to end)". |
| Local only | Project Sharing set to "This device": "Listening on loopback only." |
| Remote access unavailable | Public sharing without a relay: "Set up a relay in Settings to share services publicly". Rejected device token: "Relay rejected the device token". LAN sharing without Wi-Fi or a VPN: "Not connected to Wi-Fi or a VPN". |

Loopback services keep working without any network. LAN listeners move to the new address when
the Wi-Fi or VPN address changes.
