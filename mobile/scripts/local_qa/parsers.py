"""Parsers for `am instrument -r` raw output, Gradle JUnit XML, dumpsys meminfo and AI QA log lines."""
from __future__ import annotations

import dataclasses
import re
from pathlib import Path
from xml.etree import ElementTree as ET


@dataclasses.dataclass
class InstrumentedResult:
    class_name: str
    method: str
    status: str            # passed | failed | skipped
    message: str = ''
    duration_s: float = 0.0

    @property
    def full_name(self) -> str:
        return f'{self.class_name}#{self.method}'


@dataclasses.dataclass
class InstrumentationRun:
    results: list[InstrumentedResult]
    completed: bool          # INSTRUMENTATION_CODE: -1 (Activity.RESULT_OK) seen and no crash message
    crash: str = ''
    code: int | None = None
    discovery_complete: bool = False  # strict, exactly one complete result per discovered test
    single_execution_complete: bool = False  # one invocation; valid assumption/ignored sequence allowed


# AndroidJUnitRunner status codes
_START, _OK, _ERROR, _FAILURE, _IGNORED, _ASSUMPTION = 1, 0, -1, -2, -3, -4
_RESULT_OK = -1
_SEVERITY = {'passed': 0, 'skipped': 1, 'failed': 2}


def parse_instrumentation(raw: str) -> InstrumentationRun:
    """Parse `adb shell am instrument -r -w` output.

    A later status never downgrades an earlier one for the same test (the runner may report an
    assumption failure followed by OK). Partial or crashed output yields completed=False.
    """
    results: dict[str, InstrumentedResult] = {}
    values: dict[str, str] = {}
    last_key = None
    started: list[str] = []
    starts: dict[str, int] = {}
    terminals: dict[str, list[int]] = {}
    code: int | None = None
    final_codes = 0
    advertised_counts: set[int] = set()
    advertised_indices: set[int] = set()
    result_stream: list[str] = []
    in_result_stream = False
    crash = ''
    for line in raw.splitlines():
        line = line.rstrip('\r')
        # Reserved runner fields must use the expected syntax, even after an otherwise valid result.
        if any(line.startswith(prefix + ':') and not line.startswith(prefix + ': ')
               for prefix in ('INSTRUMENTATION_STATUS', 'INSTRUMENTATION_STATUS_CODE',
                              'INSTRUMENTATION_RESULT', 'INSTRUMENTATION_CODE')):
            crash = crash or 'Malformed instrumentation protocol line'
            in_result_stream = False
            continue
        if line.startswith('INSTRUMENTATION_STATUS: '):
            in_result_stream = False
            if final_codes:
                crash = crash or 'Instrumentation status after final result'
            key, separator, value = line[len('INSTRUMENTATION_STATUS: '):].partition('=')
            if not separator or not key:
                crash = crash or 'Malformed instrumentation status field'
            if key in ('class', 'test', 'numtests', 'current') and key in values:
                crash = crash or 'Duplicate instrumentation identity field'
            values[key] = value
            last_key = key
        elif line.startswith('INSTRUMENTATION_STATUS_CODE: '):
            in_result_stream = False
            try:
                status_code = int(line.split(':', 1)[1].strip())
            except ValueError:
                crash = 'Malformed instrumentation status code'
                values, last_key = {}, None
                continue
            if final_codes:
                crash = crash or 'Instrumentation status after final result'
            if 'numtests' in values:
                try:
                    advertised_counts.add(int(values['numtests']))
                except ValueError:
                    crash = crash or 'Malformed instrumentation test count'
            if 'current' in values:
                try:
                    index = int(values['current'])
                    if index < 1:
                        raise ValueError('nonpositive index')
                    advertised_indices.add(index)
                except ValueError:
                    crash = crash or 'Malformed instrumentation test index'
            cls, method = values.get('class', ''), values.get('test', '')
            name = f'{cls}#{method}'
            if not cls or not method:
                crash = crash or 'Instrumentation status missing class or test'
            elif status_code == _START:
                if name in terminals:
                    crash = crash or 'Instrumentation start after terminal result'
                starts[name] = starts.get(name, 0) + 1
                if name not in started:
                    started.append(name)
            else:
                if name not in starts and status_code != _IGNORED:
                    crash = crash or 'Instrumentation terminal without a start'
                terminals.setdefault(name, []).append(status_code)
                if status_code not in (_OK, _ERROR, _FAILURE, _IGNORED, _ASSUMPTION):
                    crash = crash or 'Unknown instrumentation status code'
                stack = values.get('stack', '')
                message = stack.strip().splitlines()[0] if stack.strip() else ''
                status = {_OK: 'passed', _ERROR: 'failed', _FAILURE: 'failed',
                          _IGNORED: 'skipped', _ASSUMPTION: 'skipped'}.get(status_code, 'failed')
                previous = results.get(name)
                if previous is None or _SEVERITY[status] > _SEVERITY[previous.status]:
                    results[name] = InstrumentedResult(cls, method, status, message)
            values, last_key = {}, None
        elif line.startswith('INSTRUMENTATION_RESULT: '):
            if values:
                crash = crash or 'Unterminated instrumentation status bundle'
            if final_codes:
                crash = crash or 'Instrumentation result after final code'
            key, separator, value = line[len('INSTRUMENTATION_RESULT: '):].partition('=')
            if not separator or not key:
                crash = crash or 'Malformed instrumentation result field'
            in_result_stream = key == 'stream'
            if in_result_stream:
                result_stream.append(value)
            if key == 'shortMsg' and value:
                crash = value
            last_key = None
        elif line.startswith('INSTRUMENTATION_CODE: '):
            in_result_stream = False
            if values:
                crash = crash or 'Unterminated instrumentation status bundle'
            final_codes += 1
            try:
                code = int(line.split(':', 1)[1].strip())
            except ValueError:
                code = None
        elif line.startswith('INSTRUMENTATION_FAILED') or 'Process crashed' in line:
            crash = crash or line.strip()
        elif in_result_stream:
            result_stream.append(line)
        elif last_key is not None:
            values[last_key] = values.get(last_key, '') + '\n' + line
    if values:
        crash = crash or 'Unterminated instrumentation status bundle'
    # A terminal result is required even when the runner reports Activity.RESULT_OK.
    for name in started:
        if name not in results:
            crash = crash or 'Instrumentation test interrupted before completion'
            cls, method = name.split('#', 1)
            results[name] = InstrumentedResult(cls, method, 'failed', crash)
    completed = code == _RESULT_OK and final_codes == 1 and not crash
    # The JUnit summary is optional. If supplied, explicit failures cannot support PASS,
    # and a reported successful test count must agree with a single successful execution.
    summary = '\n'.join(result_stream)
    summary_failed = bool(re.search(r'(?m)^\s*FAILURES!!!\s*$', summary)) or any(
        int(count) > 0 for count in re.findall(r'(?m)^\s*Tests run:\s*\d+,\s*Failures:\s*(\d+)', summary))
    summary_pass_counts = {int(count) for count in re.findall(r'(?m)^\s*OK \((\d+) tests?\)\s*$', summary)}
    # Ignored tests can have a terminal event without a start. Duplicate terminal events
    # are tolerated in normal execution (e.g. assumption then OK), never for discovery.
    discovery_complete = (completed and not summary_failed and bool(results)
                          and (not advertised_counts or advertised_counts == {len(results)})) and all(
        len(terminals.get(name, [])) == 1
        and (starts.get(name, 0) == 1 or (
            starts.get(name, 0) == 0 and terminals.get(name) == [_IGNORED]))
        and result.status in ('passed', 'skipped')
        for name, result in results.items()
    )
    single_execution_complete = False
    if (completed and not summary_failed and len(results) == 1
            and (not advertised_counts or advertised_counts == {1})
            and (not advertised_indices or advertised_indices == {1})):
        name = next(iter(results))
        events = terminals.get(name, [])
        summary_matches = (results[name].status != 'passed' or not summary_pass_counts or summary_pass_counts == {1})
        # An ignored test may omit its start. An assumption (or failure) followed by OK
        # is a runner convention, not a second execution; its stronger status is retained.
        single_execution_complete = summary_matches and (
            (starts.get(name, 0) == 1 and (
                len(events) == 1 or events in ([_ASSUMPTION, _OK], [_FAILURE, _OK], [_ERROR, _OK])))
            or (starts.get(name, 0) == 0 and events == [_IGNORED])
        )
    return InstrumentationRun(list(results.values()), completed, crash, code, discovery_complete,
                              single_execution_complete)


@dataclasses.dataclass
class HostTestResult:
    class_name: str
    name: str
    status: str
    message: str
    duration_s: float


def parse_junit_dir(directory: Path) -> list[HostTestResult]:
    """Read every Gradle `TEST-*.xml` file below directory."""
    results = []
    for file in sorted(directory.rglob('TEST-*.xml')):
        root = ET.parse(file).getroot()
        for case in root.iter('testcase'):
            status, message = 'passed', ''
            failure = case.find('failure')
            if failure is None:
                failure = case.find('error')
            if failure is not None:
                status, message = 'failed', (failure.get('message') or failure.text or '').strip()[:500]
            elif case.find('skipped') is not None:
                status = 'skipped'
            results.append(HostTestResult(case.get('classname', ''), case.get('name', ''), status, message,
                                          float(case.get('time', '0') or 0)))
    return results


_PSS = re.compile(r'^\s*TOTAL PSS:\s*(\d+)', re.MULTILINE)
_TOTAL = re.compile(r'^\s*TOTAL\s+(\d+)', re.MULTILINE)


def parse_meminfo_pss_kib(text: str) -> int | None:
    match = _PSS.search(text) or _TOTAL.search(text)
    return int(match.group(1)) if match else None


_AI_LINE = re.compile(r'AJNotesAiQA[^:]*:\s*(?P<body>(?:capability|real|simulated)\b.*)$')
_KV = re.compile(r'(\w+)=([^\s]+)')


def parse_ai_log(logcat: str) -> list[dict[str, str]]:
    """Lines like `AJNotesAiQA: real op=PROOFREAD case=seed1 outcome=SUCCESS ms=812 pss_kib=9000`."""
    events = []
    for line in logcat.splitlines():
        match = _AI_LINE.search(line)
        if not match:
            continue
        body = match.group('body')
        event = {'kind': body.split()[0]}
        event.update(dict(_KV.findall(body)))
        events.append(event)
    return events


_FATAL_START = re.compile(r'AndroidRuntime.*FATAL EXCEPTION')
_TAG = re.compile(r'^\S+\s+\S+\s+\d+\s+\d+\s+[VDIWEF]\s+(?P<tag>[^:]+?)\s*:')


def filter_logcat(text: str, packages: tuple[str, ...], tags: tuple[str, ...]) -> str:
    """Keep only allow-listed tags, and AndroidRuntime crash blocks that belong to our packages.

    Device logs contain other apps' data; nothing else is retained.
    """
    kept: list[str] = []
    block: list[str] = []

    def flush() -> None:
        if block and any(p in line for line in block for p in packages):
            kept.extend(block)
        block.clear()

    for line in text.splitlines():
        match = _TAG.match(line)
        tag = match.group('tag').strip() if match else ''
        if tag == 'AndroidRuntime':
            if _FATAL_START.search(line):
                flush()
            block.append(line)
            continue
        flush()
        if tag in tags:
            kept.append(line)
    flush()
    return '\n'.join(kept) + ('\n' if kept else '')


_DEVICE_LINE = re.compile(r'^\S+\s+\S+\s+(\d+)\s+\d+\s+[VDIWEF]\s+'
                          r'(AJNotesAiQA|AJNotesMemoryQA)\s*:\s*(.*)$')
_DEVICE_AI_FIELDS = ('mode', 'run', 'test', 'pid', 'op', 'case', 'request_id', 'inference', 'validation',
                     'quality', 'outcome', 'ms', 'pss_kib_before', 'pss_kib_after', 'status', 'offline')
_DEVICE_MODES = {'capability': 'probe', 'real': 'ai-real', 'simulated': 'ai-simulated'}
_DEVICE_CASES = {'capability', 'proofread-korean', 'proofread-protected', 'proofread-name',
                 'summarize-korean', 'proofread-repeat-1', 'proofread-repeat-2',
                 'smoke-proofread', 'smoke-summarize', 'preserve-number-url-emoji-name',
                 'summary-facts', 'invalid-responses', 'approve-undo', 'async-duplicate-stale',
                 'unsupported-device'}
_DEVICE_FIXED = {
    'op': {'PROOFREAD', 'SUMMARIZE', 'EXTRACT_TASKS'},
    'inference': {'COMPLETED', 'NOT_RUN', 'FAILED'},
    'quality': {'UNVERIFIED'},
    'status': {'UNAVAILABLE', 'NEEDS_MODEL', 'READY'},
    'offline': {'true', 'false'},
}


def filter_device_logcat(raw: str, run_id: str, test_id: str, mode: str) -> str:
    """After device-side UID filtering, retain only matching structured events, never raw messages."""
    kept = []
    for line in raw.splitlines():
        match = _DEVICE_LINE.fullmatch(line)
        if not match:
            continue
        pid, tag, body = match.groups()
        kind, _, fields = body.partition(' ') if tag == 'AJNotesAiQA' else ('memory', ' ', body)
        values = {}
        for token in fields.split():
            key, sep, value = token.partition('=')
            if not sep or not re.fullmatch(r'[A-Za-z0-9_-]{1,180}', value) or key in values:
                break
            values[key] = value
        else:
            if (values.get('run'), values.get('test'), values.get('mode'), values.get('pid')) != (
                    run_id, test_id, mode, pid):
                continue
            if tag == 'AJNotesMemoryQA':
                if mode != 'instrumented' or not all(values.get(k, '').isdigit() for k in ('cycles', 'pss_kib')):
                    continue
                kept.append(f"AJNotesMemoryQA: cycles={values['cycles']} pss_kib={values['pss_kib']}")
                continue
            if _DEVICE_MODES.get(kind) != mode or set(values) - set(_DEVICE_AI_FIELDS):
                continue
            if 'case' in values and values['case'] not in _DEVICE_CASES:
                continue
            if any(key in values and values[key] not in allowed for key, allowed in _DEVICE_FIXED.items()):
                continue
            if any(key in values and not values[key].isdigit()
                   for key in ('request_id', 'ms', 'pss_kib_before', 'pss_kib_after')):
                continue
            if any(key in values and not re.fullmatch(r'[A-Z_]{1,60}', values[key])
                   for key in ('validation', 'outcome')):
                continue
            kept.append('AJNotesAiQA: ' + kind + ' ' + ' '.join(
                f'{key}={values[key]}' for key in _DEVICE_AI_FIELDS if key in values))
    return '\n'.join(kept) + ('\n' if kept else '')
