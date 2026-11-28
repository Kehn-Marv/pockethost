<#
.SYNOPSIS
  Captures an emulator/device screenshot to screenshots/<Name>.png.
.EXAMPLE
  powershell -File scripts/shot.ps1 -Name 02-projects
#>
param([Parameter(Mandatory = $true)][string]$Name)
$adb = if ($env:ADB) { $env:ADB } else { "adb" }
$root = Split-Path -Parent $PSScriptRoot
New-Item -ItemType Directory -Force (Join-Path $root "screenshots") | Out-Null
$out = Join-Path $root "screenshots\$Name.png"
cmd /c "`"$adb`" shell screencap -p /data/local/tmp/ph-shot.png" | Out-Null
cmd /c "`"$adb`" pull /data/local/tmp/ph-shot.png `"$out`"" | Out-Null
Write-Output $out
