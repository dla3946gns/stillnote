# Shared helpers for setup-qa.ps1 and run-qa.ps1. Windows PowerShell 5.1 and PowerShell 7 compatible.
# All real work happens in the Python package mobile/scripts/local_qa (unit-tested); this file only
# locates Python, maps parameters and runs it.

$script:QaScripts = $PSScriptRoot
$script:QaRepo = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$script:QaHome = Join-Path $script:QaRepo '.qa-local'
$script:QaVenvPython = Join-Path $script:QaHome 'venv\Scripts\python.exe'

$QaExit = @{
    Pass = 0; TestFailure = 1; Usage = 2; Environment = 3; Device = 4; Build = 5; Timeout = 6
    Incomplete = 7; Artifact = 8; Internal = 9
}

function Test-QaPythonVersion {
    param([string]$Exe)
    $ErrorActionPreference = 'Continue'   # Windows PowerShell 5.1 turns redirected stderr into errors
    try {
        $out = & $Exe -c 'import sys; print("%d.%d" % sys.version_info[:2]); print(sys.executable)' 2>$null
        if ($LASTEXITCODE -ne 0 -or -not $out) { return $null }
        $lines = @($out)
        $parts = $lines[0].Split('.')
        if ([int]$parts[0] -eq 3 -and [int]$parts[1] -ge 10) { return $lines[1] }
    } catch { }
    return $null
}

function Find-QaPython {
    $ErrorActionPreference = 'Continue'
    if (Test-Path $script:QaVenvPython) {
        $found = Test-QaPythonVersion $script:QaVenvPython
        if ($found) { return $found }
    }
    $launcher = Get-Command py.exe -ErrorAction SilentlyContinue
    if ($launcher) {
        try {
            $exe = & $launcher.Source -3 -c 'import sys; print(sys.executable)' 2>$null
            if ($LASTEXITCODE -eq 0 -and $exe) {
                $found = Test-QaPythonVersion ([string]@($exe)[0])
                if ($found) { return $found }
            }
        } catch { }
    }
    foreach ($name in @('python.exe', 'python3.exe', 'python', 'python3')) {
        $command = Get-Command $name -ErrorAction SilentlyContinue
        # Skip the Microsoft Store alias stub, which opens the Store instead of running Python.
        if ($command -and $command.Source -notlike '*WindowsApps*') {
            $found = Test-QaPythonVersion $command.Source
            if ($found) { return $found }
        }
    }
    return $null
}

function Test-QaJava {
    $java = $null
    if ($env:JAVA_HOME) {
        $candidate = Join-Path $env:JAVA_HOME 'bin\java.exe'
        if (Test-Path $candidate) { $java = $candidate }
    }
    if (-not $java) {
        $command = Get-Command java.exe -ErrorAction SilentlyContinue
        if ($command) { $java = $command.Source }
    }
    if (-not $java) { return $false }
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $text = (& $java -version 2>&1 | Out-String)
    $ErrorActionPreference = $previous
    if ($text -match 'version "(\d+)') { return ([int]$Matches[1] -ge 17) }
    return $false
}

function Install-QaWinget {
    param([string]$Id, [string]$Name)
    $winget = Get-Command winget.exe -ErrorAction SilentlyContinue
    if (-not $winget) {
        throw "$Name is missing and winget is unavailable. Install $Name manually, then re-run."
    }
    Write-Host "Installing $Name with winget ($Id). Review and accept the prompts shown by winget."
    & $winget.Source install --id $Id --exact --scope user | Out-Host
    if ($LASTEXITCODE -ne 0) {
        # Some packages do not offer a user scope; retry with the package default (may ask for elevation).
        & $winget.Source install --id $Id --exact | Out-Host
        if ($LASTEXITCODE -ne 0) { throw "winget could not install $Name (exit $LASTEXITCODE)." }
    }
    Write-Host "$Name installed. If the command is still not found, open a new PowerShell window."
}

function Initialize-QaVenv {
    param([string]$BasePython)
    $ErrorActionPreference = 'Continue'
    $venv = Join-Path $script:QaHome 'venv'
    if ((Test-Path $script:QaVenvPython) -and -not (Test-QaPythonVersion $script:QaVenvPython)) {
        # Our own venv only (.qa-local): rebuilt when its Python is missing, broken or older than 3.10.
        Write-Host '.qa-local\venv has an unusable Python; recreating it.'
        & $BasePython -m venv --clear $venv | Out-Host
        if ($LASTEXITCODE -ne 0) { throw 'Could not recreate .qa-local\venv' }
    }
    if (-not (Test-Path $script:QaVenvPython)) {
        New-Item -ItemType Directory -Force $script:QaHome | Out-Null
        & $BasePython -m venv $venv | Out-Host
        if ($LASTEXITCODE -ne 0) { throw 'Could not create .qa-local\venv' }
    }
    $requirements = Join-Path $script:QaScripts 'local_qa\requirements.txt'
    & $script:QaVenvPython -m pip install --disable-pip-version-check -r $requirements | Out-Host
    if ($LASTEXITCODE -ne 0) { throw 'pip install of QA requirements failed' }
    return $script:QaVenvPython
}

function Get-QaRunnerPython {
    param([string]$Fallback)
    if ((Test-Path $script:QaVenvPython) -and (Test-QaPythonVersion $script:QaVenvPython)) { return $script:QaVenvPython }
    if (Test-Path $script:QaVenvPython) {
        Write-Host 'Warning: .qa-local\venv Python is unusable; using system Python. Run setup-qa.ps1 -Install to rebuild it.'
    }
    return $Fallback
}

function Invoke-QaPython {
    param([string]$Python, [string[]]$Arguments)
    $previousPath = $env:PYTHONPATH
    $previousUtf8 = $env:PYTHONUTF8
    # Windows PowerShell 5.1 turns native stderr into terminating errors under 'Stop'. Python's stderr
    # is left unredirected (straight to the console) and only the process exit code is used.
    $ErrorActionPreference = 'Continue'
    $code = [int]$QaExit.Internal
    try {
        $env:PYTHONPATH = $script:QaScripts
        $env:PYTHONUTF8 = '1'
        # Out-Host keeps Python's stdout out of this function's return value (the exit code).
        & $Python -m local_qa.cli @Arguments | Out-Host
        if ($null -ne $LASTEXITCODE) { $code = [int]$LASTEXITCODE }
    } finally {
        $env:PYTHONPATH = $previousPath
        $env:PYTHONUTF8 = $previousUtf8
    }
    return $code
}

# Pure mapping from run-qa.ps1 parameters to the Python CLI; covered by Invoke-QaSelfTest.
function ConvertTo-QaRunArguments {
    param([System.Collections.IDictionary]$Bound)
    $result = @('run')
    $values = @{
        Target = '--target'; Suite = '--suite'; Serial = '--serial'; Connect = '--connect'; Pair = '--pair'
        Udid = '--udid'; IosVersion = '--ios-version'; BuildTimeoutSec = '--build-timeout'
        TestTimeoutSec = '--test-timeout'; BootTimeoutSec = '--boot-timeout'
    }
    $switches = @{
        AllowModelDownload = '--allow-model-download'; AllowQaAppReplace = '--allow-qa-app-replace'
        AllowDeviceScreenshots = '--allow-device-screenshots'; Headless = '--headless'; KeepEmulator = '--keep-emulator'
        KeepApps = '--keep-apps'; SkipBuild = '--skip-build'; SkipAppium = '--skip-appium'; Strict = '--strict'
    }
    foreach ($key in ($values.Keys | Sort-Object)) {
        if ($Bound.ContainsKey($key) -and "$($Bound[$key])" -ne '') { $result += @($values[$key], "$($Bound[$key])") }
    }
    foreach ($key in ($switches.Keys | Sort-Object)) {
        if ($Bound.ContainsKey($key) -and [bool]$Bound[$key]) { $result += $switches[$key] }
    }
    return ,$result
}

function Invoke-QaSelfTest {
    function Assert-Qa([bool]$Condition, [string]$Message) {
        if ($Condition) { Write-Host "[PASS] $Message" } else { Write-Host "[FAIL] $Message"; $script:QaSelfFailures++ }
    }
    $script:QaSelfFailures = 0
    foreach ($file in Get-ChildItem -Path $script:QaScripts -Filter '*.ps1') {
        $tokens = $null; $errors = $null
        [System.Management.Automation.Language.Parser]::ParseFile($file.FullName, [ref]$tokens, [ref]$errors) | Out-Null
        Assert-Qa ($errors.Count -eq 0) "PowerShell syntax: $($file.Name)"
    }
    $mapped = ConvertTo-QaRunArguments @{ Target = 'Device'; Suite = 'AI'; AllowModelDownload = [switch]$true; Serial = 'R5' }
    Assert-Qa (($mapped -join ' ') -eq 'run --serial R5 --suite AI --target Device --allow-model-download') "Argument mapping: $($mapped -join ' ')"
    $replace = ConvertTo-QaRunArguments @{ Target = 'Device'; AllowQaAppReplace = [switch]$true }
    Assert-Qa (($replace -join ' ') -eq 'run --target Device --allow-qa-app-replace') 'AllowQaAppReplace mapping'
    $unset = ConvertTo-QaRunArguments @{ Suite = 'Unit'; Strict = [switch]$false }
    Assert-Qa (($unset -join ' ') -eq 'run --suite Unit') 'False switches are omitted'
    Assert-Qa ($QaExit.Device -eq 4 -and $QaExit.Build -eq 5 -and $QaExit.Timeout -eq 6) 'Exit code table matches Python ExitCode'
    $python = Find-QaPython
    if (-not $python) {
        Write-Host '[FAIL] Python not found; Python self-tests NOT RUN'
        return $QaExit.Environment
    }
    $usage = Invoke-QaPython (Get-QaRunnerPython $python) @('run', '--target', 'Nowhere')
    Assert-Qa (($usage -is [int]) -and $usage -eq $QaExit.Usage) "Exit code passes through as a single int ($usage)"
    $code = Invoke-QaPython (Get-QaRunnerPython $python) @('selftest', '--quiet')
    Assert-Qa ($code -eq 0) "Python automation self-tests (exit $code)"
    if ($script:QaSelfFailures -gt 0) { return $QaExit.TestFailure }
    return $QaExit.Pass
}
