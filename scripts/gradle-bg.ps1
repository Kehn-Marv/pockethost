<#
.SYNOPSIS
  Runs Gradle tasks and records the result to build-<Name>.log / build-<Name>.done.

.DESCRIPTION
  Developer convenience for long builds: start it in the background, then poll for the .done
  marker. The marker contains "DONE exit=<code>".

.EXAMPLE
  powershell -File scripts/gradle-bg.ps1 -Name app -Tasks ":app:assembleDebug"
#>
param(
    [Parameter(Mandatory = $true)][string]$Name,
    [Parameter(Mandatory = $true)][string]$Tasks
)

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root
$log = Join-Path $root "build-$Name.log"
$done = Join-Path $root "build-$Name.done"
Remove-Item $log, $done -ErrorAction SilentlyContinue

if (-not $env:JAVA_HOME) {
    $env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21.0.10.7-hotspot"
}

cmd /c ".\gradlew.bat $Tasks --console=plain > `"$log`" 2>&1"
"DONE exit=$LASTEXITCODE" | Out-File -FilePath $done -Encoding utf8
