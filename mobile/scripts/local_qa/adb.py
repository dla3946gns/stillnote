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


class UnsafeArguments(ValueError):
    pass


# Output of these commands can contain other apps' or the owner's data: never copy it into adb.log.
_PRIVATE_OUTPUT = ('logcat', 'dumpsys', 'content', 'ime list', 'pm list packages', 'pm list instrumentation',
                   'am instrument')


def is_private(args: tuple[str, ...]) -> bool:
    text = ' '.join(args[1:] if args and args[0] == 'shell' else args)
    return any(text.startswith(prefix) for prefix in _PRIVATE_OUTPUT)


_CURRENT_FOCUS = re.compile(r'(?m)^[ \t]*mCurrentFocus[ \t]*=[ \t]*([^\r\n]*)$')
_FOCUS_PACKAGE = re.compile(r'(?:^|\s)([A-Za-z][\w.]*)/[\w.$]+')
_KEYGUARD = re.compile(r'(?:\bisKeyguardShowing|\bmShowingLockscreen|\bmDreamingLockscreen|\bKeyguardShowing)'
                       r'\s*=\s*(true|false)\b')
_INSTRUMENTATION = re.compile(r'^instrumentation:(\S+)\s+\(target=([^)]+)\)', re.MULTILINE)


def parse_foreground(text: str) -> str | None:
    # A resumed/background activity does not establish which window is currently visible.
    current = _CURRENT_FOCUS.findall(text)
    matches = [_FOCUS_PACKAGE.search(value) for value in current]
    if not matches or any(match is None for match in matches):
        return None
    packages = {match.group(1) for match in matches if match}
    return next(iter(packages)) if len(packages) == 1 else None


def parse_keyguard_showing(text: str) -> bool:
    """Unknown or contradictory state is treated as locked, not as permission to capture."""
    flags = _KEYGUARD.findall(text)
    return not flags or 'true' in flags


def parse_instrumentations(text: str) -> dict[str, str]:
    return dict(_INSTRUMENTATION.findall(text))


def is_wireless(serial: str | None) -> bool:
    return bool(serial) and (':' in serial or '._adb-tls-connect.' in serial)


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
        self._verified_runners: set[str] = set()
        proc.register_sensitive(serial, 'device')

    def _base(self) -> list[str]:
        return [self.executable] + (['-s', self.serial] if self.serial else [])

    def run(self, *args: str, timeout: float = 60, check: bool = True) -> proc.Completed:
        result = proc.run(self._base() + list(args), timeout=timeout, log=self.log, log_output=not is_private(args))
        if check and not result.ok:
            detail = '[private output withheld]' if is_private(args) else proc.redact(result.output.strip()[-300:])
            raise DeviceError(f'adb {proc.redact(" ".join(args[:3]))} failed ({result.returncode}): {detail}')
        return result

    def shell(self, command: str, timeout: float = 60, check: bool = True) -> str:
        return self.run('shell', command, timeout=timeout, check=check).output

    # ------------------------------------------------------------------ discovery
    def devices(self) -> list[Device]:
        # Discovery precedes registration of serials: never log the raw device list.
        result = proc.run([self.executable, 'devices', '-l'], timeout=30, log=self.log, log_output=False)
        if not result.ok:
            raise DeviceError('ADB device discovery failed')
        devices = parse_devices(result.output)
        for device in devices:
            proc.register_sensitive(device.serial, 'device')
        return devices

    def connect(self, address: str) -> None:
        proc.register_sensitive(address, 'adb-address')
        output = proc.run([self.executable, 'connect', address], timeout=30, log=self.log).output
        if 'connected' not in output or 'cannot' in output or 'failed' in output:
            raise DeviceError(f'Wireless ADB connect failed: {proc.redact(output.strip())}')

    def pair(self, address: str, code: str) -> None:
        proc.register_sensitive(address, 'adb-address')
        proc.register_sensitive(code, 'pairing-code')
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
        result['connection'] = 'wireless' if is_wireless(self.serial) else 'usb-or-emulator'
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
    def installed_state(self, package: str) -> bool | None:
        """True/False when the package manager answered, None when it could not be asked."""
        result = self.run('shell', f'pm list packages {package}; echo rc=$?', timeout=30, check=False)
        lines = [line.strip() for line in result.output.splitlines()]
        if not result.ok or 'rc=0' not in lines or any('Exception' in line or 'Error' in line for line in lines):
            return None
        return f'package:{package}' in lines

    def is_installed(self, package: str) -> bool:
        return self.installed_state(package) is True

    def package_version(self, package: str) -> str | None:
        output = self.shell(f'dumpsys package {package}', timeout=30, check=False)
        match = re.search(r'versionName=(\S+)', output)
        return match.group(1) if match else None

    def install(self, apk: Path, package: str) -> None:
        """Callers must have verified the APK's real package (apk.verify) first."""
        require_mutable(package)
        self.run('install', '-r', '-t', str(apk), timeout=300)
        self._verified_runners.clear()

    def uninstall(self, package: str) -> bool:
        """Returns True only when adb reports Success and the package is really gone."""
        require_mutable(package)
        result = self.run('uninstall', package, timeout=120, check=False)
        return result.ok and 'Success' in result.output and self.installed_state(package) is False

    def verify_runner(self, runner: str) -> str:
        """Check on the device that the runner exists and instruments an isolated QA package."""
        package = runner.split('/', 1)[0]
        require_mutable(package)
        if runner in self._verified_runners:
            return package
        targets = parse_instrumentations(self.shell('pm list instrumentation', timeout=30, check=False))
        target = targets.get(runner)
        if target is None:
            raise DeviceError(f'Instrumentation {runner} is not installed')
        if target == PRODUCTION_PACKAGE or target not in MUTABLE_PACKAGES:
            raise UnsafePackage(f'{runner} targets {target}; only isolated QA packages may be instrumented')
        self._verified_runners.add(runner)
        return target

    def instrument(self, runner: str, args: dict[str, str], timeout: float) -> proc.Completed:
        if args.get('offline') == 'true' and 'allowModelDownload' in args:
            raise UnsafeArguments('allowModelDownload must never be combined with offline=true')
        for key, value in args.items():
            if not re.fullmatch(r'[\w.#,:-]+', key + value):
                raise UnsafeArguments(f'Unsafe instrumentation argument {key}={value}')
        self.verify_runner(runner)
        command = 'am instrument -r -w ' + ' '.join(f'-e {k} {v}' for k, v in args.items()) + f' {runner}'
        return self.run('shell', command, timeout=timeout, check=False)

    # ------------------------------------------------------------------ evidence
    def device_time(self) -> str:
        return self.shell("date '+%m-%d %H:%M:%S.000'", timeout=20, check=False).strip()

    def package_uid(self, package: str) -> str:
        require_mutable(package)
        result = self.run('shell', f'pm list packages -U {package}', timeout=30, check=False)
        match = re.search(r'^package:' + re.escape(package) + r'\s+uid:(\d+)\s*$',
                          result.output, re.MULTILINE)
        if not result.ok or not match:
            raise DeviceError('Cannot identify QA package UID; device Logcat not collected')
        return match.group(1)

    def logcat_since(self, since: str, destination: Path, *, package: str | None = None,
                     run_id: str = '', test_id: str = '', mode: str = '') -> Path:
        # On a physical phone require device-side UID filtering, not tags alone.
        args = ['logcat', '-d', '-v', 'threadtime'] + (['-T', f"'{since}'"] if since else [])
        if package:
            args += ['--uid=' + self.package_uid(package)]
        result = self.run(*args, timeout=120, check=False)
        if not result.ok:
            raise DeviceError('Logcat command failed; no raw output saved')
        destination.parent.mkdir(parents=True, exist_ok=True)
        filtered = (parsers.filter_device_logcat(result.output, run_id, test_id, mode) if package else
                    parsers.filter_logcat(result.output, LOG_PACKAGES, LOG_TAGS))
        destination.write_text(proc.redact(filtered), encoding='utf-8')
        return destination

    def keyguard_showing(self) -> bool:
        result = self.run('shell', 'dumpsys window', timeout=30, check=False)
        return not result.ok or parse_keyguard_showing(result.output)

    def foreground_package(self) -> str | None:
        result = self.run('shell', 'dumpsys window', timeout=30, check=False)
        return parse_foreground(result.output) if result.ok else None

    def screenshot_bytes(self) -> bytes:
        """Physical captures use stdout only; no temporary device or host files."""
        data = proc.run_private_binary(self._base() + ['exec-out', 'screencap', '-p'], timeout=30)
        if not data.startswith(b'\x89PNG\r\n\x1a\n') or len(data) <= 8:
            raise DeviceError('Invalid screenshot data')
        return data

    def screenshot(self, destination: Path, tag: str = 'shot') -> Path:
        """tag makes the on-device temp file unique per run and test, so parallel runs never share it."""
        if not re.fullmatch(r'[\w.-]{1,120}', tag):
            raise UnsafeArguments(f'Unsafe screenshot tag {tag!r}')
        destination.parent.mkdir(parents=True, exist_ok=True)
        remote = f'/data/local/tmp/ajnotes-qa-{tag}.png'
        try:
            self.shell(f'screencap -p {remote}', timeout=30)
            result = self.run('pull', remote, str(destination), timeout=60)
            if not result.ok:
                raise DeviceError('Screenshot pull failed')
        finally:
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
    def _setting(self, namespace: str, key: str) -> str:
        return self.shell(f'settings get {namespace} {key}', timeout=20, check=False).strip()

    def airplane_mode(self) -> bool | None:
        return {'1': True, '0': False}.get(self._setting('global', 'airplane_mode_on'))

    def wifi_enabled(self) -> bool | None:
        return {'1': True, '2': True, '0': False}.get(self._setting('global', 'wifi_on'))

    def mobile_data_enabled(self) -> bool | None:
        return {'1': True, '0': False}.get(self._setting('global', 'mobile_data'))

    def set_airplane_mode(self, enabled: bool) -> None:
        state = 'enable' if enabled else 'disable'
        self.shell(f'cmd connectivity airplane-mode {state}', timeout=30)
        time.sleep(3)
        if self.airplane_mode() is not enabled:
            raise DeviceError(f'Could not {state} airplane mode (Android 11+ needed for adb control)')

    def set_wifi(self, enabled: bool) -> None:
        self.shell(f'svc wifi {"enable" if enabled else "disable"}', timeout=30)

    def set_mobile_data(self, enabled: bool) -> None:
        self.shell(f'svc data {"enable" if enabled else "disable"}', timeout=30)

    def network_reachable(self) -> bool | None:
        """True if a probe answers; False only for valid no-reply exit codes, otherwise unknown."""
        unknown = False
        for target in ('8.8.8.8', 'connectivitycheck.gstatic.com'):
            result = self.run('shell', f'ping -c 1 -W 3 {target} 2>&1; echo rc=$?',
                              timeout=30, check=False)
            match = re.search(r'^rc=(\d+)\s*$', result.output, re.MULTILINE)
            if not result.ok or not match:
                unknown = True
                continue
            if match.group(1) == '0':
                return True
            if match.group(1) != '1' or re.search(
                    r'not found|permission denied|invalid option|usage:|operation not permitted',
                    result.output, re.IGNORECASE):
                unknown = True
        return None if unknown else False

    def has_default_route(self) -> bool | None:
        """Inspect both address families; only explicit network-unreachable results prove no route."""
        unknown = False
        for command in ('ip route get 8.8.8.8', 'ip -6 route get 2001:4860:4860::8888'):
            result = self.run('shell', command + ' 2>&1; echo rc=$?', timeout=30, check=False)
            match = re.search(r'^rc=(\d+)\s*$', result.output, re.MULTILINE)
            if not result.ok or not match:
                unknown = True
                continue
            if match.group(1) == '0' and (' via ' in result.output or ' dev ' in result.output):
                return True
            if match.group(1) != '2' or not re.search(
                    r'network is unreachable|no route to host', result.output, re.IGNORECASE):
                unknown = True
        return None if unknown else False

    def night_mode(self) -> str:
        return self.shell('cmd uimode night', timeout=20, check=False).strip()

    def set_night_mode(self, dark: bool) -> None:
        self.shell(f'cmd uimode night {"yes" if dark else "no"}', timeout=20)

    def restore_night_mode(self, reported: str) -> None:
        """Restore from `cmd uimode night` output such as "Night mode: auto" and verify it stuck."""
        value = night_value(reported)
        if value is None:
            raise DeviceError(f'Unknown original night mode {reported!r}; left as is')
        self.shell(f'cmd uimode night {value}', timeout=20)
        if night_value(self.night_mode()) != value:
            raise DeviceError(f'Night mode did not return to {value}')


def night_value(reported: str) -> str | None:
    value = reported.rsplit(':', 1)[-1].strip().lower()
    return value if value in ('yes', 'no', 'auto', 'custom') else None
