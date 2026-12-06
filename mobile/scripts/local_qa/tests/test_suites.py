import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from local_qa import catalog, cli, ios, proc, suites
from local_qa.adb import PRODUCTION_PACKAGE, QA_APP, UnsafePackage, parse_devices, require_mutable
from local_qa.results import ExitCode, Failure, Mode, Status, verdict
from local_qa.tests.fakes import FakeAdb, make_session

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

    def test_parse_devices(self):
        devices = parse_devices('List of devices attached\nR5CT123 device usb:1 model:SM_S918\n'
                                'emulator-5600 device\n192.168.0.5:5555 unauthorized\n\n')
        self.assertEqual([(d.serial, d.state) for d in devices],
                         [('R5CT123', 'device'), ('emulator-5600', 'device'), ('192.168.0.5:5555', 'unauthorized')])
        self.assertTrue(devices[1].is_emulator)

    def test_cleanup_restores_state_and_uninstalls_only_qa_packages(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123')
        restored = []
        suites.cleanup(session, handle(adb, emulator=False), [lambda: restored.append('night')])
        self.assertEqual(restored, ['night'])
        uninstalled = [c[1] for c in adb.calls if c[0] == 'uninstall']
        self.assertEqual(sorted(uninstalled), sorted(['com.stillnotes.app.qa', 'com.stillnotes.app.qa.test',
                                                      'com.stillnotes.app.ailab', 'com.stillnotes.app.ailab.test']))
        self.assertFalse(any(PRODUCTION_PACKAGE == part for call in adb.calls for part in call))

    def test_keep_apps(self):
        session = make_session('Device', keep_apps=True)
        adb = FakeAdb('R5CT123')
        suites.cleanup(session, handle(adb, emulator=False), [])
        self.assertFalse([c for c in adb.calls if c[0] == 'uninstall'])


class OptionTests(unittest.TestCase):
    def test_invalid_combinations(self):
        for options in [suites.Options(target='Mars'), suites.Options(suite='Everything'),
                        suites.Options(target='Host', suite='AI'),
                        suites.Options(target='Emulator', allow_model_download=True),
                        suites.Options(target='Emulator', serial='X'), suites.Options(test_timeout=0)]:
            with self.subTest(options=options), self.assertRaises(suites.UsageError):
                suites.validate(options)
        suites.validate(suites.Options(target='Device', suite='AI', allow_model_download=True))

    def test_cli_usage_errors_exit_2(self):
        self.assertEqual(cli.main(['run', '--target', 'Nowhere']), int(ExitCode.USAGE))
        with mock.patch.object(cli, 'make_context'):
            self.assertEqual(cli.main(['run', '--target', 'Host', '--suite', 'AI']), int(ExitCode.USAGE))


class InstrumentedRunTests(unittest.TestCase):
    def test_statuses_timeout_and_evidence(self):
        session = make_session()
        adb = FakeAdb(tests={catalog.UI_CLASS: {'a': 'passed', 'b': 'failed', 'c': 'skipped', 'd': 'passed'}})
        adb.timeout_on.add(f'{catalog.UI_CLASS}#d')
        cases = suites.run_class(session, handle(adb), catalog.APP_RUNNER, catalog.UI_CLASS, prefix='REG-light',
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

    def test_missing_test_apk_is_device_error(self):
        session = make_session()
        ok = session.stage('REG-STAGE', 'r', Mode.INSTRUMENTED, 'e', 'regression',
                           lambda: suites.run_class(session, handle(FakeAdb()), catalog.APP_RUNNER, catalog.UI_CLASS,
                                                    prefix='REG', suite='r', mode=Mode.INSTRUMENTED))
        self.assertFalse(ok)
        self.assertEqual(by_id(session)['REG-STAGE'].status, Status.NOT_RUN)
        self.assertEqual(by_id(session)['REG-STAGE'].failure_kind, Failure.DEVICE)

    def test_screenshot_and_lock_failures_are_artifact_errors(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests={catalog.UI_CLASS: {'a': 'passed'}})
        adb.screenshot_fails = True
        suites.run_class(session, handle(adb, False), catalog.APP_RUNNER, catalog.UI_CLASS, prefix='X', suite='s',
                         mode=Mode.INSTRUMENTED)
        self.assertTrue(any('screenshot failed' in e for e in session.recorder.artifact_errors))
        self.assertEqual(exit_code(session), ExitCode.ARTIFACT)
        locked_session = make_session('Device')
        locked = FakeAdb('R5CT123', tests={catalog.UI_CLASS: {'a': 'passed'}})
        locked.locked = True
        cases = suites.run_class(locked_session, handle(locked, False), catalog.APP_RUNNER, catalog.UI_CLASS,
                                 prefix='X', suite='s', mode=Mode.INSTRUMENTED)
        self.assertEqual(cases[0].screenshots, [])
        self.assertFalse(any(c[:2] == ('shell', 'screencap -p /data/local/tmp/ajnotes-qa-shot.png')
                             for c in locked.calls))

    def test_emulator_only_tests_skipped_on_device(self):
        session = make_session('Device')
        methods = {'storeListingScreenshotsUseOnlySyntheticSampleNotes': 'passed', 'pinFilterKeepsOnlyPinnedNotes': 'passed'}
        adb = FakeAdb('R5CT123', tests={catalog.UI_CLASS: methods, catalog.DOC_CLASS: {'backupDocumentRoundTripsUnicodeAndPinnedNotes': 'passed'}})
        suites.run_regression(session, handle(adb, False), [])
        cases = by_id(session)
        self.assertEqual(cases['REG-light-NotesUiTest-storeListingScreenshotsUseOnlySyntheticSampleNotes'].status,
                         Status.SKIPPED)
        self.assertEqual(cases['REG-dark-NotesUiTest-pinFilterKeepsOnlyPinnedNotes'].status, Status.PASSED)
        self.assertIn(('shell', 'cmd uimode night yes'), adb.calls)


AI_TESTS = {
    catalog.PROBE_CLASS: {'reportCapabilityWithoutDownloadOrInference': 'passed'},
    catalog.SIM_CLASS: {'approvalIsExplicitAndUndoRestoresTheOriginal': 'passed',
                        'numbersUrlsEmojiAndNamesMustBePreserved': 'passed'},
    catalog.GUARD_CLASS: {'invalidInputIsRejectedBeforeInference': 'passed'},
    catalog.REAL_CLASS: {'koreanProofreading': 'passed', 'koreanSummarization': 'passed'},
    catalog.SMOKE_CLASS: {'koreanProofreading': 'passed'},
}


def capability_log(status):
    return (f'12-06 10:00:00.000  1  2 I AJNotesAiQA: capability op=PROOFREAD status={status} ms=30\n'
            f'12-06 10:00:00.000  1  2 I AJNotesAiQA: capability op=SUMMARIZE status={status} ms=30\n'
            '12-06 10:00:00.000  1  2 I AJNotesAiQA: real op=PROOFREAD case=proofread-korean outcome=SUCCESS ms=812 '
            'pss_kib_before=100 pss_kib_after=120 offline=false\n')


class AiSuiteTests(unittest.TestCase):
    def test_emulator_uses_simulated_and_skips_real(self):
        session = make_session()
        adb = FakeAdb(tests=AI_TESTS)
        adb.logcat_text = capability_log('UNAVAILABLE')
        suites.run_ai(session, handle(adb), [])
        cases = by_id(session)
        self.assertEqual(cases['AI-SIM-SimulatedAiResponseQaTest-approvalIsExplicitAndUndoRestoresTheOriginal'].mode,
                         Mode.AI_SIMULATED)
        real = [c for c in cases.values() if c.mode == Mode.AI_REAL]
        self.assertTrue(real and all(c.status == Status.SKIPPED for c in real))
        self.assertIn('가상 응답', real[0].failure_reason)
        self.assertIn('capability.PROOFREAD', cases['AI-CAP-AiCapabilityProbeTest-reportCapabilityWithoutDownloadOrInference'].metrics)
        manual = [c for c in cases.values() if c.mode == Mode.MANUAL]
        self.assertTrue(manual and all(c.status == Status.SKIPPED and not c.required for c in manual))
        self.assertFalse(any('aiSmoke' in ' '.join(call) for call in adb.calls))
        self.assertEqual(verdict(session.recorder.cases, [])[0], 'PASS_WITH_SKIPS')

    def test_device_without_consent_never_downloads(self):
        session = make_session('Device')
        adb = FakeAdb('R5CT123', tests=AI_TESTS)
        adb.logcat_text = capability_log('NEEDS_MODEL')
        suites.run_ai(session, handle(adb, False), [])
        self.assertFalse(any('allowModelDownload' in ' '.join(call) for call in adb.calls))
        self.assertFalse(any('aiSmoke' in ' '.join(call) for call in adb.calls))
        reason = by_id(session)['AI-REAL-AiRealModelQaTest-koreanProofreading'].failure_reason
        self.assertIn('-AllowModelDownload', reason)

    def test_ready_device_runs_real_and_offline_and_restores_airplane_mode(self):
        session = make_session('Device', allow_model_download=True)
        adb = FakeAdb('R5CT123', tests=AI_TESTS)
        adb.logcat_text = capability_log('READY')
        restore = []
        suites.run_ai(session, handle(adb, False), restore)
        cases = by_id(session)
        real = cases['AI-REAL-AiRealModelQaTest-koreanProofreading']
        self.assertEqual((real.status, real.mode), (Status.PASSED, Mode.AI_REAL))
        self.assertEqual(real.metrics['proofread-korean.ms'], 812)
        self.assertEqual(cases['AI-REAL-OFFLINE-AiRealModelQaTest-koreanProofreading'].status, Status.PASSED)
        self.assertTrue(any('allowModelDownload true' in ' '.join(c) for c in adb.calls))
        offline_calls = [' '.join(c) for c in adb.calls if 'offline true' in ' '.join(c)]
        self.assertTrue(offline_calls and not any('allowModelDownload' in c for c in offline_calls))
        self.assertEqual(adb.airplane, '0')
        self.assertIn(('shell', 'cmd connectivity airplane-mode enable'), adb.calls)


class BuildAndDeviceStageTests(unittest.TestCase):
    def test_build_failure_marks_device_tests_not_run(self):
        session = make_session()
        with mock.patch.object(suites, 'gradle', return_value=proc.Completed(['gradlew'], 1, 'e: compile error', 1)):
            suites.run_device_suites(session, lambda s, h: None)
        cases = by_id(session)
        self.assertEqual(cases['BUILD-android-debug'].failure_kind, Failure.BUILD)
        self.assertEqual(cases['DEVICE-STAGE'].status, Status.NOT_RUN)
        self.assertEqual(exit_code(session), ExitCode.BUILD)

    def test_missing_toolchain_is_environment(self):
        session = make_session()
        with mock.patch.object(suites, 'gradle', side_effect=proc.ToolMissing('JDK missing')):
            suites.run_device_suites(session, lambda s, h: None)
        self.assertEqual(exit_code(session), ExitCode.ENVIRONMENT)

    def test_no_device_connected(self):
        session = make_session('Device', skip_build=True)
        for relative in suites.APKS.values():
            path = session.mobile / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b'apk')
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


class UnitSuiteTests(unittest.TestCase):
    def _xml(self, session, count):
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
        self.assertEqual(exit_code(session), ExitCode.PASS)

    def test_compile_error_without_xml_is_build_failure(self):
        session = make_session('Host', 'Unit')
        with mock.patch.object(suites, 'gradle', return_value=proc.Completed([], 1, 'e: error', 1)):
            suites.run_unit(session)
        self.assertEqual(by_id(session)['UNIT-gradle'].failure_kind, Failure.BUILD)


class RequirementTests(unittest.TestCase):
    def test_coverage_derivation(self):
        session = make_session()
        adb = FakeAdb(tests={catalog.SIM_CLASS: {'approvalIsExplicitAndUndoRestoresTheOriginal': 'passed',
                                                 'lateDuplicateAndStaleResponsesCannotChangeTheDraft': 'failed'}})
        suites.run_simulated_ai(session, handle(adb))
        suites.requirement_coverage(session)
        cases = by_id(session)
        self.assertEqual(cases['REQ-E9'].status, Status.FAILED)
        self.assertFalse(cases['REQ-E9'].required)


class IosTests(unittest.TestCase):
    def test_missing_pr52_tools(self):
        session = make_session('iOS')
        ios.run(session, 'udid', '26.1')
        cases = by_id(session)
        self.assertEqual(cases['IOS-TOOLS'].status, Status.NOT_RUN)
        self.assertIn('PR #52', cases['IOS-TOOLS'].failure_reason)
        self.assertTrue(all(cases[f'IOS-SMOKE-{s}'].status == Status.NOT_RUN for s, _ in ios.SMOKE_STEPS))
        self.assertEqual(cases['IOS-MAC-build'].status, Status.SKIPPED)
        self.assertEqual(exit_code(session), ExitCode.ENVIRONMENT)

    def test_ingest_partial_result(self):
        session = make_session('iOS')
        result = Path(tempfile.mkdtemp()) / 'result.json'
        result.write_text(json.dumps({'passed': False, 'steps': ['created'], 'error': 'Saved note contents differ'}),
                          encoding='utf-8')
        ios.ingest(session, result)
        cases = by_id(session)
        self.assertEqual(cases['IOS-SMOKE-created'].status, Status.PASSED)
        self.assertEqual(cases['IOS-SMOKE-edited'].failure_reason, 'Saved note contents differ')
        self.assertEqual(cases['IOS-SMOKE-search'].failure_reason, '선행 단계 실패로 미도달')


if __name__ == '__main__':
    unittest.main()


class EndToEndTests(unittest.TestCase):
    """Whole emulator pipeline against the scripted ADB, through to the written reports."""

    def test_emulator_all_suite_writes_reports(self):
        from local_qa import reports
        session = make_session('Emulator', 'All')
        tests = dict(AI_TESTS)
        tests[catalog.UI_CLASS] = {'explicitSaveSurvivesClosingAndReopeningTheActivity': 'passed',
                                   'appRendersCorrectBackgroundInCurrentLightOrDarkMode': 'passed'}
        tests[catalog.DOC_CLASS] = {'backupDocumentRoundTripsUnicodeAndPinnedNotes': 'passed'}
        adb = FakeAdb(tests=tests)
        adb.logcat_text = capability_log('UNAVAILABLE')
        emulator = DummyEmulator()

        def built(*args, **kwargs):
            for relative in suites.APKS.values():
                path = session.mobile / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b'apk')
            return proc.Completed(['gradlew'], 0, 'BUILD SUCCESSFUL', 1)

        appium_calls = []
        with mock.patch.object(suites, 'gradle', side_effect=built), \
                mock.patch.object(suites, 'acquire', return_value=suites.DeviceHandle(adb, emulator, {'aicore': 'absent'})):
            suites.run_device_suites(session, lambda s, h: appium_calls.append(h))
        document = reports.write_all(session.recorder, session.output)
        self.assertEqual(document['verdict'], 'PASS_WITH_SKIPS')
        self.assertEqual(document['exitCode'], 0)
        self.assertTrue(emulator.stopped)
        self.assertEqual(len(appium_calls), 1)
        ids = {t['id'] for t in document['tests']}
        self.assertIn('REG-dark-NotesUiTest-appRendersCorrectBackgroundInCurrentLightOrDarkMode', ids)
        self.assertIn('REQ-E7', ids)
        installs = [c[2] for c in adb.calls if c[0] == 'install']
        self.assertEqual(len(installs), 4)
        for name in ('report.json', 'report.junit.xml', 'report.html', 'REVIEW.md'):
            self.assertTrue((session.output / name).is_file(), name)
