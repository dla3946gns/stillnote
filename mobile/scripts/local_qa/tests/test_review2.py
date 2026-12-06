"""Regression tests for the second independent review of d57305b. Each finding: a failure case and a normal case."""
import json
import os
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

from local_qa import appium_android, catalog, cli, emulator, ios, proc, suites
from local_qa.adb import AI_LAB, QA_APP, UnsafeArguments
from local_qa.android_env import QA_AVD_NAME
from local_qa.results import ExitCode, Failure, Mode, Status, TestCase, verdict
from local_qa.tests.fakes import FakeAdb, fake_verify, make_session, write_apks

_patchers = [mock.patch('local_qa.suites.time.sleep'), mock.patch('local_qa.adb.time.sleep')]


def setUpModule():
    for patcher in _patchers:
        patcher.start()


def tearDownModule():
    for patcher in _patchers:
        patcher.stop()


class Emu:
    stopped = False

    def stop(self, adb):
        self.stopped = True


def device(adb):
    return suites.DeviceHandle(adb, None, {'aicore': 'absent'})


def emu(adb):
    return suites.DeviceHandle(adb, Emu(), {'aicore': 'absent'})


def ids(session):
    return {c.id: c for c in session.recorder.cases}


def all_tests():
    return {cls: {m: 'passed' for m in methods} for cls, methods in catalog.CLASS_TESTS.items()}


LINE = '12-06 10:00:00.000  1  2 I AJNotesAiQA: '


def events(status, real_mode='ai-real'):
    return {
        catalog.PROBE_CLASS: [LINE + f'capability mode=probe run={{run}} test={{test}} op=PROOFREAD status={status} ms=3'],
        catalog.REAL_CLASS: [LINE + f'real mode={real_mode} run={{run}} test={{test}} op=PROOFREAD case=c '
                             'inference=COMPLETED validation=ACCEPTED quality=UNVERIFIED outcome=SUCCESS ms=500'],
    }


class BackgroundLogTests(unittest.TestCase):
    """P0-1: background child output is masked before it is written, even after a forced kill."""

    def setUp(self):
        proc.clear_sensitive()
        proc.register_sensitive('R5CT123ABC', 'device')

    def _wait_for(self, log, text, timeout=10):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if log.exists() and text in log.read_text(encoding='utf-8'):
                return
            time.sleep(0.05)
        self.fail(f'{text!r} never reached {log}')

    def test_output_is_redacted_before_reaching_disk(self):
        log = Path(tempfile.mkdtemp()) / 'emulator.log'
        child = proc.start_background([sys.executable, '-c', 'print("boot R5CT123ABC on 192.168.0.12", flush=True)'],
                                      log)
        child.wait(timeout=30)
        child.log_pump.join(timeout=10)
        text = log.read_text(encoding='utf-8')
        self.assertEqual(text, 'boot <device> on <ip>\n')

    def test_forced_kill_leaves_no_raw_text(self):
        log = Path(tempfile.mkdtemp()) / 'appium.log'
        script = 'import time; print("session R5CT123ABC fe80::1", flush=True); time.sleep(60)'
        child = proc.start_background([sys.executable, '-c', script], log)
        self._wait_for(log, 'session')
        child.kill()
        child.wait(timeout=30)
        text = log.read_text(encoding='utf-8')
        self.assertNotIn('R5CT123ABC', text)
        self.assertNotIn('fe80', text)
        self.assertEqual(list(log.parent.iterdir()), [log])   # no raw side file

    def test_ordinary_output_is_kept(self):
        log = Path(tempfile.mkdtemp()) / 'x.log'
        child = proc.start_background([sys.executable, '-c', 'print("emulator: boot completed")'], log)
        child.wait(timeout=30)
        child.log_pump.join(timeout=10)
        self.assertIn('emulator: boot completed', log.read_text(encoding='utf-8'))


class MaskingTests(unittest.TestCase):
    """Additional: IPv6/MAC masking and redacted console output."""

    def test_ipv6_and_mac_masked_but_times_kept(self):
        text = proc.redact('12-06 10:00:00.000 fe80::1c2b:3cff:fe4d:5e6f%wlan0 2001:db8:0:0:0:0:2:1 a4:5e:60:12:34:56')
        self.assertEqual(text, '12-06 10:00:00.000 <ip> <ip> <mac>')
        self.assertEqual(proc.redact('Foo::class 1.2.3'), 'Foo::class 1.2.3')

    def test_console_summary_is_redacted(self):
        proc.register_sensitive('R5CT123ABC', 'device')
        session = make_session('Device')
        session.add(TestCase('A', 'n', 's', Mode.INSTRUMENTED, 'e')).not_run('adb -s R5CT123ABC offline', Failure.DEVICE)
        with mock.patch('builtins.print') as printed:
            cli.finish(session.recorder, session.output)
        text = ' '.join(str(call.args[0]) for call in printed.call_args_list)
        self.assertNotIn('R5CT123ABC', text)
        self.assertIn('<device>', text)


class DeviceCaptureConsentTests(unittest.TestCase):
    """P0-2: no screenshots or page source on a physical phone without -AllowDeviceScreenshots."""

    def _run(self, **options):
        session = make_session('Device', **options)
        adb = FakeAdb('R5CT123', tests={'com.x.T': {'a': 'passed'}})
        case = suites.run_class(session, device(adb), catalog.APP_RUNNER, 'com.x.T', prefix='X', suite='s',
                                mode=Mode.INSTRUMENTED)[0]
        return session, adb, case

    def test_default_device_run_captures_nothing(self):
        session, adb, case = self._run()
        self.assertEqual(case.screenshots, [])
        self.assertFalse(any('screencap' in ' '.join(c) or 'am start' in ' '.join(c) for c in adb.calls))
        self.assertEqual(session.recorder.artifact_errors, [])
        self.assertTrue(any('-AllowDeviceScreenshots' in n for n in session.recorder.notes))
        self.assertEqual(case.status, Status.PASSED)

    def test_consent_enables_guarded_capture(self):
        _, _, case = self._run(allow_device_screenshots=True)
        self.assertEqual(len(case.screenshots), 1)

    def test_emulator_captures_without_consent(self):
        session = make_session('Emulator')
        adb = FakeAdb(tests={'com.x.T': {'a': 'passed'}})
        case = suites.run_class(session, emu(adb), catalog.APP_RUNNER, 'com.x.T', prefix='X', suite='s',
                                mode=Mode.INSTRUMENTED)[0]
        self.assertEqual(len(case.screenshots), 1)

    def test_appium_respects_consent(self):
        session = make_session('Device')
        handle = device(FakeAdb('R5CT123'))
        driver = mock.MagicMock(current_package=QA_APP)
        self.assertFalse(appium_android.capture_allowed(session, handle, driver, 'APPIUM-x'))
        self.assertFalse(any(c[1:2] == ('dumpsys window',) for c in handle.adb.calls))
        consented = make_session('Device', allow_device_screenshots=True)
        self.assertTrue(appium_android.capture_allowed(consented, handle, driver, 'APPIUM-x'))

    def test_device_regression_does_not_pull_in_app_captures_without_consent(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        suites.run_regression(session, device(adb), [])
        self.assertFalse(any(c[0] == 'pull' for c in adb.calls))

    def test_option_only_for_device(self):
        with self.assertRaises(suites.UsageError):
            suites.validate(suites.Options(target='Emulator', allow_device_screenshots=True))


class OfflineSafetyTests(unittest.TestCase):
    """P0-3, P1-3, P1-4."""

    def _network_changes(self, adb):
        return [c for c in adb.calls if 'airplane-mode' in ' '.join(c) or ' '.join(c).startswith('shell svc')]

    def test_unknown_mobile_data_changes_nothing(self):
        for key in ('mobile_data', 'wifi_on', 'airplane_mode_on'):
            with self.subTest(key=key):
                session = make_session('Device')
                adb = FakeAdb('R5CT123')
                adb.unreadable = {key}
                restore = []
                suites.run_offline(session, device(adb), restore)
                self.assertEqual(self._network_changes(adb), [])
                self.assertEqual(restore, [])
                self.assertEqual(ids(session)['AI-REAL-OFFLINE'].status, Status.NOT_RUN)

    def test_known_states_proceed(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.events = events('READY')
        suites.run_offline(session, device(adb), [])
        self.assertTrue(any('offline true' in ' '.join(c) for c in adb.calls))

    def test_default_route_still_present_is_not_offline(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.route_output = '8.8.8.8 dev rmnet0 src 10.1.2.3\nrc=0'
        suites.run_offline(session, device(adb), [])
        offline = ids(session)['AI-REAL-OFFLINE']
        self.assertEqual(offline.status, Status.NOT_RUN)
        self.assertIn('no default route', offline.failure_reason)
        self.assertFalse(any('offline true' in ' '.join(c) for c in adb.calls))

    def test_undeterminable_checks_are_not_offline(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.route_output = 'sh: ip: not found'   # no rc= marker -> unknown
        suites.run_offline(session, device(adb), [])
        self.assertEqual(ids(session)['AI-REAL-OFFLINE'].status, Status.NOT_RUN)

    def test_state_readback_must_match(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        original = adb.run

        def keep_data_on(*args, **kwargs):
            result = original(*args, **kwargs)
            adb.data = '1'          # the device ignores `svc data disable`
            return result

        adb.run = keep_data_on
        suites.run_offline(session, device(adb), [])
        self.assertIn('mobile data off', ids(session)['AI-REAL-OFFLINE'].failure_reason)

    def test_restores_are_independent(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.events = events('READY')
        restore = []
        suites.run_offline(session, device(adb), restore)
        adb.airplane_toggle_fails = True          # airplane restore breaks ...
        suites.cleanup(session, device(adb), restore)
        self.assertEqual((adb.wifi, adb.data), ('1', '1'))   # ... Wi-Fi and data are still restored
        result = ids(session)['DEVICE-RESTORE']
        self.assertEqual(result.status, Status.FAILED)
        self.assertIn('airplane', result.failure_reason)
        self.assertNotIn('wifi not restored', result.failure_reason)


class RealAiEvidenceTests(unittest.TestCase):
    """P1-1, P1-5, P1-6."""

    def test_device_with_all_real_tests_skipped_is_incomplete(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.events = events('UNAVAILABLE')
        suites.run_ai(session, device(adb), [])
        coverage = ids(session)['AI-REAL-COVERAGE']
        self.assertEqual((coverage.status, coverage.failure_kind), (Status.NOT_RUN, Failure.COVERAGE))
        self.assertEqual(verdict(session.recorder.cases, [])[1], ExitCode.INCOMPLETE)

    def test_emulator_skips_are_by_design(self):
        session = make_session('Emulator')
        adb = FakeAdb(tests=all_tests())
        adb.events = events('UNAVAILABLE')
        suites.run_ai(session, emu(adb), [])
        self.assertNotIn('AI-REAL-COVERAGE', ids(session))
        self.assertEqual(verdict(session.recorder.cases, [])[1], ExitCode.PASS)

    def test_real_pass_without_log_is_not_verified(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.events = {catalog.PROBE_CLASS: events('READY')[catalog.PROBE_CLASS]}   # no real log lines
        suites.run_ai(session, device(adb), [])
        real = ids(session)['AI-REAL-AiRealModelQaTest-koreanProofreading']
        self.assertEqual((real.status, real.failure_kind), (Status.NOT_RUN, Failure.COVERAGE))
        self.assertEqual(verdict(session.recorder.cases, [])[1], ExitCode.INCOMPLETE)

    def test_real_pass_with_log_is_verified(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.events = events('READY')
        suites.run_ai(session, device(adb), [])
        cases = ids(session)
        self.assertEqual(cases['AI-REAL-AiRealModelQaTest-koreanProofreading'].status, Status.PASSED)
        self.assertNotIn('AI-REAL-COVERAGE', cases)

    def test_log_with_wrong_mode_is_ignored(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.events = events('READY', real_mode='ai-simulated')
        suites.run_ai(session, device(adb), [])
        self.assertEqual(ids(session)['AI-REAL-AiRealModelQaTest-koreanProofreading'].status, Status.NOT_RUN)

    def test_probe_without_mode_field_is_ignored(self):
        session = make_session()
        adb = FakeAdb(tests=all_tests())
        adb.events = {catalog.PROBE_CLASS: [LINE + 'capability run={run} test={test} op=PROOFREAD status=READY']}
        probe = suites.run_class(session, emu(adb), catalog.AILAB_RUNNER, catalog.PROBE_CLASS, prefix='AI-CAP',
                                 suite='s', mode=Mode.PROBE)
        self.assertEqual(suites.capability_from(probe, 'run-1'), {})


class StrictVerdictTests(unittest.TestCase):
    """P1-2."""

    def test_strict_incomplete_outranks_artifact_errors(self):
        ok = TestCase('A', 'n', 's', Mode.INSTRUMENTED, 'e').passed()
        skipped = TestCase('B', 'n', 's', Mode.INSTRUMENTED, 'e').skipped('x')
        self.assertEqual(verdict([ok, skipped], ['shot missing'], strict=True), ('INCOMPLETE', ExitCode.INCOMPLETE))
        self.assertEqual(verdict([ok, skipped], ['shot missing'])[1], ExitCode.ARTIFACT)
        self.assertEqual(verdict([ok], ['shot missing'], strict=True)[1], ExitCode.ARTIFACT)


class NightModeTests(unittest.TestCase):
    """P1-7."""

    def test_unknown_original_theme_is_left_alone(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.night = '???'
        restore = []
        suites.run_regression(session, device(adb), restore)
        self.assertFalse(any(' '.join(c).startswith('shell cmd uimode night ') for c in adb.calls))
        self.assertEqual(restore, [])
        cases = ids(session)
        self.assertEqual(cases['REG-THEME'].failure_kind, Failure.COVERAGE)
        self.assertIn('REG-current-NotesUiTest-pinFilterKeepsOnlyPinnedNotes', cases)
        self.assertNotIn('REG-dark-NotesUiTest-pinFilterKeepsOnlyPinnedNotes', cases)

    def test_known_theme_runs_both_and_restores(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        restore = []
        suites.run_regression(session, device(adb), restore)
        self.assertIn('REG-dark-NotesUiTest-pinFilterKeepsOnlyPinnedNotes', ids(session))
        self.assertEqual(len(restore), 1)


class InstalledStateTests(unittest.TestCase):
    """P1-8 and the uninstall check."""

    def test_package_manager_failure_is_not_absence(self):
        adb = FakeAdb('R5CT123')
        adb.pm_broken = True
        self.assertIsNone(adb.installed_state(QA_APP))
        session = make_session('Device')
        write_apks(session)
        with mock.patch.object(suites.apk, 'verify', side_effect=fake_verify):
            with self.assertRaises(suites.DeviceError):
                suites.install_qa_apps(session, device(adb))
        self.assertFalse([c for c in adb.calls if c[0] == 'install'])

    def test_answered_states(self):
        adb = FakeAdb('R5CT123')
        self.assertIs(adb.installed_state(QA_APP), False)
        adb.installed_packages.add(QA_APP)
        self.assertIs(adb.installed_state(QA_APP), True)

    def test_failed_uninstall_is_reported(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123')
        adb.installed_packages = {QA_APP, AI_LAB}
        adb.uninstall_fails = {AI_LAB}
        session.installed = {QA_APP, AI_LAB}
        suites.cleanup(session, device(adb), [])
        cleanup = ids(session)['DEVICE-CLEANUP']
        self.assertEqual(cleanup.status, Status.FAILED)
        self.assertIn(AI_LAB, cleanup.failure_reason)

    def test_successful_uninstall_is_verified(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123')
        adb.installed_packages = {QA_APP}
        session.installed = {QA_APP}
        suites.cleanup(session, device(adb), [])
        self.assertEqual(ids(session)['DEVICE-CLEANUP'].status, Status.PASSED)
        self.assertNotIn(QA_APP, adb.installed_packages)


class ScreenshotPathTests(unittest.TestCase):
    """Additional: per-run on-device temp file, safe tags only."""

    def test_remote_path_is_unique_per_run_and_test(self):
        session = make_session('Emulator')
        adb = FakeAdb(tests={'com.x.T': {'a': 'passed'}})
        suites.run_class(session, emu(adb), catalog.APP_RUNNER, 'com.x.T', prefix='X', suite='s', mode=Mode.INSTRUMENTED)
        shot = next(c[1] for c in adb.calls if c[0] == 'shell' and c[1].startswith('screencap'))
        self.assertIn('run-1-X-T-a', shot)

    def test_unsafe_tag_rejected(self):
        with self.assertRaises(UnsafeArguments):
            FakeAdb().screenshot(Path(tempfile.mkdtemp()) / 'a.png', tag='x; rm -rf /')


@unittest.skipIf(os.name == 'nt', 'symlink creation needs extra rights on Windows')
class AvdLocationTests(unittest.TestCase):
    """P1-9."""

    def _owned(self, home):
        directory = home / f'{QA_AVD_NAME}.avd'
        directory.mkdir(parents=True)
        (directory / emulator.MARKER).write_text(json.dumps({'owner': emulator.OWNER, 'name': QA_AVD_NAME}),
                                                 encoding='utf-8')
        return directory

    def test_symlinked_avd_folder_is_refused(self):
        outside = Path(tempfile.mkdtemp())
        self._owned(outside)
        home = Path(tempfile.mkdtemp())
        (home / f'{QA_AVD_NAME}.avd').symlink_to(outside / f'{QA_AVD_NAME}.avd', target_is_directory=True)
        with self.assertRaises(emulator.EmulatorError):
            emulator.check_ownership(home)

    def test_symlinked_home_is_refused(self):
        real = Path(tempfile.mkdtemp())
        self._owned(real)
        link = Path(tempfile.mkdtemp()) / 'avd'
        link.symlink_to(real, target_is_directory=True)
        with self.assertRaises(emulator.EmulatorError):
            emulator.check_ownership(link)

    def test_real_owned_avd_passes(self):
        home = Path(tempfile.mkdtemp())
        self._owned(home)
        emulator.check_ownership(home)


class AvdConcurrencyTests(unittest.TestCase):
    def test_lock_is_exclusive_and_released(self):
        home = Path(tempfile.mkdtemp())
        lock = emulator.AvdLock(home, QA_AVD_NAME, 'run-a')
        with self.assertRaises(emulator.EmulatorError):
            emulator.AvdLock(home, QA_AVD_NAME, 'run-b')
        lock.release()
        emulator.AvdLock(home, QA_AVD_NAME, 'run-c').release()

    def test_already_running_avd_is_refused_and_lock_released(self):
        home = Path(tempfile.mkdtemp())
        directory = home / f'{QA_AVD_NAME}.avd'
        directory.mkdir()
        (directory / emulator.MARKER).write_text(json.dumps({'owner': emulator.OWNER, 'name': QA_AVD_NAME}),
                                                 encoding='utf-8')
        sdk = mock.MagicMock(emulator='emulator')
        with mock.patch.object(emulator, 'running_avd_serials', return_value=['emulator-5554']), \
                mock.patch.object(emulator.proc, 'start_background') as start:
            with self.assertRaises(emulator.EmulatorError):
                emulator.start(sdk, 'adb', home=home, headless=True, log=home / 'logs' / 'emu.log', boot_timeout=5)
        start.assert_not_called()
        self.assertFalse((home / f'{QA_AVD_NAME}.qa-lock').exists())

    def test_running_avd_detection(self):
        running = FakeAdb('emulator-5554')
        running.avd_name = QA_AVD_NAME
        other = FakeAdb('emulator-5556')

        def make(executable, serial=None, log=None):
            return {None: probe, 'emulator-5554': running, 'emulator-5556': other}[serial]

        probe = mock.MagicMock()
        probe.devices.return_value = [mock.MagicMock(serial='emulator-5554', state='device', is_emulator=True),
                                      mock.MagicMock(serial='emulator-5556', state='device', is_emulator=True)]
        with mock.patch.object(emulator, 'Adb', side_effect=make):
            self.assertEqual(emulator.running_avd_serials('adb', QA_AVD_NAME), ['emulator-5554'])


class IosExitCodeTests(unittest.TestCase):
    """P1-10."""

    def _result(self, passed, steps):
        folder = Path(tempfile.mkdtemp())
        path = folder / 'result.json'
        path.write_text(json.dumps({'passed': passed, 'steps': steps}), encoding='utf-8')
        return path

    def test_nonzero_exit_fails_even_if_result_says_passed(self):
        session = make_session('iOS')
        ios.ingest(session, self._result(True, [s for s, _ in ios.SMOKE_STEPS]), smoke_exit=1)
        self.assertTrue(all(c.status == Status.FAILED for c in session.recorder.cases))

    def test_result_false_with_all_steps_fails(self):
        session = make_session('iOS')
        ios.ingest(session, self._result(False, [s for s, _ in ios.SMOKE_STEPS]), smoke_exit=0)
        self.assertEqual(ids(session)['IOS-SMOKE-deleted'].status, Status.FAILED)

    def test_both_success_passes(self):
        session = make_session('iOS')
        ios.ingest(session, self._result(True, [s for s, _ in ios.SMOKE_STEPS]), smoke_exit=0)
        self.assertTrue(all(c.status == Status.PASSED for c in session.recorder.cases))


class ScopeTests(unittest.TestCase):
    """Additional: the All suite states that Unit is not included."""

    def test_all_suite_scope_note(self):
        session = make_session('Emulator', 'All')
        adb = FakeAdb(tests=all_tests())

        def built(*args, **kwargs):
            write_apks(session)
            return proc.Completed(['gradlew'], 0, 'ok', 1)

        with mock.patch.object(suites, 'gradle', side_effect=built), \
                mock.patch.object(suites.apk, 'verify', side_effect=fake_verify), \
                mock.patch.object(suites, 'acquire', return_value=emu(adb)):
            suites.run_device_suites(session, lambda s, h: None)
        self.assertTrue(any('-Suite Unit' in note for note in session.recorder.notes))


class SharedTestIdTests(unittest.TestCase):
    """Additional: the expected KMP unit-test IDs are derived from the sources (130 on this branch)."""

    def test_branch_has_130_unique_ids(self):
        self.assertEqual(len(catalog.shared_test_ids(Path(__file__).resolve().parents[3])), 130)

    def test_junit_name_normalisation(self):
        self.assertEqual(catalog.junit_test_id('com.stillnote.shared.NotesStoreTest', 'saves()[jvm]'),
                         'NotesStoreTest.saves')


if __name__ == '__main__':
    unittest.main()


class RepositoryPinTests(unittest.TestCase):
    """Additional: UiAutomator2 is pinned to an exact version in the repository."""

    def test_versions_are_exact(self):
        import re
        from local_qa import setup
        versions = setup.pinned_versions()
        for package in ('appium', setup.DRIVER_PACKAGE):
            self.assertRegex(versions[package] or '', r'^\d+\.\d+\.\d+$', package)
        qa = Path(tempfile.mkdtemp())
        self.assertEqual(setup.driver_pin(qa), (versions[setup.DRIVER_PACKAGE], 'versions.json'))
        self.assertTrue(re.fullmatch(r'uiautomator2@\d+\.\d+\.\d+',
                                     setup.driver_install_command('appium', setup.driver_pin(qa)[0])[-1]))
