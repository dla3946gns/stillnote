"""Command-line entry used by setup-qa.ps1 / run-qa.ps1. Run as `python -m local_qa.cli <command>`."""
from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import platform
import sys
import unittest
import uuid
from pathlib import Path

from . import android_env, appium_android, ios, proc, reports, setup, suites
from .results import ExitCode, Failure, Mode, Recorder, RunContext, Status, TestCase


def repo_root() -> Path:
    return Path(__file__).resolve().parents[3]


def git(repo: Path, *args: str) -> str:
    try:
        result = proc.run(['git', '-C', str(repo), *args], timeout=30)
        return result.output.strip() if result.ok else ''
    except (proc.ToolMissing, proc.CommandTimeout):
        return ''


def scrub_path(value: str) -> str:
    """Hide the Windows user name in paths that end up in reports."""
    home = str(Path.home())
    return value.replace(home, '~') if home and home != '/' else value


def make_context(repo: Path, target: str, suite: str, strict: bool) -> RunContext:
    # Untracked files count too: they can change what Gradle builds. Ignored files (.qa-local/) do not.
    status = git(repo, 'status', '--porcelain', '--untracked-files=normal')
    java = android_env.java_command()
    java_version = ''
    if java:
        try:
            java_version = (proc.run([java, '-version'], timeout=30).output.strip().splitlines() or [''])[0]
        except (proc.ToolMissing, proc.CommandTimeout):
            java_version = 'unavailable'
    sdk = android_env.find_sdk(repo / 'mobile')
    return RunContext(
        run_id=dt.datetime.now().strftime('%Y%m%d-%H%M%S') + '-' + uuid.uuid4().hex[:6],
        target=target, suite=suite,
        commit_sha=git(repo, 'rev-parse', 'HEAD') or 'unknown',
        commit_dirty=bool(status),
        branch=git(repo, 'rev-parse', '--abbrev-ref', 'HEAD') or 'unknown',
        started_at=dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds'),
        environment={
            'host.os': f'{platform.system()} {platform.release()} ({platform.machine()})',
            'host.python': platform.python_version(),
            'host.java': java_version,
            'android.sdk': scrub_path(str(sdk.root)) if sdk.root else 'not found',
            'android.emulatorAbi': android_env.host_abi(),
            'git.describe': git(repo, 'describe', '--always', '--dirty', '--abbrev=12') or 'unknown',
            'git.changedFiles': str(len([line for line in status.splitlines() if line.strip()])),
        },
        strict=strict,
    )


def output_dir(repo: Path, context: RunContext) -> Path:
    path = repo / '.qa-local' / 'results' / f'{context.run_id}-{context.target}-{context.suite}'
    path.mkdir(parents=True, exist_ok=True)
    return path


def finish(recorder: Recorder, output: Path) -> int:
    for problem in proc.finalize_background_logs(output):
        recorder.artifact_error(problem)
    proc.sanitize_tree(output)   # child-process logs (emulator, Appium, Gradle) are redacted too
    document = reports.write_all(recorder, output)
    counts = document['counts']
    print(f"\nVerdict: {document['verdict']} (exit {document['exitCode']})")
    print(f"passed={counts['passed']} failed={counts['failed']} not_run={counts['not_run']} "
          f"skipped={counts['skipped']} total={counts['total']}")
    for case in recorder.cases:
        if case.status in (Status.FAILED, Status.NOT_RUN):
            print(proc.redact(f'  [{case.status.value}] {case.id}: {case.failure_reason}'))
    print(proc.redact(f'Reports: {output}'))
    return document['exitCode']


def cmd_doctor(args: argparse.Namespace) -> int:
    repo = repo_root()
    checks = android_env.doctor(repo / 'mobile', repo / '.qa-local')
    if args.json:
        print(json.dumps([c.__dict__ for c in checks], ensure_ascii=False, indent=2))
    else:
        for check in checks:
            mark = 'OK ' if check.ok else ('-- ' if check.optional else 'NO ')
            print(proc.redact(f'[{mark}] {check.name}: {scrub_path(check.detail)}'))
            if not check.ok and check.fix:
                print(f'       fix: {check.fix}' + ('  (administrator rights required)' if check.needs_admin else ''))
    required_missing = [c for c in checks if not c.ok and not c.optional]
    return int(ExitCode.ENVIRONMENT) if required_missing else 0


def cmd_setup(args: argparse.Namespace) -> int:
    repo = repo_root()
    try:
        actions = setup.install(repo, accept_licenses=args.accept_licenses, skip_appium=args.skip_appium,
                                cmdline_tools_url=args.cmdline_tools_url,
                                cmdline_tools_sha256=args.cmdline_tools_sha256,
                                with_system_image=not args.no_system_image)
    except (proc.ToolMissing, OSError, ValueError, RuntimeError, proc.CommandTimeout) as error:
        print(proc.redact(f'Setup failed: {error}'), file=sys.stderr)
        return int(ExitCode.ENVIRONMENT)
    for action in actions:
        print(proc.redact(f'- {scrub_path(action)}'))
    return cmd_doctor(argparse.Namespace(json=False))


def cmd_run(args: argparse.Namespace) -> int:
    repo = repo_root()
    options = suites.Options(
        target=args.target or ('Host' if args.suite == 'Unit' else 'Emulator'), suite=args.suite,
        serial=args.serial, connect=args.connect, pair=args.pair, allow_model_download=args.allow_model_download,
        headless=args.headless, keep_emulator=args.keep_emulator, keep_apps=args.keep_apps,
        skip_build=args.skip_build, skip_appium=args.skip_appium, strict=args.strict,
        allow_qa_app_replace=args.allow_qa_app_replace, allow_device_screenshots=args.allow_device_screenshots,
        build_timeout=args.build_timeout, test_timeout=args.test_timeout, boot_timeout=args.boot_timeout)
    try:
        suites.validate(options)
    except suites.UsageError as error:
        print(f'Usage error: {error}', file=sys.stderr)
        return int(ExitCode.USAGE)
    for value, label in ((args.serial, 'device'), (args.connect, 'adb-address'), (args.pair, 'adb-address'),
                         (args.udid, 'udid')):
        proc.register_sensitive(value, label)
    context = make_context(repo, options.target, options.suite, options.strict)
    if options.allow_model_download:
        context.environment['ai.modelDownloadConsent'] = 'explicit (-AllowModelDownload)'
    recorder = Recorder(context)
    output = output_dir(repo, context)
    session = suites.Session(repo, options, output, recorder)
    try:
        if options.target == 'iOS':
            ios.run(session, args.udid, args.ios_version)
        else:
            if options.suite == 'Unit' or options.target == 'Host':
                suites.run_unit(session)
            if options.target in ('Emulator', 'Device') and options.suite != 'Unit':
                suites.run_device_suites(session, appium_android.run)
    except KeyboardInterrupt:
        recorder.add(TestCase('RUN-INTERRUPTED', '사용자 중단', 'run', Mode.PROBE, '끝까지 실행')).not_run(
            'Ctrl+C로 중단됨', Failure.TIMEOUT)
    except Exception as error:  # automation bug: still write what we have
        recorder.add(TestCase('RUN-INTERNAL', '자동화 내부 오류', 'run', Mode.PROBE, '오류 없이 실행')).failed(
            proc.redact(f'{type(error).__name__}: {error}'), Failure.INTERNAL)
        return finish(recorder, output)
    return finish(recorder, output)


def cmd_selftest(args: argparse.Namespace) -> int:
    """Unit tests of this automation, reported in the same format as product tests."""
    repo = repo_root()
    context = make_context(repo, 'Host', 'SelfTest', strict=True)
    recorder = Recorder(context)
    output = output_dir(repo, context)
    tests_dir = Path(__file__).resolve().parent / 'tests'
    suite = unittest.defaultTestLoader.discover(str(tests_dir), top_level_dir=str(tests_dir.parents[1]))

    class Collect(unittest.TextTestResult):
        def __init__(self, *a, **k):
            super().__init__(*a, **k)
            self.outcomes: list[tuple[str, str, str]] = []

        def addSuccess(self, test):
            super().addSuccess(test)
            self.outcomes.append((test.id(), 'passed', ''))

        def addFailure(self, test, err):
            super().addFailure(test, err)
            self.outcomes.append((test.id(), 'failed', self._exc_info_to_string(err, test).splitlines()[-1]))

        def addError(self, test, err):
            super().addError(test, err)
            self.outcomes.append((test.id(), 'failed', self._exc_info_to_string(err, test).splitlines()[-1]))

        def addSkip(self, test, reason):
            super().addSkip(test, reason)
            self.outcomes.append((test.id(), 'skipped', reason))

    runner = unittest.TextTestRunner(resultclass=Collect, verbosity=1 if args.quiet else 2, stream=sys.stdout)
    result = runner.run(suite)
    for test_id, status, message in result.outcomes:
        case = recorder.add(TestCase('SELF-' + test_id.split('.', 2)[-1], test_id.rsplit('.', 1)[-1],
                                     'automation-selftest', Mode.HOST, 'QA 자동화 단위 테스트 통과'))
        {'passed': lambda: case.passed(), 'failed': lambda: case.failed(message),
         'skipped': lambda: case.skipped(message)}[status]()
    return finish(recorder, output)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog='local_qa')
    commands = parser.add_subparsers(dest='command', required=True)
    doctor = commands.add_parser('doctor')
    doctor.add_argument('--json', action='store_true')
    doctor.set_defaults(func=cmd_doctor)
    setup_cmd = commands.add_parser('setup')
    setup_cmd.add_argument('--accept-licenses', action='store_true')
    setup_cmd.add_argument('--skip-appium', action='store_true')
    setup_cmd.add_argument('--no-system-image', action='store_true')
    setup_cmd.add_argument('--cmdline-tools-url', default=setup.CMDLINE_TOOLS_URL)
    setup_cmd.add_argument('--cmdline-tools-sha256')
    setup_cmd.set_defaults(func=cmd_setup)
    run = commands.add_parser('run')
    run.add_argument('--target', choices=suites.TARGETS)
    run.add_argument('--suite', choices=suites.SUITES, default='All')
    run.add_argument('--serial')
    run.add_argument('--connect', help='host:port for wireless ADB')
    run.add_argument('--pair', help='host:port for wireless pairing; code from QA_ADB_PAIRING_CODE')
    run.add_argument('--allow-model-download', action='store_true')
    run.add_argument('--allow-qa-app-replace', action='store_true')
    run.add_argument('--allow-device-screenshots', action='store_true')
    run.add_argument('--headless', action='store_true')
    run.add_argument('--keep-emulator', action='store_true')
    run.add_argument('--keep-apps', action='store_true')
    run.add_argument('--skip-build', action='store_true')
    run.add_argument('--skip-appium', action='store_true')
    run.add_argument('--strict', action='store_true')
    run.add_argument('--udid')
    run.add_argument('--ios-version')
    run.add_argument('--build-timeout', type=float, default=float(os.environ.get('QA_BUILD_TIMEOUT', 3600)))
    run.add_argument('--test-timeout', type=float, default=float(os.environ.get('QA_TEST_TIMEOUT', 900)))
    run.add_argument('--boot-timeout', type=float, default=float(os.environ.get('QA_BOOT_TIMEOUT', 600)))
    run.set_defaults(func=cmd_run)
    selftest = commands.add_parser('selftest')
    selftest.add_argument('--quiet', action='store_true')
    selftest.set_defaults(func=cmd_selftest)
    return parser


MIN_PYTHON = (3, 10)


def main(argv: list[str] | None = None) -> int:
    if sys.version_info[:2] < MIN_PYTHON:
        print(f'Python {MIN_PYTHON[0]}.{MIN_PYTHON[1]}+ is required (found {platform.python_version()})',
              file=sys.stderr)
        return int(ExitCode.ENVIRONMENT)
    proc.register_sensitive(str(Path.home()) if str(Path.home()) not in ('/', '') else None, 'home')
    parser = build_parser()
    try:
        args = parser.parse_args(argv)
    except SystemExit as exit_:
        return int(ExitCode.USAGE) if exit_.code else 0
    return args.func(args)


if __name__ == '__main__':
    sys.exit(main())
