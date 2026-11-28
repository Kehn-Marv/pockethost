<#
.SYNOPSIS
  Installs the debug and instrumentation APKs and runs every instrumented test class on the
  connected emulator or device, one class at a time.

.DESCRIPTION
  AGP's connectedDebugAndroidTest failed with "Unknown API Level" against the API 35 emulator used
  during development, so this script drives `am instrument` directly. Each class's raw output goes
  to device-results/<Class>.txt and a one-line summary per class to device-results/summary.txt.
  UiFlowTest screenshots are pulled to screenshots/ui/.

.EXAMPLE
  powershell -File scripts/device-tests.ps1
  powershell -File scripts/device-tests.ps1 -Classes dev.pockethost.EndToEndTest
#>
param(
    [string]$Adb = $(if ($env:ADB) { $env:ADB } else { "adb" }),
    [string[]]$Classes = @(
        "dev.pockethost.runtime.PythonExecTest",
        "dev.pockethost.security.SecurityAndStorageTest",
        "dev.pockethost.EndToEndTest",
        "dev.pockethost.SubsystemsDeviceTest",
        "dev.pockethost.DataImportDeviceTest",
        "dev.pockethost.UiFlowTest"
    ),
    [switch]$SkipInstall
)

$root = Split-Path -Parent $PSScriptRoot
# `powershell -File` passes "A,B" as one string; split it so each class gets its own summary line.
$Classes = @($Classes | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ })
$results = Join-Path $root "device-results"
New-Item -ItemType Directory -Force $results | Out-Null
$summary = Join-Path $results "summary.txt"
"PocketHost device tests $(Get-Date -Format s)" | Out-File $summary -Encoding utf8

function Adb([string]$cmdline) { & cmd.exe /c "`"$Adb`" $cmdline 2>&1" }

$device = (Adb "shell getprop ro.product.model") -join " "
$api = (Adb "shell getprop ro.build.version.sdk") -join " "
$abi = (Adb "shell getprop ro.product.cpu.abi") -join " "
"device: $device, API $api, $abi" | Out-File $summary -Append -Encoding utf8

if (-not $SkipInstall) {
    $app = Join-Path $root "app\build\outputs\apk\debug\app-debug.apk"
    $test = Join-Path $root "app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk"
    foreach ($apk in @($app, $test)) {
        $r = Adb "install -r -t `"$apk`""
        "install $(Split-Path -Leaf $apk): $($r -join ' ')" | Out-File $summary -Append -Encoding utf8
    }
}

foreach ($class in $Classes) {
    $short = $class.Substring($class.LastIndexOf('.') + 1)
    $out = Join-Path $results "$short.txt"
    $started = Get-Date
    $raw = Adb "shell am instrument -w -r -e class $class dev.pockethost.test/androidx.test.runner.AndroidJUnitRunner"
    $raw | Out-File $out -Encoding utf8
    $secs = [math]::Round(((Get-Date) - $started).TotalSeconds)
    $ok = $raw | Select-String -Pattern '^OK \((\d+) tests?\)' | Select-Object -Last 1
    $fail = $raw | Select-String -Pattern '^Tests run: (\d+),\s+Failures: (\d+)' | Select-Object -Last 1
    $line = if ($ok) { "$short $($ok.Line) in ${secs}s" } elseif ($fail) { "$short FAILED $($fail.Line) in ${secs}s" } else { "$short NO RESULT (see $short.txt) in ${secs}s" }
    Write-Output $line
    $line | Out-File $summary -Append -Encoding utf8
}

if ($Classes -contains "dev.pockethost.UiFlowTest") {
    $shots = Join-Path $root "screenshots\ui"
    New-Item -ItemType Directory -Force $shots | Out-Null
    Adb "pull /sdcard/Android/data/dev.pockethost/files/screenshots/. `"$shots`"" | Out-Null
}
