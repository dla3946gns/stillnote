"""Regression tests for the independent-review findings (P0/P1/P2): each has a failure and a normal case."""
import json
import re
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from local_qa import adb as adb_module
from local_qa import android_env, appium_android, catalog, emulator, parsers, proc, reports, setup
from local_qa.adb import Adb, parse_foreground, parse_instrumentations
from local_qa.results import ExitCode, Failure, Mode, Recorder, RunContext, Status, TestCase, verdict
from local_qa.tests.fakes import FakeAdb, instrumentation_output, make_session

MOBILE = Path(__file__).resolve().parents[3]


def case(mode, status=Status.PASSED, required=True):
    item = TestCase(f'T-{mode.value}-{status.value}-{id(object())}', 'n', 's', mode, 'e', required=required)
    if status == Status.PASSED:
        item.passed()
    elif status == Status.NOT_RUN:
        item.not_run('x', Failure.ENVIRONMENT)
    else:
        item.skipped('x')
    return item


class ProductEvidenceVerdictTests(unittest.TestCase):
    """P1-1: probes/builds alone never make a run succeed."""

    def test_probe_and_build_only_is_incomplete(self):
        cases = [case(Mode.PROBE), case(Mode.BUILD), case(Mode.INSTRUMENTED, Status.SKIPPED)]
        self.assertEqual(verdict(cases, []), ('INCOMPLETE', ExitCode.INCOMPLETE))

    def test_optional_product_pass_does_not_count(self):
        self.assertEqual(verdict([case(Mode.PROBE), case(Mode.INSTRUMENTED, required=False)], [])[1],
                         ExitCode.INCOMPLETE)

    def test_real_product_pass_succeeds(self):
        self.assertEqual(verdict([case(Mode.PROBE), case(Mode.INSTRUMENTED)], []), ('PASS', ExitCode.PASS))
        self.assertEqual(verdict([case(Mode.AI_SIMULATED)], [])[1], ExitCode.PASS)

    def test_internal_error_has_its_own_exit_code(self):
        bug = TestCase('RUN-INTERNAL', 'n', 's', Mode.PROBE, 'e').failed('KeyError', Failure.INTERNAL)
        self.assertEqual(verdict([case(Mode.INSTRUMENTED), bug], [])[1], ExitCode.INTERNAL)


class InstrumentationParserHardeningTests(unittest.TestCase):
    """P1-2: completion code, exact class, no downgrading of failures."""

    def test_completion_requires_result_ok(self):
        self.assertTrue(parsers.parse_instrumentation(instrumentation_output('a.B', {'x': 'passed'})).completed)
        run = parsers.parse_instrumentation(instrumentation_output('a.B', {'x': 'passed'}, code=0))
        self.assertFalse(run.completed)
        self.assertEqual(run.code, 0)
        self.assertFalse(parsers.parse_instrumentation('INSTRUMENTATION_STATUS: class=a.B\n').completed)

    def test_failure_then_ok_stays_failed(self):
        run = parsers.parse_instrumentation(instrumentation_output('a.B', {'x': 'failed-then-ok',
                                                                           'y': 'assume-then-ok'}))
        statuses = {r.method: r.status for r in run.results}
        self.assertEqual(statuses, {'x': 'failed', 'y': 'skipped'})

    def test_results_keep_their_class(self):
        raw = instrumentation_output('a.Other', {'x': 'passed'})
        self.assertEqual(parsers.parse_instrumentation(raw).results[0].class_name, 'a.Other')


class CatalogTests(unittest.TestCase):
    """P1-3: the expected test lists must match the Kotlin sources exactly."""

    def test_catalog_matches_kotlin_sources(self):
        for cls, relative in catalog.SOURCE_FILES.items():
            with self.subTest(cls=cls):
                source = (MOBILE / relative).read_text(encoding='utf-8')
                found = re.findall(r'@Test\s+(?:@\w+(?:\([^)]*\))?\s+)*fun\s+(\w+)', source)
                self.assertEqual(found, catalog.CLASS_TESTS[cls])

    def test_requirements_reference_known_tests(self):
        known = {m for methods in catalog.CLASS_TESTS.values() for m in methods}
        for requirement, methods in catalog.REQUIREMENTS.items():
            self.assertTrue(set(methods) <= known, requirement)


class LogPrivacyTests(unittest.TestCase):
    """P0-2 and P1-8: raw device output and identifiers never reach logs or reports."""

    def setUp(self):
        proc.clear_sensitive()

    def test_logcat_output_is_withheld_from_adb_log(self):
        device = Adb('adb', 'R5CT123ABC', Path(tempfile.mkdtemp()) / 'adb.log')
        with mock.patch.object(adb_module.proc, 'run', return_value=proc.Completed([], 0, 'x', 0.1)) as run:
            device.logcat_since('12-06 10:00:00.000', Path(tempfile.mkdtemp()) / 'out.txt')
            self.assertFalse(run.call_args.kwargs['log_output'])
            device.night_mode()
            self.assertTrue(run.call_args.kwargs['log_output'])

    def test_withheld_output_never_written(self):
        import sys
        log = Path(tempfile.mkdtemp()) / 'adb.log'
        secret = 'private message to mom'
        proc.run([sys.executable, '-c', 'import sys; print(sys.stdin.read())'], timeout=30, log=log,
                 log_output=False, input_text=secret)
        proc.run([sys.executable, '-c', 'print("Night mode: auto")'], timeout=30, log=log)
        text = log.read_text(encoding='utf-8')
        self.assertNotIn(secret, text)
        self.assertIn('output withheld', text)
        self.assertIn('Night mode: auto', text)

    def test_private_commands(self):
        self.assertTrue(adb_module.is_private(('logcat', '-d')))
        self.assertTrue(adb_module.is_private(('shell', 'dumpsys window')))
        self.assertFalse(adb_module.is_private(('shell', 'cmd uimode night')))

    def test_redact_masks_registered_and_generic_identifiers(self):
        proc.register_sensitive('00008110-001A2B3C4D5E', 'udid')
        text = proc.redact('udid 00008110-001A2B3C4D5E at 192.168.0.12:41567 in C:\\Users\\Kim\\AppData and '
                           '/home/kim/sdk, Java 17.0.12, Windows 10.0.22631')
        self.assertNotIn('00008110', text)
        self.assertNotIn('192.168', text)
        self.assertNotIn('Kim', text)
        self.assertNotIn('/home/kim', text)
        self.assertIn('17.0.12', text)
        self.assertIn('10.0.22631', text)

    def test_sanitize_tree_rewrites_child_process_logs(self):
        directory = Path(tempfile.mkdtemp())
        (directory / 'emulator.log').write_text('serial R5CT123ABC on 10.0.2.15\n', encoding='utf-8')
        (directory / 'shot.png').write_bytes(b'R5CT123ABC')
        proc.register_sensitive('R5CT123ABC', 'device')
        self.assertEqual(proc.sanitize_tree(directory), 1)
        self.assertEqual((directory / 'emulator.log').read_text(encoding='utf-8'), 'serial <device> on <ip>\n')
        self.assertEqual((directory / 'shot.png').read_bytes(), b'R5CT123ABC')   # binaries untouched

    def test_report_fields_are_redacted(self):
        proc.register_sensitive('R5CT123ABC', 'device')
        output = Path(tempfile.mkdtemp())
        recorder = Recorder(RunContext('r', 'Device', 'All', 'sha', False, 'b', 'now', {'device.serial': 'R5CT123ABC'}))
        recorder.add(TestCase('A', 'n', 's', Mode.INSTRUMENTED, 'e')).failed('adb -s R5CT123ABC failed')
        reports.write_all(recorder, output)
        for name in ('report.json', 'report.html', 'report.junit.xml', 'REVIEW.md'):
            self.assertNotIn('R5CT123ABC', (output / name).read_text(encoding='utf-8'), name)


class ForegroundParsingTests(unittest.TestCase):
    """P0-4 helpers."""

    def test_parse_foreground(self):
        self.assertEqual(parse_foreground('  mCurrentFocus=Window{4f1 u0 com.stillnotes.app.qa/com.stillnotes.app.MainActivity}'),
                         'com.stillnotes.app.qa')
        self.assertEqual(parse_foreground('mCurrentFocus=Window{9 u0 NotificationShade}\n'
                                          'mFocusedApp=ActivityRecord{77 u0 com.kakao.talk/.Main t12}'), None)
        self.assertIsNone(parse_foreground('nothing here'))

    def test_parse_instrumentations(self):
        text = ('instrumentation:com.stillnotes.app.qa.test/androidx.test.runner.AndroidJUnitRunner '
                '(target=com.stillnotes.app.qa)\n')
        self.assertEqual(parse_instrumentations(text),
                         {'com.stillnotes.app.qa.test/androidx.test.runner.AndroidJUnitRunner': 'com.stillnotes.app.qa'})


class AvdOwnershipTests(unittest.TestCase):
    """P0-5: only an AVD created (and marked) by this automation, in its own AVD home, is used."""

    def _sdk(self, listed):
        sdk = mock.MagicMock()
        sdk.avdmanager = 'avdmanager'
        sdk.emulator = 'emulator'
        sdk.has_system_image.return_value = True
        self.listed = listed
        return sdk

    def test_unmarked_avd_is_refused(self):
        home = Path(tempfile.mkdtemp())
        (home / f'{android_env.QA_AVD_NAME}.avd').mkdir()
        with mock.patch.object(emulator, 'list_avds', return_value=[android_env.QA_AVD_NAME]):
            with self.assertRaises(emulator.EmulatorError):
                emulator.ensure_avd(self._sdk([]), home)

    def test_ini_pointing_elsewhere_is_refused(self):
        home = Path(tempfile.mkdtemp())
        directory = home / f'{android_env.QA_AVD_NAME}.avd'
        directory.mkdir()
        (directory / emulator.MARKER).write_text(json.dumps({'owner': emulator.OWNER,
                                                             'name': android_env.QA_AVD_NAME}), encoding='utf-8')
        (home / f'{android_env.QA_AVD_NAME}.ini').write_text('path=C:/Users/me/.android/avd/Pixel.avd\n',
                                                             encoding='utf-8')
        with self.assertRaises(emulator.EmulatorError):
            emulator.check_ownership(home)

    def test_creation_uses_qa_home_and_marks_ownership(self):
        home = Path(tempfile.mkdtemp())
        calls = []

        def fake_run(command, **kwargs):
            calls.append((command, kwargs))
            Path(command[command.index('--path') + 1]).mkdir(parents=True)
            return proc.Completed(command, 0, '', 0.1)

        with mock.patch.object(emulator.proc, 'run', side_effect=fake_run), \
                mock.patch.object(emulator, 'list_avds', return_value=[android_env.QA_AVD_NAME]):
            self.assertEqual(emulator.ensure_avd(self._sdk([]), home), 'created')
            self.assertEqual(emulator.ensure_avd(self._sdk([]), home), 'reused')
        command, kwargs = calls[0]
        self.assertNotIn('--force', command)
        self.assertEqual(kwargs['env'], {'ANDROID_AVD_HOME': str(home)})
        self.assertEqual(len(calls), 1)
        emulator.check_ownership(home)   # does not raise

    def test_avd_listing_is_scoped_to_qa_home(self):
        sdk = android_env.Sdk(None)
        with mock.patch.object(android_env.proc, 'run', return_value=proc.Completed([], 0, 'AJNotes_QA_API35\n', 0)) as run, \
                mock.patch.object(android_env.Sdk, 'emulator', new_callable=mock.PropertyMock, return_value='emulator'):
            android_env.list_avds(sdk, Path('/qa/avd'))
        self.assertEqual(run.call_args.kwargs['env'], {'ANDROID_AVD_HOME': str(Path('/qa/avd'))})

    def test_ui_preparation_refuses_physical_devices(self):
        with self.assertRaises(emulator.EmulatorError):
            emulator.prepare_for_ui_tests(FakeAdb('R5CT123'))


class AppiumHardeningTests(unittest.TestCase):
    """P1-11, P0-4 and P2-5 for the Appium suite."""

    class Driver:
        def __init__(self, package, writes=True):
            self.current_package, self.writes, self.sources = package, writes, 0

        def save_screenshot(self, path):
            if self.writes:
                Path(path).write_bytes(b'png')
            return self.writes

        @property
        def page_source(self):
            self.sources += 1
            return '<hierarchy/>'

    def test_capture_requires_unlocked_qa_foreground(self):
        session = make_session('Device', allow_device_screenshots=True)
        handle = mock.MagicMock()
        handle.is_emulator = False
        handle.adb.foreground_package.return_value = adb_module.QA_APP
        handle.adb.keyguard_showing.return_value = False
        self.assertFalse(appium_android.capture_allowed(session, handle, self.Driver('com.kakao.talk'), 'A'))
        self.assertTrue(appium_android.capture_allowed(session, handle, self.Driver(adb_module.QA_APP), 'A'))
        handle.adb.keyguard_showing.return_value = True
        self.assertFalse(appium_android.capture_allowed(session, handle, self.Driver(adb_module.QA_APP), 'A'))

    def test_failed_step_with_foreign_foreground_saves_no_page_source(self):
        session = make_session('Device', allow_device_screenshots=True)
        handle = mock.MagicMock()
        handle.is_emulator = False
        handle.adb.foreground_package.return_value = 'com.kakao.talk'
        handle.adb.keyguard_showing.return_value = False
        driver = self.Driver('com.kakao.talk')
        driver.find_element = mock.MagicMock(side_effect=RuntimeError('not found'))
        cases = {cid: session.add(TestCase(cid, n, 'appium', Mode.APPIUM, e)) for cid, n, e in appium_android.FLOWS}
        appium_android._flows(session, handle, driver, mock.MagicMock(), cases)
        self.assertEqual(driver.sources, 0)
        self.assertEqual(cases['APPIUM-create-save'].status, Status.FAILED)
        self.assertEqual(cases['APPIUM-relaunch'].status, Status.NOT_RUN)

    def test_screenshot_return_value_is_checked(self):
        session = make_session('Device')
        item = TestCase('A', 'n', 's', Mode.APPIUM, 'e')
        path = session.shots / 'a.png'
        self.assertFalse(appium_android.save_screenshot(session, self.Driver(adb_module.QA_APP, writes=False), item, path))
        self.assertEqual(item.screenshots, [])
        self.assertTrue(session.recorder.artifact_errors)
        self.assertTrue(appium_android.save_screenshot(session, self.Driver(adb_module.QA_APP), item, path))
        self.assertEqual(item.screenshots, [str(path)])

    def test_server_uses_free_port_and_private_base_path(self):
        session = make_session('Device')
        with mock.patch.object(appium_android.proc, 'start_background') as start, \
                mock.patch.object(appium_android, 'free_port', return_value=4731):
            server = appium_android.start_server(session, 'appium', {})
        command = start.call_args.args[0]
        self.assertEqual(command[command.index('--port') + 1], '4731')
        base = command[command.index('--base-path') + 1]
        self.assertRegex(base, r'^/ajnotes-[0-9a-f]{12}$')
        self.assertEqual(server.url, f'http://127.0.0.1:4731{base}')

    def test_server_that_died_is_not_ready_even_if_port_answers(self):
        process = mock.MagicMock()
        process.poll.return_value = 1
        server = appium_android.OwnedServer(process, 4723, '/ajnotes-x')
        with mock.patch.object(appium_android.urllib.request, 'urlopen') as urlopen:
            self.assertFalse(server.ready(timeout=1))
        urlopen.assert_not_called()

    def test_capabilities_pin_qa_package(self):
        caps = appium_android.capabilities('emulator-5600', 8201)
        self.assertEqual(caps['appium:appPackage'], adb_module.QA_APP)
        self.assertEqual(caps['appium:systemPort'], 8201)
        with self.assertRaises(ValueError):
            appium_android.capabilities('')


class DriverPinTests(unittest.TestCase):
    """P2-4: the UiAutomator2 driver version is pinned (repository first, then local lock)."""

    def test_install_command_uses_pin(self):
        self.assertEqual(setup.driver_install_command('appium', '9.9.9'),
                         ['appium', 'driver', 'install', 'uiautomator2@9.9.9'])
        self.assertEqual(setup.driver_install_command('appium', None), ['appium', 'driver', 'install', 'uiautomator2'])

    def test_pin_precedence(self):
        qa = Path(tempfile.mkdtemp())
        versions = qa / 'versions.json'
        versions.write_text(json.dumps({'appium': '4.0.2', 'appium-uiautomator2-driver': None}), encoding='utf-8')
        self.assertEqual(setup.driver_pin(qa, versions), (None, 'unpinned'))
        setup.lock_file(qa).write_text(json.dumps({'appium-uiautomator2-driver': '1.2.3'}), encoding='utf-8')
        self.assertEqual(setup.driver_pin(qa, versions), ('1.2.3', 'local lock'))
        versions.write_text(json.dumps({'appium': '4.0.2', 'appium-uiautomator2-driver': '2.0.0'}), encoding='utf-8')
        self.assertEqual(setup.driver_pin(qa, versions), ('2.0.0', 'versions.json'))

    def test_mismatched_installed_driver_is_refused(self):
        qa = Path(tempfile.mkdtemp())
        package = qa / 'appium-home' / 'node_modules' / setup.DRIVER_PACKAGE
        package.mkdir(parents=True)
        (package / 'package.json').write_text(json.dumps({'version': '1.0.0'}), encoding='utf-8')
        (qa / 'appium' / 'node_modules' / '.bin').mkdir(parents=True)
        with mock.patch.object(setup.proc, 'which', return_value='npm'), \
                mock.patch.object(setup.android_env, 'appium_command', return_value='appium'), \
                mock.patch.object(setup.proc, 'run', return_value=proc.Completed([], 0, '4.0.2', 0)), \
                mock.patch.object(setup, 'driver_pin', return_value=('2.0.0', 'versions.json')):
            with self.assertRaises(RuntimeError):
                setup.install_appium(qa, qa / 'setup.log', {})
        with mock.patch.object(setup.proc, 'which', return_value='npm'), \
                mock.patch.object(setup.android_env, 'appium_command', return_value='appium'), \
                mock.patch.object(setup.proc, 'run', return_value=proc.Completed([], 0, '4.0.2', 0)), \
                mock.patch.object(setup, 'driver_pin', return_value=('1.0.0', 'versions.json')):
            self.assertIn('reused UiAutomator2 driver 1.0.0', setup.install_appium(qa, qa / 'setup.log', {}))


class KotlinGuardSourceTests(unittest.TestCase):
    """P1-5 / P1-10: static checks of the Kotlin guards (Kotlin itself is not compiled here)."""

    def test_offline_never_downloads(self):
        source = (MOBILE / catalog.SOURCE_FILES[catalog.REAL_CLASS]).read_text(encoding='utf-8')
        self.assertIn('assertFalse("allowModelDownload must never be combined with offline=true"', source)
        self.assertIn('downloadRequested && !offline', source)

    def test_notes_ui_test_protects_production_notes(self):
        source = (MOBILE / catalog.SOURCE_FILES[catalog.UI_CLASS]).read_text(encoding='utf-8')
        guard = source.index('check(packageName != PRODUCTION_PACKAGE || isEmulator())')
        self.assertLess(guard, source.index('"stillnote-notes.json").let { !it.exists() || it.delete() }'))
        self.assertIn('getString("sharedMediaCapture") == "false"', source)

    def test_ai_logs_carry_run_and_test_ids(self):
        for cls in (catalog.REAL_CLASS, catalog.SIM_CLASS, catalog.PROBE_CLASS):
            source = (MOBILE / catalog.SOURCE_FILES[cls]).read_text(encoding='utf-8')
            self.assertIn('qaRunId', source, cls)
            self.assertIn('qaTestId', source, cls)


if __name__ == '__main__':
    unittest.main()
