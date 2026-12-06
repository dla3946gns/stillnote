"""Device logs must be isolated before writing to disk."""
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from local_qa import adb, parsers, proc


class PhysicalLogTests(unittest.TestCase):
    VALID = ('12-06 10:00:00.000 1 2 I AJNotesAiQA: capability mode=probe '
             'run=run-1 test=probe-1 pid=1 op=PROOFREAD status=READY ms=1')

    def test_other_process_and_unstructured_messages_are_dropped(self):
        raw = '\n'.join([self.VALID, self.VALID.replace('pid=1', 'pid=9'),
                         self.VALID.replace('run=run-1', 'run=old'),
                         '12-06 10:00:00.000 7 8 I TestRunner: private message',
                         self.VALID + ' free text'])
        result = parsers.filter_device_logcat(raw, 'run-1', 'probe-1', 'probe')
        self.assertEqual(len(parsers.parse_ai_log(result)), 1)
        self.assertNotIn('private message', result)
        self.assertNotIn('free text', result)

    def test_wrong_mode_is_dropped(self):
        self.assertEqual(parsers.filter_device_logcat(self.VALID, 'run-1', 'probe-1', 'ai-real'), '')

    def test_uid_filter_is_required_on_device(self):
        device = adb.Adb('adb')
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(device, 'run', side_effect=[
                proc.Completed([], 0, f'package:{adb.AI_LAB} uid:10123\n', 0),
                proc.Completed([], 0, self.VALID, 0)]) as run:
            path = device.logcat_since('', Path(tmp) / 'log.txt', package=adb.AI_LAB,
                                      run_id='run-1', test_id='probe-1', mode='probe')
            self.assertIn('--uid=10123', run.call_args.args)
            self.assertIn('status=READY', path.read_text(encoding='utf-8'))

    def test_uid_failure_does_not_collect_unfiltered_log(self):
        device = adb.Adb('adb')
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(device, 'run', return_value=proc.Completed(
                [], 1, 'failure', 0)) as run:
            path = Path(tmp) / 'log.txt'
            with self.assertRaises(adb.DeviceError):
                device.logcat_since('', path, package=adb.AI_LAB)
            self.assertEqual(run.call_count, 1)
            self.assertFalse(path.exists())
