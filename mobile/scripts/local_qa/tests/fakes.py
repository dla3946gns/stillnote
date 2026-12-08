"""Test doubles: a scripted ADB device and a session in a temporary repository."""
from __future__ import annotations

import re
import tempfile
from pathlib import Path

from local_qa import catalog, proc, suites
from local_qa.adb import AI_LAB, AI_LAB_TEST, QA_APP, QA_APP_TEST, Adb
from local_qa.results import Recorder, RunContext

RUNNERS = {
    catalog.APP_RUNNER: QA_APP,
    catalog.AILAB_RUNNER: AI_LAB,
}


def instrumentation_output(cls: str, results: dict[str, str], crash: str = '', code: int | None = None) -> str:
    """Build `am instrument -r` output. results maps method -> passed|failed|skipped|start-only|assume-then-ok."""
    status_code = {'passed': [0], 'failed': [-2], 'skipped': [-3], 'assume-then-ok': [-4, 0],
                   'failed-then-ok': [-2, 0]}
    lines = []
    for method, status in results.items():
        lines += [f'INSTRUMENTATION_STATUS: class={cls}', f'INSTRUMENTATION_STATUS: test={method}',
                  'INSTRUMENTATION_STATUS_CODE: 1']
        if status == 'start-only':
            continue
        for value in status_code[status]:
            lines += [f'INSTRUMENTATION_STATUS: class={cls}', f'INSTRUMENTATION_STATUS: test={method}']
            if value in (-2, -4):
                lines += ['INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: expected:<a> but was:<b>',
                          '\tat com.example.Test.method(Test.kt:10)']
            lines.append(f'INSTRUMENTATION_STATUS_CODE: {value}')
    if crash:
        lines += [f'INSTRUMENTATION_RESULT: shortMsg={crash}', f'INSTRUMENTATION_CODE: {0 if code is None else code}']
    else:
        lines += ['INSTRUMENTATION_RESULT: stream=', 'OK', f'INSTRUMENTATION_CODE: {-1 if code is None else code}']
    return '\n'.join(lines) + '\n'


class FakeAdb(Adb):
    """A scripted device. Answers the adb commands the automation uses and records every call."""

    def __init__(self, serial: str = 'emulator-5600', tests: dict[str, dict[str, str]] | None = None):
        super().__init__('adb', serial)
        self.tests = tests or {}
        self.calls: list[tuple[str, ...]] = []
        self.timeout_on: set[str] = set()
        self.listing_override: dict[str, list[str]] = {}
        self.instrument_code: int | None = None
        self.screenshot_fails = False
        self.events: dict[str, list[str]] = {}       # class -> AI log lines with {run} {test} placeholders
        self.extra_logcat = ''
        self.installed_packages: set[str] = set()
        self.runner_targets = dict(RUNNERS)
        self.airplane, self.wifi, self.data = '0', '1', '1'
        self.online_in_airplane = False
        self.restore_breaks_wifi = False
        self.night = 'auto'
        self.pm_broken = False
        self.airplane_toggle_fails = False
        self.unreadable: set[str] = set()             # settings keys that read back as 'null'
        self.uninstall_fails: set[str] = set()
        self.route_output = None                      # None: derived from network state
        self.locked = False
        self.foreground: str | None = None           # None: follows the last `am start`
        self._last: dict[str, str] = {}

    # Records the package list the automation would see.
    def install(self, apk: Path, package: str) -> None:
        super().install(apk, package)
        self.installed_packages.add(package)

    def run(self, *args: str, timeout: float = 60, check: bool = True) -> proc.Completed:
        self.calls.append(args)
        text = ' '.join(args)
        out, code = '', 0
        if args[:2] == ('shell', "date '+%m-%d %H:%M:%S.000'"):
            out = '12-06 10:00:00.000'
        elif args and args[0] == 'logcat':
            full = self._last.get('class', '')
            cls = full.split('#')[0]
            lines = [t.format(run=self._last.get('qaRunId', ''), test=self._last.get('qaTestId', ''),
                              offline=self._last.get('offline', 'false'))
                     for t in self.events.get(full, self.events.get(cls, []))]
            out = '\n'.join(lines) + '\n' + self.extra_logcat
        elif args[:1] == ('pull',):
            if args[1].endswith('.png'):
                if self.screenshot_fails:
                    return proc.Completed(list(args), 1, 'remote object does not exist', 0.1)
                Path(args[2]).write_bytes(b'\x89PNG fake')
        elif args[:1] == ('install',):
            pass
        elif args[:1] == ('uninstall',):
            if args[1] in self.uninstall_fails:
                out = 'Failure [DELETE_FAILED_INTERNAL_ERROR]'
            else:
                self.installed_packages.discard(args[1])
                out = 'Success'
        elif text == 'shell pm list instrumentation':
            out = '\n'.join(f'instrumentation:{r} (target={t})' for r, t in self.runner_targets.items())
        elif text.startswith('shell pm list packages -U '):
            out = f'package:{text.split()[-1]} uid:10123'
        elif text.startswith('shell pm list packages '):
            package = text.split()[4].rstrip(';')
            if self.pm_broken:
                out = 'Error: Could not access the Package Manager.\nrc=255'
            else:
                out = (f'package:{package}\n' if package in self.installed_packages else '') + 'rc=0'
        elif text.startswith('shell am instrument'):
            out, code = self._instrument(text, timeout)
        elif text.startswith('shell am start -W -n '):
            self._started = text.split('-n ', 1)[1].split('/')[0]
        elif text == 'shell dumpsys window':
            front = self.foreground if self.foreground is not None else getattr(self, '_started', 'com.android.launcher')
            out = (f'isKeyguardShowing={"true" if self.locked else "false"}\n'
                   f'  mCurrentFocus=Window{{1a2b u0 {front}/{front}.MainActivity}}')
        elif text.startswith('shell settings get global '):
            key = text.rsplit(' ', 1)[1]
            values = {'airplane_mode_on': self.airplane, 'wifi_on': self.wifi, 'mobile_data': self.data}
            out = 'null' if key in self.unreadable else values.get(key, 'null')
        elif text.startswith('shell cmd connectivity airplane-mode'):
            if self.airplane_toggle_fails:
                return proc.Completed(list(args), 1, 'Error: airplane mode is restricted', 0.01)
            self.airplane = '1' if 'enable' in text else '0'
        elif args[:3] == ('emu', 'avd', 'name'):
            out = getattr(self, 'avd_name', 'Pixel_8_API_35') + '\nOK'
        elif text.startswith('shell svc wifi'):
            enable = 'enable' in text
            self.wifi = '0' if (enable and self.restore_breaks_wifi) else ('1' if enable else '0')
        elif text.startswith('shell svc data'):
            self.data = '1' if 'enable' in text else '0'
        elif text.startswith(('shell ip route get', 'shell ip -6 route get')):
            offline = self.airplane == '1' and self.wifi == '0' and self.data == '0'
            out = self.route_output if self.route_output is not None else (
                'RTNETLINK answers: Network is unreachable\nrc=2' if offline and not self.online_in_airplane
                else '8.8.8.8 via 192.168.0.1 dev wlan0 src 192.168.0.5\nrc=0')
        elif text.startswith('shell ping'):
            offline = self.airplane == '1' and self.wifi == '0' and self.data == '0'
            out = 'rc=1' if offline and not self.online_in_airplane else 'rc=0'
        elif text == 'shell cmd uimode night':
            out = f'Night mode: {self.night}'
        elif text.startswith('shell cmd uimode night '):
            self.night = text.rsplit(' ', 1)[1]
        return proc.Completed(list(args), code, out, 0.01)

    def screenshot_bytes(self) -> bytes:
        self.calls.append(('exec-out', 'screencap', '-p'))
        if self.screenshot_fails:
            raise RuntimeError('synthetic capture failed')
        return b'\x89PNG\r\n\x1a\n fake'

    def _instrument(self, text: str, timeout: float) -> tuple[str, int]:
        args = dict(re.findall(r'-e (\S+) (\S+)', text))
        klass = args.get('class', '')
        cls, _, method = klass.partition('#')
        if args.get('log') == 'true':
            names = self.listing_override.get(cls, list(self.tests.get(cls, {})))
            return instrumentation_output(cls, {m: 'passed' for m in names}), 0
        self._last = args
        if klass in self.timeout_on:
            raise proc.CommandTimeout(['adb'], timeout, 'partial')
        status = self.tests.get(cls, {}).get(method, 'failed')
        return instrumentation_output(cls, {method: status}, code=self.instrument_code), 0

    def devices(self):
        return []


def make_session(target: str = 'Emulator', suite: str = 'All', **options) -> suites.Session:
    temp = Path(tempfile.mkdtemp(prefix='qa-test-'))
    (temp / 'mobile').mkdir()
    context = RunContext('run-1', target, suite, 'abc123', False, 'work', '2026-12-06T00:00:00+00:00')
    opts = suites.Options(target=target, suite=suite, **options)
    return suites.Session(temp, opts, temp / 'out', Recorder(context))


def write_apks(session: suites.Session) -> None:
    for relative in suites.APKS.values():
        path = session.mobile / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b'apk-' + relative.encode())


def fake_verify(aapt2, apk_path, expected_package, expected_target=None):
    """Stands in for apk.verify (aapt2 is unavailable in unit tests)."""
    return 'f' * 64


__all__ = ['AI_LAB_TEST', 'QA_APP_TEST', 'FakeAdb', 'instrumentation_output', 'make_session', 'write_apks',
           'fake_verify']


def real_ai_events(line, outcome='SUCCESS', inference='COMPLETED', validation='ACCEPTED', mode='ai-real', ms=812):
    events = {}
    for cls, catalog_cases in ((catalog.REAL_CLASS, suites.REAL_EVIDENCE), (catalog.SMOKE_CLASS, suites.SMOKE_EVIDENCE)):
        for method, cases in catalog_cases.items():
            events[f'{cls}#{method}'] = [
                line + f'real mode={mode} run={{run}} test={{test}} pid=1 op={op} case={name} request_id={token} '
                + (f'inference={inference} validation={validation} outcome={outcome} ' if cls == catalog.REAL_CLASS
                   else 'inference=COMPLETED validation=ACCEPTED outcome=SUCCESS ')
                + f'quality=UNVERIFIED ms={ms} pss_kib_before=100 pss_kib_after=120 offline={{offline}}'
                for name, op, token in cases]
    return events
