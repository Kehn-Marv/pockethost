<#
.SYNOPSIS
  Android lifecycle checks for PocketHost on a connected emulator/device (debug build).

.DESCRIPTION
  Drives the debug-only DebugCommandReceiver over adb and records what actually happens to the
  hosted workload when the UI closes, the app is killed in the background, the device dozes,
  memory is trimmed, the app is force-stopped and relaunched, and the device reboots.
  Output goes to the console and to lifecycle-results.txt.

.EXAMPLE
  powershell -File scripts/lifecycle.ps1            # everything including reboot
  powershell -File scripts/lifecycle.ps1 -NoReboot
#>
param(
    [string]$Adb = $(if ($env:ADB) { $env:ADB } else { "adb" }),
    [switch]$NoReboot,
    [string]$Out = "",
    [string]$Apk = ""
)

$root = Split-Path -Parent $PSScriptRoot
$out = if ($Out) { $Out } else { Join-Path $root "lifecycle-results.txt" }
"PocketHost lifecycle run $(Get-Date -Format s)" | Out-File $out -Encoding utf8

function Log($msg) { Write-Output $msg; "$msg" | Out-File $out -Append -Encoding utf8 }
function Adb([string]$cmdline) { & cmd.exe /c "`"$Adb`" $cmdline 2>&1" }
function Probe([string]$name) {
    Adb "logcat -c" | Out-Null
    Adb "shell am broadcast -n dev.pockethost/.debug.DebugCommandReceiver -a dev.pockethost.debug.CMD --es cmd $name" | Out-Null
    for ($i = 0; $i -lt 120; $i++) {
        Start-Sleep -Seconds 1
        $line = Adb "logcat -d -s PocketHost/Debug:I" | Select-String "RESULT $name" | Select-Object -Last 1
        if ($line) { return $line.Line.Substring($line.Line.IndexOf("RESULT")) }
    }
    return "RESULT $name TIMEOUT"
}
function WorkerPids() {
    (Adb "shell ps -A -o PID,NAME") | Select-String "libpocketpython" | ForEach-Object { ($_.Line.Trim() -split '\s+')[0] }
}
function ServiceUp() {
    $d = Adb "shell dumpsys activity services dev.pockethost/.service.HostingService"
    return [bool]($d | Select-String "isForeground=true")
}
# The HTTP probe right after a (re)start can run before the server listens (state STARTING);
# retry for up to ~a minute and report how many attempts it took.
function ProbeHttp() {
    for ($a = 1; $a -le 6; $a++) {
        $r = Probe "http"
        if ($r -match '-> 200') { return "$r (attempt $a)" }
        Start-Sleep -Seconds 10
    }
    return "$r (after 6 attempts)"
}
function WaitRunning([int]$seconds) {
    for ($i = 0; $i -lt $seconds; $i += 3) {
        if ((WorkerPids).Count -gt 0) { return }
        Start-Sleep -Seconds 3
    }
}

Log "== 1. Setup (from adb): create + deploy a service, Hosting Mode on, Start on boot on"
Log (Probe "setup")
Log "   (Android refuses to start a foreground service from a background broadcast; expected)"

Log "== 2. User opens PocketHost (foreground): hosting must start and run the workload"
Adb "shell am start -n dev.pockethost/.MainActivity" | Out-Null
WaitRunning 60
Log ("   foreground service: " + (ServiceUp) + "   worker pids: " + ((WorkerPids) -join ','))
Log (ProbeHttp)

Log "== 3. UI closed: HOME, then remove the task from Recents"
Adb "shell input keyevent KEYCODE_HOME" | Out-Null
Adb "shell am stack remove-all" | Out-Null
Start-Sleep -Seconds 8
Log ("   foreground service: " + (ServiceUp) + "   worker pids: " + ((WorkerPids) -join ','))
Log (ProbeHttp)

Log "== 4. Background kill (am kill: only kills processes Android considers safe to kill)"
Adb "shell am kill dev.pockethost" | Out-Null
Start-Sleep -Seconds 4
Log ("   foreground service: " + (ServiceUp) + "   worker pids: " + ((WorkerPids) -join ','))
Log (ProbeHttp)

Log "== 5. Screen off + Doze (deviceidle force-idle)"
Adb "shell input keyevent KEYCODE_SLEEP" | Out-Null
Log ("   " + ((Adb "shell dumpsys deviceidle force-idle") -join ' '))
Start-Sleep -Seconds 15
Log ("   foreground service: " + (ServiceUp) + "   worker pids: " + ((WorkerPids) -join ','))
Log (ProbeHttp)
Adb "shell dumpsys deviceidle unforce" | Out-Null
Adb "shell input keyevent KEYCODE_WAKEUP" | Out-Null

Log "== 6. Memory pressure signal (send-trim-memory RUNNING_CRITICAL)"
Log ("   " + ((Adb "shell am send-trim-memory dev.pockethost RUNNING_CRITICAL") -join ' '))
Start-Sleep -Seconds 3
Log (ProbeHttp)

Log "== 7. Kill only the workload process (simulates a crash): restart policy must recover it"
$p = WorkerPids | Select-Object -First 1
if ($p) {
    Adb "shell run-as dev.pockethost kill -9 $p" | Out-Null
    Start-Sleep -Seconds 12
    Log ("   killed pid $p; worker pids now: " + ((WorkerPids) -join ','))
    Log (Probe "status")
    Log (ProbeHttp)
}

Log "== 8. Stop from Android's active-apps control (cmd activity stop-app, what the Task Manager's Stop button does)"
$before = WorkerPids
Adb "shell cmd activity stop-app dev.pockethost" | Out-Null
Start-Sleep -Seconds 4
Log ("   worker pids before: " + ($before -join ',') + "  after: " + ((WorkerPids) -join ','))
Log ("   foreground service: " + (ServiceUp))

Log "== 9. User opens PocketHost again after stop-app"
Adb "shell am start -n dev.pockethost/.MainActivity" | Out-Null
WaitRunning 60
Log (Probe "status")
Log ("   worker pids: " + ((WorkerPids) -join ','))
Log (ProbeHttp)

Log "== 10. App update while hosting (adb install -r of the same APK sends MY_PACKAGE_REPLACED)"
$apkPath = if ($Apk) { $Apk } else { Join-Path $root "app\build\outputs\apk\debug\app-debug.apk" }
$before = WorkerPids
Log ("   " + ((Adb "install -r -t `"$apkPath`"") -join ' '))
WaitRunning 90
Log ("   worker pids before: " + ($before -join ',') + "  after: " + ((WorkerPids) -join ','))
Log ("   foreground service: " + (ServiceUp))
Log (Probe "status")
Log (ProbeHttp)

Log "== 11. Force-stop"
$before = WorkerPids
Adb "shell am force-stop dev.pockethost" | Out-Null
Start-Sleep -Seconds 4
Log ("   worker pids before: " + ($before -join ',') + "  after: " + ((WorkerPids) -join ','))
Log ("   foreground service: " + (ServiceUp))

Log "== 12. User opens PocketHost again"
Adb "shell am start -n dev.pockethost/.MainActivity" | Out-Null
WaitRunning 60
Log (Probe "status")
Log ("   worker pids: " + ((WorkerPids) -join ','))
Log (ProbeHttp)

if (-not $NoReboot) {
    Log "== 13. Reboot the device (Hosting Mode on, Start on boot on)"
    Adb "reboot" | Out-Null
    Start-Sleep -Seconds 20
    Adb "wait-for-device" | Out-Null
    for ($i = 0; $i -lt 90; $i++) {
        $b = "$(Adb 'shell getprop sys.boot_completed')".Trim()
        if ($b -eq "1") { break }
        Start-Sleep -Seconds 5
    }
    Log "   boot completed: $b"
    WaitRunning 600
    Log ("   foreground service: " + (ServiceUp) + "   worker pids: " + ((WorkerPids) -join ','))
    Log (Probe "status")
    Log (ProbeHttp)
}

Log "done; see $out"
