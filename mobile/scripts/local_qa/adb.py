"""ADB access restricted to QA packages. The production app is inspected, never modified."""
from __future__ import annotations

import dataclasses
import hashlib
import re
import time
from pathlib import Path

from . import parsers, proc

PRODUCTION_PACKAGE = 'com.stillnotes.app'
QA_APP = 'com.stillnotes.app.qa'
QA_APP_TEST = 'com.stillnotes.app.qa.test'
AI_LAB = 'com.stillnotes.app.ailab'
AI_LAB_TEST = 'com.stillnotes.app.ailab.test'
# Only these packages may be installed over, cleared or uninstalled by the automation.
MUTABLE_PACKAGES = frozenset({QA_APP, QA_APP_TEST, AI_LAB, AI_LAB_TEST})
LOG_TAGS = ('AJNotesAiQA', 'AJNotesMemoryQA', 'AJNotesImeQA', 'TestRunner')
LOG_PACKAGES = tuple(MUTABLE_PACKAGES)


class UnsafePackage(PermissionError):
    pass


class DeviceError(RuntimeError):
    pass


def require_mutable(package: str) -> str:
    if package not in MUTABLE_PACKAGES:
        raise UnsafePackage(f'Refusing to modify {package}: only isolated QA packages may be changed')
    return package


@dataclasses.dataclass
class Device:
    serial: str
    state: str
    description: str

    @property
    def is_emulator(self) -> bool:
        return self.serial.startswith('emulator-')


def parse_devices(output: str) -> list[Device]:
    devices = []
    for line in output.splitlines():
        line = line.strip()
        if not line or line.startswith(('List of devices', '*')):
            continue
        parts = line.split()
        if len(parts) >= 2:
            devices.append(Device(parts[0], parts[1], ' '.join(parts[2:])))
    return devices


def serial_fingerprint(serial: str) -> str:
    """Stable but non-identifying label for reports (the raw serial is a device identifier)."""
    return 'dev-' + hashlib.sha256(serial.encode()).hexdigest()[:10]


class Adb:
    def __init__(self, executable: str, serial: str | None = None, log: Path | None = None):
        self.executable, self.serial, self.log = executable, serial, log

    def _base(self) -> list[str]:
        return [self.executable] + (['-s', self.serial] if self.serial else [])

    def run(self, *args: str, timeout: float = 60, check: bool = True) -> proc.Completed:
        result = proc.run(self._base() + list(args), timeout=timeout, log=self.log)
        if check and not result.ok:
            raise DeviceError(f'adb {" ".join(args[:3])} failed ({result.returncode}): {result.output.strip()[-300:]}')
        return result

    def shell(self, command: str, timeout: float = 60, check: bool = True) -> str:
        return self.run('shell', command, timeout=timeout, check=check).output

    # ------------------------------------------------------------------ discovery
    def devices(self) -> list[Device]:
        return parse_devices(proc.run([self.executable, 'devices', '-l'], timeout=30, log=self.log).output)

    def connect(self, address: str) -> None:
        output = proc.run([self.executable, 'connect', address], timeout=30, log=self.log).output
        if 'connected' not in output or 'cannot' in output or 'failed' in output:
            raise DeviceError(f'Wireless ADB connect failed: {output.strip()}')

    def pair(self, address: str, code: str) -> None:
        output = proc.run([self.executable, 'pair', address], timeout=60, input_text=code + '\n').output
        if 'Successfully paired' not in output:
            raise DeviceError('Wireless ADB pairing failed (check the pairing code and port)')

    def prop(self, name: str) -> str:
        return self.shell(f'getprop {name}', timeout=20, check=False).strip()

    def info(self) -> dict[str, str]:
        props = {
            'manufacturer': 'ro.product.manufacturer', 'model': 'ro.product.model',
            'android': 'ro.build.version.release', 'sdk': 'ro.build.version.sdk',
            'abi': 'ro.product.cpu.abi', 'build': 'ro.build.display.id',
            'securityPatch': 'ro.build.version.security_patch',
        }
        result = {key: self.prop(value) for key, value in props.items()}
        result['device'] = serial_fingerprint(self.serial or '')
        result['emulator'] = str(bool(self.serial and self.serial.startswith('emulator-')))
        result['aicore'] = self.package_version('com.google.android.aicore') or 'absent'
        result['productionAppInstalled'] = str(self.is_installed(PRODUCTION_PACKAGE))
        return result

    def wait_for_boot(self, timeout: float) -> None:
        deadline = time.monotonic() + timeout
        self.run('wait-for-device', timeout=timeout)
        while time.monotonic() < deadline:
            if self.prop('sys.boot_completed') == '1' and self.prop('init.svc.bootanim') in ('stopped', ''):
                return
            time.sleep(3)
        raise proc.CommandTimeout(['adb', 'wait boot'], timeout)

    # ------------------------------------------------------------------ packages
    def is_installed(self, package: str) -> bool:
        output = self.shell(f'pm list packages {package}', timeout=30, check=False)
        return any(line.strip() == f'package:{package}' for line in output.splitlines())

    def package_version(self, package: str) -> str | None:
        output = self.shell(f'dumpsys package {package}', timeout=30, check=False)
        match = re.search(r'versionName=(\S+)', output)
        return match.group(1) if match else None

    def install(self, apk: Path, package: str) -> None:
        require_mutable(package)
        self.run('install', '-r', '-t', str(apk), timeout=300)

    def uninstall(self, package: str) -> None:
        require_mutable(package)
        self.run('uninstall', package, timeout=120, check=False)

    def instrument(self, runner: str, args: dict[str, str], timeout: float) -> str:
        package = runner.split('/', 1)[0]
        require_mutable(package)
        command = 'am instrument -r -w ' + ' '.join(f'-e {k} {v}' for k, v in args.items()) + f' {runner}'
        return self.run('shell', command, timeout=timeout, check=False).output

    # ------------------------------------------------------------------ evidence
    def device_time(self) -> str:
        return self.shell("date '+%m-%d %H:%M:%S.000'", timeout=20, check=False).strip()

    def logcat_since(self, since: str, destination: Path) -> Path:
        # adb joins arguments into one device shell command, so the timestamp must be quoted.
        args = ['logcat', '-d', '-v', 'threadtime'] + (['-T', f"'{since}'"] if since else [])
        raw = self.run(*args, timeout=120, check=False).output
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_text(parsers.filter_logcat(raw, LOG_PACKAGES, LOG_TAGS), encoding='utf-8')
        return destination

    def screenshot(self, destination: Path) -> Path:
        destination.parent.mkdir(parents=True, exist_ok=True)
        remote = '/data/local/tmp/ajnotes-qa-shot.png'
        self.shell(f'screencap -p {remote}', timeout=30)
        self.run('pull', remote, str(destination), timeout=60)
        self.shell(f'rm -f {remote}', timeout=20, check=False)
        if not destination.is_file() or destination.stat().st_size == 0:
            raise DeviceError('Empty screenshot')
        return destination

    def pss_kib(self, package: str) -> int | None:
        return parsers.parse_meminfo_pss_kib(self.shell(f'dumpsys meminfo {package}', timeout=60, check=False))

    def pull_dir(self, remote: str, destination: Path) -> bool:
        destination.mkdir(parents=True, exist_ok=True)
        return self.run('pull', remote + '/.', str(destination), timeout=120, check=False).ok

    # ------------------------------------------------------------------ device state (always restored)
    def airplane_mode(self) -> bool | None:
        value = self.shell('settings get global airplane_mode_on', timeout=20, check=False).strip()
        return {'1': True, '0': False}.get(value)

    def set_airplane_mode(self, enabled: bool) -> None:
        state = 'enable' if enabled else 'disable'
        self.shell(f'cmd connectivity airplane-mode {state}', timeout=30)
        time.sleep(3)
        if self.airplane_mode() is not enabled:
            raise DeviceError(f'Could not {state} airplane mode (Android 11+ needed for adb control)')

    def night_mode(self) -> str:
        return self.shell('cmd uimode night', timeout=20, check=False).strip()

    def set_night_mode(self, dark: bool) -> None:
        self.shell(f'cmd uimode night {"yes" if dark else "no"}', timeout=20)

    def restore_night_mode(self, reported: str) -> None:
        """Restore from `cmd uimode night` output such as "Night mode: auto"."""
        value = reported.rsplit(':', 1)[-1].strip().lower()
        self.shell(f'cmd uimode night {value if value in ("yes", "no", "auto") else "no"}', timeout=20)
