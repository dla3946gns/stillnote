"""Black-box Appium (UiAutomator2) checks against the isolated QA app `com.stillnotes.app.qa`.

Complements the Compose instrumentation tests by driving the installed app from outside, through
accessibility labels a user (or TalkBack) sees. Synthetic notes only; the production app is never
targeted because the capabilities pin the QA package.

Each run starts its own Appium server on a free port with a random base path, so the driver can only
ever talk to the server this run owns (never a server someone else left running on 4723).
"""
from __future__ import annotations

import json
import secrets
import socket
import time
import urllib.error
import urllib.request
import uuid

from . import android_env, proc, setup, suites
from .adb import QA_APP
from .results import Failure, Mode, TestCase

HOST = '127.0.0.1'


def free_port(start: int = 4723, end: int = 4823) -> int:
    for port in range(start, end):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
            if sock.connect_ex((HOST, port)) != 0:
                return port
    raise RuntimeError('No free port for Appium in 4723-4822')


def capabilities(serial: str, system_port: int | None = None) -> dict:
    if not serial:
        raise ValueError('An explicit device serial is required')
    caps = {
        'platformName': 'Android',
        'appium:automationName': 'UiAutomator2',
        'appium:udid': serial,
        'appium:appPackage': QA_APP,
        'appium:appActivity': 'com.stillnotes.app.MainActivity',
        'appium:noReset': True,          # never clears any app; the QA app is fresh from install
        'appium:autoGrantPermissions': False,
        'appium:newCommandTimeout': 120,
    }
    if system_port:
        caps['appium:systemPort'] = system_port
    return caps


class OwnedServer:
    """An Appium server process started by this run, reachable only under its random base path."""

    def __init__(self, process, port: int, base_path: str):
        self.process, self.port, self.base_path = process, port, base_path

    @property
    def url(self) -> str:
        return f'http://{HOST}:{self.port}{self.base_path}'

    def ready(self, timeout: float = 60) -> bool:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if self.process.poll() is not None:
                return False   # our process died; whatever answers on the port is not ours
            try:
                with urllib.request.urlopen(f'{self.url}/status', timeout=5) as response:
                    if json.load(response).get('value', {}).get('ready'):
                        return True
            except (urllib.error.URLError, OSError, ValueError):
                pass
            time.sleep(2)
        return False

    def stop(self) -> None:
        if self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(timeout=20)
            except Exception:
                self.process.kill()
                self.process.wait(timeout=20)


def start_server(session, appium: str, env: dict) -> OwnedServer:
    port = free_port()
    base_path = '/ajnotes-' + secrets.token_hex(6)
    process = proc.start_background([appium, '--address', HOST, '--port', str(port), '--base-path', base_path],
                                    session.logs / 'appium-server.log', env=env,
                                    log_output=session.options.target != 'Device')
    return OwnedServer(process, port, base_path)


FLOWS = [
    ('APPIUM-create-save', '외부 UI 자동화로 메모 작성·저장', '작성한 합성 메모가 목록에 표시'),
    ('APPIUM-relaunch', '앱 강제 종료 후 재실행 시 보존', '재실행 후 같은 메모 표시'),
    ('APPIUM-edit', '메모 수정 후 저장', '수정한 본문이 다시 열었을 때 유지'),
    ('APPIUM-delete-undo', '메모 삭제 후 삭제 취소', '삭제 취소로 메모 복원'),
]


def run(session, handle) -> None:
    """Entry used by suites.run_device_suites."""
    cases = {cid: session.add(TestCase(cid, name, 'appium', Mode.APPIUM, expected)) for cid, name, expected in FLOWS}

    def not_run(reason: str) -> None:
        for case in cases.values():
            if case.actual == '':
                case.not_run(reason, Failure.ENVIRONMENT)

    try:
        from appium import webdriver
        from appium.options.android import UiAutomator2Options
        from appium.webdriver.common.appiumby import AppiumBy
    except ImportError:
        not_run('Appium-Python-Client가 없음 (setup-qa.ps1 -Install)')
        return
    appium = android_env.appium_command(session.qa_home)
    if not appium:
        not_run('Appium 서버 미설치 (setup-qa.ps1 -Install)')
        return
    env = {'APPIUM_HOME': str(session.qa_home / 'appium-home')}
    if session.sdk.root:
        env.update({'ANDROID_HOME': str(session.sdk.root), 'ANDROID_SDK_ROOT': str(session.sdk.root)})
    try:
        setup.verify_appium_versions(session.qa_home, appium, env)
    except (RuntimeError, ValueError) as error:
        not_run(proc.redact(str(error)))
        return
    server = start_server(session, appium, env)
    driver = None
    try:
        if not server.ready():
            not_run('이 실행이 시작한 Appium 서버가 60초 안에 준비되지 않음 (appium-server.log)')
            return
        options = UiAutomator2Options().load_capabilities(
            capabilities(handle.adb.serial or '', free_port(8200, 8300)))
        driver = webdriver.Remote(server.url, options=options)
        driver.implicitly_wait(10)
        _flows(session, handle, driver, AppiumBy, cases)
    except Exception as error:  # session creation problems
        not_run(proc.redact(f'Appium 세션 실패: {error}') if handle.is_emulator
                else 'Appium 세션 실패 (실기기 원문 메시지 비저장)')
    finally:
        if driver is not None:
            try:
                driver.quit()
            except Exception:
                pass
        server.stop()


def capture_allowed(session, handle, driver, case_id: str) -> bool:
    """Screenshots and page source only with consent on phones, while unlocked and the QA app is in front."""
    if not suites.device_captures_allowed(session, handle):
        return False
    try:
        locked = handle.adb.keyguard_showing()
    except Exception:
        locked = True
    if locked:
        session.recorder.artifact_error(f'{case_id}: screen locked or unknown; capture skipped for privacy')
        return False
    try:
        package = getattr(driver, 'current_package', None)
        actual = QA_APP if handle.is_emulator else handle.adb.foreground_package()
    except Exception:
        package = actual = None
    if package != QA_APP or actual != QA_APP:
        session.recorder.artifact_error(f'{case_id}: QA app is not in foreground; capture skipped for privacy')
        return False
    return True


def save_screenshot(session, driver, case: TestCase, path) -> bool:
    try:
        ok = driver.save_screenshot(str(path))
    except Exception as error:
        session.recorder.artifact_error(f'{case.id}: screenshot failed: {proc.redact(str(error))}')
        return False
    if not ok or not path.is_file() or path.stat().st_size == 0:
        session.recorder.artifact_error(f'{case.id}: screenshot was not written')
        return False
    case.screenshots.append(str(path))
    return True


def capture_screenshot(session, handle, driver, case: TestCase, path) -> bool:
    if not capture_allowed(session, handle, driver, case.id):
        return False
    if handle.is_emulator:
        return save_screenshot(session, driver, case, path)
    try:
        # Keep physical-device pixels in memory until the second window check.
        data = driver.get_screenshot_as_png()
        if not capture_allowed(session, handle, driver, case.id):
            return False
        if not data:
            raise ValueError('empty screenshot')
        path.write_bytes(data)
        case.screenshots.append(str(path))
        return True
    except Exception:
        session.recorder.artifact_error(f'{case.id}: physical-device screenshot failed')
        return False


def _flows(session, handle, driver, by, cases: dict[str, TestCase]) -> None:
    title = 'AJ QA ' + uuid.uuid4().hex[:8]
    body = '가상 Appium 메모 😀 3월 15일'
    shots = session.shots

    def find_desc(label: str):
        return driver.find_element(by.ACCESSIBILITY_ID, label)

    def find_text(text: str):
        return driver.find_element(by.ANDROID_UIAUTOMATOR, f'new UiSelector().text("{text}")')

    def find_contains(text: str):
        return driver.find_element(by.ANDROID_UIAUTOMATOR, f'new UiSelector().textContains("{text}")')

    def step(case_id: str, action) -> bool:
        case = cases[case_id]
        start = time.monotonic()
        path = shots / f'{case_id}.png'
        try:
            action()
        except Exception as error:
            capture_screenshot(session, handle, driver, case, path)
            # Physical-device XML may include system UI, other apps and personal text.
            # Keep it disabled even with screenshot consent; emulator XML is still available.
            if handle.is_emulator and capture_allowed(session, handle, driver, case_id):
                try:
                    source = session.logs / f'{case_id}.page-source.xml'
                    source.write_text(proc.redact(driver.page_source), encoding='utf-8')
                    case.logs.append(str(source))
                except Exception as capture_error:
                    session.recorder.artifact_error(f'{case_id}: page source failed: {proc.redact(str(capture_error))}')
            message = str(error).splitlines()[0] if str(error) and handle.is_emulator else 'UI action failed'
            case.failed(proc.redact(f'{type(error).__name__}: {message}'),
                        duration_s=round(time.monotonic() - start, 3))
            return False
        capture_screenshot(session, handle, driver, case, path)
        case.passed(duration_s=round(time.monotonic() - start, 3))
        return True

    def create() -> None:
        find_desc('새 메모').click()
        find_desc('메모 제목').send_keys(title)
        find_desc('메모 내용').send_keys(body)
        find_text('저장').click()
        find_contains(title)

    def relaunch() -> None:
        driver.terminate_app(QA_APP)
        driver.activate_app(QA_APP)
        find_contains(title)

    def edit() -> None:
        find_contains(title).click()
        field = find_desc('메모 내용')
        field.clear()
        field.send_keys(body + ' 수정')
        find_text('저장').click()
        find_contains(title).click()
        if '수정' not in (find_desc('메모 내용').text or ''):
            raise AssertionError('수정한 본문이 유지되지 않음')
        find_desc('목록').click()

    def delete_undo() -> None:
        find_contains(title).click()
        find_desc('메모 메뉴').click()
        find_text('메모 삭제').click()
        find_text('삭제').click()
        driver.find_element(by.ANDROID_UIAUTOMATOR, 'new UiSelector().textContains("삭제 취소")').click()
        find_contains(title)

    ok = step('APPIUM-create-save', create)
    for case_id, action in (('APPIUM-relaunch', relaunch), ('APPIUM-edit', edit), ('APPIUM-delete-undo', delete_undo)):
        if not ok:
            cases[case_id].not_run('선행 단계 실패로 실행하지 않음', Failure.TEST)
            continue
        ok = step(case_id, action)
