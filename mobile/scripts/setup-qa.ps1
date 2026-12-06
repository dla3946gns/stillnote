<#
.SYNOPSIS
    Check (default) or install (-Install) the local Windows QA toolchain for AJ Notes.

.DESCRIPTION
    Reuses anything already installed. Installs only missing pieces:
      JDK 17, Python 3.12, Node.js LTS    -> winget (user scope where supported)
      Android cmdline-tools, platform-tools, emulator, build-tools, API 35 system image -> sdkmanager
      Python venv (.qa-local/venv) with Appium-Python-Client
      Appium 4 + UiAutomator2 driver      -> npm into .qa-local/appium (no global install)
    Never changes BIOS, Windows features, drivers or existing AVDs; those need administrator rights and are
    reported with instructions instead.

.EXAMPLE
    ./mobile/scripts/setup-qa.ps1             # check only, changes nothing
    ./mobile/scripts/setup-qa.ps1 -Install    # install what is missing
#>
[CmdletBinding()]
param(
    [switch]$Install,
    [switch]$AcceptAndroidLicenses,
    [switch]$SkipAppium,
    [switch]$NoSystemImage,
    [string]$CmdlineToolsUrl,
    [string]$CmdlineToolsSha256,
    [switch]$SelfTest
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'qa-common.ps1')
trap { Write-Host "Setup error: $_"; exit $QaExit.Environment }

if ($SelfTest) { exit (Invoke-QaSelfTest) }

$python = Find-QaPython
if (-not $python) {
    if (-not $Install) {
        Write-Host '[NO ] Python 3.10+ not found. Run with -Install (winget Python.Python.3.12) or install it manually.'
        exit $QaExit.Environment
    }
    Install-QaWinget 'Python.Python.3.12' 'Python 3.12'
    $python = Find-QaPython
    if (-not $python) { Write-Host 'Python was installed; open a new PowerShell window and re-run.'; exit $QaExit.Environment }
}

if ($Install) {
    if (-not (Test-QaJava)) { Install-QaWinget 'Microsoft.OpenJDK.17' 'JDK 17' }
    if (-not $SkipAppium -and -not (Get-Command npm.cmd -ErrorAction SilentlyContinue)) {
        Install-QaWinget 'OpenJS.NodeJS.LTS' 'Node.js LTS'
    }
    $venvPython = Initialize-QaVenv $python
    $setupArgs = @('setup')
    if ($AcceptAndroidLicenses) { $setupArgs += '--accept-licenses' }
    if ($SkipAppium) { $setupArgs += '--skip-appium' }
    if ($NoSystemImage) { $setupArgs += '--no-system-image' }
    if ($CmdlineToolsUrl) { $setupArgs += @('--cmdline-tools-url', $CmdlineToolsUrl) }
    if ($CmdlineToolsSha256) { $setupArgs += @('--cmdline-tools-sha256', $CmdlineToolsSha256) }
    exit (Invoke-QaPython $venvPython $setupArgs)
}

$runner = Get-QaRunnerPython $python
exit (Invoke-QaPython $runner @('doctor'))
