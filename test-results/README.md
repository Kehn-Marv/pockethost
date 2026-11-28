# Recorded test outputs

Raw outputs from the test sessions on 2026-11-27 and 2026-11-28, on the Android emulator (AVD
"Pixel_8", Android 15, API 35, x86_64). [docs/TESTING.md](../docs/TESTING.md) explains what each run
covered and how failures were handled. JVM test reports are produced by Gradle under
`core/build/test-results/` and `relay/build/test-results/` and are not copied here.

| Path | Contents |
|---|---|
| `device-run1-uiflow-failure.png` | Screen at the moment `UiFlowTest` failed in the first device run (Compose idling timeout with the "New project" sheet open). The raw output of that run was overwritten by run 2 and is not kept. |
| `device-run2/` | Second device run on the 2026-11-27 build: `summary.txt` and the `am instrument` output of each class. `PythonExecTest` and `SecurityAndStorageTest` did not start in this run ("failed to attach"). |
| `device-run2-rerun/` | Those two classes run again without reinstalling, in one `am instrument` call: 9 tests, all passed. The summary line names only the second class because of how the script then labelled a comma-separated class list (fixed since). |
| `device-run3/` | Final build of 2026-11-28 (with data import): all six classes, 37 tests, all passed. |
| `device-run4/` | The same build and APKs, run again straight after run 3: 37 tests, all passed. |
| `lifecycle-run1-with-reboot.txt` | Lifecycle script, earlier build, including a reboot. |
| `lifecycle-run2-no-reboot.txt` | Lifecycle script, 2026-11-27 build, without reboot. Some HTTP checks ran before the restarted workload was listening. |
| `lifecycle-run3-with-reboot.txt` | Lifecycle script, 2026-11-27 build, including stop-app, an app update, force-stop and a reboot. All HTTP checks returned 200. The lifecycle script was not run on the 2026-11-28 build. |

The UI test's screenshots from the passing run are in `../screenshots/ui/`. Screenshots of the
manual check of the data screens are `../screenshots/data-*.png`.
