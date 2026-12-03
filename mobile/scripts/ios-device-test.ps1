[CmdletBinding()]
param(
    [ValidateSet('Help', 'Setup', 'Doctor', 'Download', 'Install', 'Tunnel', 'Server', 'Smoke', 'Logs')]
    [string]$Action = 'Help',
    [string]$Udid,
    [string]$IosVersion,
    [string]$AppRunId,
    [string]$WdaRunId,
    [ValidateSet('app', 'wda')][string]$Component = 'app'
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$root = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$tools = Join-Path $PSScriptRoot 'ios_device'
$state = Join-Path $root '.ios-device'
$python = Join-Path $state 'venv/Scripts/python.exe'
$appium = Join-Path $tools 'node_modules/.bin/appium.cmd'

function Invoke-Checked {
    param([string]$Program, [string[]]$Arguments)
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Program failed with exit code $LASTEXITCODE" }
}

if ($Action -eq 'Help') {
    Write-Output @'
Run from Windows PowerShell with an unlocked, trusted iPhone on iOS 18+.
Setup                       Install the pinned local Python and Appium tools
Doctor                      List connected devices and inspect prerequisites
Download -AppRunId N -WdaRunId N
                            Download encrypted artifacts from successful signed CI runs
Install -Udid ID -Component app|wda
                            Decrypt, verify device registration, and install the package
Tunnel -Udid ID              Keep running in an elevated PowerShell window
Server                      Keep running in another PowerShell window
Smoke -Udid ID -IosVersion VERSION
                            Exercise Debug note CRUD and search, save local screenshots
Logs -Udid ID               Stream the device log until Ctrl+C

Before Install, set IOS_DEVICE_ARTIFACT_KEY to the same base64 key used by CI.
See mobile/iosApp/WINDOWS_DEVICE_DEBUG.md for signing and first-device setup.
'@
    exit 0
}
if ($env:OS -ne 'Windows_NT') { throw 'Run this entry point on Windows.' }
New-Item -ItemType Directory -Force $state | Out-Null
if ($Action -eq 'Setup') {
    Invoke-Checked 'py' @('-3.12', '-m', 'venv', (Join-Path $state 'venv'))
    Invoke-Checked $python @('-m', 'pip', 'install', '-r', (Join-Path $tools 'requirements.txt'))
    Invoke-Checked 'npm.cmd' @('ci', '--prefix', $tools)
    Write-Output 'Tools installed. Connect the iPhone and run Doctor.'
    exit 0
}
if (!(Test-Path $python) -or !(Test-Path $appium)) { throw 'Run -Action Setup first.' }
if ($Action -in @('Install', 'Tunnel', 'Smoke', 'Logs') -and !$Udid) { throw '-Udid is required.' }
Push-Location $tools
try {
    switch ($Action) {
        'Doctor' {
            Invoke-Checked $python @('-m', 'pymobiledevice3', 'usbmux', 'list')
            Invoke-Checked $appium @('driver', 'doctor', 'xcuitest')
        }
        'Download' {
            if (!$AppRunId -or !$WdaRunId) { throw 'Supply -AppRunId and -WdaRunId from successful signed runs.' }
            foreach ($item in @(@('app', $AppRunId), @('wda', $WdaRunId))) {
                $download = Join-Path $state ($item[0] + '-' + $item[1])
                New-Item -ItemType Directory -Force $download | Out-Null
                Invoke-Checked 'gh' @('run', 'download', $item[1], '--repo', 'dla3946gns/stillnote', '--name', ($item[0] + '-debug-encrypted'), '--dir', $download)
                Copy-Item (Join-Path $download ($item[0] + '.zip.aesgcm')) (Join-Path $state ($item[0] + '.zip.aesgcm')) -Force
            }
        }
        'Install' {
            Invoke-Checked $python @((Join-Path $tools 'device.py'), 'install', '--udid', $Udid, '--component', $Component, '--state', $state)
        }
        'Tunnel' {
            # Device trust and Developer Mode are confirmed on the iPhone by its owner.
            Invoke-Checked $python @('-m', 'pymobiledevice3', 'mounter', 'auto-mount', '--udid', $Udid)
            Invoke-Checked $appium @('driver', 'run', 'xcuitest', 'tunnel-creation', '--', '--udid', $Udid, '--tunnel-registry-port', '43000')
        }
        'Server' {
            Invoke-Checked $appium @('--address', '127.0.0.1', '--port', '4723', '--log', (Join-Path $state 'appium.log'))
        }
        'Smoke' {
            if (!$IosVersion) { throw '-IosVersion is required, for example 26.1.' }
            Invoke-Checked $python @((Join-Path $tools 'device.py'), 'smoke', '--udid', $Udid, '--ios-version', $IosVersion, '--state', $state)
        }
        'Logs' {
            Invoke-Checked $python @('-m', 'pymobiledevice3', 'syslog', 'live', '--udid', $Udid)
        }
    }
} finally {
    Pop-Location
}
