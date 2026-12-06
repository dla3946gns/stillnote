"""iOS from Windows: reuse PR #52's Windows–iPhone tools when present; never assume Xcode or a Simulator.

PR #52 (`feat/windows-ios-debug`) provides `mobile/scripts/ios-device-test.ps1` (Setup/Doctor/Download/
Install/Tunnel/Server/Smoke/Logs) and writes `.ios-device/results-*/result.json`. This module only
delegates to its Smoke action and converts that evidence into the shared report format.
"""
from __future__ import annotations

import json
import os
import shutil
from pathlib import Path

from . import proc
from .results import Failure, Mode, TestCase

SMOKE_STEPS = [
    ('created', '메모 작성·저장'),
    ('edited', '메모 다시 열기·수정·저장 및 앱 재실행 후 복원'),
    ('search', '검색'),
    ('deleted', '삭제'),
]

MANUAL = {
    'I3': ('Apple Intelligence 미지원 처리', 'iPhone 13 mini(A15)는 Apple Intelligence 비대상: AI 기능이 unavailable로 '
                                         '표시되고 앱 전체 기능은 정상이어야 함 — Debug 하네스 화면 확인'),
    'I7': ('Siri "AJ Notes 열어 줘"', '기기 인증 후 앱 열림, 메모 내용은 읽지 않음'),
    'I8': ('단축어 앱의 Open AJ Notes', 'Debug 빌드에서만 표시'),
    'I9': ('잠긴 기기 + Siri', '열기 전에 인증 요구'),
    'I11': ('라이트·다크 모드 가독성', '두 모드 모두 읽기 쉬움'),
}


def tools_script(repo: Path) -> Path:
    return repo / 'mobile' / 'scripts' / 'ios-device-test.ps1'


def latest_result(repo: Path) -> Path | None:
    results = sorted((repo / '.ios-device').glob('results-*/result.json'), key=lambda p: p.stat().st_mtime)
    return results[-1] if results else None


def copy_evidence(session, result_file: Path) -> Path:
    """Copy PR #52's evidence into this report folder so it is hashed and survives later runs."""
    destination = session.output / 'ios'
    destination.mkdir(parents=True, exist_ok=True)
    copied = destination / 'result.json'
    copied.write_text(proc.redact(result_file.read_text(encoding='utf-8')), encoding='utf-8')
    for shot in result_file.parent.glob('*.png'):
        shutil.copy2(shot, destination / shot.name)
    return copied


def ingest(session, result_file: Path | None, failure: str = '', smoke_exit: int | None = None) -> None:
    """Steps pass only when result.json records them AND (if known) the Smoke command exited 0."""
    data = {}
    if result_file and result_file.is_file():
        result_file = copy_evidence(session, result_file)
        data = json.loads(result_file.read_text(encoding='utf-8'))
    steps = data.get('steps', [])
    for step, description in SMOKE_STEPS:
        case = session.add(TestCase(f'IOS-SMOKE-{step}', description, 'ios-regression', Mode.APPIUM,
                                    f'iPhone Debug 앱에서 {description} 성공'))
        if result_file:
            shot = result_file.parent / f'{step}.png'
            if shot.is_file():
                case.screenshots.append(str(shot))
            case.logs.append(str(result_file))
        if not data:
            case.not_run(failure or 'Smoke 결과(result.json)가 없음', Failure.ENVIRONMENT)
        elif smoke_exit not in (None, 0):
            case.failed(f'Smoke 명령이 exit {smoke_exit}로 끝남 (result.json passed={data.get("passed")}); '
                        '두 결과가 모두 성공이어야 함')
        elif step in steps and _first_missing(steps) is None and (data.get('passed') is not True or smoke_exit != 0):
            case.failed('모든 단계가 기록됐지만 명시적인 passed=true 및 exit 0이 없음 — 결과 불일치')
        elif step in steps:
            case.passed('result.json에 단계 캡처 기록됨')
        elif data.get('passed'):
            case.failed('passed=true인데 단계 기록이 없음 — 결과 형식 불일치')
        else:
            case.failed(data.get('error', 'Smoke 실패') if step == _first_missing(steps) else '선행 단계 실패로 미도달',
                        actual='단계 미완료')


def _first_missing(steps: list[str]) -> str | None:
    return next((step for step, _ in SMOKE_STEPS if step not in steps), None)


def run(session, udid: str | None, ios_version: str | None) -> None:
    repo = session.repo
    proc.register_sensitive(udid, 'udid')
    script = tools_script(repo)
    tools = session.add(TestCase('IOS-TOOLS', 'PR #52 Windows-iPhone 도구 확인', 'ios-environment', Mode.PROBE,
                                 'ios-device-test.ps1 및 .ios-device 환경 존재'))
    for code, (name, description) in MANUAL.items():
        session.add(TestCase(f'IOS-MANUAL-{code}', name, 'ios-manual', Mode.MANUAL, description,
                             required=False)).skipped(f'사람 확인 필요 (AI_ONDEVICE_DEVICE_QA.md {code})')
    session.add(TestCase('IOS-MAC-build', 'Xcode 빌드·iOS Simulator 검증', 'ios-macos', Mode.MANUAL,
                         'macOS 최종 검증 단계에서 실행', required=False)).skipped(
        'Windows에서는 Xcode/Simulator를 실행하지 않음 — 최종 단계에서 macOS(ios-ci.yml, 별도 승인)로 검증')
    if not script.is_file():
        tools.not_run('ios-device-test.ps1 없음: PR #52(feat/windows-ios-debug)가 이 브랜치에 병합되지 않았음',
                      Failure.ENVIRONMENT)
        ingest(session, None, 'PR #52 도구 미병합')
        return
    if os.name != 'nt':
        tools.not_run('PR #52 도구는 Windows 전용', Failure.ENVIRONMENT)
        ingest(session, None, 'Windows가 아님')
        return
    if not udid or not ios_version:
        tools.not_run('-Udid 와 -IosVersion 이 필요함 (Doctor로 확인)', Failure.USAGE)
        ingest(session, None, '-Udid/-IosVersion 누락')
        return
    tools.passed(str(script.relative_to(repo)))
    before = latest_result(repo)
    try:
        result = proc.run(['powershell.exe', '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', str(script),
                           '-Action', 'Smoke', '-Udid', udid, '-IosVersion', ios_version],
                          timeout=session.options.test_timeout, log=session.logs / 'ios-smoke.log')
    except proc.CommandTimeout as error:
        ingest(session, None, str(error))
        return
    after = latest_result(repo)
    fresh = after if after and after != before else None
    ingest(session, fresh, '' if fresh else f'Smoke exit {result.returncode}, 새 result.json 없음 '
                                            '(Tunnel/Server 창이 실행 중인지 확인)', smoke_exit=result.returncode)
