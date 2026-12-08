"""Regression checks for device privacy, command failures and stale evidence."""
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from local_qa import adb, ios, proc, suites
from local_qa.results import Status
from local_qa.tests.fakes import make_session


class DevicePrivacyTests(unittest.TestCase):
    def test_discovery_never_logs_unregistered_serial(self):
        device = adb.Adb('adb')
        with mock.patch.object(proc, 'run', return_value=proc.Completed(
                [], 0, 'List of devices attached\nPRIVATE123 device\n', 0)) as run:
            self.assertEqual(device.devices()[0].serial, 'PRIVATE123')
            self.assertFalse(run.call_args.kwargs['log_output'])
        self.assertNotIn('PRIVATE123', proc.redact('PRIVATE123'))

    def test_discovery_failure_is_not_empty_device_list(self):
        with mock.patch.object(proc, 'run', return_value=proc.Completed([], 1, 'error', 0)):
            with self.assertRaises(adb.DeviceError):
                adb.Adb('adb').devices()

    def test_binary_capture_error_does_not_expose_stderr_or_bytes(self):
        import subprocess
        with mock.patch.object(proc.subprocess, 'run', return_value=subprocess.CompletedProcess(
                ['adb'], 1, b'private pixels', b'private stderr')) as run:
            with self.assertRaises(RuntimeError) as raised:
                proc.run_private_binary(['adb', 'exec-out', 'screencap', '-p'], timeout=30)
        self.assertNotIn('private', str(raised.exception))
        self.assertEqual(run.call_args.kwargs['stderr'], subprocess.DEVNULL)

    def test_pull_failure_still_removes_remote_screenshot(self):
        device = adb.Adb('adb')
        with tempfile.TemporaryDirectory() as tmp, \
                mock.patch.object(device, 'shell') as shell, \
                mock.patch.object(device, 'run', side_effect=adb.DeviceError('pull failed')):
            with self.assertRaises(adb.DeviceError):
                device.screenshot(Path(tmp) / 'out.png', tag='unique')
            self.assertEqual(shell.call_args.args[0], 'rm -f /data/local/tmp/ajnotes-qa-unique.png')


class NetworkEvidenceTests(unittest.TestCase):
    def check(self, method, outputs):
        device = adb.Adb('adb')
        results = [proc.Completed([], rc, output, 0) for rc, output in outputs]
        with mock.patch.object(device, 'run', side_effect=results):
            return getattr(device, method)()

    def test_ping_command_error_is_unknown(self):
        self.assertIsNone(self.check('network_reachable', [(0, 'not found\nrc=127'), (0, 'rc=1')]))

    def test_ping_no_reply(self):
        self.assertIs(self.check('network_reachable', [(0, 'rc=1'), (0, 'rc=1')]), False)

    def test_ping_reachable_overrides_unknown(self):
        self.assertIs(self.check('network_reachable', [(1, 'error'), (0, 'rc=0')]), True)

    def test_route_command_error_is_unknown(self):
        self.assertIsNone(self.check('has_default_route', [(0, 'permission denied\nrc=2'),
                          (0, 'Network is unreachable\nrc=2')]))

    def test_both_routes_unreachable(self):
        self.assertIs(self.check('has_default_route', [(0, 'Network is unreachable\nrc=2')] * 2), False)

    def test_ipv6_route_blocks_offline(self):
        self.assertIs(self.check('has_default_route', [(0, 'Network is unreachable\nrc=2'),
                          (0, '2001:4860:4860::8888 dev wlan0\nrc=0')]), True)


class StaleEvidenceTests(unittest.TestCase):
    def test_old_xml_cleanup_failure_stops_gradle(self):
        session = make_session('Host', 'Unit')
        directory = session.mobile / 'shared/build/test-results'
        directory.mkdir(parents=True, exist_ok=True)
        with mock.patch.object(suites.shutil, 'rmtree', side_effect=PermissionError('locked')), \
                mock.patch.object(suites, 'gradle') as gradle:
            suites.run_unit(session)
            gradle.assert_not_called()
        self.assertFalse(any(c.status == Status.PASSED for c in session.recorder.cases))

    def test_ios_all_steps_without_explicit_pass_is_failure(self):
        import json
        session = make_session('iOS')
        with tempfile.TemporaryDirectory() as tmp:
            result = Path(tmp) / 'result.json'
            result.write_text(json.dumps({'steps': [s for s, _ in ios.SMOKE_STEPS]}), encoding='utf-8')
            ios.ingest(session, result, smoke_exit=0)
        self.assertTrue(all(c.status == Status.FAILED for c in session.recorder.cases))
