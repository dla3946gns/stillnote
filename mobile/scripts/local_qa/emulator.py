"""Create (only if absent), start, wait for and stop the dedicated QA emulator.

The QA AVD lives in its own AVD home (`.qa-local/avd`, via ANDROID_AVD_HOME), so the owner's AVDs in
~/.android/avd are never listed, reused, modified or deleted. An AVD is reused only when it carries the
ownership marker written at creation and its files sit inside that home. Only an emulator process
started by this module is stopped at the end.
"""
from __future__ import annotations

import datetime as dt
import json
import os
import socket
import subprocess
import time
from pathlib import Path

from . import proc
from .adb import Adb
from .android_env import QA_AVD_NAME, Sdk, avd_env, list_avds, system_image

OWNER = 'ajnotes-local-qa'
MARKER = 'ajnotes-qa-owner.json'


class EmulatorError(RuntimeError):
    pass


def free_port_pair(start: int = 5600, end: int = 5680) -> int:
    """Even console port whose adb port (+1) is also free. Avoids the default 5554 of user emulators."""
    for port in range(start, end, 2):
        if all(_free(p) for p in (port, port + 1)):
            return port
    raise EmulatorError('No free emulator port in 5600-5680')


def _free(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        return sock.connect_ex(('127.0.0.1', port)) != 0


def avd_dir(home: Path, name: str = QA_AVD_NAME) -> Path:
    return home / f'{name}.avd'


def is_link(path: Path) -> bool:
    """Symbolic link or (on Windows) a directory junction."""
    junction = getattr(path, 'is_junction', None)   # Python 3.12+
    if path.is_symlink() or bool(junction and junction()):
        return True
    # Older Pythons do not see junctions: the last path component must resolve to itself.
    expected = os.path.join(os.path.realpath(path.parent), path.name)
    return path.exists() and os.path.normcase(os.path.realpath(path)) != os.path.normcase(expected)


def check_real_location(home: Path, name: str = QA_AVD_NAME) -> None:
    """The AVD home and the AVD folder must be real folders, and the AVD must really sit inside the home."""
    directory = avd_dir(home, name)
    for path in (home.parent, home, directory):
        if is_link(path):
            raise EmulatorError(f'{path} is a symbolic link or junction; refusing to use it as the QA AVD')
    real_home = os.path.normcase(os.path.realpath(home))
    real_dir = os.path.normcase(os.path.realpath(directory))
    if os.path.commonpath([real_home, real_dir]) != real_home:
        raise EmulatorError(f'{directory} resolves outside the QA AVD home')


def check_ownership(home: Path, name: str = QA_AVD_NAME) -> None:
    """Raise unless the AVD in `home` was created by this automation and points inside `home`."""
    check_real_location(home, name)
    directory = avd_dir(home, name)
    marker = directory / MARKER
    if not marker.is_file():
        raise EmulatorError(f'{directory} exists but has no {MARKER}; refusing to reuse an AVD this '
                            'automation did not create. Move it away or choose another QA home.')
    data = json.loads(marker.read_text(encoding='utf-8'))
    if data.get('owner') != OWNER or data.get('name') != name:
        raise EmulatorError(f'{marker} does not belong to {OWNER}/{name}')
    ini = home / f'{name}.ini'
    if ini.is_file():
        if is_link(ini):
            raise EmulatorError(f'{ini} is a link; refusing to use it')
        for line in ini.read_text(encoding='utf-8', errors='replace').splitlines():
            if line.startswith('path='):
                target = os.path.normcase(os.path.realpath(line.split('=', 1)[1].strip()))
                if target != os.path.normcase(os.path.realpath(directory)):
                    raise EmulatorError(f'{ini} points outside the QA AVD home ({target})')


def ensure_avd(sdk: Sdk, home: Path, name: str = QA_AVD_NAME, image: str | None = None, log: Path | None = None,
               device_profile: str = 'pixel_6') -> str:
    """Return 'reused' or 'created'. Never uses --force and never touches other AVD homes."""
    image = image or system_image()
    home.mkdir(parents=True, exist_ok=True)
    if is_link(home):
        raise EmulatorError(f'{home} is a symbolic link or junction; refusing to use it as the QA AVD home')
    if avd_dir(home, name).exists() or (home / f'{name}.ini').exists():
        check_ownership(home, name)
        if name not in list_avds(sdk, home):
            raise EmulatorError(f'QA AVD files exist but the emulator does not list {name}')
        return 'reused'
    if not sdk.avdmanager:
        raise EmulatorError('avdmanager not found; run setup-qa.ps1 -Install')
    if not sdk.has_system_image(image):
        raise EmulatorError(f'System image missing: {image}. Run setup-qa.ps1 -Install '
                            f'(or sdkmanager "{image}") — it is not downloaded implicitly.')
    result = proc.run([sdk.avdmanager, 'create', 'avd', '--name', name, '--package', image,
                       '--device', device_profile, '--path', str(avd_dir(home, name))],
                      timeout=300, log=log, input_text='no\n', env=avd_env(home))
    if not result.ok or not avd_dir(home, name).is_dir():
        raise EmulatorError(f'AVD creation failed: {result.output.strip()[-300:]}')
    (avd_dir(home, name) / MARKER).write_text(json.dumps({
        'owner': OWNER, 'name': name, 'image': image,
        'created': dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds'),
    }), encoding='utf-8')
    if name not in list_avds(sdk, home):
        raise EmulatorError(f'AVD {name} was created but is not listed in {home}')
    return 'created'


class AvdLock:
    """Exclusive lock so two QA runs never boot the same AVD (created atomically with O_EXCL)."""

    def __init__(self, home: Path, name: str, owner: str):
        self.path = home / f'{name}.qa-lock'
        self._released = False
        try:
            descriptor = os.open(self.path, os.O_CREAT | os.O_EXCL | os.O_WRONLY)
        except FileExistsError:
            raise EmulatorError(f'Another QA run is using {name} ({self.path}). If no run is active, delete that '
                                'file and retry.') from None
        with os.fdopen(descriptor, 'w', encoding='utf-8') as stream:
            json.dump({'owner': owner, 'pid': os.getpid()}, stream)

    def release(self) -> None:
        if self._released:
            return
        self._released = True
        try:
            self.path.unlink()
        except FileNotFoundError:
            pass


class RunningEmulator:
    def __init__(self, process: subprocess.Popen, serial: str, lock: AvdLock | None = None):
        self.process, self.serial, self.lock = process, serial, lock

    def stop(self, adb: Adb, timeout: float = 60) -> None:
        try:
            if self.process.poll() is not None:
                return
            try:
                adb.run('emu', 'kill', timeout=30, check=False)
                self.process.wait(timeout=timeout)
            except (subprocess.TimeoutExpired, proc.CommandTimeout):
                self.process.kill()
                self.process.wait(timeout=30)
        finally:
            if self.lock and self.process.poll() is not None:
                self.lock.release()


def running_avd_serials(adb_exe: str, name: str) -> list[str]:
    """Serials of emulators already running this AVD (started by anyone)."""
    probe = Adb(adb_exe)
    serials = []
    for device in probe.devices():
        if device.is_emulator and device.state == 'device':
            output = Adb(adb_exe, device.serial).run('emu', 'avd', 'name', timeout=20, check=False).output
            if output.strip().splitlines()[:1] == [name]:
                serials.append(device.serial)
    return serials


def start(sdk: Sdk, adb_exe: str, *, home: Path, name: str = QA_AVD_NAME, headless: bool, log: Path,
          boot_timeout: float, lock: AvdLock | None = None) -> tuple[RunningEmulator, Adb]:
    if lock is None:
        check_ownership(home, name)
        lock = AvdLock(home, name, owner=str(log.parent.parent.name))
    try:
        if not sdk.emulator:
            raise EmulatorError('Android Emulator not installed')
        check_ownership(home, name)
        if running_avd_serials(adb_exe, name):
            raise EmulatorError(f'{name} is already running; stop it before starting a QA run')
        port = free_port_pair()
    except BaseException:
        lock.release()
        raise
    serial = f'emulator-{port}'
    command = [sdk.emulator, '-avd', name, '-port', str(port), '-no-snapshot-save', '-no-boot-anim',
               '-no-audio', '-gpu', 'swiftshader_indirect', '-netdelay', 'none', '-netspeed', 'full']
    if headless:
        command.append('-no-window')
    try:
        process = proc.start_background(command, log, env=avd_env(home))
    except BaseException:
        lock.release()
        raise
    emulator = RunningEmulator(process, serial, lock)
    adb = Adb(adb_exe, serial, log)
    try:
        deadline = time.monotonic() + boot_timeout
        while time.monotonic() < deadline:
            if process.poll() is not None:
                raise EmulatorError(f'Emulator exited early with code {process.returncode}; see {log.name}')
            if any(d.serial == serial and d.state == 'device' for d in adb.devices()):
                break
            time.sleep(3)
        else:
            raise proc.CommandTimeout(command, boot_timeout)
        adb.wait_for_boot(max(30.0, deadline - time.monotonic()))
    except BaseException:
        emulator.stop(adb)
        raise
    return emulator, adb


def prepare_for_ui_tests(adb: Adb) -> str:
    """Port of run-emulator-ui-tests.sh: suppress crash dialogs, unlock, select a real IME. Emulator only."""
    if not (adb.serial or '').startswith('emulator-'):
        raise EmulatorError('prepare_for_ui_tests changes global settings and is only allowed on the QA emulator')
    adb.shell('settings put global hide_error_dialogs 1')
    adb.shell('input keyevent KEYCODE_WAKEUP')
    adb.shell('wm dismiss-keyguard', check=False)
    imes = [line.strip() for line in adb.shell('ime list -s').splitlines() if '/' in line]
    preferred = [i for i in imes if i.startswith('com.google.android.inputmethod.latin/')] or \
                [i for i in imes if i.startswith('com.android.inputmethod.latin/')] or imes
    if not preferred:
        raise EmulatorError('The emulator has no input method; keyboard QA is impossible')
    target = preferred[0]
    adb.shell(f'ime enable {target}')
    adb.shell(f'ime set {target}')
    adb.shell('settings put secure show_ime_with_hard_keyboard 1')
    if adb.shell('settings get secure default_input_method').strip() != target:
        raise EmulatorError('IME selection did not stick')
    return target
