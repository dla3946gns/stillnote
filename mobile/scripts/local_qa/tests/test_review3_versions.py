"""Reject wrong Appium and driver versions before opening a device session."""
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from local_qa import proc, setup


class VersionTests(unittest.TestCase):
    def test_server_wrong_version_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(setup.proc, 'run', return_value=proc.Completed(
                [], 0, '3.0.0', 0)):
            with self.assertRaises(RuntimeError):
                setup.verify_appium_versions(Path(tmp), 'appium', {}, verify_driver=False)

    def test_driver_wrong_version_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp, \
                mock.patch.object(setup.proc, 'run', return_value=proc.Completed([], 0, setup.APPIUM_VERSION, 0)), \
                mock.patch.object(setup, 'installed_driver_version', return_value='1.0.0'):
            with self.assertRaises(RuntimeError):
                setup.verify_appium_versions(Path(tmp), 'appium', {})

    def test_exact_versions_pass(self):
        with tempfile.TemporaryDirectory() as tmp, \
                mock.patch.object(setup.proc, 'run', return_value=proc.Completed([], 0, setup.APPIUM_VERSION, 0)), \
                mock.patch.object(setup, 'installed_driver_version',
                                  return_value=setup.pinned_versions()[setup.DRIVER_PACKAGE]):
            setup.verify_appium_versions(Path(tmp), 'appium', {})
