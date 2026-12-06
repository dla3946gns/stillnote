"""QA AVD locks and stable log snapshots."""
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from local_qa import android_env, emulator, proc, suites
from local_qa.tests.fakes import make_session


class LifecycleTests(unittest.TestCase):
    def test_avd_creation_runs_under_lock(self):
        session = make_session('Emulator')
        session.sdk = mock.MagicMock(adb='adb')
        home = android_env.avd_home(session.qa_home)
        lock_file = home / f'{android_env.QA_AVD_NAME}.qa-lock'

        def ensure(*args, **kwargs):
            self.assertTrue(lock_file.is_file())
            raise emulator.EmulatorError('stop before starting emulator')

        with mock.patch.object(emulator, 'ensure_avd', side_effect=ensure), \
                mock.patch.object(emulator, 'start') as start:
            with self.assertRaises(emulator.EmulatorError):
                suites.acquire(session)
            start.assert_not_called()
        self.assertFalse(lock_file.exists())

    def test_stopped_child_log_drained_before_hash(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp)
            log = output / 'child.log'
            process = proc.start_background([sys.executable, '-c', 'print("last line")'], log)
            process.wait(timeout=10)
            self.assertEqual(proc.finalize_background_logs(output), [])
            self.assertIn('last line', log.read_text(encoding='utf-8'))
