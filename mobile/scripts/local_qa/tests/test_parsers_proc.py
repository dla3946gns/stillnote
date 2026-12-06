import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from local_qa import android_env, parsers, proc
from local_qa.tests.fakes import instrumentation_output


class InstrumentationParserTests(unittest.TestCase):
    def test_statuses(self):
        raw = instrumentation_output('a.B', {'ok': 'passed', 'bad': 'failed', 'assume': 'skipped'})
        run = parsers.parse_instrumentation(raw)
        self.assertTrue(run.completed)
        statuses = {r.method: r.status for r in run.results}
        self.assertEqual(statuses, {'ok': 'passed', 'bad': 'failed', 'assume': 'skipped'})
        bad = next(r for r in run.results if r.method == 'bad')
        self.assertIn('AssertionError', bad.message)

    def test_crash_marks_started_test_failed(self):
        raw = instrumentation_output('a.B', {'ok': 'passed', 'dies': 'start-only'}, crash='Process crashed.')
        run = parsers.parse_instrumentation(raw)
        self.assertFalse(run.completed)
        dies = next(r for r in run.results if r.method == 'dies')
        self.assertEqual(dies.status, 'failed')
        self.assertIn('crashed', dies.message)

    def test_empty_output_is_incomplete(self):
        run = parsers.parse_instrumentation('')
        self.assertEqual(run.results, [])
        self.assertFalse(run.completed)


class JunitParserTests(unittest.TestCase):
    def test_reads_gradle_xml(self):
        directory = Path(tempfile.mkdtemp())
        (directory / 'sub').mkdir()
        (directory / 'sub' / 'TEST-x.xml').write_text(
            '<testsuite><testcase classname="com.stillnote.shared.A" name="ok" time="0.5"/>'
            '<testcase classname="com.stillnote.shared.A" name="bad"><failure message="nope">trace</failure></testcase>'
            '<testcase classname="com.stillnote.shared.A" name="skip"><skipped/></testcase></testsuite>',
            encoding='utf-8')
        results = {r.name: r for r in parsers.parse_junit_dir(directory)}
        self.assertEqual(results['ok'].status, 'passed')
        self.assertEqual(results['ok'].duration_s, 0.5)
        self.assertEqual((results['bad'].status, results['bad'].message), ('failed', 'nope'))
        self.assertEqual(results['skip'].status, 'skipped')


class DeviceTextParserTests(unittest.TestCase):
    def test_meminfo(self):
        self.assertEqual(parsers.parse_meminfo_pss_kib('  TOTAL PSS:    51234   TOTAL RSS: 9'), 51234)
        self.assertEqual(parsers.parse_meminfo_pss_kib('           TOTAL    40000    100'), 40000)
        self.assertIsNone(parsers.parse_meminfo_pss_kib('No process found for: x'))

    def test_ai_log(self):
        log = ('12-06 10:00:01.000  1  2 I AJNotesAiQA: real op=PROOFREAD case=seed1 outcome=SUCCESS ms=812\n'
               '12-06 10:00:02.000  1  2 I AJNotesAiQA: capability op=SUMMARIZE status=NEEDS_MODEL ms=40\n'
               '12-06 10:00:03.000  1  2 I Other: real op=X\n')
        events = parsers.parse_ai_log(log)
        self.assertEqual(len(events), 2)
        self.assertEqual(events[0], {'kind': 'real', 'op': 'PROOFREAD', 'case': 'seed1', 'outcome': 'SUCCESS',
                                     'ms': '812'})
        self.assertEqual(events[1]['status'], 'NEEDS_MODEL')

    def test_logcat_keeps_only_allowed_tags_and_own_crashes(self):
        log = '\n'.join([
            '12-06 10:00:00.000  10  11 I AJNotesAiQA: simulated case=x outcome=OK',
            '12-06 10:00:00.000  10  11 I Messenger: private message from a friend',
            '12-06 10:00:00.000  20  20 E AndroidRuntime: FATAL EXCEPTION: main',
            '12-06 10:00:00.000  20  20 E AndroidRuntime: Process: com.other.app, PID: 20',
            '12-06 10:00:00.000  30  30 E AndroidRuntime: FATAL EXCEPTION: main',
            '12-06 10:00:00.000  30  30 E AndroidRuntime: Process: com.stillnotes.app.qa, PID: 30',
        ])
        kept = parsers.filter_logcat(log, ('com.stillnotes.app.qa',), ('AJNotesAiQA',))
        self.assertIn('simulated case=x', kept)
        self.assertNotIn('private message', kept)
        self.assertNotIn('com.other.app', kept)
        self.assertIn('com.stillnotes.app.qa', kept)


class ProcTests(unittest.TestCase):
    def test_redact(self):
        self.assertEqual(proc.redact('password=hunter2 token: abc artifact_key=Zm9v'),
                         'password=*** token: *** artifact_key=***')
        self.assertEqual(proc.redact('keyboard visible'), 'keyboard visible')

    def test_timeout_kills_and_raises(self):
        with self.assertRaises(proc.CommandTimeout):
            proc.run([sys.executable, '-c', 'import time; time.sleep(30)'], timeout=1)

    def test_missing_program(self):
        with self.assertRaises(proc.ToolMissing):
            proc.run(['definitely-not-a-real-program-ajnotes'], timeout=5)

    def test_log_is_written_redacted(self):
        log = Path(tempfile.mkdtemp()) / 'x.log'
        result = proc.run([sys.executable, '-c', 'print("password=secret")'], timeout=30, log=log)
        self.assertTrue(result.ok)
        self.assertIn('password=***', log.read_text(encoding='utf-8'))
        self.assertNotIn('secret', log.read_text(encoding='utf-8'))


class AndroidEnvTests(unittest.TestCase):
    def test_java_versions(self):
        self.assertEqual(android_env.parse_java_major('openjdk version "17.0.12" 2024-07-16'), 17)
        self.assertEqual(android_env.parse_java_major('java version "1.8.0_202"'), 8)
        self.assertIsNone(android_env.parse_java_major('garbage'))

    def test_accel_check(self):
        ok, detail = android_env.parse_accel_check('accel:\n0\nWHPX(10.0.22631) is installed and usable.\naccel\n', 0)
        self.assertTrue(ok)
        self.assertIn('WHPX', detail)
        ok, detail = android_env.parse_accel_check('accel:\n1\nWHPX is not installed\naccel\n', 1)
        self.assertFalse(ok)

    def test_find_sdk_order(self):
        base = Path(tempfile.mkdtemp())
        env_sdk = base / 'env-sdk'
        env_sdk.mkdir()
        mobile = base / 'mobile'
        mobile.mkdir()
        self.assertEqual(android_env.find_sdk(mobile, {'ANDROID_HOME': str(env_sdk)}).root, env_sdk)
        local_sdk = base / 'local-sdk'
        local_sdk.mkdir()
        (mobile / 'local.properties').write_text(f'sdk.dir={local_sdk}\n', encoding='utf-8')
        self.assertEqual(android_env.find_sdk(mobile, {}).root, local_sdk)

    def test_missing_sdk(self):
        with mock.patch.object(Path, 'home', return_value=Path(tempfile.mkdtemp())):
            sdk = android_env.find_sdk(Path(tempfile.mkdtemp()), {})
        self.assertIsNone(sdk.root)
        self.assertFalse(sdk.has_system_image(android_env.system_image()))

    def test_system_image_abi(self):
        with mock.patch('platform.machine', return_value='ARM64'):
            self.assertTrue(android_env.system_image().endswith('arm64-v8a'))
        with mock.patch('platform.machine', return_value='AMD64'):
            self.assertEqual(android_env.system_image(), 'system-images;android-35;google_apis;x86_64')

    @unittest.skipIf(os.name == 'nt', 'POSIX permission bits')
    def test_which_prefers_sdk_dir(self):
        directory = Path(tempfile.mkdtemp())
        tool = directory / 'adb'
        tool.write_text('#!/bin/sh\n')
        tool.chmod(0o755)
        self.assertEqual(proc.which('adb', [directory]), str(tool))


if __name__ == '__main__':
    unittest.main()
