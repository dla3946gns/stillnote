<#
.SYNOPSIS
    One-click local QA for AJ Notes (no GitHub Actions).

.EXAMPLE
    ./mobile/scripts/run-qa.ps1 -Target Emulator
    ./mobile/scripts/run-qa.ps1 -Target Device
    ./mobile/scripts/run-qa.ps1 -Target Device -Suite AI
    ./mobile/scripts/run-qa.ps1 -Suite Unit
    ./mobile/scripts/run-qa.ps1 -Suite Regression
    ./mobile/scripts/run-qa.ps1 -Target iOS -Udid <UDID> -IosVersion 26.1
    ./mobile/scripts/run-qa.ps1 -SelfTest

.NOTES
    Exit codes: 0 pass (skips allowed unless -Strict), 1 test failure, 2 usage, 3 environment missing,
    4 device not connected, 5 build failure, 6 timeout, 7 incomplete, 8 artifact collection failure,
    9 automation bug. See mobile/LOCAL_QA_WINDOWS.md.
#>
[CmdletBinding()]
param(
    [ValidateSet('Emulator', 'Device', 'Host', 'iOS')][string]$Target,
    [ValidateSet('All', 'Unit', 'Regression', 'AI', 'Appium')][string]$Suite = 'All',
    [string]$Serial,
    [string]$Connect,
    [string]$Pair,
    [switch]$AllowModelDownload,
    [switch]$AllowQaAppReplace,
    [switch]$AllowDeviceScreenshots,
    [switch]$Headless,
    [switch]$KeepEmulator,
    [switch]$KeepApps,
    [switch]$SkipBuild,
    [switch]$SkipAppium,
    [switch]$Strict,
    [string]$Udid,
    [string]$IosVersion,
    [int]$BuildTimeoutSec,
    [int]$TestTimeoutSec,
    [int]$BootTimeoutSec,
    [switch]$SelfTest
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'qa-common.ps1')
trap { Write-Host "run-qa error: $_"; exit $QaExit.Internal }

if ($SelfTest) { exit (Invoke-QaSelfTest) }

$python = Find-QaPython
if (-not $python) {
    Write-Host 'Python 3.10+ not found. Run ./mobile/scripts/setup-qa.ps1 -Install first.'
    exit $QaExit.Environment
}
if ($AllowModelDownload) {
    Write-Host 'Model download consent given: on-device models may be downloaded over the network (Wi-Fi recommended).'
}
$arguments = ConvertTo-QaRunArguments -Bound $PSBoundParameters
exit (Invoke-QaPython (Get-QaRunnerPython $python) $arguments)
