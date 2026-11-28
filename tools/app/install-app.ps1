# First installation of the versioned software (V0) on this PC. Run through install-app.cmd as Administrator.
#  - makes the App folder, copies the Launcher into it, unpacks V0 (checks the signature), writes launcher.properties
#  - registers the Windows task "Design to Cost App" (starts at boot, restarts itself); it does NOT start it
# The old Node task "Design to Cost Server" is not touched.
param(
  [string]$AppDir     = 'D:\Project\Software\App',
  [string]$Package    = 'D:\Project\Software\Releases\V0.dtcpkg',
  [string]$KeyDir     = 'D:\Project\Software\ReleaseKeys',
  [string]$BackendDir = 'D:\Project\Software\Database\backend\backend',
  [int]$Port          = 8080
)
$ErrorActionPreference = 'Stop'
$proj = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)      # ...\design-to-cost
$jdk = Get-ChildItem "$env:ProgramFiles\Eclipse Adoptium" -Directory -Filter 'jdk-21*' -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1
if (-not $jdk) { throw 'Java 21 was not found. Install it with: winget install EclipseAdoptium.Temurin.21.JDK' }
$java = Join-Path $jdk.FullName 'bin\java.exe'
if (-not (Test-Path $Package)) { throw "The V0 file was not found: $Package  (make it first with make-release.cmd V0 ...)" }
if (-not (Test-Path (Join-Path $KeyDir 'release-public.pem'))) { throw "The release key was not found in $KeyDir" }
$pgBin = Get-ChildItem "$env:ProgramFiles\PostgreSQL" -Directory -ErrorAction SilentlyContinue | Sort-Object { [int]($_.Name -replace '\D','0') } -Descending |
         ForEach-Object { Join-Path $_.FullName 'bin' } | Where-Object { Test-Path (Join-Path $_ 'pg_dump.exe') } | Select-Object -First 1
if (-not $pgBin) { throw 'PostgreSQL tools (pg_dump.exe) were not found under C:\Program Files\PostgreSQL' }

New-Item -ItemType Directory -Force -Path $AppDir | Out-Null
Copy-Item (Join-Path $proj 'tools\Launcher.java') (Join-Path $AppDir 'Launcher.java') -Force
Copy-Item (Join-Path $PSScriptRoot 'run-launcher.cmd') (Join-Path $AppDir 'run-launcher.cmd') -Force
Copy-Item (Join-Path $PSScriptRoot 'restore-backup.cmd') (Join-Path $AppDir 'restore-backup.cmd') -Force

& $java (Join-Path $proj 'tools\ReleaseTool.java') unpack $Package (Join-Path $KeyDir 'release-public.pem') $AppDir
if ($LASTEXITCODE -ne 0) { throw 'The V0 file could not be installed (see the message above).' }

$props = Join-Path $AppDir 'launcher.properties'
if (-not (Test-Path $props)) {
  $fw = { param($p) ($p -replace '\\','/') }       # a Java properties file needs / (a backslash is an escape character)
  $lines = @(
    "# Design to Cost Launcher settings. Change a value, save; it is read again at the next update.",
    "port=$Port",
    "backendDir=$(& $fw $BackendDir)",
    "pgdump=$(& $fw (Join-Path $pgBin 'pg_dump.exe'))",
    "pgrestore=$(& $fw (Join-Path $pgBin 'pg_restore.exe'))",
    "psql=$(& $fw (Join-Path $pgBin 'psql.exe'))",
    "healthTimeoutSec=240",
    "restartDelaySec=10"
  )
  Set-Content -Path $props -Value $lines -Encoding ASCII
}

$taskName = 'Design to Cost App'
$action   = New-ScheduledTaskAction -Execute 'cmd.exe' -Argument ('/c "' + (Join-Path $AppDir 'run-launcher.cmd') + '"') -WorkingDirectory $AppDir
$trigger  = New-ScheduledTaskTrigger -AtStartup
$settings = New-ScheduledTaskSettingsSet -StartWhenAvailable -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 5 -RestartInterval (New-TimeSpan -Minutes 1) -MultipleInstances IgnoreNew
$principal = New-ScheduledTaskPrincipal -UserId 'SYSTEM' -LogonType ServiceAccount -RunLevel Highest
Register-ScheduledTask -TaskName $taskName -Action $action -Trigger $trigger -Settings $settings -Principal $principal -Force | Out-Null

Write-Host ''
Write-Host "Installed: $AppDir" -ForegroundColor Green
Get-ChildItem (Join-Path $AppDir 'releases') | ForEach-Object { Write-Host "  version $($_.Name)" }
Write-Host "Windows task '$taskName' is registered (starts at boot). It is NOT started yet; port $Port."
Write-Host "Settings file: $props"
