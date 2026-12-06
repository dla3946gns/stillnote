"""Suite orchestration: build, device acquisition, instrumented/AI/Appium runs, evidence and cleanup."""
from __future__ import annotations

import dataclasses
import os
import re
import shutil
import time
from pathlib import Path
from typing import Callable

from . import android_env, catalog, emulator, parsers, proc
from .adb import AI_LAB, AI_LAB_TEST, Adb, DeviceError, QA_APP, QA_APP_TEST, UnsafePackage
from .results import Failure, Mode, Recorder, Status, TestCase

TARGETS = ('Emulator', 'Device', 'Host', 'iOS')
SUITES = ('All', 'Unit', 'Regression', 'AI', 'Appium')


@dataclasses.dataclass
class Options:
    target: str = 'Emulator'
    suite: str = 'All'
    serial: str | None = None
    connect: str | None = None
    pair: str | None = None
    allow_model_download: bool = False
    headless: bool = False
    keep_emulator: bool = False
    keep_apps: bool = False
    skip_build: bool = False
    skip_appium: bool = False
    strict: bool = False
    build_timeout: float = 3600
    test_timeout: float = 900
    boot_timeout: float = 600


class UsageError(ValueError):
    pass


class BuildError(RuntimeError):
    pass


def validate(options: Options) -> Options:
    if options.target not in TARGETS:
        raise UsageError(f'Unknown target {options.target}; use one of {", ".join(TARGETS)}')
    if options.suite not in SUITES:
        raise UsageError(f'Unknown suite {options.suite}; use one of {", ".join(SUITES)}')
    if options.target == 'Host' and options.suite not in ('Unit', 'All'):
        raise UsageError('Target Host only runs the Unit suite')
    if options.allow_model_download and options.target != 'Device':
        raise UsageError('-AllowModelDownload is only meaningful with -Target Device')
    if options.serial and options.target != 'Device':
        raise UsageError('-Serial selects a physical device; use it with -Target Device')
    for name in ('build_timeout', 'test_timeout', 'boot_timeout'):
        if getattr(options, name) <= 0:
            raise UsageError(f'{name} must be positive')
    return options


def classify(error: BaseException) -> Failure:
    if isinstance(error, proc.CommandTimeout):
        return Failure.TIMEOUT
    if isinstance(error, (DeviceError,)):
        return Failure.DEVICE
    if isinstance(error, (proc.ToolMissing, emulator.EmulatorError)):
        return Failure.ENVIRONMENT
    if isinstance(error, BuildError):
        return Failure.BUILD
    if isinstance(error, (UnsafePackage, UsageError)):
        return Failure.USAGE
    return Failure.TEST


class Session:
    def __init__(self, repo: Path, options: Options, output: Path, recorder: Recorder):
        self.repo, self.options, self.output, self.recorder = repo, options, output, recorder
        self.mobile = repo / 'mobile'
        self.qa_home = repo / '.qa-local'
        self.sdk = android_env.find_sdk(self.mobile)
        self.logs = output / 'logs'
        self.shots = output / 'screenshots'
        self.logs.mkdir(parents=True, exist_ok=True)
        self.shots.mkdir(parents=True, exist_ok=True)
        self.build_ok: bool | None = None

    def add(self, case: TestCase) -> TestCase:
        return self.recorder.add(case)

    def stage(self, case_id: str, name: str, mode: Mode, expected: str, suite: str,
              body: Callable[[], None]) -> bool:
        """Run a stage; if it raises before producing per-test cases, record why it did not run."""
        start = time.monotonic()
        try:
            body()
            return True
        except Exception as error:  # every failure must end up in the report
            kind = classify(error)
            case = TestCase(case_id, name, suite, mode, expected)
            reason = f'{type(error).__name__}: {error}'
            if kind == Failure.TEST:
                case.failed(reason, kind, duration_s=round(time.monotonic() - start, 3))
            else:
                case.not_run(reason, kind)
            self.add(case)
            return False


# ---------------------------------------------------------------------------- Gradle
def gradlew(session: Session) -> str:
    wrapper = session.mobile / ('gradlew.bat' if os.name == 'nt' else 'gradlew')
    if not wrapper.is_file():
        raise proc.ToolMissing(f'Gradle wrapper missing: {wrapper}')
    return str(wrapper)


def gradle(session: Session, tasks: list[str], log_name: str, extra: list[str] | None = None) -> proc.Completed:
    if not android_env.java_command():
        raise proc.ToolMissing('JDK 17+ not found (JAVA_HOME / PATH)')
    if not session.sdk.root:
        raise proc.ToolMissing('Android SDK not found (ANDROID_HOME / local.properties)')
    env = {}
    if session.sdk.root:
        env['ANDROID_HOME'] = str(session.sdk.root)
    command = [gradlew(session)] + tasks + (extra or []) + ['--console=plain', '--stacktrace']
    return proc.run(command, cwd=session.mobile, env=env, timeout=session.options.build_timeout,
                    log=session.logs / log_name)


APKS = {
    QA_APP: 'androidApp/build/outputs/apk/debug/androidApp-debug.apk',
    QA_APP_TEST: 'androidApp/build/outputs/apk/androidTest/debug/androidApp-debug-androidTest.apk',
    AI_LAB: 'androidAiLab/build/outputs/apk/debug/androidAiLab-debug.apk',
    AI_LAB_TEST: 'androidAiLab/build/outputs/apk/androidTest/debug/androidAiLab-debug-androidTest.apk',
}


def build_android(session: Session) -> bool:
    case = session.add(TestCase('BUILD-android-debug', 'QA 앱·AI Lab Debug APK 로컬 빌드', 'build', Mode.HOST,
                                'com.stillnotes.app.qa / com.stillnotes.app.ailab 및 테스트 APK 생성'))
    if session.options.skip_build:
        missing = [p for p in APKS.values() if not (session.mobile / p).is_file()]
        if missing:
            case.not_run('-SkipBuild but APKs missing: ' + ', '.join(missing), Failure.BUILD)
            session.build_ok = False
        else:
            case.skipped('-SkipBuild: reused existing APKs (not rebuilt for this commit)')
            session.build_ok = True
        return bool(session.build_ok)
    start = time.monotonic()
    try:
        result = gradle(session, [':androidApp:assembleDebug', ':androidApp:assembleDebugAndroidTest',
                                  ':androidAiLab:assembleDebug', ':androidAiLab:assembleDebugAndroidTest'],
                        'gradle-build.log', ['-PstillnoteQaBuild=true', '-PenableAiLab=true'])
    except (proc.ToolMissing, proc.CommandTimeout) as error:
        kind = classify(error)
        case.not_run(str(error), kind) if kind != Failure.TIMEOUT else case.failed(str(error), kind)
        session.build_ok = False
        return False
    case.logs.append(str(session.logs / 'gradle-build.log'))
    missing = [p for p in APKS.values() if not (session.mobile / p).is_file()]
    duration = round(time.monotonic() - start, 3)
    if not result.ok or missing:
        tail = '\n'.join(result.output.strip().splitlines()[-15:])
        case.failed(f'Gradle exit {result.returncode}; missing: {missing}', Failure.BUILD, tail, duration)
        session.build_ok = False
    else:
        case.passed('4 APKs built', duration)
        session.build_ok = True
    return bool(session.build_ok)


def run_unit(session: Session) -> None:
    results_dirs = [session.mobile / 'shared/build/test-results', session.mobile / 'androidApp/build/test-results']

    def body() -> None:
        for directory in results_dirs:  # forces re-execution so results belong to this run
            shutil.rmtree(directory, ignore_errors=True)
        result = gradle(session, [':shared:testAndroidHostTest', ':androidApp:testDebugUnitTest'], 'gradle-unit.log',
                        ['--continue'])
        host = [r for d in results_dirs if d.is_dir() for r in parsers.parse_junit_dir(d)]
        if not host:
            raise BuildError(f'Gradle exit {result.returncode} and no JUnit XML was produced (see gradle-unit.log)')
        for item in host:
            short = item.class_name.rsplit('.', 1)[-1]
            case = session.add(TestCase(f'UNIT-{short}-{item.name}', item.name, 'unit', Mode.HOST,
                                        'JVM 단위 테스트 통과', duration_s=item.duration_s))
            case.logs.append(str(session.logs / 'gradle-unit.log'))
            {'passed': lambda: case.passed(),
             'skipped': lambda: case.skipped(item.message or 'skipped by test'),
             'failed': lambda: case.failed(item.message or 'failed')}[item.status]()
        shared = [r for r in host if '.shared.' in r.class_name and r.status != 'skipped']
        count = session.add(TestCase('UNIT-COUNT-shared', '공통 단위 테스트 수 보존', 'unit', Mode.HOST,
                                     f'shared 테스트 {catalog.MIN_SHARED_UNIT_TESTS}개 이상 실행'))
        if len(shared) >= catalog.MIN_SHARED_UNIT_TESTS:
            count.passed(f'{len(shared)}개 실행')
        else:
            count.failed(f'shared 테스트 {len(shared)}개만 실행됨 (최소 {catalog.MIN_SHARED_UNIT_TESTS})')
        if result.returncode != 0 and all(r.status != 'failed' for r in host):
            raise BuildError(f'Gradle exit {result.returncode} without a failing test (compile error?)')

    session.stage('UNIT-gradle', 'Gradle 단위 테스트 실행', Mode.HOST, '모든 JVM 단위 테스트 실행', 'unit', body)


# ---------------------------------------------------------------------------- devices
class DeviceHandle:
    def __init__(self, adb: Adb, running: emulator.RunningEmulator | None, info: dict[str, str]):
        self.adb, self.running, self.info = adb, running, info

    @property
    def is_emulator(self) -> bool:
        return self.running is not None


def acquire(session: Session) -> DeviceHandle:
    if not session.sdk.adb:
        raise proc.ToolMissing('adb not found; run setup-qa.ps1')
    log = session.logs / 'adb.log'
    if session.options.target == 'Emulator':
        state = emulator.ensure_avd(session.sdk, log=log)
        session.recorder.notes.append(f'QA AVD {android_env.QA_AVD_NAME}: {state}')
        running, adb = emulator.start(session.sdk, session.sdk.adb, headless=session.options.headless,
                                      log=session.logs / 'emulator.log', boot_timeout=session.options.boot_timeout)
        try:
            ime = emulator.prepare_for_ui_tests(adb)
            session.recorder.notes.append(f'Emulator IME: {ime}')
            return DeviceHandle(adb, running, adb.info())
        except BaseException:
            running.stop(adb)
            raise
    base = Adb(session.sdk.adb, None, log)
    code = os.environ.get('QA_ADB_PAIRING_CODE', '')
    if session.options.pair:
        if not code:
            raise DeviceError('Set QA_ADB_PAIRING_CODE before -Pair (kept out of command history)')
        base.pair(session.options.pair, code)
    if session.options.connect:
        base.connect(session.options.connect)
    devices = [d for d in base.devices() if not d.is_emulator]
    unauthorized = [d for d in devices if d.state == 'unauthorized']
    ready = [d for d in devices if d.state == 'device']
    if session.options.serial:
        ready = [d for d in ready if d.serial == session.options.serial]
        if not ready:
            raise DeviceError('Requested device is not connected/authorized')
    if not ready:
        hint = ' (accept the USB debugging prompt on the phone)' if unauthorized else ''
        raise DeviceError('No Android device connected' + hint)
    if len(ready) > 1:
        raise DeviceError(f'{len(ready)} devices connected; choose one with -Serial')
    adb = Adb(session.sdk.adb, ready[0].serial, log)
    return DeviceHandle(adb, None, adb.info())


def install_qa_apps(session: Session, handle: DeviceHandle) -> None:
    for package, relative in APKS.items():
        handle.adb.install(session.mobile / relative, package)


def cleanup(session: Session, handle: DeviceHandle, restore: list[Callable[[], None]]) -> None:
    for action in reversed(restore):
        try:
            action()
        except Exception as error:
            session.recorder.artifact_error(f'Device state restore failed: {error}')
    if not handle.is_emulator:
        # Synthetic snackbar capture written by the deletion test; created only by QA runs.
        handle.adb.shell('rm -rf /sdcard/Pictures/StillnoteQA', check=False)
    if not session.options.keep_apps:
        for package in (QA_APP_TEST, QA_APP, AI_LAB_TEST, AI_LAB):
            handle.adb.uninstall(package)
    if handle.running and not session.options.keep_emulator:
        handle.running.stop(handle.adb)


# ---------------------------------------------------------------------------- instrumentation
EVIDENCE_ACTIVITY = {
    catalog.APP_RUNNER: f'{QA_APP}/com.stillnotes.app.MainActivity',
    catalog.AILAB_RUNNER: f'{AI_LAB}/com.stillnotes.app.ailab.AiLabActivity',
}
_SAFE_ID = re.compile(r'[^A-Za-z0-9_.-]+')


def keyguard_showing(adb: Adb) -> bool:
    text = adb.shell('dumpsys window', timeout=30, check=False)
    return bool(re.search(r'(isKeyguardShowing|mShowingLockscreen|mDreamingLockscreen|KeyguardShowing)=true', text))


def collect_evidence(session: Session, handle: DeviceHandle, case: TestCase, runner: str, since: str,
                     raw: str) -> None:
    safe = _SAFE_ID.sub('_', case.id)
    raw_log = session.logs / f'{safe}.instrument.txt'
    raw_log.write_text(proc.redact(raw), encoding='utf-8')
    case.logs.append(str(raw_log))
    try:
        case.logs.append(str(handle.adb.logcat_since(since, session.logs / f'{safe}.logcat.txt')))
    except Exception as error:
        session.recorder.artifact_error(f'{case.id}: logcat collection failed: {error}')
    try:
        # Bring the isolated QA app to the front so a screenshot never shows the owner's home screen.
        if keyguard_showing(handle.adb):
            session.recorder.artifact_error(f'{case.id}: screen locked; screenshot skipped for privacy')
            return
        handle.adb.shell(f'am start -W -n {EVIDENCE_ACTIVITY[runner]}', timeout=60, check=False)
        time.sleep(1)
        case.screenshots.append(str(handle.adb.screenshot(session.shots / f'{safe}.png')))
    except Exception as error:
        session.recorder.artifact_error(f'{case.id}: screenshot failed: {error}')


def list_tests(handle: DeviceHandle, runner: str, test_class: str) -> list[str]:
    raw = handle.adb.instrument(runner, {'class': test_class, 'log': 'true'}, timeout=180)
    names = [r.method for r in parsers.parse_instrumentation(raw).results]
    if not names:
        raise DeviceError(f'No tests found for {test_class}; is the test APK installed? {raw.strip()[-200:]}')
    return names


def run_class(session: Session, handle: DeviceHandle, runner: str, test_class: str, *, prefix: str, suite: str,
              mode: Mode, args: dict[str, str] | None = None, skip: dict[str, str] | None = None,
              required: bool = True) -> list[TestCase]:
    cases = []
    for method in list_tests(handle, runner, test_class):
        full = f'{test_class}#{method}'
        case = session.add(TestCase(f'{prefix}-{test_class.rsplit(".", 1)[-1]}-{method}', method, suite, mode,
                                    catalog.expected_for(method), required=required))
        cases.append(case)
        if skip and full in skip:
            case.skipped(skip[full])
            continue
        since = handle.adb.device_time()
        start = time.monotonic()
        try:
            raw = handle.adb.instrument(runner, {'class': full, **(args or {})}, timeout=session.options.test_timeout)
        except proc.CommandTimeout as error:
            case.failed(f'Timed out after {session.options.test_timeout:.0f}s', Failure.TIMEOUT,
                        duration_s=round(time.monotonic() - start, 3))
            collect_evidence(session, handle, case, runner, since, error.output)
            continue
        duration = round(time.monotonic() - start, 3)
        run = parsers.parse_instrumentation(raw)
        result = next((r for r in run.results if r.method == method), None)
        if result is None:
            case.failed(run.crash or 'Runner reported no result (process crash or missing APK?)', duration_s=duration)
        elif result.status == 'passed':
            case.passed('passed on device', duration)
        elif result.status == 'skipped':
            case.skipped(result.message or 'assumption not met')
            case.duration_s = duration
        else:
            case.failed(result.message or 'failed', actual=result.message, duration_s=duration)
        collect_evidence(session, handle, case, runner, since, raw)
    return cases


def attach_log_metrics(cases: list[TestCase]) -> None:
    """Move numbers the tests logged (memory, AI latency) onto the matching cases."""
    for case in cases:
        for path in case.logs:
            if not path.endswith('.logcat.txt') or not Path(path).is_file():
                continue
            text = Path(path).read_text(encoding='utf-8', errors='replace')
            samples = re.findall(r'AJNotesMemoryQA.*cycles=(\d+) pss_kib=(\d+)', text)
            for cycles, pss in samples:
                case.metrics[f'pss_kib_cycles_{cycles}'] = int(pss)
            for event in parsers.parse_ai_log(text):
                key = event.get('case') or event.get('op', 'event')
                for field in ('outcome', 'ms', 'pss_kib_before', 'pss_kib_after', 'status', 'offline'):
                    if field in event:
                        case.metrics[f'{key}.{field}'] = int(event[field]) if event[field].isdigit() else event[field]


def run_regression(session: Session, handle: DeviceHandle, restore: list[Callable[[], None]]) -> None:
    skip = {} if handle.is_emulator else {
        name: '공유 사진 폴더에 Play 캡처를 저장하므로 실기기에서는 실행하지 않음(에뮬레이터 전용)'
        for name in catalog.EMULATOR_ONLY}
    original = handle.adb.night_mode()
    restore.append(lambda: handle.adb.restore_night_mode(original))
    for theme in ('light', 'dark'):
        handle.adb.set_night_mode(theme == 'dark')
        for test_class in (catalog.UI_CLASS, catalog.DOC_CLASS):
            cases = run_class(session, handle, catalog.APP_RUNNER, test_class, prefix=f'REG-{theme}',
                              suite=f'regression-{theme}', mode=Mode.INSTRUMENTED, skip=skip)
            attach_log_metrics(cases)
    remote = f'/sdcard/Android/data/{QA_APP}/files/qa'
    if not handle.adb.pull_dir(remote, session.shots / 'in-app'):
        session.recorder.notes.append('In-app keyboard captures were not retrievable (optional).')
    if handle.is_emulator and not handle.adb.pull_dir('/sdcard/Pictures/StillnoteQA', session.shots / 'store'):
        session.recorder.notes.append('Store listing captures were not retrievable.')


def run_simulated_ai(session: Session, handle: DeviceHandle) -> None:
    if any(c.id.startswith('AI-SIM-') for c in session.recorder.cases):
        return
    run_class(session, handle, catalog.AILAB_RUNNER, catalog.SIM_CLASS, prefix='AI-SIM', suite='ai-simulated',
              mode=Mode.AI_SIMULATED)


def capability_from(cases: list[TestCase]) -> dict[str, str]:
    result = {}
    for case in cases:
        for path in case.logs:
            if path.endswith('.logcat.txt') and Path(path).is_file():
                for event in parsers.parse_ai_log(Path(path).read_text(encoding='utf-8', errors='replace')):
                    if event['kind'] == 'capability' and 'op' in event:
                        result[event['op']] = event.get('status', 'UNKNOWN')
    return result


def run_ai(session: Session, handle: DeviceHandle, restore: list[Callable[[], None]]) -> None:
    aicore = handle.info.get('aicore', 'absent')
    env_case = session.add(TestCase('AI-ENV-aicore', 'AICore 설치 상태', 'ai-environment', Mode.PROBE,
                                    'AICore 버전 또는 미설치 여부 보고'))
    env_case.passed(f'AICore {aicore}')
    probe = run_class(session, handle, catalog.AILAB_RUNNER, catalog.PROBE_CLASS, prefix='AI-CAP',
                      suite='ai-environment', mode=Mode.PROBE)
    capability = capability_from(probe)
    for case in probe:
        case.metrics.update({f'capability.{op}': status for op, status in capability.items()})
        if case.status == Status.PASSED:
            case.actual = 'capability ' + ', '.join(f'{op}={status}' for op, status in capability.items())
    session.recorder.context.environment['ai.capability'] = ', '.join(f'{k}={v}' for k, v in capability.items())
    run_simulated_ai(session, handle)
    run_class(session, handle, catalog.AILAB_RUNNER, catalog.GUARD_CLASS, prefix='AI-GUARD', suite='ai-guard',
              mode=Mode.INSTRUMENTED)

    ready = {op for op, status in capability.items() if status == 'READY'}
    downloadable = {op for op, status in capability.items() if status == 'NEEDS_MODEL'}
    can_real = bool(ready) or (bool(downloadable) and session.options.allow_model_download)
    if handle.is_emulator or not can_real:
        if handle.is_emulator:
            reason = '에뮬레이터에는 AICore/Gemini Nano가 없어 실제 추론 불가 — 가상 응답(AI-SIM)으로 대체 검증'
        elif downloadable:
            reason = '모델 미준비(NEEDS_MODEL). 다운로드 동의(-AllowModelDownload)가 없어 실제 추론을 실행하지 않음'
        else:
            reason = f'기기가 온디바이스 모델을 지원하지 않음 ({capability or "상태 확인 실패"})'
        for method in ('koreanProofreading', 'protectedTokensSurviveOrAreRejected', 'koreanSummarization',
                       'repeatedRequestsCompleteIndependently'):
            session.add(TestCase(f'AI-REAL-AiRealModelQaTest-{method}', method, 'ai-real', Mode.AI_REAL,
                                 catalog.expected_for(method))).skipped(reason)
        session.add(TestCase('AI-REAL-OFFLINE', '비행기 모드 실제 추론', 'ai-real', Mode.AI_REAL,
                             '모델 준비 후 비행기 모드에서도 추론 성공')).skipped(reason)
    else:
        args = {'aiSmoke': 'true'}
        if session.options.allow_model_download:
            args['allowModelDownload'] = 'true'
        before = handle.adb.pss_kib('com.google.android.aicore')
        real = run_class(session, handle, catalog.AILAB_RUNNER, catalog.REAL_CLASS, prefix='AI-REAL',
                         suite='ai-real', mode=Mode.AI_REAL, args=args)
        run_class(session, handle, catalog.AILAB_RUNNER, catalog.SMOKE_CLASS, prefix='AI-REAL-SMOKE',
                  suite='ai-real', mode=Mode.AI_REAL, args=args)
        after = handle.adb.pss_kib('com.google.android.aicore')
        attach_log_metrics(real)
        memory = session.add(TestCase('AI-REAL-aicore-memory', 'AICore 프로세스 메모리', 'ai-real', Mode.PROBE,
                                      '실제 추론 전후 AICore PSS 측정'))
        memory.metrics.update({'aicore_pss_kib_before': before or -1, 'aicore_pss_kib_after': after or -1})
        if after:
            memory.passed(f'AICore PSS {before} → {after} KiB')
        else:
            memory.skipped('AICore 프로세스가 실행 중이 아니어서 PSS를 읽지 못함')
        run_offline(session, handle, restore)
    for code, description in catalog.MANUAL_AI_CHECKS.items():
        session.add(TestCase(f'AI-MANUAL-{code}', description, 'ai-manual', Mode.MANUAL, description,
                             required=False)).skipped(f'사람 확인 필요 (AI_ONDEVICE_DEVICE_QA.md {code})')


def run_offline(session: Session, handle: DeviceHandle, restore: list[Callable[[], None]]) -> None:
    previous = handle.adb.airplane_mode()
    if previous is None:
        session.add(TestCase('AI-REAL-OFFLINE', '비행기 모드 실제 추론', 'ai-real', Mode.AI_REAL,
                             '비행기 모드에서도 추론 성공')).not_run('비행기 모드 상태를 읽을 수 없음', Failure.DEVICE)
        return
    restore.append(lambda: handle.adb.set_airplane_mode(previous))
    handle.adb.set_airplane_mode(True)
    try:
        cases = run_class(session, handle, catalog.AILAB_RUNNER, catalog.REAL_CLASS, prefix='AI-REAL-OFFLINE',
                          suite='ai-real-offline', mode=Mode.AI_REAL, args={'aiSmoke': 'true', 'offline': 'true'})
        attach_log_metrics(cases)
    finally:
        handle.adb.set_airplane_mode(previous)


def requirement_coverage(session: Session) -> None:
    for requirement, methods in catalog.REQUIREMENTS.items():
        related = [c for c in session.recorder.cases if c.name in methods and c.mode != Mode.MANUAL]
        if not related:
            continue
        case = TestCase('REQ-' + requirement.split()[0], requirement, 'requirements', related[0].mode, '연결된 모든 테스트 통과', required=False)
        statuses = {c.status for c in related}
        ids = ', '.join(c.id for c in related)
        if Status.FAILED in statuses:
            case.failed(f'실패한 연결 테스트 있음: {ids}')
        elif statuses == {Status.PASSED}:
            case.passed(f'{len(related)}개 통과: {ids}')
        elif Status.NOT_RUN in statuses:
            case.not_run(f'일부 미실행: {ids}', Failure.ENVIRONMENT)
        else:
            case.skipped(f'일부 건너뜀: {ids}')
        session.add(case)


def run_device_suites(session: Session, run_appium: Callable[[Session, DeviceHandle], None]) -> None:
    suite = session.options.suite
    if not build_android(session):
        session.add(TestCase('DEVICE-STAGE', f'{session.options.target} 테스트', 'device', Mode.INSTRUMENTED,
                             '빌드 후 기기 테스트 실행')).not_run('빌드 실패로 실행하지 않음', Failure.BUILD)
        return
    handles: list[DeviceHandle] = []
    restore: list[Callable[[], None]] = []

    def acquire_stage() -> None:
        handles.append(acquire(session))

    if not session.stage('DEVICE-ACQUIRE', '기기/에뮬레이터 준비', Mode.PROBE, '테스트 기기 연결 및 부팅 완료',
                         'device', acquire_stage):
        return
    handle = handles[0]
    session.recorder.context.environment.update({f'device.{k}': v for k, v in handle.info.items()})
    try:
        if not session.stage('DEVICE-INSTALL', 'QA APK 설치', Mode.PROBE, '격리된 QA 패키지 설치', 'device',
                             lambda: install_qa_apps(session, handle)):
            return
        if suite in ('All', 'Regression'):
            session.stage('REG-STAGE', '회귀 테스트', Mode.INSTRUMENTED, '회귀 테스트 실행', 'regression',
                          lambda: run_regression(session, handle, restore))
            session.stage('AI-SIM-STAGE', '가상 응답 AI 회귀', Mode.AI_SIMULATED, 'AI 적용 전후 원본 보존',
                          'ai-simulated', lambda: run_simulated_ai(session, handle))
        if suite in ('All', 'AI'):
            session.stage('AI-STAGE', '온디바이스 AI QA', Mode.PROBE, 'AI QA 실행', 'ai',
                          lambda: run_ai(session, handle, restore))
        if suite in ('All', 'Appium', 'Regression'):
            if session.options.skip_appium:
                session.add(TestCase('APPIUM-STAGE', 'Appium UI 테스트', 'appium', Mode.APPIUM,
                                     'Appium 추가 UI 흐름 통과')).skipped('-SkipAppium 지정')
            else:
                session.stage('APPIUM-STAGE', 'Appium UI 테스트', Mode.APPIUM, 'Appium 추가 UI 흐름 통과',
                              'appium', lambda: run_appium(session, handle))
    finally:
        try:
            cleanup(session, handle, restore)
        except Exception as error:
            session.recorder.artifact_error(f'Cleanup failed: {error}')
    requirement_coverage(session)
