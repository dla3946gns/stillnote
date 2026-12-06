import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from local_qa import apk, catalog, cli, ios, proc, suites
from local_qa.adb import (AI_LAB, PRODUCTION_PACKAGE, QA_APP, UnsafeArguments, UnsafePackage, parse_devices,
                          require_mutable)
from local_qa.results import ExitCode, Failure, Mode, Status, verdict
from local_qa.tests.fakes import FakeAdb, fake_verify, make_session, write_apks

_patchers = [mock.patch('local_qa.suites.time.sleep'), mock.patch('local_qa.adb.time.sleep')]


def setUpModule():
    for patcher in _patchers:
        patcher.start()


def tearDownModule():
    for patcher in _patchers:
        patcher.stop()


class DummyEmulator:
    stopped = False

    def stop(self, adb):
        self.stopped = True


def handle(adb, emulator=True):
    return suites.DeviceHandle(adb, DummyEmulator() if emulator else None, {'aicore': 'absent'})


def by_id(session):
    return {c.id: c for c in session.recorder.cases}


def exit_code(session):
    return verdict(session.recorder.cases, session.recorder.artifact_errors, session.options.strict)[1]


FAKE_CLASS = 'com.stillnotes.app.FakeQaTest'   # not in the catalog: no expected-list check


def all_tests(status='passed'):
    return {cls: {m: status for m in methods} for cls, methods in catalog.CLASS_TESTS.items()}


class SafetyTests(unittest.TestCase):
    def test_production_package_is_never_mutable(self):
        with self.assertRaises(UnsafePackage):
            require_mutable(PRODUCTION_PACKAGE)
        adb = FakeAdb()
        with self.assertRaises(UnsafePackage):
            adb.install(Path('x.apk'), PRODUCTION_PACKAGE)
        with self.assertRaises(UnsafePackage):
            adb.uninstall(PRODUCTION_PACKAGE)
        with self.assertRaises(UnsafePackage):
            adb.instrument(f'{PRODUCTION_PACKAGE}.test/androidx.test.runner.AndroidJUnitRunner', {}, 10)
        self.assertEqual(adb.calls, [])
        self.assertEqual(require_mutable(QA_APP), QA_APP)

    def test_runner_targeting_production_is_refused_on_device(self):
        adb = FakeAdb('R5CT123')
        adb.runner_targets[catalog.APP_RUNNER] = PRODUCTION_PACKAGE
        with self.assertRaises(UnsafePackage):
            adb.instrument(catalog.APP_RUNNER, {'class': catalog.UI_CLASS}, 10)
        self.assertFalse(any('am instrument' in ' '.join(c) for c in adb.calls))
        adb.runner_targets[catalog.APP_RUNNER] = QA_APP
        adb.instrument(catalog.APP_RUNNER, {'class': catalog.UI_CLASS, 'log': 'true'}, 10)
        self.assertTrue(any('am instrument' in ' '.join(c) for c in adb.calls))

    def test_missing_runner_is_device_error(self):
        adb = FakeAdb()
        adb.runner_targets = {}
        with self.assertRaises(suites.DeviceError):
            adb.verify_runner(catalog.APP_RUNNER)

    def test_offline_never_combined_with_download(self):
        adb = FakeAdb('R5CT123')
        with self.assertRaises(UnsafeArguments):
            adb.instrument(catalog.AILAB_RUNNER, {'offline': 'true', 'allowModelDownload': 'true'}, 10)
        with self.assertRaises(UnsafeArguments):
            adb.instrument(catalog.AILAB_RUNNER, {'class': 'x; rm -rf /'}, 10)
        self.assertEqual(adb.calls, [])

    def test_parse_devices(self):
        devices = parse_devices('List of devices attached\nR5CT123 device usb:1 model:SM_S918\n'
                                'emulator-5600 device\n192.168.0.5:5555 unauthorized\n\n')
        self.assertEqual([(d.serial, d.state) for d in devices],
                         [('R5CT123', 'device'), ('emulator-5600', 'device'), ('192.168.0.5:5555', 'unauthorized')])
        self.assertTrue(devices[1].is_emulator)

    def test_cleanup_restores_state_and_uninstalls_only_what_this_run_installed(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123')
        session.installed = {QA_APP}
        restored = []
        suites.cleanup(session, handle(adb, emulator=False), [lambda: restored.append('night')])
        self.assertEqual(restored, ['night'])
        self.assertEqual([c[1] for c in adb.calls if c[0] == 'uninstall'], [QA_APP])
        self.assertFalse(any(PRODUCTION_PACKAGE == part for call in adb.calls for part in call))
        self.assertFalse(any('rm -rf' in ' '.join(call) for call in adb.calls))
        self.assertEqual(by_id(session)['DEVICE-RESTORE'].status, Status.PASSED)

    def test_restore_failure_is_reported(self):
        session = make_session('Device')

        def broken():
            raise suites.DeviceError('Wi-Fi not restored')

        suites.cleanup(session, handle(FakeAdb('R5CT123'), emulator=False), [broken])
        restore = by_id(session)['DEVICE-RESTORE']
        self.assertEqual((restore.status, restore.failure_kind), (Status.FAILED, Failure.DEVICE))

    def test_keep_apps(self):
        session = make_session('Device', keep_apps=True)
        adb = FakeAdb('R5CT123')
        session.installed = {QA_APP}
        suites.cleanup(session, handle(adb, emulator=False), [])
        self.assertFalse([c for c in adb.calls if c[0] == 'uninstall'])


class ApkVerificationTests(unittest.TestCase):
    def _fake_aapt(self, package, target=None):
        def run(command, **kwargs):
            if 'badging' in command:
                return proc.Completed(command, 0, f"package: name='{package}' versionCode='1'\n", 0.1)
            out = (f'E: instrumentation (line=1)\n A: http://schemas.android.com/apk/res/android:'
                   f'targetPackage(0x01010021)="{target}" (Raw: "{target}")\n') if target else 'E: manifest\n'
            return proc.Completed(command, 0, out, 0.1)
        return run

    def test_wrong_package_is_refused(self):
        file = Path(tempfile.mkdtemp()) / 'app.apk'
        file.write_bytes(b'apk')
        with mock.patch.object(apk.proc, 'run', side_effect=self._fake_aapt(PRODUCTION_PACKAGE)):
            with self.assertRaises(apk.ApkMismatch):
                apk.verify('aapt2', file, QA_APP)
        with mock.patch.object(apk.proc, 'run', side_effect=self._fake_aapt('com.stillnotes.app.qa.test',
                                                                            PRODUCTION_PACKAGE)):
            with self.assertRaises(apk.ApkMismatch):
                apk.verify('aapt2', file, 'com.stillnotes.app.qa.test', QA_APP)

    def test_correct_apk_passes_and_returns_hash(self):
        file = Path(tempfile.mkdtemp()) / 'app.apk'
        file.write_bytes(b'apk')
        with mock.patch.object(apk.proc, 'run', side_effect=self._fake_aapt('com.stillnotes.app.qa.test', QA_APP)):
            self.assertEqual(len(apk.verify('aapt2', file, 'com.stillnotes.app.qa.test', QA_APP)), 64)

    def test_missing_aapt2_is_environment(self):
        with self.assertRaises(proc.ToolMissing):
            apk.verify(None, Path('x.apk'), QA_APP)

    def test_skip_build_still_verifies_apks(self):
        session = make_session('Device', skip_build=True)
        write_apks(session)
        adb = FakeAdb('R5CT123')
        with mock.patch.object(suites.apk, 'verify', side_effect=apk.ApkMismatch('is com.stillnotes.app')):
            ok = session.stage('DEVICE-INSTALL', 'i', Mode.PROBE, 'e', 'device',
                               lambda: suites.install_qa_apps(session, handle(adb, False)))
        self.assertFalse(ok)
        self.assertEqual(by_id(session)['DEVICE-INSTALL'].failure_kind, Failure.BUILD)
        self.assertFalse([c for c in adb.calls if c[0] == 'install'])


class PreexistingAppTests(unittest.TestCase):
    def test_existing_qa_app_on_device_is_protected(self):
        session = make_session('Device')
        write_apks(session)
        adb = FakeAdb('R5CT123')
        adb.installed_packages = {QA_APP}
        with mock.patch.object(suites.apk, 'verify', side_effect=fake_verify):
            with self.assertRaises(suites.PreexistingQaApp):
                suites.install_qa_apps(session, handle(adb, False))
        self.assertFalse([c for c in adb.calls if c[0] == 'install'])

    def test_replace_allowed_but_preexisting_apps_are_kept(self):
        session = make_session('Device', allow_qa_app_replace=True)
        write_apks(session)
        adb = FakeAdb('R5CT123')
        adb.installed_packages = {QA_APP, AI_LAB}
        with mock.patch.object(suites.apk, 'verify', side_effect=fake_verify):
            suites.install_qa_apps(session, handle(adb, False))
        self.assertNotIn(QA_APP, session.installed)
        self.assertNotIn(AI_LAB, session.installed)
        suites.cleanup(session, handle(adb, False), [])
        self.assertIn(QA_APP, adb.installed_packages)
        self.assertIn(AI_LAB, adb.installed_packages)


class OptionTests(unittest.TestCase):
    def test_invalid_combinations(self):
        for options in [suites.Options(target='Mars'), suites.Options(suite='Everything'),
                        suites.Options(target='Host', suite='AI'),
                        suites.Options(target='Emulator', allow_model_download=True),
                        suites.Options(target='Emulator', serial='X'), suites.Options(test_timeout=0),
                        suites.Options(target='Emulator', allow_qa_app_replace=True)]:
            with self.subTest(options=options), self.assertRaises(suites.UsageError):
                suites.validate(options)
        suites.validate(suites.Options(target='Device', suite='AI', allow_model_download=True))

    def test_cli_usage_errors_exit_2(self):
        self.assertEqual(cli.main(['run', '--target', 'Nowhere']), int(ExitCode.USAGE))
        with mock.patch.object(cli, 'make_context'):
            self.assertEqual(cli.main(['run', '--target', 'Host', '--suite', 'AI']), int(ExitCode.USAGE))

    def test_old_python_is_environment_error(self):
        with mock.patch.object(cli.sys, 'version_info', (3, 9, 0)):
            self.assertEqual(cli.main(['doctor']), int(ExitCode.ENVIRONMENT))


class InstrumentedRunTests(unittest.TestCase):
    def test_statuses_timeout_and_evidence(self):
        session = make_session()
        adb = FakeAdb(tests={FAKE_CLASS: {'a': 'passed', 'b': 'failed', 'c': 'skipped', 'd': 'passed'}})
        adb.timeout_on.add(f'{FAKE_CLASS}#d')
        cases = suites.run_class(session, handle(adb), catalog.APP_RUNNER, FAKE_CLASS, prefix='REG-light',
                                 suite='regression-light', mode=Mode.INSTRUMENTED)
        statuses = {c.name: c.status for c in cases}
        self.assertEqual(statuses, {'a': Status.PASSED, 'b': Status.FAILED, 'c': Status.SKIPPED, 'd': Status.FAILED})
        timeout = next(c for c in cases if c.name == 'd')
        self.assertEqual(timeout.failure_kind, Failure.TIMEOUT)
        passed = next(c for c in cases if c.name == 'a')
        self.assertTrue(passed.screenshots and Path(passed.screenshots[0]).is_file())
        self.assertTrue(any(p.endswith('.logcat.txt') for p in passed.logs))
        self.assertIn('AssertionError', next(c for c in cases if c.name == 'b').failure_reason)
        self.assertEqual(exit_code(session), ExitCode.TIMEOUT)

    def test_run_and_test_ids_are_passed(self):
        session = make_session()
        adb = FakeAdb(tests={FAKE_CLASS: {'a': 'passed'}})
        suites.run_class(session, handle(adb), catalog.APP_RUNNER, FAKE_CLASS, prefix='X', suite='s',
                         mode=Mode.INSTRUMENTED)
        call = next(' '.join(c) for c in adb.calls if '#a' in ' '.join(c))
        self.assertIn('-e qaRunId run-1', call)
        self.assertIn('-e qaTestId X-FakeQaTest-a', call)

    def test_incomplete_instrumentation_is_not_a_pass(self):
        session = make_session()
        adb = FakeAdb(tests={FAKE_CLASS: {'a': 'passed'}})
        adb.instrument_code = 0   # INSTRUMENTATION_CODE: 0 = run did not finish normally
        case = suites.run_class(session, handle(adb), catalog.APP_RUNNER, FAKE_CLASS, prefix='X', suite='s',
                                mode=Mode.INSTRUMENTED)[0]
        self.assertEqual(case.status, Status.FAILED)
        self.assertIn('did not complete', case.failure_reason)

    def test_failure_and_skip_are_not_overwritten_by_later_ok(self):
        session = make_session()
        adb = FakeAdb(tests={FAKE_CLASS: {'a': 'failed-then-ok', 'b': 'assume-then-ok'}})
        cases = {c.name: c for c in suites.run_class(session, handle(adb), catalog.APP_RUNNER, FAKE_CLASS, prefix='X',
                                                     suite='s', mode=Mode.INSTRUMENTED)}
        self.assertEqual(cases['a'].status, Status.FAILED)
        self.assertEqual(cases['b'].status, Status.SKIPPED)

    def test_missing_expected_tests_are_failures(self):
        session = make_session()
        tests = all_tests()
        adb = FakeAdb(tests=tests)
        adb.listing_override[catalog.DOC_CLASS] = catalog.CLASS_TESTS[catalog.DOC_CLASS][:-1]
        cases = suites.run_class(session, handle(adb), catalog.APP_RUNNER, catalog.DOC_CLASS, prefix='REG',
                                 suite='r', mode=Mode.INSTRUMENTED)
        missing = [c for c in cases if c.status == Status.FAILED]
        self.assertEqual([c.name for c in missing], ['providerMissingDocumentDoesNotDeleteCommittedLocalData'])
        self.assertIn('missing', missing[0].failure_reason)
        complete = make_session()
        all_ok = suites.run_class(complete, handle(FakeAdb(tests=tests)), catalog.APP_RUNNER, catalog.DOC_CLASS,
                                  prefix='REG', suite='r', mode=Mode.INSTRUMENTED)
        self.assertTrue(all(c.status == Status.PASSED for c in all_ok))

    def test_missing_test_apk_is_device_error(self):
        session = make_session()
        ok = session.stage('REG-STAGE', 'r', Mode.INSTRUMENTED, 'e', 'regression',
                           lambda: suites.run_class(session, handle(FakeAdb()), catalog.APP_RUNNER, catalog.UI_CLASS,
                                                    prefix='REG', suite='r', mode=Mode.INSTRUMENTED))
        self.assertFalse(ok)
        self.assertEqual(by_id(session)['REG-STAGE'].status, Status.NOT_RUN)
        self.assertEqual(by_id(session)['REG-STAGE'].failure_kind, Failure.DEVICE)

    def test_screenshot_failure_is_artifact_error(self):
        session = make_session('Device', allow_device_screenshots=True)
        adb = FakeAdb('R5CT123', tests={FAKE_CLASS: {'a': 'passed'}})
        adb.screenshot_fails = True
        suites.run_class(session, handle(adb, False), catalog.APP_RUNNER, FAKE_CLASS, prefix='X', suite='s',
                         mode=Mode.INSTRUMENTED)
        self.assertTrue(any('screenshot failed' in e for e in session.recorder.artifact_errors))
        self.assertEqual(exit_code(session), ExitCode.ARTIFACT)

    def _screencaps(self, adb):
        return [c for c in adb.calls if c[0] == 'shell' and c[1].startswith('screencap -p /data/local/tmp/ajnotes-qa-')]

    def test_locked_screen_is_never_captured(self):
        session = make_session('Device', allow_device_screenshots=True)
        adb = FakeAdb('R5CT123', tests={FAKE_CLASS: {'a': 'passed'}})
        adb.locked = True
        case = suites.run_class(session, handle(adb, False), catalog.APP_RUNNER, FAKE_CLASS, prefix='X', suite='s',
                                mode=Mode.INSTRUMENTED)[0]
        self.assertEqual(case.screenshots, [])
        self.assertEqual(self._screencaps(adb), [])

    def test_other_foreground_app_is_never_captured(self):
        session = make_session('Device', allow_device_screenshots=True)
        adb = FakeAdb('R5CT123', tests={FAKE_CLASS: {'a': 'passed'}})
        adb.foreground = 'com.kakao.talk'
        case = suites.run_class(session, handle(adb, False), catalog.APP_RUNNER, FAKE_CLASS, prefix='X', suite='s',
                                mode=Mode.INSTRUMENTED)[0]
        self.assertEqual(case.screenshots, [])
        self.assertEqual(self._screencaps(adb), [])
        self.assertTrue(any('foreground is com.kakao.talk' in e for e in session.recorder.artifact_errors))

    def test_qa_app_in_front_is_captured(self):
        session = make_session('Device', allow_device_screenshots=True)
        adb = FakeAdb('R5CT123', tests={FAKE_CLASS: {'a': 'passed'}})
        case = suites.run_class(session, handle(adb, False), catalog.APP_RUNNER, FAKE_CLASS, prefix='X', suite='s',
                                mode=Mode.INSTRUMENTED)[0]
        self.assertEqual(len(case.screenshots), 1)
        self.assertEqual(len(self._screencaps(adb)), 1)

    def test_device_regression_disables_shared_media_and_never_deletes_pictures(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        suites.run_regression(session, handle(adb, False), [])
        cases = by_id(session)
        self.assertEqual(cases['REG-light-NotesUiTest-storeListingScreenshotsUseOnlySyntheticSampleNotes'].status,
                         Status.SKIPPED)
        self.assertEqual(cases['REG-dark-NotesUiTest-pinFilterKeepsOnlyPinnedNotes'].status, Status.PASSED)
        runs = [' '.join(c) for c in adb.calls if 'am instrument' in ' '.join(c) and 'log true' not in ' '.join(c)]
        self.assertTrue(runs and all('-e sharedMediaCapture false' in r for r in runs))
        self.assertFalse(any('rm ' in ' '.join(c) and 'Pictures' in ' '.join(c) for c in adb.calls))
        self.assertIn(('shell', 'cmd uimode night yes'), adb.calls)

    def test_emulator_regression_keeps_store_captures(self):
        session = make_session('Emulator')
        adb = FakeAdb(tests=all_tests())
        suites.run_regression(session, handle(adb), [])
        runs = [' '.join(c) for c in adb.calls if 'am instrument' in ' '.join(c)]
        self.assertFalse(any('sharedMediaCapture' in r for r in runs))
        self.assertEqual(by_id(session)['REG-light-NotesUiTest-storeListingScreenshotsUseOnlySyntheticSampleNotes']
                         .status, Status.PASSED)

    def test_night_mode_restore_is_verified(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        restore = []
        suites.run_regression(session, handle(adb, False), restore)
        self.assertEqual(adb.night, 'yes')   # dark phase ran last
        for action in restore:
            action()
        self.assertEqual(adb.night, 'auto')


def ai_events(status, outcome='SUCCESS', inference='COMPLETED', validation='ACCEPTED'):
    line = '12-06 10:00:00.000  1  2 I AJNotesAiQA: '
    return {
        catalog.PROBE_CLASS: [line + f'capability mode=probe run={{run}} test={{test}} op=PROOFREAD status={status} ms=30',
                              line + f'capability mode=probe run={{run}} test={{test}} op=SUMMARIZE status={status} ms=30'],
        catalog.REAL_CLASS: [line + 'real mode=ai-real run={run} test={test} op=PROOFREAD case=proofread-korean '
                             f'inference={inference} validation={validation} quality=UNVERIFIED outcome={outcome} '
                             'ms=812 pss_kib_before=100 pss_kib_after=120 offline=false'],
    }


class AiSuiteTests(unittest.TestCase):
    def test_emulator_uses_simulated_and_skips_real(self):
        session = make_session()
        adb = FakeAdb(tests=all_tests())
        adb.events = ai_events('UNAVAILABLE')
        suites.run_ai(session, handle(adb), [])
        cases = by_id(session)
        self.assertEqual(cases['AI-SIM-SimulatedAiResponseQaTest-approvalIsExplicitAndUndoRestoresTheOriginal'].mode,
                         Mode.AI_SIMULATED)
        real = [c for c in cases.values() if c.mode == Mode.AI_REAL]
        self.assertTrue(real and all(c.status == Status.SKIPPED for c in real))
        self.assertIn('가상 응답', real[0].failure_reason)
        probe = cases['AI-CAP-AiCapabilityProbeTest-reportCapabilityWithoutDownloadOrInference']
        self.assertEqual(probe.metrics['capability.PROOFREAD'], 'UNAVAILABLE')
        manual = [c for c in cases.values() if c.mode == Mode.MANUAL]
        self.assertTrue(manual and all(c.status == Status.SKIPPED and not c.required for c in manual))
        self.assertIn('AI-QUALITY', cases)
        self.assertFalse(any('aiSmoke' in ' '.join(call) for call in adb.calls))
        self.assertEqual(verdict(session.recorder.cases, [])[0], 'PASS_WITH_SKIPS')

    def test_capability_from_another_test_is_ignored(self):
        session = make_session()
        adb = FakeAdb(tests=all_tests())
        adb.events = {catalog.PROBE_CLASS: ['12-06 10:00:00.000  1  2 I AJNotesAiQA: capability mode=probe run=run-1 '
                                            'test=SOMETHING-ELSE op=PROOFREAD status=READY ms=1']}
        probe = suites.run_class(session, handle(adb), catalog.AILAB_RUNNER, catalog.PROBE_CLASS, prefix='AI-CAP',
                                 suite='s', mode=Mode.PROBE)
        self.assertEqual(suites.capability_from(probe, 'run-1'), {})
        adb.events = {catalog.PROBE_CLASS: ['12-06 10:00:00.000  1  2 I AJNotesAiQA: capability mode=probe run=old-run '
                                            'test={test} op=PROOFREAD status=READY ms=1']}
        later = make_session()
        probe = suites.run_class(later, handle(adb), catalog.AILAB_RUNNER, catalog.PROBE_CLASS, prefix='AI-CAP',
                                 suite='s', mode=Mode.PROBE)
        self.assertEqual(suites.capability_from(probe, 'run-1'), {})

    def test_device_without_consent_never_downloads(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.events = ai_events('NEEDS_MODEL')
        suites.run_ai(session, handle(adb, False), [])
        self.assertFalse(any('allowModelDownload' in ' '.join(call) for call in adb.calls))
        self.assertFalse(any('aiSmoke' in ' '.join(call) for call in adb.calls))
        reason = by_id(session)['AI-REAL-AiRealModelQaTest-koreanProofreading'].failure_reason
        self.assertIn('-AllowModelDownload', reason)

    def test_ready_device_runs_real_and_offline_and_restores_network(self):
        session = make_session('Device', allow_model_download=True)
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.events = ai_events('READY')
        restore = []
        suites.run_ai(session, handle(adb, False), restore)
        cases = by_id(session)
        real = cases['AI-REAL-AiRealModelQaTest-koreanProofreading']
        self.assertEqual((real.status, real.mode), (Status.PASSED, Mode.AI_REAL))
        self.assertEqual(real.metrics['proofread-korean.ms'], 812)
        self.assertEqual(real.metrics['proofread-korean.inference'], 'COMPLETED')
        self.assertEqual(real.metrics['proofread-korean.quality'], 'UNVERIFIED')
        self.assertIn('validation=ACCEPTED', real.actual)
        self.assertEqual(cases['AI-REAL-OFFLINE-AiRealModelQaTest-koreanProofreading'].status, Status.PASSED)
        self.assertTrue(any('allowModelDownload true' in ' '.join(c) for c in adb.calls))
        offline_calls = [' '.join(c) for c in adb.calls if 'offline true' in ' '.join(c)]
        self.assertTrue(offline_calls and not any('allowModelDownload' in c for c in offline_calls))
        self.assertIn(('shell', 'svc wifi disable'), adb.calls)
        self.assertIn(('shell', 'svc data disable'), adb.calls)
        for action in restore:
            action()
        self.assertEqual((adb.airplane, adb.wifi, adb.data), ('0', '1', '1'))

    def test_rejected_response_is_reported_as_completed_inference(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.events = ai_events('READY', outcome='REJECTED_PROTECTED_CHANGED', validation='REJECTED_PROTECTED_CHANGED')
        suites.run_ai(session, handle(adb, False), [])
        real = by_id(session)['AI-REAL-AiRealModelQaTest-koreanProofreading']
        self.assertEqual(real.metrics['proofread-korean.validation'], 'REJECTED_PROTECTED_CHANGED')
        self.assertIn('inference=COMPLETED validation=REJECTED_PROTECTED_CHANGED quality=UNVERIFIED', real.actual)

    def test_network_still_reachable_blocks_offline_claim(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.online_in_airplane = True
        restore = []
        suites.run_offline(session, handle(adb, False), restore)
        offline = by_id(session)['AI-REAL-OFFLINE']
        self.assertEqual(offline.status, Status.NOT_RUN)
        self.assertFalse(any('offline true' in ' '.join(c) for c in adb.calls))
        for action in restore:
            action()
        self.assertEqual(adb.airplane, '0')

    def test_wireless_adb_offline_is_not_run(self):
        session = make_session('Device')
        adb = FakeAdb('192.168.0.12:41567', tests=all_tests())
        suites.run_offline(session, handle(adb, False), [])
        self.assertEqual(by_id(session)['AI-REAL-OFFLINE'].status, Status.NOT_RUN)
        self.assertFalse(any('airplane-mode' in ' '.join(c) for c in adb.calls))

    def test_network_restore_is_verified(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=all_tests())
        adb.restore_breaks_wifi = True
        restore = []
        suites.run_offline(session, handle(adb, False), restore)
        suites.cleanup(session, handle(adb, False), restore)
        result = by_id(session)['DEVICE-RESTORE']
        self.assertEqual(result.status, Status.FAILED)
        self.assertIn('wifi not restored', result.failure_reason)


class BuildAndDeviceStageTests(unittest.TestCase):
    def test_build_failure_marks_device_tests_not_run(self):
        session = make_session()
        with mock.patch.object(suites, 'gradle', return_value=proc.Completed(['gradlew'], 1, 'e: compile error', 1)):
            suites.run_device_suites(session, lambda s, h: None)
        cases = by_id(session)
        self.assertEqual(cases['BUILD-android-debug'].failure_kind, Failure.BUILD)
        self.assertEqual(cases['BUILD-android-debug'].mode, Mode.BUILD)
        self.assertEqual(cases['DEVICE-STAGE'].status, Status.NOT_RUN)
        self.assertEqual(exit_code(session), ExitCode.BUILD)

    def test_missing_toolchain_is_environment(self):
        session = make_session()
        with mock.patch.object(suites, 'gradle', side_effect=proc.ToolMissing('JDK missing')):
            suites.run_device_suites(session, lambda s, h: None)
        self.assertEqual(exit_code(session), ExitCode.ENVIRONMENT)

    def _provenance(self, session, **override):
        data = {'commit': 'abc123', 'dirty': False, 'apks': suites.apk_hashes(session)}
        data.update(override)
        suites.provenance_file(session).parent.mkdir(parents=True, exist_ok=True)
        suites.provenance_file(session).write_text(json.dumps(data), encoding='utf-8')

    def test_no_device_connected(self):
        session = make_session('Device', skip_build=True)
        write_apks(session)
        self._provenance(session)
        with mock.patch.object(suites, 'acquire', side_effect=suites.DeviceError('No Android device connected')):
            suites.run_device_suites(session, lambda s, h: None)
        cases = by_id(session)
        self.assertEqual(cases['DEVICE-ACQUIRE'].failure_kind, Failure.DEVICE)
        self.assertEqual(cases['BUILD-android-debug'].status, Status.SKIPPED)
        self.assertEqual(exit_code(session), ExitCode.DEVICE)

    def test_skip_build_without_apks(self):
        session = make_session(skip_build=True)
        self.assertFalse(suites.build_android(session))
        self.assertEqual(by_id(session)['BUILD-android-debug'].status, Status.NOT_RUN)

    def test_skip_build_refuses_apks_from_another_commit_dirty_tree_or_modified_files(self):
        for override in ({'commit': 'other'}, {'dirty': True}, {'apks': {QA_APP: '0' * 64}}):
            with self.subTest(override=override):
                session = make_session(skip_build=True)
                write_apks(session)
                self._provenance(session, **override)
                self.assertFalse(suites.build_android(session))
                self.assertIn('-SkipBuild refused', by_id(session)['BUILD-android-debug'].failure_reason)
        session = make_session(skip_build=True)
        write_apks(session)
        self.assertFalse(suites.build_android(session))   # no provenance file at all

    def test_successful_build_records_provenance(self):
        session = make_session()

        def built(*args, **kwargs):
            write_apks(session)
            return proc.Completed(['gradlew'], 0, 'BUILD SUCCESSFUL', 1)

        with mock.patch.object(suites, 'gradle', side_effect=built):
            self.assertTrue(suites.build_android(session))
        data = json.loads(suites.provenance_file(session).read_text(encoding='utf-8'))
        self.assertEqual(data['commit'], 'abc123')
        self.assertEqual(len(data['apks']), 4)
        self.assertEqual(suites.check_provenance(session), '')


class UnitSuiteTests(unittest.TestCase):
    def _xml(self, session, count, sources=None):
        source_dir = session.mobile / 'shared/src/commonTest/kotlin'
        source_dir.mkdir(parents=True, exist_ok=True)
        tests = ''.join(f'    @Test fun t{i}() {{}}\n' for i in range(130 if sources is None else sources))
        (source_dir / 'T.kt').write_text(f'class T {{\n{tests}}}\n', encoding='utf-8')
        directory = session.mobile / 'shared/build/test-results/testAndroidHostTest'
        directory.mkdir(parents=True)
        cases = ''.join(f'<testcase classname="com.stillnote.shared.T" name="t{i}" time="0.01"/>' for i in range(count))
        (directory / 'TEST-T.xml').write_text(f'<testsuite>{cases}</testsuite>', encoding='utf-8')

    def test_shared_count_guard(self):
        session = make_session('Host', 'Unit')
        with mock.patch.object(suites, 'gradle', side_effect=lambda *a, **k: (self._xml(session, 12),
                                                                               proc.Completed([], 0, '', 1))[1]):
            suites.run_unit(session)
        count = by_id(session)['UNIT-COUNT-shared']
        self.assertEqual(count.status, Status.FAILED)
        self.assertIn('12', count.failure_reason)

    def test_full_count_passes(self):
        session = make_session('Host', 'Unit')
        with mock.patch.object(suites, 'gradle', side_effect=lambda *a, **k: (self._xml(session, 130),
                                                                               proc.Completed([], 0, '', 1))[1]):
            suites.run_unit(session)
        self.assertEqual(by_id(session)['UNIT-COUNT-shared'].status, Status.PASSED)
        self.assertEqual(by_id(session)['UNIT-IDS-shared'].status, Status.PASSED)
        self.assertEqual(exit_code(session), ExitCode.PASS)

    def test_renamed_or_missing_test_ids_fail_even_when_count_is_met(self):
        session = make_session('Host', 'Unit')

        def gradle(*a, **k):
            self._xml(session, 131, sources=132)   # 131 ran, but the source declares 132
            return proc.Completed([], 0, '', 1)

        with mock.patch.object(suites, 'gradle', side_effect=gradle):
            suites.run_unit(session)
        cases = by_id(session)
        self.assertEqual(cases['UNIT-COUNT-shared'].status, Status.PASSED)
        self.assertEqual(cases['UNIT-IDS-shared'].status, Status.FAILED)
        self.assertIn('T.t131', cases['UNIT-IDS-shared'].failure_reason)

    def test_compile_error_without_xml_is_build_failure(self):
        session = make_session('Host', 'Unit')
        with mock.patch.object(suites, 'gradle', return_value=proc.Completed([], 1, 'e: error', 1)):
            suites.run_unit(session)
        self.assertEqual(by_id(session)['UNIT-gradle'].failure_kind, Failure.BUILD)


class RequirementTests(unittest.TestCase):
    def test_coverage_derivation(self):
        session = make_session()
        tests = all_tests()
        tests[catalog.SIM_CLASS]['lateDuplicateAndStaleResponsesCannotChangeTheDraft'] = 'failed'
        suites.run_simulated_ai(session, handle(FakeAdb(tests=tests)))
        suites.requirement_coverage(session)
        cases = by_id(session)
        self.assertEqual(cases['REQ-E9'].status, Status.FAILED)
        self.assertFalse(cases['REQ-E9'].required)


class IosTests(unittest.TestCase):
    def test_missing_pr52_tools(self):
        session = make_session('iOS')
        ios.run(session, '00008110-001A2B3C4D5E', '26.1')
        cases = by_id(session)
        self.assertEqual(cases['IOS-TOOLS'].status, Status.NOT_RUN)
        self.assertIn('PR #52', cases['IOS-TOOLS'].failure_reason)
        self.assertTrue(all(cases[f'IOS-SMOKE-{s}'].status == Status.NOT_RUN for s, _ in ios.SMOKE_STEPS))
        self.assertEqual(cases['IOS-MAC-build'].status, Status.SKIPPED)
        self.assertEqual(exit_code(session), ExitCode.ENVIRONMENT)

    def test_ingest_partial_result_copies_evidence(self):
        session = make_session('iOS')
        folder = Path(tempfile.mkdtemp())
        result = folder / 'result.json'
        result.write_text(json.dumps({'passed': False, 'steps': ['created'], 'error': 'Saved note contents differ',
                                      'udid': '00008110-001A2B3C4D5E'}), encoding='utf-8')
        (folder / 'created.png').write_bytes(b'png')
        proc.register_sensitive('00008110-001A2B3C4D5E', 'udid')
        ios.ingest(session, result)
        cases = by_id(session)
        self.assertEqual(cases['IOS-SMOKE-created'].status, Status.PASSED)
        self.assertEqual(cases['IOS-SMOKE-edited'].failure_reason, 'Saved note contents differ')
        self.assertEqual(cases['IOS-SMOKE-search'].failure_reason, '선행 단계 실패로 미도달')
        copied = session.output / 'ios' / 'result.json'
        self.assertTrue(copied.is_file())
        self.assertTrue((session.output / 'ios' / 'created.png').is_file())
        self.assertTrue(all(str(session.output) in p for p in cases['IOS-SMOKE-created'].logs))
        self.assertNotIn('00008110-001A2B3C4D5E', copied.read_text(encoding='utf-8'))


class EndToEndTests(unittest.TestCase):
    """Whole emulator pipeline against the scripted ADB, through to the written reports."""

    def test_emulator_all_suite_writes_reports(self):
        from local_qa import reports
        session = make_session('Emulator', 'All')
        adb = FakeAdb(tests=all_tests())
        adb.events = ai_events('UNAVAILABLE')
        emulator = DummyEmulator()

        def built(*args, **kwargs):
            write_apks(session)
            return proc.Completed(['gradlew'], 0, 'BUILD SUCCESSFUL', 1)

        appium_calls = []
        with mock.patch.object(suites, 'gradle', side_effect=built), \
                mock.patch.object(suites.apk, 'verify', side_effect=fake_verify), \
                mock.patch.object(suites, 'acquire', return_value=suites.DeviceHandle(adb, emulator, {'aicore': 'absent'})):
            suites.run_device_suites(session, lambda s, h: appium_calls.append(h))
        document = reports.write_all(session.recorder, session.output)
        self.assertEqual(document['verdict'], 'PASS_WITH_SKIPS', [t['id'] for t in document['tests']
                                                                  if t['status'] in ('failed', 'not_run')])
        self.assertEqual(document['exitCode'], 0)
        self.assertTrue(emulator.stopped)
        self.assertEqual(len(appium_calls), 1)
        ids = {t['id'] for t in document['tests']}
        self.assertIn('REG-dark-NotesUiTest-appRendersCorrectBackgroundInCurrentLightOrDarkMode', ids)
        self.assertIn('REQ-E7', ids)
        self.assertIn('DEVICE-RESTORE', ids)
        self.assertEqual(len([c for c in adb.calls if c[0] == 'install']), 4)
        self.assertEqual(len([c for c in adb.calls if c[0] == 'uninstall']), 4)
        for name in ('report.json', 'report.junit.xml', 'report.html', 'REVIEW.md'):
            self.assertTrue((session.output / name).is_file(), name)


class InternalErrorTests(unittest.TestCase):
    def test_internal_error_exit_code_matches_report(self):
        repo = Path(tempfile.mkdtemp())
        (repo / 'mobile').mkdir()
        with mock.patch.object(cli, 'repo_root', return_value=repo), \
                mock.patch.object(cli.suites, 'run_unit', side_effect=KeyError('bug')):
            code = cli.main(['run', '--suite', 'Unit'])
        self.assertEqual(code, int(ExitCode.INTERNAL))
        report = next((repo / '.qa-local' / 'results').glob('*/report.json'))
        data = json.loads(report.read_text(encoding='utf-8'))
        self.assertEqual(data['exitCode'], int(ExitCode.INTERNAL))
        self.assertEqual(data['tests'][0]['failure_kind'], 'automation-internal-error')


if __name__ == '__main__':
    unittest.main()
