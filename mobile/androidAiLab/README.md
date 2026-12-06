# AJ Notes AI Lab — internal QA only

The module is excluded from normal builds unless explicitly enabled. Application ID: `com.stillnotes.app.ailab`; release variants are disabled. No production note storage or account access, no cloud inference and no external paid AI API.

## Build and install

From `mobile`, using an existing local Android SDK and Gradle cache:

```sh
./gradlew -PenableAiLab=true :androidAiLab:assembleDebug :androidAiLab:assembleDebugAndroidTest
adb install -r androidAiLab/build/outputs/apk/debug/androidAiLab-debug.apk
adb install -r androidAiLab/build/outputs/apk/androidTest/debug/androidAiLab-debug-androidTest.apk
```

On Windows, use `gradlew.bat` instead of `./gradlew`. Do not start a paid GitHub Actions run; confirm the repository's billing settings first.

## Manual QA

1. Install beside the normal AJ Notes app. Verify the two application IDs differ.
2. On a supported Android device, launch AI Lab. Adult internal testers only; accept the experiment notice.
3. Check Korean proofreading and summarization separately. Only if the feature reports NEEDS_MODEL, explicitly choose model preparation over Wi-Fi.
4. When READY, execute each operation and compare the synthetic original and suggestion. Results are not persisted or automatically applied.
5. After both models are available, enable airplane mode, reopen AI Lab and repeat the checks. Record capability, inference success, factual errors and manual quality separately. Do not use real personal notes.
6. On an unsupported device, verify the app remains usable, shows UNAVAILABLE and never starts inference or downloads.

## Optional instrumented smoke tests

Without explicit opt-in, the real-model smoke checks skip. Standard guard tests do not invoke inference.

```sh
adb shell am instrument -w -e class com.stillnotes.app.ailab.AndroidLocalNoteAiSmokeTest -e aiSmoke true com.stillnotes.app.ailab.test/androidx.test.runner.AndroidJUnitRunner
```

Only after the tester explicitly permits model downloads may the command include `-e allowModelDownload true`. Run the offline check without that option.

Smoke success requires a ready model and a nonblank response for each operation. It does not establish Korean semantic quality. Full 78-case QA, editor integration, build verification and store policy review are separate release gates. No production release is authorized by this experiment.

## Local QA tests

`mobile/scripts/run-qa.ps1` (see `mobile/LOCAL_QA_WINDOWS.md`) also runs:

- `AiCapabilityProbeTest`: status checks only, never downloads or infers.
- `SimulatedAiResponseQaTest`: scripted (fake) responses through the shared validator, approval/undo and async/duplicate handling. Emulator-safe; says nothing about real model quality.
- `AiRealModelQaTest`: opt-in (`aiSmoke=true`) real inference with latency and PSS logs (`AJNotesAiQA`), and an airplane-mode rerun. Download only with `allowModelDownload=true`.

## Status

Source only until Gradle compilation and device tests have actually completed. The two built-in Korean samples are smoke fixtures, not the full QA corpus.
