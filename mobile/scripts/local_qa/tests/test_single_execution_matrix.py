"""Independent matrix for single-test runs: PASSED only with exactly one valid success of the requested test."""
import random
import unittest
from unittest import mock

from local_qa import catalog, proc, suites
from local_qa.results import Mode, Status
from local_qa.tests.fakes import FakeAdb, make_session

CLS = 'com.example.Test'


def status(cls, method, code, numtests=None):
    lines = []
    if numtests is not None:
        lines.append(f'INSTRUMENTATION_STATUS: numtests={numtests}')
    lines += [f'INSTRUMENTATION_STATUS: class={cls}', f'INSTRUMENTATION_STATUS: test={method}']
    if code in (-2, -4, -1):
        lines.append('INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: synthetic')
    lines.append(f'INSTRUMENTATION_STATUS_CODE: {code}')
    return lines


def output(events, code=-1, tail=True):
    """events: list of (class, method, status code[, numtests])."""
    lines = []
    for event in events:
        lines += status(*event)
    if tail:
        lines += ['INSTRUMENTATION_RESULT: stream=', 'OK', f'INSTRUMENTATION_CODE: {code}']
    return '\n'.join(lines) + '\n'


START, OK, ERROR, FAILURE, IGNORED, ASSUMPTION = 1, 0, -1, -2, -3, -4


class SingleExecutionMatrix(unittest.TestCase):
    def run_with(self, raw, returncode=0):
        session = make_session('Emulator')
        device = FakeAdb('emulator-5600', tests={CLS: {'ok': 'passed'}})
        original = device.instrument

        def instrument(runner, args, timeout):
            if args.get('log') == 'true':  # discovery
                return original(runner, args, timeout)
            return proc.Completed([], returncode, raw, 0)

        with mock.patch.object(device, 'instrument', side_effect=instrument):
            cases = suites.run_class(session, suites.DeviceHandle(device, None, {}), catalog.APP_RUNNER,
                                     CLS, prefix='M', suite='regression', mode=Mode.INSTRUMENTED)
        self.assertEqual(len(cases), 1)
        return cases[0].status

    def test_requested_test_alone_passes(self):
        self.assertEqual(self.run_with(output([(CLS, 'ok', START), (CLS, 'ok', OK)])), Status.PASSED)

    def test_requested_test_alone_fails(self):
        self.assertEqual(self.run_with(output([(CLS, 'ok', START), (CLS, 'ok', FAILURE)])), Status.FAILED)

    def test_requested_pass_plus_other_fail_or_pass(self):
        for other in (FAILURE, OK):
            raw = output([(CLS, 'ok', START), (CLS, 'ok', OK), (CLS, 'x', START), (CLS, 'x', other)])
            self.assertEqual(self.run_with(raw), Status.FAILED, other)

    def test_other_class_mixed_in(self):
        raw = output([(CLS, 'ok', START), (CLS, 'ok', OK), ('com.example.Other', 'ok', START),
                      ('com.example.Other', 'ok', OK)])
        self.assertEqual(self.run_with(raw), Status.FAILED)

    def test_requested_result_missing(self):
        self.assertEqual(self.run_with(output([(CLS, 'x', START), (CLS, 'x', OK)])), Status.FAILED)
        self.assertEqual(self.run_with(output([(CLS, 'ok', START)])), Status.FAILED)
        self.assertEqual(self.run_with(output([])), Status.FAILED)

    def test_duplicate_start_or_end(self):
        for events in ([START, START, OK], [START, OK, OK], [START, OK, START, OK], [START, ASSUMPTION, OK, OK]):
            raw = output([(CLS, 'ok', e) for e in events])
            self.assertEqual(self.run_with(raw), Status.FAILED, events)

    def test_whole_run_duplicated(self):
        once = output([(CLS, 'ok', START), (CLS, 'ok', OK)])
        self.assertEqual(self.run_with(once + once), Status.FAILED)

    def test_count_mismatch(self):
        raw = output([(CLS, 'ok', START, 2), (CLS, 'ok', OK, 2)])
        self.assertEqual(self.run_with(raw), Status.FAILED)
        raw = output([(CLS, 'ok', START, 1), (CLS, 'ok', OK, 1)])
        self.assertEqual(self.run_with(raw), Status.PASSED)

    def test_abnormal_exit(self):
        good = [(CLS, 'ok', START), (CLS, 'ok', OK)]
        self.assertEqual(self.run_with(output(good, code=0)), Status.FAILED)
        self.assertEqual(self.run_with(output(good), returncode=1), Status.FAILED)
        self.assertEqual(self.run_with(output(good, tail=False)), Status.FAILED)

    def test_assumption_and_ignored_are_never_passed(self):
        raw = output([(CLS, 'ok', START), (CLS, 'ok', ASSUMPTION), (CLS, 'ok', OK)])
        self.assertEqual(self.run_with(raw), Status.SKIPPED)
        self.assertEqual(self.run_with(output([(CLS, 'ok', IGNORED)])), Status.SKIPPED)

    def test_ok_after_failure_or_error_fails(self):
        for bad in (FAILURE, ERROR):
            raw = output([(CLS, 'ok', START), (CLS, 'ok', bad), (CLS, 'ok', OK)])
            self.assertEqual(self.run_with(raw), Status.FAILED, bad)

    def test_partial_status_after_valid_success_is_not_passed(self):
        good = output([(CLS, 'ok', START), (CLS, 'ok', OK)])
        for fragment in (
            'INSTRUMENTATION_STATUS: class=com.example.Other\n',
            'INSTRUMENTATION_STATUS: class=com.example.Other\nINSTRUMENTATION_STATUS: test=x\n',
            'INSTRUMENTATION_STATUS: numtests=2\n',
        ):
            for marker in ('INSTRUMENTATION_RESULT:', 'INSTRUMENTATION_CODE:'):
                with self.subTest(fragment=fragment, marker=marker):
                    raw = good.replace(marker, fragment + marker, 1)
                    self.assertEqual(self.run_with(raw), Status.FAILED)

    def test_duplicate_identity_fields_are_not_passed(self):
        good = output([(CLS, 'ok', START), (CLS, 'ok', OK)])
        for field, extra in (
            ('class=', 'INSTRUMENTATION_STATUS: class=com.example.Other\n'),
            ('test=', 'INSTRUMENTATION_STATUS: test=x\n'),
        ):
            raw = good.replace('INSTRUMENTATION_STATUS: ' + field,
                               extra + 'INSTRUMENTATION_STATUS: ' + field, 1)
            self.assertEqual(self.run_with(raw), Status.FAILED)

    def test_contradictory_or_malformed_current_index_never_passes(self):
        good = output([(CLS, 'ok', START, 1), (CLS, 'ok', OK, 1)])
        for index in ('2', '0', '-1', 'unknown'):
            raw = good.replace('INSTRUMENTATION_STATUS: class=',
                               f'INSTRUMENTATION_STATUS: current={index}\nINSTRUMENTATION_STATUS: class=')
            self.assertEqual(self.run_with(raw), Status.FAILED)
        raw = good.replace('INSTRUMENTATION_STATUS: class=',
                           'INSTRUMENTATION_STATUS: current=1\nINSTRUMENTATION_STATUS: class=')
        self.assertEqual(self.run_with(raw), Status.PASSED)

    def test_malformed_reserved_protocol_line_never_passes(self):
        good = output([(CLS, 'ok', START), (CLS, 'ok', OK)])
        for line in ('INSTRUMENTATION_STATUS:', 'INSTRUMENTATION_STATUS:class=x',
                     'INSTRUMENTATION_STATUS_CODE:0', 'INSTRUMENTATION_RESULT:stream=',
                     'INSTRUMENTATION_CODE:-1'):
            raw = good.replace('INSTRUMENTATION_RESULT:', line + '\nINSTRUMENTATION_RESULT:', 1)
            self.assertEqual(self.run_with(raw), Status.FAILED)

    def test_junit_summary_cannot_contradict_pass(self):
        good = output([(CLS, 'ok', START), (CLS, 'ok', OK)])
        for summary in ('FAILURES!!!\nTests run: 2,  Failures: 1',
                        'Tests run: 1, Failures: 1', 'OK (2 tests)', 'OK (0 tests)'):
            raw = good.replace('\nOK\n', '\n' + summary + '\n')
            self.assertEqual(self.run_with(raw), Status.FAILED)
        self.assertEqual(self.run_with(good.replace('\nOK\n', '\nOK (1 test)\n')), Status.PASSED)
        skipped = output([(CLS, 'ok', IGNORED)]).replace('\nOK\n', '\nOK (0 tests)\n')
        self.assertEqual(self.run_with(skipped), Status.SKIPPED)

    def test_result_bundle_after_final_code_never_passes(self):
        good = output([(CLS, 'ok', START), (CLS, 'ok', OK)])
        self.assertEqual(self.run_with(good + 'INSTRUMENTATION_RESULT: stream=late\n'), Status.FAILED)

    def test_random_sequences_pass_only_on_exact_success(self):
        rng = random.Random(20261208)
        codes = [START, OK, ERROR, FAILURE, IGNORED, ASSUMPTION]
        methods = ['ok', 'ok', 'ok', 'x']
        for _ in range(400):
            events = [(CLS, rng.choice(methods), rng.choice(codes)) for _ in range(rng.randint(0, 5))]
            final = rng.choice([-1, -1, -1, 0])
            rc = rng.choice([0, 0, 0, 1])
            got = self.run_with(output(events, code=final), returncode=rc)
            exact = events == [(CLS, 'ok', START), (CLS, 'ok', OK)] and final == -1 and rc == 0
            if got == Status.PASSED:
                self.assertTrue(exact, (events, final, rc))
            if exact:
                self.assertEqual(got, Status.PASSED)


if __name__ == '__main__':
    unittest.main()
