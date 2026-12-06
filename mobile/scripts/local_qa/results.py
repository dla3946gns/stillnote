"""Test result model, overall verdict and process exit codes.

A test is only PASSED when it actually ran and its checks held. Anything that could not run is
NOT_RUN (unexpected: missing tool, build failure, device lost) or SKIPPED (by design: opt-in
not given, unsupported device, real model unavailable). Neither is ever counted as a pass.
"""
from __future__ import annotations

import dataclasses
import enum
import time
from typing import Iterable


class Status(str, enum.Enum):
    PASSED = 'passed'
    FAILED = 'failed'
    NOT_RUN = 'not_run'
    SKIPPED = 'skipped'


class Mode(str, enum.Enum):
    """How a result was produced. Simulated AI results must never be read as real-model results."""
    HOST = 'host'                    # JVM / Python unit tests on the laptop
    INSTRUMENTED = 'instrumented'    # Android instrumentation on emulator/device
    APPIUM = 'appium'                # black-box UI automation
    AI_SIMULATED = 'ai-simulated'    # scripted fake model responses through the real validator
    AI_REAL = 'ai-real'              # actual on-device model inference
    PROBE = 'probe'                  # environment / capability inspection
    BUILD = 'build'                  # compiling/packaging; never proof that the product works
    MANUAL = 'manual'                # needs a human; never auto-passed


class Failure(str, enum.Enum):
    """Failure categories; each maps to a distinct exit code."""
    TEST = 'test-failure'
    ENVIRONMENT = 'environment-missing'
    DEVICE = 'device-not-connected'
    BUILD = 'build-failure'
    TIMEOUT = 'timeout'
    ARTIFACT = 'artifact-collection-failure'
    USAGE = 'usage-error'
    INTERNAL = 'automation-internal-error'
    COVERAGE = 'required-evidence-missing'   # ran, but what had to be proven was not (e.g. no real AI result)


class ExitCode(enum.IntEnum):
    PASS = 0
    TEST_FAILURE = 1
    USAGE = 2
    ENVIRONMENT = 3
    DEVICE = 4
    BUILD = 5
    TIMEOUT = 6
    INCOMPLETE = 7       # no failure, but something required was NOT_RUN (or SKIPPED with --strict)
    ARTIFACT = 8         # tests passed but screenshots/logs could not be collected
    INTERNAL = 9         # bug in the automation itself


# Priority when several problems occur: the most actionable root cause wins.
_FAILURE_EXIT = {
    Failure.INTERNAL: ExitCode.INTERNAL,
    Failure.USAGE: ExitCode.USAGE,
    Failure.ENVIRONMENT: ExitCode.ENVIRONMENT,
    Failure.DEVICE: ExitCode.DEVICE,
    Failure.BUILD: ExitCode.BUILD,
    Failure.TIMEOUT: ExitCode.TIMEOUT,
    Failure.TEST: ExitCode.TEST_FAILURE,
    Failure.COVERAGE: ExitCode.INCOMPLETE,
    Failure.ARTIFACT: ExitCode.ARTIFACT,
}
_PRIORITY = [Failure.INTERNAL, Failure.USAGE, Failure.ENVIRONMENT, Failure.DEVICE, Failure.BUILD, Failure.TIMEOUT,
             Failure.TEST, Failure.COVERAGE, Failure.ARTIFACT]


@dataclasses.dataclass
class TestCase:
    id: str
    name: str
    suite: str
    mode: Mode
    expected: str
    status: Status = Status.NOT_RUN
    actual: str = ''
    failure_reason: str = ''
    failure_kind: Failure | None = None
    duration_s: float = 0.0
    screenshots: list[str] = dataclasses.field(default_factory=list)
    logs: list[str] = dataclasses.field(default_factory=list)
    metrics: dict[str, float | int | str] = dataclasses.field(default_factory=dict)
    required: bool = True

    def passed(self, actual: str = '', duration_s: float | None = None) -> 'TestCase':
        self.status, self.actual = Status.PASSED, actual or self.actual or 'as expected'
        self.failure_reason, self.failure_kind = '', None
        if duration_s is not None:
            self.duration_s = duration_s
        return self

    def failed(self, reason: str, kind: Failure = Failure.TEST, actual: str = '',
               duration_s: float | None = None) -> 'TestCase':
        self.status, self.failure_reason, self.failure_kind = Status.FAILED, reason, kind
        self.actual = actual or self.actual or reason
        if duration_s is not None:
            self.duration_s = duration_s
        return self

    def not_run(self, reason: str, kind: Failure = Failure.ENVIRONMENT) -> 'TestCase':
        self.status, self.failure_reason, self.failure_kind = Status.NOT_RUN, reason, kind
        self.actual = self.actual or 'not executed'
        return self

    def skipped(self, reason: str) -> 'TestCase':
        self.status, self.failure_reason, self.failure_kind = Status.SKIPPED, reason, None
        self.actual = self.actual or 'skipped'
        return self

    def to_json(self) -> dict:
        data = dataclasses.asdict(self)
        data['mode'] = self.mode.value
        data['status'] = self.status.value
        data['failure_kind'] = self.failure_kind.value if self.failure_kind else None
        return data


@dataclasses.dataclass
class RunContext:
    run_id: str
    target: str
    suite: str
    commit_sha: str
    commit_dirty: bool
    branch: str
    started_at: str
    environment: dict = dataclasses.field(default_factory=dict)
    strict: bool = False


class Recorder:
    """Collects test cases and artifact problems for one run."""

    def __init__(self, context: RunContext):
        self.context = context
        self.cases: list[TestCase] = []
        self.artifact_errors: list[str] = []
        self.notes: list[str] = []
        self._start = time.monotonic()

    def add(self, case: TestCase) -> TestCase:
        if any(existing.id == case.id for existing in self.cases):
            raise ValueError(f'Duplicate test id: {case.id}')
        self.cases.append(case)
        return case

    def extend(self, cases: Iterable[TestCase]) -> None:
        for case in cases:
            self.add(case)

    def artifact_error(self, message: str) -> None:
        self.artifact_errors.append(message)

    @property
    def elapsed_s(self) -> float:
        return round(time.monotonic() - self._start, 3)

    def counts(self) -> dict[str, int]:
        result = {status.value: 0 for status in Status}
        for case in self.cases:
            result[case.status.value] += 1
        result['total'] = len(self.cases)
        return result


NON_PRODUCT = frozenset({Mode.PROBE, Mode.BUILD, Mode.MANUAL})


def verdict(cases: list[TestCase], artifact_errors: list[str], strict: bool = False) -> tuple[str, ExitCode]:
    """Overall verdict. Never PASS when nothing ran or a required test did not run."""
    kinds = {case.failure_kind for case in cases
             if case.status in (Status.FAILED, Status.NOT_RUN) and case.failure_kind and case.required}
    failed = any(case.status == Status.FAILED for case in cases)
    for kind in _PRIORITY:
        if kind in kinds and kind != Failure.ARTIFACT:
            if kind == Failure.TEST and not failed:
                continue
            return ('FAIL' if failed else 'INCOMPLETE'), _FAILURE_EXIT[kind]
    if failed:
        return 'FAIL', ExitCode.TEST_FAILURE
    required_not_run = [c for c in cases if c.required and c.status == Status.NOT_RUN]
    if required_not_run:
        return 'INCOMPLETE', ExitCode.INCOMPLETE
    # Builds, probes and manual placeholders prove nothing about the product on their own.
    product_passed = [c for c in cases if c.status == Status.PASSED and c.required and c.mode not in NON_PRODUCT]
    if not product_passed:
        return 'INCOMPLETE', ExitCode.INCOMPLETE
    skipped = [c for c in cases if c.status == Status.SKIPPED and c.required]
    # Strict mode: something required did not run, which outranks missing screenshots/logs.
    if skipped and strict:
        return 'INCOMPLETE', ExitCode.INCOMPLETE
    if artifact_errors or Failure.ARTIFACT in kinds:
        return 'PASS_WITH_ARTIFACT_ERRORS', ExitCode.ARTIFACT
    if skipped:
        return 'PASS_WITH_SKIPS', ExitCode.PASS
    return 'PASS', ExitCode.PASS
