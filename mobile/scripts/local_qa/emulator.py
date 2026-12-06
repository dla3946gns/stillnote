"""Create (only if absent), start, wait for and stop the dedicated QA emulator.

Existing AVDs and their user data are never modified or deleted. Only an emulator process started
by this module is stopped at the end.
"""
from __future__ import annotations

import socket
import subprocess
import time
from pathlib import Path

from . import proc
from .adb import Adb
from .android_env import QA_AVD_NAME, Sdk, list_avds, system_image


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


def ensure_avd(sdk: Sdk, name: str = QA_AVD_NAME, image: str | None = None, log: Path | None = None,
               device_profile: str = 'pixel_6') -> str:
    """Return the AVD name; create it only if it does not exist. Never uses --force."""
    image = image or system_image()
    if name in list_avds(sdk):
        return 'reused'
    if not sdk.avdmanager:
        raise EmulatorError('avdmanager not found; run setup-qa.ps1 -Install')
    if not sdk.has_system_image(image):
        raise EmulatorError(f'System image missing: {image}. Run setup-qa.ps1 -Install '
                            f'(or sdkmanager "{image}") — it is not downloaded implicitly.')
    result = proc.run([sdk.avdmanager, 'create', 'avd', '--name', name, '--package', image,
                       '--device', device_profile], timeout=300, log=log, input_text='no\n')
    if not result.ok or name not in list_avds(sdk):
        raise EmulatorError(f'AVD creation failed: {result.output.strip()[-300:]}')
    return 'created'


class RunningEmulator:
    def __init__(self, process: subprocess.Popen, serial: str):
        self.process, self.serial = process, serial

    def stop(self, adb: Adb, timeout: float = 60) -> None:
        if self.process.poll() is not None:
            return
        try:
            adb.run('emu', 'kill', timeout=30, check=False)
            self.process.wait(timeout=timeout)
        except (subprocess.TimeoutExpired, proc.CommandTimeout):
            self.process.kill()
            self.process.wait(timeout=30)


def start(sdk: Sdk, adb_exe: str, *, name: str = QA_AVD_NAME, headless: bool, log: Path,
          boot_timeout: float) -> tuple[RunningEmulator, Adb]:
    if not sdk.emulator:
        raise EmulatorError('Android Emulator not installed')
    port = free_port_pair()
    serial = f'emulator-{port}'
    command = [sdk.emulator, '-avd', name, '-port', str(port), '-no-snapshot-save', '-no-boot-anim',
               '-no-audio', '-gpu', 'swiftshader_indirect', '-netdelay', 'none', '-netspeed', 'full']
    if headless:
        command.append('-no-window')
    process = proc.start_background(command, log)
    emulator = RunningEmulator(process, serial)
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
    """Port of run-emulator-ui-tests.sh: suppress crash dialogs, unlock, select a real IME."""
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
