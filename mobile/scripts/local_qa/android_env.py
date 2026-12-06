"""Discover and check the local Android/Appium toolchain without changing anything."""
from __future__ import annotations

import dataclasses
import os
import platform
import re
from pathlib import Path

from . import proc

# Matches the existing emulator CI (API 35, x86_64, Google APIs) so results are comparable.
DEFAULT_API = 35
QA_AVD_NAME = 'AJNotes_QA_API35'
REQUIRED_SDK_PACKAGES = ['platform-tools', 'emulator', 'build-tools;36.0.0']
MIN_JDK = 17


def host_abi() -> str:
    machine = platform.machine().lower()
    return 'arm64-v8a' if machine in ('arm64', 'aarch64') else 'x86_64'


def system_image(api: int = DEFAULT_API, abi: str | None = None) -> str:
    return f'system-images;android-{api};google_apis;{abi or host_abi()}'


@dataclasses.dataclass
class Check:
    name: str
    ok: bool
    detail: str
    fix: str = ''
    needs_admin: bool = False
    optional: bool = False


@dataclasses.dataclass
class Sdk:
    root: Path | None

    def _dirs(self, *parts: str) -> list[Path]:
        return [self.root.joinpath(*parts)] if self.root else []

    @property
    def adb(self) -> str | None:
        return proc.which('adb', self._dirs('platform-tools'))

    @property
    def emulator(self) -> str | None:
        return proc.which('emulator', self._dirs('emulator'))

    @property
    def sdkmanager(self) -> str | None:
        return proc.which('sdkmanager', self._dirs('cmdline-tools', 'latest', 'bin'))

    @property
    def avdmanager(self) -> str | None:
        return proc.which('avdmanager', self._dirs('cmdline-tools', 'latest', 'bin'))

    def has_system_image(self, package: str) -> bool:
        return bool(self.root) and self.root.joinpath(*package.split(';')).joinpath('system.img').is_file()


def find_sdk(mobile_dir: Path, env: dict | None = None) -> Sdk:
    env = os.environ if env is None else env
    candidates: list[Path] = []
    for key in ('ANDROID_HOME', 'ANDROID_SDK_ROOT'):
        if env.get(key):
            candidates.append(Path(env[key]))
    local = mobile_dir / 'local.properties'
    if local.is_file():
        for line in local.read_text(encoding='utf-8', errors='replace').splitlines():
            if line.strip().startswith('sdk.dir='):
                # local.properties escapes ':' and '\' on Windows
                candidates.append(Path(line.split('=', 1)[1].strip().replace('\\:', ':').replace('\\\\', '\\')))
    if env.get('LOCALAPPDATA'):
        candidates.append(Path(env['LOCALAPPDATA']) / 'Android' / 'Sdk')
    candidates.append(Path.home() / 'Android' / 'Sdk')
    for candidate in candidates:
        if candidate.is_dir():
            return Sdk(candidate)
    return Sdk(None)


_JAVA_VERSION = re.compile(r'version "(\d+)(?:\.(\d+))?')


def parse_java_major(text: str) -> int | None:
    match = _JAVA_VERSION.search(text)
    if not match:
        return None
    major = int(match.group(1))
    return int(match.group(2) or 0) if major == 1 else major


def java_command(env: dict | None = None) -> str | None:
    env = os.environ if env is None else env
    if env.get('JAVA_HOME'):
        found = proc.which('java', [Path(env['JAVA_HOME']) / 'bin'])
        if found:
            return found
    return proc.which('java')


def check_jdk() -> Check:
    java = java_command()
    if not java:
        return Check('JDK', False, 'java not found', 'setup-qa.ps1 -Install (winget Microsoft.OpenJDK.17) or set JAVA_HOME')
    out = proc.run([java, '-version'], timeout=30).output
    major = parse_java_major(out)
    if major is None or major < MIN_JDK:
        return Check('JDK', False, f'unsupported Java: {out.strip().splitlines()[0] if out.strip() else "?"}',
                     f'Install JDK {MIN_JDK}+ and set JAVA_HOME')
    return Check('JDK', True, f'Java {major} ({java})')


def parse_accel_check(output: str, returncode: int) -> tuple[bool, str]:
    """`emulator -accel-check` prints e.g. "WHPX(10.0.22631) is installed and usable." and exits 0."""
    lines = [line.strip() for line in output.splitlines() if line.strip() and line.strip() not in ('accel', 'accel:')]
    ok = returncode == 0 and any('is installed and usable' in line.lower() for line in lines)
    informative = [line for line in lines if not line.isdigit()]
    return ok, informative[-1] if informative else f'exit {returncode}'


def check_acceleration(sdk: Sdk) -> Check:
    emulator = sdk.emulator
    if not emulator:
        return Check('Hardware virtualization', False, 'emulator not installed; cannot run -accel-check',
                     'Install the SDK emulator package first')
    try:
        result = proc.run([emulator, '-accel-check'], timeout=60)
    except proc.CommandTimeout:
        return Check('Hardware virtualization', False, 'emulator -accel-check timed out')
    ok, detail = parse_accel_check(result.output, result.returncode)
    fix = ('Enable virtualization (VT-x/AMD-V/SVM) in BIOS/UEFI, then enable "Windows Hypervisor Platform" '
           'in Windows Features (or install the Android Emulator hypervisor driver). Requires administrator '
           'rights and a reboot; this script does not change it.')
    return Check('Hardware virtualization', ok, detail, '' if ok else fix, needs_admin=not ok)


def avd_home(qa_home: Path) -> Path:
    """AVDs created by the automation live here, never in the owner's ~/.android/avd."""
    return qa_home / 'avd'


def avd_env(home: Path | None) -> dict | None:
    return {'ANDROID_AVD_HOME': str(home)} if home else None


def list_avds(sdk: Sdk, home: Path | None = None) -> list[str]:
    if not sdk.emulator:
        return []
    result = proc.run([sdk.emulator, '-list-avds'], timeout=60, env=avd_env(home))
    return [line.strip() for line in result.output.splitlines()
            if line.strip() and not line.startswith(('INFO', 'WARNING', 'ERROR', '|'))]


def doctor(mobile_dir: Path, qa_home: Path) -> list[Check]:
    sdk = find_sdk(mobile_dir)
    checks = [check_jdk()]
    checks.append(Check('Android SDK', sdk.root is not None, str(sdk.root or 'not found'),
                        'setup-qa.ps1 -Install, or set ANDROID_HOME'))
    checks.append(Check('Android command-line tools', bool(sdk.sdkmanager and sdk.avdmanager),
                        sdk.sdkmanager or 'sdkmanager/avdmanager not found',
                        'setup-qa.ps1 -Install downloads cmdline-tools into <SDK>/cmdline-tools/latest'))
    checks.append(Check('ADB', bool(sdk.adb), sdk.adb or 'adb not found', 'sdkmanager "platform-tools"'))
    checks.append(Check('Android Emulator', bool(sdk.emulator), sdk.emulator or 'emulator not found',
                        'sdkmanager "emulator"'))
    wrapper = mobile_dir / ('gradlew.bat' if os.name == 'nt' else 'gradlew')
    checks.append(Check('Gradle wrapper', wrapper.is_file(), str(wrapper),
                        'Use the repository wrapper; no global Gradle needed'))
    image = system_image()
    checks.append(Check('Emulator system image', sdk.has_system_image(image), image,
                        f'sdkmanager "{image}"', optional=True))
    avds = list_avds(sdk, avd_home(qa_home)) if sdk.emulator else []
    checks.append(Check('QA AVD', QA_AVD_NAME in avds,
                        f'{QA_AVD_NAME} {"present" if QA_AVD_NAME in avds else "absent"} in .qa-local/avd',
                        'run-qa.ps1 -Target Emulator creates it on first use in .qa-local/avd; '
                        'your own AVDs in ~/.android/avd are never listed, used or modified',
                        optional=True))
    checks.append(check_acceleration(sdk))
    appium = appium_command(qa_home)
    checks.append(Check('Appium', bool(appium), appium or 'not installed in .qa-local/appium',
                        'setup-qa.ps1 -Install', optional=True))
    from . import setup  # local import: setup imports this module
    installed = setup.installed_driver_version(qa_home)
    pin, source = setup.driver_pin(qa_home)
    driver_ok = bool(installed) and (pin is None or installed == pin) and source == 'versions.json'
    detail = f'installed={installed or "missing"} pin={pin or "none"} ({source})'
    checks.append(Check('Appium UiAutomator2 driver', driver_ok, detail,
                        'setup-qa.ps1 -Install; pin the version in local_qa/appium/versions.json', optional=True))
    try:
        import appium  # noqa: F401
        client = True
    except ImportError:
        client = False
    checks.append(Check('Python Appium client', client, 'importable' if client else 'not importable',
                        'setup-qa.ps1 -Install (creates .qa-local/venv)', optional=True))
    return checks


def appium_command(qa_home: Path) -> str | None:
    bin_dir = qa_home / 'appium' / 'node_modules' / '.bin'
    suffixes = ('appium.cmd', 'appium.exe', 'appium') if os.name == 'nt' else ('appium',)
    for name in suffixes:
        candidate = bin_dir / name
        if candidate.is_file():
            return str(candidate)
    return None
