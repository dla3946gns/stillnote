import json
import tempfile
import unittest
from pathlib import Path
from xml.etree import ElementTree as ET

from local_qa import reports
from local_qa.results import ExitCode, Failure, Mode, Recorder, RunContext, Status, TestCase, verdict


def case(status: Status, kind: Failure | None = None, required: bool = True, mode: Mode = Mode.HOST) -> TestCase:
    item = TestCase(f'T-{status.value}-{id(object())}', 'n', 's', mode, 'e', required=required)
    if status == Status.PASSED:
        item.passed()
    elif status == Status.FAILED:
        item.failed('boom', kind or Failure.TEST)
    elif status == Status.NOT_RUN:
        item.not_run('missing', kind or Failure.ENVIRONMENT)
    else:
        item.skipped('by design')
    return item


class VerdictTests(unittest.TestCase):
    def test_all_passed(self):
        self.assertEqual(verdict([case(Status.PASSED)], []), ('PASS', ExitCode.PASS))

    def test_nothing_ran_is_never_pass(self):
        self.assertEqual(verdict([], [])[1], ExitCode.INCOMPLETE)
        self.assertEqual(verdict([case(Status.SKIPPED)], [])[1], ExitCode.INCOMPLETE)

    def test_failure(self):
        self.assertEqual(verdict([case(Status.PASSED), case(Status.FAILED)], []), ('FAIL', ExitCode.TEST_FAILURE))

    def test_not_run_is_not_success(self):
        result = verdict([case(Status.PASSED), case(Status.NOT_RUN)], [])
        self.assertEqual(result, ('INCOMPLETE', ExitCode.ENVIRONMENT))

    def test_root_cause_exit_codes(self):
        for kind, code in [(Failure.DEVICE, ExitCode.DEVICE), (Failure.BUILD, ExitCode.BUILD),
                           (Failure.TIMEOUT, ExitCode.TIMEOUT), (Failure.ENVIRONMENT, ExitCode.ENVIRONMENT)]:
            with self.subTest(kind=kind):
                self.assertEqual(verdict([case(Status.PASSED), case(Status.NOT_RUN, kind)], [])[1], code)
        self.assertEqual(verdict([case(Status.FAILED, Failure.TIMEOUT)], [])[1], ExitCode.TIMEOUT)

    def test_skips_pass_unless_strict(self):
        cases = [case(Status.PASSED), case(Status.SKIPPED)]
        self.assertEqual(verdict(cases, []), ('PASS_WITH_SKIPS', ExitCode.PASS))
        self.assertEqual(verdict(cases, [], strict=True), ('INCOMPLETE', ExitCode.INCOMPLETE))

    def test_optional_items_do_not_block(self):
        cases = [case(Status.PASSED), case(Status.SKIPPED, required=False), case(Status.NOT_RUN, required=False)]
        self.assertEqual(verdict(cases, []), ('PASS', ExitCode.PASS))

    def test_artifact_errors(self):
        self.assertEqual(verdict([case(Status.PASSED)], ['logcat failed'])[1], ExitCode.ARTIFACT)

    def test_duplicate_ids_rejected(self):
        recorder = Recorder(RunContext('r', 'Host', 'Unit', 'sha', False, 'b', 'now'))
        recorder.add(TestCase('A', 'n', 's', Mode.HOST, 'e'))
        with self.assertRaises(ValueError):
            recorder.add(TestCase('A', 'n', 's', Mode.HOST, 'e'))


class ReportTests(unittest.TestCase):
    def setUp(self):
        self.output = Path(tempfile.mkdtemp())
        recorder = Recorder(RunContext('run-9', 'Device', 'AI', 'deadbeef', True, 'work', 'now', {'host.os': 'Windows'}))
        shot = self.output / 'screenshots' / 'a.png'
        shot.parent.mkdir()
        shot.write_bytes(b'png')
        ok = TestCase('AI-SIM-1', 'sim', 'ai-simulated', Mode.AI_SIMULATED, 'accepted <ok>')
        ok.passed('done & dusted')
        ok.screenshots.append(str(shot))
        real = TestCase('AI-REAL-1', 'real', 'ai-real', Mode.AI_REAL, 'inference')
        real.skipped('model not ready')
        real.metrics['ms'] = 812
        bad = TestCase('REG-1', 'reg', 'regression', Mode.INSTRUMENTED, 'saved')
        bad.failed('AssertionError: x', actual='y')
        down = TestCase('APPIUM-1', 'appium', 'appium', Mode.APPIUM, 'flow')
        down.not_run('Appium missing')
        recorder.extend([ok, real, bad, down])
        self.document = reports.write_all(recorder, self.output)

    def test_json_contains_required_fields(self):
        data = json.loads((self.output / 'report.json').read_text(encoding='utf-8'))
        self.assertEqual(data['commit'], {'sha': 'deadbeef', 'dirty': True, 'branch': 'work'})
        self.assertEqual(data['verdict'], 'FAIL')
        test = data['tests'][0]
        for field in ('id', 'suite', 'mode', 'expected', 'actual', 'status', 'failure_reason', 'duration_s',
                      'screenshots', 'logs'):
            self.assertIn(field, test)
        self.assertEqual(test['screenshots'], ['screenshots/a.png'])
        self.assertEqual(data['countsByMode']['ai-real']['skipped'], 1)
        self.assertEqual(data['artifacts'][0]['path'], 'screenshots/a.png')
        self.assertEqual(len(data['artifacts'][0]['sha256']), 64)

    def test_junit_maps_statuses(self):
        root = ET.parse(self.output / 'report.junit.xml').getroot()
        self.assertEqual(root.get('failures'), '1')
        self.assertEqual(root.get('errors'), '1')
        self.assertEqual(root.get('skipped'), '1')
        names = {c.get('name'): c for c in root.iter('testcase')}
        self.assertIsNotNone(names['APPIUM-1 appium'].find('error'))
        self.assertTrue(names['APPIUM-1 appium'].find('error').get('message').startswith('NOT RUN'))

    def test_html_escapes_and_labels(self):
        page = (self.output / 'report.html').read_text(encoding='utf-8')
        self.assertIn('accepted &lt;ok&gt;', page)
        self.assertIn('미실행·건너뜀은 성공이 아닙니다', page)

    def test_review_separates_ai_modes(self):
        review = (self.output / 'REVIEW.md').read_text(encoding='utf-8')
        self.assertIn('### ai-real (1)', review)
        self.assertIn('### ai-simulated (1)', review)
        self.assertIn('`APPIUM-1` [appium] **not_run**', review)


if __name__ == '__main__':
    unittest.main()
