"""Black-box Appium (UiAutomator2) checks against the isolated QA app `com.stillnotes.app.qa`.

Complements the Compose instrumentation tests by driving the installed app from outside, through
accessibility labels a user (or TalkBack) sees. Synthetic notes only; the production app is never
targeted because the capabilities pin the QA package.
"""
from __future__ import annotations

import json
import time
import urllib.error
import urllib.request
import uuid

from . import android_env, proc
from .adb import QA_APP
from .results import Failure, Mode, TestCase

HOST, PORT = '127.0.0.1', 4723


def capabilities(serial: str) -> dict:
    if not serial:
        raise ValueError('An explicit device serial is required')
    return {
        'platformName': 'Android',
        'appium:automationName': 'UiAutomator2',
        'appium:udid': serial,
        'appium:appPackage': QA_APP,
        'appium:appActivity': 'com.stillnotes.app.MainActivity',
        'appium:noReset': True,          # never clears any app; the QA app is fresh from install
        'appium:autoGrantPermissions': False,
        'appium:newCommandTimeout': 120,
    }


def server_ready(timeout: float = 60) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            with urllib.request.urlopen(f'http://{HOST}:{PORT}/status', timeout=5) as response:
                if json.load(response).get('value', {}).get('ready'):
                    return True
        except (urllib.error.URLError, OSError, ValueError):
            pass
        time.sleep(2)
    return False


FLOWS = [
    ('APPIUM-create-save', '외부 UI 자동화로 메모 작성·저장', '작성한 합성 메모가 목록에 표시'),
    ('APPIUM-relaunch', '앱 강제 종료 후 재실행 시 보존', '재실행 후 같은 메모 표시'),
    ('APPIUM-edit', '메모 수정 후 저장', '수정한 본문이 다시 열었을 때 유지'),
    ('APPIUM-delete-undo', '메모 삭제 후 삭제 취소', '삭제 취소로 메모 복원'),
]


def run(session, handle) -> None:
    """Entry used by suites.run_device_suites."""
    cases = {cid: session.add(TestCase(cid, name, 'appium', Mode.APPIUM, expected)) for cid, name, expected in FLOWS}
    try:
        from appium import webdriver
        from appium.options.android import UiAutomator2Options
        from appium.webdriver.common.appiumby import AppiumBy
    except ImportError:
        for case in cases.values():
            case.not_run('Appium-Python-Client가 없음 (setup-qa.ps1 -Install)', Failure.ENVIRONMENT)
        return
    appium = android_env.appium_command(session.qa_home)
    if not appium:
        for case in cases.values():
            case.not_run('Appium 서버 미설치 (setup-qa.ps1 -Install)', Failure.ENVIRONMENT)
        return
    env = {'APPIUM_HOME': str(session.qa_home / 'appium-home')}
    if session.sdk.root:
        env.update({'ANDROID_HOME': str(session.sdk.root), 'ANDROID_SDK_ROOT': str(session.sdk.root)})
    server = proc.start_background([appium, '--address', HOST, '--port', str(PORT)],
                                   session.logs / 'appium-server.log', env=env)
    driver = None
    try:
        if not server_ready():
            for case in cases.values():
                case.not_run('Appium 서버가 60초 안에 준비되지 않음 (appium-server.log)', Failure.ENVIRONMENT)
            return
        options = UiAutomator2Options().load_capabilities(capabilities(handle.adb.serial or ''))
        driver = webdriver.Remote(f'http://{HOST}:{PORT}', options=options)
        driver.implicitly_wait(10)
        _flows(session, driver, AppiumBy, cases)
    except Exception as error:  # session creation problems
        for case in cases.values():
            if case.actual == '':
                case.not_run(f'Appium 세션 실패: {error}', Failure.ENVIRONMENT)
    finally:
        if driver is not None:
            try:
                driver.quit()
            except Exception:
                pass
        server.terminate()
        try:
            server.wait(timeout=20)
        except Exception:
            server.kill()


def _flows(session, driver, by, cases: dict[str, TestCase]) -> None:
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
            driver.save_screenshot(str(path))
            case.screenshots.append(str(path))
            case.passed(duration_s=round(time.monotonic() - start, 3))
            return True
        except Exception as error:
            try:
                driver.save_screenshot(str(path))
                case.screenshots.append(str(path))
                source = session.logs / f'{case_id}.page-source.xml'
                source.write_text(driver.page_source, encoding='utf-8')
                case.logs.append(str(source))
            except Exception as capture_error:
                session.recorder.artifact_error(f'{case_id}: capture failed: {capture_error}')
            case.failed(f'{type(error).__name__}: {str(error).splitlines()[0] if str(error) else ""}',
                        duration_s=round(time.monotonic() - start, 3))
            return False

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
