"""Test doubles: a scripted ADB and a session in a temporary repository."""
from __future__ import annotations

import tempfile
from pathlib import Path

from local_qa import proc, suites
from local_qa.adb import Adb
from local_qa.results import Recorder, RunContext


def instrumentation_output(cls: str, results: dict[str, str], crash: str = '') -> str:
    """Build `am instrument -r` output. results maps method -> passed|failed|skipped|start-only."""
    code = {'passed': 0, 'failed': -2, 'skipped': -3}
    lines = []
    for method, status in results.items():
        lines += [f'INSTRUMENTATION_STATUS: class={cls}', f'INSTRUMENTATION_STATUS: test={method}',
                  'INSTRUMENTATION_STATUS_CODE: 1']
        if status == 'start-only':
            continue
        lines += [f'INSTRUMENTATION_STATUS: class={cls}', f'INSTRUMENTATION_STATUS: test={method}']
        if status == 'failed':
            lines += ['INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: expected:<a> but was:<b>',
                      '\tat com.example.Test.method(Test.kt:10)']
        lines.append(f'INSTRUMENTATION_STATUS_CODE: {code[status]}')
    if crash:
        lines += [f'INSTRUMENTATION_RESULT: shortMsg={crash}', 'INSTRUMENTATION_CODE: 0']
    else:
        lines += ['INSTRUMENTATION_RESULT: stream=', 'OK', 'INSTRUMENTATION_CODE: -1']
    return '\n'.join(lines) + '\n'


class FakeAdb(Adb):
    """Answers adb calls from a script; records every command for assertions."""

    def __init__(self, serial: str = 'emulator-5600', tests: dict[str, dict[str, str]] | None = None):
        super().__init__('adb', serial)
        self.tests = tests or {}
        self.calls: list[tuple[str, ...]] = []
        self.timeout_on: set[str] = set()
        self.screenshot_fails = False
        self.logcat_text = ''
        self.airplane = '0'
        self.locked = False

    def run(self, *args: str, timeout: float = 60, check: bool = True) -> proc.Completed:
        self.calls.append(args)
        text = ' '.join(args)
        out = ''
        if args[:2] == ('shell', 'date \'+%m-%d %H:%M:%S.000\''):
            out = '12-06 10:00:00.000'
        elif args and args[0] == 'logcat':
            out = self.logcat_text
        elif args[:1] == ('pull',):
            if self.screenshot_fails and args[1].endswith('.png'):
                return proc.Completed(list(args), 1, 'remote object does not exist', 0.1)
            if args[1].endswith('.png'):
                Path(args[2]).write_bytes(b'\x89PNG fake')
        elif text.startswith('shell am instrument'):
            klass = text.split('-e class ', 1)[1].split()[0]
            cls, _, method = klass.partition('#')
            if '-e log true' in text:
                out = instrumentation_output(cls, {m: 'passed' for m in self.tests.get(cls, {})})
            else:
                if klass in self.timeout_on:
                    raise proc.CommandTimeout(['adb'], timeout, 'partial')
                status = self.tests.get(cls, {}).get(method, 'failed')
                out = instrumentation_output(cls, {method: status})
        elif text.startswith('shell dumpsys window'):
            out = 'isKeyguardShowing=true' if self.locked else 'isKeyguardShowing=false'
        elif text.startswith('shell settings get global airplane_mode_on'):
            out = self.airplane
        elif text.startswith('shell cmd connectivity airplane-mode'):
            self.airplane = '1' if 'enable' in text else '0'
        elif text.startswith('shell cmd uimode night') and len(args) == 2 and args[1] == 'cmd uimode night':
            out = 'Night mode: auto'
        return proc.Completed(list(args), 0, out, 0.01)

    def devices(self):
        return []


def make_session(target: str = 'Emulator', suite: str = 'All', **options) -> suites.Session:
    temp = Path(tempfile.mkdtemp(prefix='qa-test-'))
    (temp / 'mobile').mkdir()
    context = RunContext('run-1', target, suite, 'abc123', False, 'work', '2026-12-06T00:00:00+00:00')
    opts = suites.Options(target=target, suite=suite, **options)
    return suites.Session(temp, opts, temp / 'out', Recorder(context))
