"""Regression tests for resumed QA hardening; no real device or network is used."""
import unittest
from unittest import mock

from local_qa import adb, catalog, parsers, proc, suites
from local_qa.results import Mode, Status, TestCase
from local_qa.tests.fakes import FakeAdb, instrumentation_output, make_session


class WindowPrivacyTests(unittest.TestCase):
    def test_unknown_lock_state_is_locked(self):
        self.assertTrue(adb.parse_keyguard_showing('no lock fields'))
        self.assertTrue(adb.parse_keyguard_showing('isKeyguardShowing=false\nKeyguardShowing=true'))
        self.assertFalse(adb.parse_keyguard_showing('isKeyguardShowing=false'))

    def test_failed_window_query_cannot_authorize_capture(self):
        device = adb.Adb('adb')
        result = proc.Completed([], 1, 'isKeyguardShowing=false\nmCurrentFocus=Window{a u0 '
                                   'com.stillnotes.app.qa/.Main}', 0)
        with mock.patch.object(device, 'run', return_value=result):
            self.assertTrue(device.keyguard_showing())
            self.assertIsNone(device.foreground_package())

    def test_current_focus_overrides_background_activity(self):
        self.assertEqual(adb.parse_foreground('mFocusedApp=ActivityRecord{a u0 com.stillnotes.app.qa/.Main}\n'
                                              'mCurrentFocus=Window{b u0 com.other.app/.Main}'),
                         'com.other.app')
        self.assertIsNone(adb.parse_foreground('mCurrentFocus=Window{b u0 NotificationShade}\n'
                                              'mFocusedApp=ActivityRecord{a u0 com.stillnotes.app.qa/.Main}'))


    def test_empty_or_missing_current_focus_is_not_qa_foreground(self):
        background = 'mFocusedApp=ActivityRecord{a u0 com.stillnotes.app.qa/.Main}'
        self.assertIsNone(adb.parse_foreground(background))
        self.assertIsNone(adb.parse_foreground('mCurrentFocus=\n' + background))
        self.assertIsNone(adb.parse_foreground(
            'mCurrentFocus=\nmCurrentFocus=Window{a u0 com.stillnotes.app.qa/.Main}'))


class PhysicalCaptureMemoryTests(unittest.TestCase):
    def test_window_change_never_writes_pixels(self):
        session = make_session('Device', allow_device_screenshots=True)
        device = FakeAdb('R5CT123')
        device.foreground = adb.QA_APP
        handle = suites.DeviceHandle(device, None, {})
        case = TestCase('capture', 'capture', 'regression', Mode.INSTRUMENTED, 'e')
        def capture():
            self.assertFalse((session.shots / 'capture.png').exists())
            device.foreground = 'com.other.app'
            return b'private pixels'
        with mock.patch.object(device, 'screenshot_bytes', side_effect=capture), \
                mock.patch.object(device, 'screenshot') as disk_capture:
            self.assertFalse(suites.safe_screenshot(session, handle, case, adb.QA_APP, 'capture.png'))
        disk_capture.assert_not_called()
        self.assertFalse((session.shots / 'capture.png').exists())

    def test_binary_capture_uses_only_exec_out(self):
        device = adb.Adb('adb', 'R5CT123')
        payload = b'\x89PNG\r\n\x1a\n synthetic'
        with mock.patch.object(proc, 'run_private_binary', return_value=payload) as binary:
            self.assertEqual(device.screenshot_bytes(), payload)
        binary.assert_called_once_with(['adb', '-s', 'R5CT123', 'exec-out', 'screencap', '-p'], timeout=30)


class InstrumentationSafetyTests(unittest.TestCase):
    def test_start_without_terminal_is_not_complete(self):
        raw = instrumentation_output('com.example.Test', {'ok': 'start-only'})
        parsed = parsers.parse_instrumentation(raw)
        self.assertFalse(parsed.completed)
        self.assertFalse(parsed.discovery_complete)
        device = FakeAdb('R5CT123')
        with mock.patch.object(device, 'instrument', return_value=proc.Completed([], 0, raw, 0)):
            with self.assertRaisesRegex(adb.DeviceError, 'did not complete'):
                suites.list_tests(suites.DeviceHandle(device, None, {}), catalog.APP_RUNNER, 'com.example.Test')

    def test_duplicate_terminal_is_not_complete_discovery(self):
        raw = instrumentation_output('com.example.Test', {'ok': 'assume-then-ok'})
        self.assertFalse(parsers.parse_instrumentation(raw).discovery_complete)

    def test_failed_terminal_is_not_complete_discovery(self):
        raw = instrumentation_output('com.example.Test', {'bad': 'failed'})
        self.assertFalse(parsers.parse_instrumentation(raw).discovery_complete)

    def test_advertised_test_count_must_match(self):
        raw = instrumentation_output('com.example.Test', {'ok': 'passed'})
        raw = raw.replace('INSTRUMENTATION_STATUS: class=', 'INSTRUMENTATION_STATUS: numtests=2\nINSTRUMENTATION_STATUS: class=')
        self.assertFalse(parsers.parse_instrumentation(raw).discovery_complete)

    def test_terminal_without_start_is_not_complete(self):
        raw = ('INSTRUMENTATION_STATUS: class=com.example.Test\n'
               'INSTRUMENTATION_STATUS: test=ok\nINSTRUMENTATION_STATUS_CODE: 0\n'
               'INSTRUMENTATION_CODE: -1\n')
        self.assertFalse(parsers.parse_instrumentation(raw).completed)

    def test_normal_discovery_is_complete(self):
        raw = instrumentation_output('com.example.Test', {'ok': 'passed'})
        self.assertTrue(parsers.parse_instrumentation(raw).discovery_complete)

    def test_malformed_status_does_not_produce_completed_run(self):
        raw = instrumentation_output('com.example.Test', {'ok': 'passed'})
        raw = raw.replace('INSTRUMENTATION_STATUS_CODE: 0', 'INSTRUMENTATION_STATUS_CODE: invalid')
        self.assertFalse(parsers.parse_instrumentation(raw).completed)

    def test_discovery_requires_normal_completion_and_no_raw_error(self):
        device = FakeAdb('R5CT123')
        raw = instrumentation_output('com.example.Test', {'ok': 'passed'}, crash='PRIVATE NOTE')
        handle = suites.DeviceHandle(device, None, {})
        with mock.patch.object(device, 'instrument', return_value=proc.Completed([], 0, raw, 0)):
            with self.assertRaisesRegex(adb.DeviceError, 'did not complete') as raised:
                suites.list_tests(handle, catalog.APP_RUNNER, 'com.example.Test')
        self.assertNotIn('PRIVATE NOTE', str(raised.exception))

    def _run_single_with_output(self, raw):
        session = make_session('Device')
        cls = 'com.example.Test'
        device = FakeAdb('R5CT123', tests={cls: {'ok': 'passed'}})
        original = device.instrument
        def instrument(runner, args, timeout):
            if args.get('log') == 'true':
                return original(runner, args, timeout)
            return proc.Completed([], 0, raw, 0)
        with mock.patch.object(device, 'instrument', side_effect=instrument):
            cases = suites.run_class(session, suites.DeviceHandle(device, None, {}), catalog.APP_RUNNER,
                                     cls, prefix='T', suite='regression', mode=Mode.INSTRUMENTED)
        self.assertEqual(len(cases), 1)
        return cases[0]

    def test_requested_pass_with_unexpected_failure_fails(self):
        raw = instrumentation_output('com.example.Test', {'ok': 'passed', 'other': 'failed'})
        self.assertEqual(self._run_single_with_output(raw).status, Status.FAILED)

    def test_requested_pass_with_unexpected_pass_fails(self):
        raw = instrumentation_output('com.example.Test', {'ok': 'passed', 'other': 'passed'})
        self.assertEqual(self._run_single_with_output(raw).status, Status.FAILED)

    def test_requested_pass_with_other_class_fails(self):
        raw = instrumentation_output('com.example.Test', {'ok': 'passed'})
        extra = instrumentation_output('com.example.Other', {'ok': 'passed'})
        raw = raw.split('INSTRUMENTATION_RESULT:', 1)[0] + extra
        self.assertEqual(self._run_single_with_output(raw).status, Status.FAILED)

    def test_duplicate_execution_fails(self):
        raw = instrumentation_output('com.example.Test', {'ok': 'passed'})
        raw = raw.split('INSTRUMENTATION_RESULT:', 1)[0] + raw
        self.assertEqual(self._run_single_with_output(raw).status, Status.FAILED)

    def test_duplicate_terminal_fails(self):
        raw = instrumentation_output('com.example.Test', {'ok': 'passed'})
        terminal = ('INSTRUMENTATION_STATUS: class=com.example.Test\n'
                    'INSTRUMENTATION_STATUS: test=ok\nINSTRUMENTATION_STATUS_CODE: 0\n')
        raw = raw.replace('INSTRUMENTATION_RESULT:', terminal + 'INSTRUMENTATION_RESULT:', 1)
        self.assertEqual(self._run_single_with_output(raw).status, Status.FAILED)

    def test_single_execution_requires_advertised_count_one(self):
        raw = instrumentation_output('com.example.Test', {'ok': 'passed'})
        raw = raw.replace('INSTRUMENTATION_STATUS: class=', 'INSTRUMENTATION_STATUS: numtests=2\nINSTRUMENTATION_STATUS: class=')
        self.assertEqual(self._run_single_with_output(raw).status, Status.FAILED)

    def test_single_valid_pass_and_assumption(self):
        self.assertEqual(self._run_single_with_output(
            instrumentation_output('com.example.Test', {'ok': 'passed'})).status, Status.PASSED)
        self.assertEqual(self._run_single_with_output(
            instrumentation_output('com.example.Test', {'ok': 'assume-then-ok'})).status, Status.SKIPPED)

    def test_single_missing_requested_result_fails(self):
        self.assertEqual(self._run_single_with_output(
            instrumentation_output('com.example.Test', {'other': 'passed'})).status, Status.FAILED)

    def test_physical_assertion_text_is_not_written_to_report(self):
        session = make_session('Device')
        device = FakeAdb('R5CT123', tests={'com.example.Test': {'bad': 'failed'}})
        handle = suites.DeviceHandle(device, None, {})
        original = device.instrument
        def instrument(runner, args, timeout):
            result = original(runner, args, timeout)
            if args.get('log') != 'true':
                result.output = result.output.replace('expected:<a> but was:<b>', 'PRIVATE NOTE')
            return result
        with mock.patch.object(device, 'instrument', side_effect=instrument):
            case = suites.run_class(session, handle, catalog.APP_RUNNER, 'com.example.Test',
                                    prefix='T', suite='regression', mode=Mode.INSTRUMENTED)[0]
        self.assertEqual(case.status, Status.FAILED)
        self.assertNotIn('PRIVATE NOTE', case.failure_reason)
        self.assertNotIn('PRIVATE NOTE', case.actual)
        self.assertNotIn('PRIVATE NOTE', ''.join(
            (session.logs / path.name).read_text(encoding='utf-8') for path in session.logs.glob('*')
            if path.is_file()))
