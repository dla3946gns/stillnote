"""Physical Appium output is not retained as raw diagnostics."""
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from local_qa import adb, appium_android, proc, suites
from local_qa.results import Mode, TestCase
from local_qa.tests.fakes import FakeAdb, make_session


class AppiumPrivacyTests(unittest.TestCase):
    def test_private_background_output_never_written(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            path = root / 'child.log'
            child = proc.start_background([sys.executable, '-c', 'print("PRIVATE NOTE")'],
                                          path, log_output=False)
            child.wait(timeout=10)
            self.assertEqual(proc.finalize_background_logs(root), [])
            self.assertNotIn('PRIVATE NOTE', path.read_text(encoding='utf-8'))
            self.assertIn('withheld', path.read_text(encoding='utf-8'))

    def test_physical_server_disables_output(self):
        session = make_session('Device')
        with mock.patch.object(proc, 'start_background') as start, \
                mock.patch.object(appium_android, 'free_port', return_value=4731):
            appium_android.start_server(session, 'appium', {})
        self.assertFalse(start.call_args.kwargs['log_output'])

    def test_capture_rechecked_before_writing(self):
        session = make_session('Device', allow_device_screenshots=True)
        device = FakeAdb('R5CT123')
        device.foreground = adb.QA_APP
        handle = suites.DeviceHandle(device, None, {})
        driver = mock.MagicMock(current_package=adb.QA_APP)
        driver.get_screenshot_as_png.side_effect = lambda: self._switch(device)
        case = TestCase('A', 'n', 's', Mode.APPIUM, 'e')
        path = session.shots / 'a.png'
        self.assertFalse(appium_android.capture_screenshot(session, handle, driver, case, path))
        self.assertFalse(path.exists())

    def _switch(self, device):
        device.foreground = 'com.other.app'
        return b'private pixels'

    def test_safe_consented_capture_saved(self):
        session = make_session('Device', allow_device_screenshots=True)
        device = FakeAdb('R5CT123')
        device.foreground = adb.QA_APP
        driver = mock.MagicMock(current_package=adb.QA_APP)
        driver.get_screenshot_as_png.return_value = b'synthetic qa pixels'
        case = TestCase('A', 'n', 's', Mode.APPIUM, 'e')
        self.assertTrue(appium_android.capture_screenshot(
            session, suites.DeviceHandle(device, None, {}), driver, case, session.shots / 'a.png'))
        self.assertEqual(len(case.screenshots), 1)
