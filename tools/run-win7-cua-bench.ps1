<#
.SYNOPSIS
Runs Minion P0-B Win7 SP1 field desktop acceptance (JUnit Win7DesktopFieldAcceptanceTest) and optional Chrome 109 loopback browser bench.

.DESCRIPTION
Offline-only runner for Win7 SP1 x64 + JDK8 + PowerShell 2.0+.
- Records PS / Java / OS fingerprints into OutputDir before running.
- Starts a fresh Notepad for normal UIA/background tests (cleaned up by JUnit; script also cleans PIDs it started).
- Unless -SkipElevatedWindow, tries to start an elevated Notepad via UAC (Start-Process -Verb RunAs) and passes its PID
  as -Dminion.win7.elevatedPid for the UIPI_TARGET_ELEVATED negative case. If current shell is already elevated or UAC is
  declined, that case is honestly recorded as NOT_RUN (never faked PASS).
- -Chrome109Path points to a Chrome 109 chrome.exe (e.g. portable). Browser tests run in --headless=new with a temporary
  user-data-dir and loopback fixture server only (BrowserFixtureRegressionTest + BrowserClosedLoopBenchTest).

.PARAMETER OutputDir
Directory for JSON/Markdown reports (default: target\win7-field).

.PARAMETER Iterations
Number of normal Notepad background UIA write iterations (default: 100).

.PARAMETER Chrome109Path
Optional full path to Chrome 109 chrome.exe. Leave empty to skip browser tests.

.PARAMETER SkipElevatedWindow
Skip launching elevated Notepad (cross-integrity case will be marked NOT_RUN).

.PARAMETER DesktopOnly
Skip Chrome browser tests even if -Chrome109Path is set.

.PARAMETER MavenCmd
Maven executable path (default: mvn.cmd from MAVEN_HOME or PATH).

.PARAMETER MavenRepo
Optional local Maven repository path for -Dmaven.repo.local (offline mode is always used).

.EXAMPLE
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools\run-win7-cua-bench.ps1 -Chrome109Path C:\tools\chrome109\chrome.exe -MavenRepo C:\offline\m2\repository
#>
[CmdletBinding()]
param(
    [string]$OutputDir = "",
    [int]$Iterations = 100,
    [string]$Chrome109Path = "",
    [switch]$SkipElevatedWindow,
    [switch]$DesktopOnly,
    [string]$MavenCmd = "",
    [string]$MavenRepo = "",
    [string]$JavaHome = ""
)

Set-StrictMode -Version 2.0
$ErrorActionPreference = "Stop"

# Self-check help path: nothing below runs when only -? / Get-Help is requested by caller.

$scriptDef = $MyInvocation.MyCommand.Definition
$repoRoot = ""
if ($scriptDef) { $repoRoot = Split-Path -Parent $scriptDef }
if (-not $repoRoot) { $repoRoot = (Get-Location).Path }
if ((Split-Path -Leaf $repoRoot) -eq "tools") { $repoRoot = Split-Path -Parent $repoRoot }
if (-not $OutputDir) { $OutputDir = Join-Path $repoRoot "target\win7-field" }
[void][System.IO.Directory]::CreateDirectory($OutputDir)

$psVer = $PSVersionTable.PSVersion.ToString()
$osVer = [System.Environment]::OSVersion.Version.ToString()
$osName = [System.Environment]::OSVersion.Platform.ToString()
$arch = [System.Environment]::Is64BitOperatingSystem
$jdkHome = $JavaHome
if (-not $jdkHome) { $jdkHome = $env:JAVA_HOME }
if (-not $jdkHome) { $jdkHome = "" }

if (-not $MavenCmd) {
    if ($env:MAVEN_HOME -and (Test-Path (Join-Path $env:MAVEN_HOME "bin\mvn.cmd"))) {
        $MavenCmd = Join-Path $env:MAVEN_HOME "bin\mvn.cmd"
    } else {
        $MavenCmd = "mvn.cmd"
    }
}

$sidecar = @"
{
  "runner": "tools/run-win7-cua-bench.ps1",
  "powershellVersion": "$psVer",
  "osVersionRaw": "$osVer",
  "osPlatform": "$osName",
  "is64BitOS": $arch,
  "isWin7Sp1Version": $(($osVer.StartsWith("6.1")).ToString().ToLower()),
  "javaHomeEnv": "$($jdkHome -replace '\\', '/')",
  "chrome109PathGiven": "$($Chrome109Path -replace '\\', '/')"
}
"@
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText((Join-Path $OutputDir "runner-env.json"), $sidecar, $utf8NoBom)

Write-Host "PowerShell: $psVer | OS version: $osVer | 64-bit OS: $arch | OutputDir: $OutputDir"

# Notepad is launched by JUnit itself per case and cleaned there; script tracks only elevated Notepad it starts.
$elevatedProc = $null
$startedPids = New-Object System.Collections.ArrayList
$exitCode = 0

try {
    $sysArgs = New-Object System.Collections.ArrayList
    [void]$sysArgs.Add("-Dminion.win7.fieldTest=true")
    [void]$sysArgs.Add("-Dminion.win7.reportDir=$OutputDir")
    [void]$sysArgs.Add("-Dminion.win7.actionIterations=$Iterations")

    if (-not $SkipElevatedWindow) {
        $currentIdentity = [System.Security.Principal.WindowsIdentity]::GetCurrent()
        $principal = New-Object System.Security.Principal.WindowsPrincipal($currentIdentity)
        $isSelfAdmin = $principal.IsInRole([System.Security.Principal.WindowsBuiltInRole]::Administrator)
        if (-not $isSelfAdmin) {
            try {
                $elevatedProc = Start-Process -FilePath "notepad.exe" -Verb RunAs -PassThru
                if ($elevatedProc -and $elevatedProc.Id -gt 0) {
                    [void]$startedPids.Add($elevatedProc.Id)
                    Write-Host "Started elevated notepad pid=$($elevatedProc.Id). If UAC prompt appears, approve it to run UIPI case."
                    [void]$sysArgs.Add("-Dminion.win7.elevatedPid=$($elevatedProc.Id)")
                }
            } catch {
                Write-Warning "Could not start elevated notepad (UAC declined/unavailable): $($_.Exception.Message). UIPI case will be marked NOT_RUN."
            }
        } else {
            Write-Warning "Current PowerShell is already elevated; UIPI non-elevated-vs-elevated mismatch cannot be produced by this shell. Re-run script from a standard (non-elevated) PowerShell."
        }
    }

    $junitArgs = @("-o", "test", "-Dtest=Win7DesktopFieldAcceptanceTest", "-Dminion.nativeTests=false", "-Dsurefire.failIfNoSpecifiedTests=false")
    foreach ($sa in $sysArgs) { $junitArgs += $sa }
    if ($MavenRepo) { $junitArgs += "-Dmaven.repo.local=$MavenRepo" }
    if ($jdkHome) { $env:JAVA_HOME = $jdkHome }

    Write-Host "Running desktop field tests: $MavenCmd $($junitArgs -join ' ')"
    & $MavenCmd $junitArgs
    $desktopExit = $LASTEXITCODE
    if ($desktopExit -ne 0) { $exitCode = $desktopExit }

    if (-not $DesktopOnly -and $Chrome109Path) {
        if (-not (Test-Path $Chrome109Path)) {
            throw "Chrome 109 executable not found: $Chrome109Path"
        }
        $browserArgs = @("-o", "test", "-Dtest=BrowserFixtureRegressionTest,BrowserClosedLoopBenchTest", "-Dminion.nativeTests=false",
            "-Dminion.browser.chrome=$Chrome109Path")
        if ($MavenRepo) { $browserArgs += "-Dmaven.repo.local=$MavenRepo" }
        Write-Host "Running Chrome 109 loopback headless bench: $MavenCmd $($browserArgs -join ' ')"
        & $MavenCmd $browserArgs
        if ($LASTEXITCODE -ne 0 -and $exitCode -eq 0) { $exitCode = $LASTEXITCODE }
    }
} finally {
    # Elevated child may refuse Stop-Process from a non-elevated runner: report honestly instead of hiding failure.
    if ($elevatedProc -ne $null) {
        try {
            if (-not $elevatedProc.HasExited) {
                Stop-Process -Id $elevatedProc.Id -Force -ErrorAction Stop
            }
        } catch {
            Write-Warning "Elevated notepad pid=$($elevatedProc.Id) could not be auto-closed from non-elevated shell; please close it manually."
        }
    }
}

exit $exitCode
