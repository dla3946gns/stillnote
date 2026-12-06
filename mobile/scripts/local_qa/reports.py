"""JSON, JUnit XML, HTML and reviewer-oriented Markdown reports for one QA run."""
from __future__ import annotations

import hashlib
import html
import json
from pathlib import Path
from xml.etree import ElementTree as ET

from . import proc
from .results import Mode, Recorder, Status, verdict

SCHEMA_VERSION = 1


def _relative(path: str, base: Path) -> str:
    try:
        return Path(path).resolve().relative_to(base.resolve()).as_posix()
    except ValueError:
        return Path(path).name


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1 << 16), b''):
            digest.update(chunk)
    return digest.hexdigest()


def _redact_all(value):
    if isinstance(value, str):
        return proc.redact(value)
    if isinstance(value, list):
        return [_redact_all(v) for v in value]
    if isinstance(value, dict):
        return {k: _redact_all(v) for k, v in value.items()}
    return value


def build_document(recorder: Recorder, output: Path) -> dict:
    return _redact_all(_build_document(recorder, output))


def _build_document(recorder: Recorder, output: Path) -> dict:
    result, exit_code = verdict(recorder.cases, recorder.artifact_errors, recorder.context.strict)
    cases = []
    for case in recorder.cases:
        data = case.to_json()
        data['screenshots'] = [_relative(p, output) for p in case.screenshots]
        data['logs'] = [_relative(p, output) for p in case.logs]
        cases.append(data)
    by_mode: dict[str, dict[str, int]] = {}
    for case in recorder.cases:
        bucket = by_mode.setdefault(case.mode.value, {s.value: 0 for s in Status})
        bucket[case.status.value] += 1
    artifacts = []
    for file in sorted(p for p in output.rglob('*') if p.is_file()):
        if file.name.startswith('report.') or file.name == 'REVIEW.md':
            continue
        artifacts.append({'path': file.relative_to(output).as_posix(), 'bytes': file.stat().st_size,
                          'sha256': _sha256(file)})
    context = recorder.context
    return {
        'schemaVersion': SCHEMA_VERSION,
        'runId': context.run_id,
        'target': context.target,
        'suite': context.suite,
        'commit': {'sha': context.commit_sha, 'dirty': context.commit_dirty, 'branch': context.branch},
        'startedAt': context.started_at,
        'durationSeconds': recorder.elapsed_s,
        'environment': context.environment,
        'verdict': result,
        'exitCode': int(exit_code),
        'counts': recorder.counts(),
        'countsByMode': by_mode,
        'artifactErrors': recorder.artifact_errors,
        'notes': recorder.notes,
        'tests': cases,
        'artifacts': artifacts,
        'disclaimers': [
            'not_run and skipped tests were NOT executed and are not successes.',
            'ai-simulated results use scripted responses and say nothing about real model quality.',
            'ai-real results only exist when on-device inference actually ran.',
        ],
    }


def write_json(document: dict, output: Path) -> Path:
    path = output / 'report.json'
    path.write_text(json.dumps(document, ensure_ascii=False, indent=2), encoding='utf-8')
    return path


def write_junit(document: dict, output: Path) -> Path:
    suites = ET.Element('testsuites', name=f"aj-notes-{document['target']}-{document['suite']}",
                        tests=str(document['counts']['total']),
                        failures=str(document['counts'][Status.FAILED.value]),
                        errors=str(document['counts'][Status.NOT_RUN.value]),
                        skipped=str(document['counts'][Status.SKIPPED.value]),
                        time=f"{document['durationSeconds']:.3f}")
    grouped: dict[str, list[dict]] = {}
    for case in document['tests']:
        grouped.setdefault(case['suite'], []).append(case)
    for suite_name, cases in grouped.items():
        suite = ET.SubElement(suites, 'testsuite', name=suite_name, tests=str(len(cases)),
                              failures=str(sum(c['status'] == 'failed' for c in cases)),
                              errors=str(sum(c['status'] == 'not_run' for c in cases)),
                              skipped=str(sum(c['status'] == 'skipped' for c in cases)),
                              time=f"{sum(c['duration_s'] for c in cases):.3f}")
        props = ET.SubElement(suite, 'properties')
        for key, value in [('commit', document['commit']['sha']), ('target', document['target']),
                           ('runId', document['runId'])]:
            ET.SubElement(props, 'property', name=key, value=str(value))
        for case in cases:
            element = ET.SubElement(suite, 'testcase', classname=f"{suite_name}.{case['mode']}",
                                    name=f"{case['id']} {case['name']}", time=f"{case['duration_s']:.3f}")
            if case['status'] == 'failed':
                ET.SubElement(element, 'failure', message=case['failure_reason'][:500],
                              type=case['failure_kind'] or 'failure').text = case['actual']
            elif case['status'] == 'not_run':
                ET.SubElement(element, 'error', message='NOT RUN: ' + case['failure_reason'][:480],
                              type=case['failure_kind'] or 'not-run')
            elif case['status'] == 'skipped':
                ET.SubElement(element, 'skipped', message=case['failure_reason'][:500])
            out = f"expected: {case['expected']}\nactual: {case['actual']}"
            if case['metrics']:
                out += '\nmetrics: ' + json.dumps(case['metrics'], ensure_ascii=False)
            ET.SubElement(element, 'system-out').text = out
    path = output / 'report.junit.xml'
    ET.ElementTree(suites).write(path, encoding='utf-8', xml_declaration=True)
    return path


_COLORS = {'passed': '#1b7f3b', 'failed': '#b3261e', 'not_run': '#8a5a00', 'skipped': '#5f6368'}


def write_html(document: dict, output: Path) -> Path:
    esc = html.escape
    rows = []
    for case in document['tests']:
        shots = ' '.join(f'<a href="{esc(p)}">{esc(Path(p).name)}</a>' for p in case['screenshots'])
        logs = ' '.join(f'<a href="{esc(p)}">{esc(Path(p).name)}</a>' for p in case['logs'])
        metrics = esc(json.dumps(case['metrics'], ensure_ascii=False)) if case['metrics'] else ''
        rows.append(
            f"<tr><td><code>{esc(case['id'])}</code></td><td>{esc(case['suite'])}</td>"
            f"<td>{esc(case['name'])}</td><td>{esc(case['mode'])}</td>"
            f"<td style='color:{_COLORS[case['status']]};font-weight:600'>{esc(case['status'])}</td>"
            f"<td>{esc(case['expected'])}</td><td>{esc(case['actual'])}</td>"
            f"<td>{esc(case['failure_reason'])}</td><td>{case['duration_s']:.2f}s</td>"
            f"<td>{metrics}</td><td>{shots} {logs}</td></tr>")
    counts = document['counts']
    env = ''.join(f'<tr><th>{esc(str(k))}</th><td>{esc(str(v))}</td></tr>'
                  for k, v in document['environment'].items())
    errors = ''.join(f'<li>{esc(e)}</li>' for e in document['artifactErrors'])
    notes = ''.join(f'<li>{esc(n)}</li>' for n in document['notes'])
    page = f"""<!DOCTYPE html>
<html lang="ko"><head><meta charset="utf-8"><title>AJ Notes QA {esc(document['runId'])}</title>
<style>body{{font-family:system-ui,sans-serif;margin:24px;color:#222}}table{{border-collapse:collapse;width:100%;font-size:13px}}
th,td{{border:1px solid #ddd;padding:6px;vertical-align:top;text-align:left}}th{{background:#f4f1ea}}
.verdict{{font-size:20px;font-weight:700}}</style></head><body>
<h1>AJ Notes 로컬 QA 보고서</h1>
<p class="verdict">결과: {esc(document['verdict'])} (exit {document['exitCode']})</p>
<p>대상 {esc(document['target'])} · 스위트 {esc(document['suite'])} · 커밋 <code>{esc(document['commit']['sha'])}</code>
{'(로컬 변경 있음)' if document['commit']['dirty'] else ''} · 브랜치 {esc(document['commit']['branch'])} ·
시작 {esc(document['startedAt'])} · {document['durationSeconds']:.1f}s</p>
<p>성공 {counts['passed']} · 실패 {counts['failed']} · 미실행 {counts['not_run']} · 건너뜀 {counts['skipped']} · 전체 {counts['total']}</p>
<p><strong>미실행·건너뜀은 성공이 아닙니다. ai-simulated는 가상 응답 검증이며 실제 모델 품질과 무관합니다.</strong></p>
<h2>환경</h2><table>{env}</table>
{f'<h2>산출물 수집 오류</h2><ul>{errors}</ul>' if errors else ''}
{f'<h2>참고</h2><ul>{notes}</ul>' if notes else ''}
<h2>테스트</h2><table><tr><th>ID</th><th>스위트</th><th>이름</th><th>모드</th><th>상태</th><th>기대 결과</th>
<th>실제 결과</th><th>실패 원인</th><th>시간</th><th>측정값</th><th>증거</th></tr>{''.join(rows)}</table>
</body></html>"""
    path = output / 'report.html'
    path.write_text(page, encoding='utf-8')
    return path


def write_review(document: dict, output: Path) -> Path:
    """Facts-only brief for an independent reviewer (e.g. ChatGPT) who did not watch the run."""
    lines = [
        '# AJ Notes QA run — independent review brief',
        '',
        'Review this run independently. Treat `report.json` as the source of truth; this file only lists',
        'facts copied from it. Check that: (1) no test marked passed lacks evidence, (2) ai-simulated and',
        'ai-real results are not mixed, (3) not_run/skipped items are not counted as success,',
        '(4) artifact SHA-256 values match the files, (5) logs contain no personal data.',
        '',
        f"- runId: `{document['runId']}`",
        f"- target / suite: `{document['target']}` / `{document['suite']}`",
        f"- commit: `{document['commit']['sha']}` dirty={document['commit']['dirty']} "
        f"branch=`{document['commit']['branch']}`",
        f"- verdict: **{document['verdict']}** (exit {document['exitCode']})",
        f"- counts: {json.dumps(document['counts'])}",
        f"- counts by mode: {json.dumps(document['countsByMode'])}",
        '',
        '## Non-passing tests',
        '',
    ]
    non_passing = [c for c in document['tests'] if c['status'] != 'passed']
    if not non_passing:
        lines.append('(none)')
    for case in non_passing:
        lines.append(f"- `{case['id']}` [{case['mode']}] **{case['status']}** — {case['failure_reason']}")
    lines += ['', '## AI results by mode', '']
    for mode in (Mode.AI_REAL.value, Mode.AI_SIMULATED.value):
        subset = [c for c in document['tests'] if c['mode'] == mode]
        lines.append(f'### {mode} ({len(subset)})')
        for case in subset:
            lines.append(f"- `{case['id']}` {case['status']}: {case['actual']}"
                         + (f" metrics={json.dumps(case['metrics'], ensure_ascii=False)}" if case['metrics'] else ''))
        lines.append('')
    lines += ['## Artifacts (SHA-256)', '']
    lines += [f"- `{a['path']}` {a['bytes']} B `{a['sha256']}`" for a in document['artifacts']] or ['(none)']
    path = output / 'REVIEW.md'
    path.write_text('\n'.join(lines) + '\n', encoding='utf-8')
    return path


def write_all(recorder: Recorder, output: Path) -> dict:
    output.mkdir(parents=True, exist_ok=True)
    document = build_document(recorder, output)
    write_json(document, output)
    write_junit(document, output)
    write_html(document, output)
    write_review(document, output)
    return document
