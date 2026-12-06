# AJ Notes 로컬 자동 QA (Windows)

GitHub Actions 없이 Windows 노트북에서 Android 빌드·에뮬레이터·실기기·AI·회귀 QA를 실행하고 JSON·JUnit XML·HTML 보고서를 만듭니다. PowerShell 진입점은 얇은 래퍼이며, 실제 로직은 단위 테스트가 있는 Python 패키지 `mobile/scripts/local_qa`(표준 라이브러리만 사용, Appium 스위트만 Appium-Python-Client 필요)에 있습니다.

> 상태: 코드와 자동화 자체 단위 테스트(54개)는 작성·실행했습니다. **실제 Windows·에뮬레이터·휴대전화에서는 아직 한 번도 실행하지 않았습니다.** 아래 "실기기 연결 후 확인할 항목"을 참고하세요.

## 1. 최초 실행 (처음 한 번)

저장소 루트의 PowerShell에서 실행합니다. 스크립트 실행이 막혀 있으면 현재 창에서만 `Set-ExecutionPolicy -Scope Process Bypass`를 실행합니다.

```powershell
git switch work/ai-ondevice-qa
./mobile/scripts/setup-qa.ps1            # 점검만. 아무것도 바꾸지 않음
./mobile/scripts/setup-qa.ps1 -Install   # 없는 것만 설치
./mobile/scripts/run-qa.ps1 -SelfTest    # 자동화 자체 검사 (PowerShell 구문 + Python 54개)
./mobile/scripts/run-qa.ps1 -Suite Unit  # KMP 공통 단위 테스트 (130개 이상 실행 확인)
./mobile/scripts/run-qa.ps1 -Target Emulator
```

`-Install`이 하는 일(이미 있으면 재사용):

| 항목 | 방법 | 위치 |
|---|---|---|
| Python 3.12, JDK 17, Node.js LTS | `winget` (가능하면 사용자 범위) | 시스템 |
| Android cmdline-tools | Google 공식 zip을 내려받아 압축 해제 | `<SDK>\cmdline-tools\latest` |
| platform-tools(ADB), emulator, build-tools 36.0.0, API 35 Google APIs 이미지 | `sdkmanager` (라이선스는 직접 동의. `-AcceptAndroidLicenses`로 자동 동의 가능) | 기존 SDK 또는 `%LOCALAPPDATA%\Android\Sdk` |
| Python 가상환경 + Appium-Python-Client 6.7.0 | `venv`, `pip` | `.qa-local\venv` |
| Appium 4.0.2 + UiAutomator2 드라이버 | `npm --prefix`, `appium driver install` (전역 설치 없음) | `.qa-local\appium`, `.qa-local\appium-home` |
| `mobile\local.properties`의 `sdk.dir` | 파일이 없을 때만 작성 (Git 제외 파일) | |

Android 플랫폼 37/37.1은 Gradle이 첫 빌드 때 받습니다. Gradle 자체는 저장소의 wrapper를 사용합니다.

**관리자 권한이 필요해 자동으로 하지 않는 것:** BIOS의 가상화(VT-x/AMD-V) 활성화, Windows 기능 "Windows 하이퍼바이저 플랫폼", USB 드라이버(제조사 ADB 드라이버, iPhone은 Apple Mobile Device). `setup-qa.ps1`이 `emulator -accel-check` 결과와 함께 안내합니다.

## 2. 명령

| 명령 | 내용 |
|---|---|
| `setup-qa.ps1` | 환경 점검 (JDK, SDK, cmdline-tools, Gradle wrapper, ADB, Emulator, 시스템 이미지, QA AVD, 가상화, Appium, UiAutomator2, Python 클라이언트) |
| `setup-qa.ps1 -Install` | 누락 도구 설치 |
| `run-qa.ps1 -Target Emulator` | 빌드 → QA AVD 생성(없을 때만)·부팅 → 설치 → 회귀(라이트·다크) → AI(가상 응답) → Appium → 정리 |
| `run-qa.ps1 -Target Device` | 연결된 Android 휴대전화에서 같은 흐름. AI는 실제 지원 여부에 따라 실제 추론 포함 |
| `run-qa.ps1 -Target Device -Suite AI` | 실기기 AI QA만 |
| `run-qa.ps1 -Suite Unit` | `:shared:testAndroidHostTest :androidApp:testDebugUnitTest` (기기 불필요) |
| `run-qa.ps1 -Suite Regression` | 회귀 테스트 (기본 대상 Emulator, `-Target Device` 가능) |
| `run-qa.ps1 -Suite Appium` | Appium 외부 UI 흐름만 |
| `run-qa.ps1 -Target iOS -Udid <UDID> -IosVersion 26.1` | PR #52 도구가 있을 때 iPhone Smoke 결과를 보고서로 변환 |
| `run-qa.ps1 -SelfTest` / `setup-qa.ps1 -SelfTest` | 자동화 자체 검사 |

주요 옵션: `-Serial`(기기 여러 대), `-Connect host:port`(무선 ADB), `-Pair host:port`(무선 페어링, 코드는 환경 변수), `-AllowModelDownload`(모델 다운로드 명시 동의), `-Headless`, `-KeepEmulator`, `-KeepApps`, `-SkipBuild`(기존 APK 재사용, 결과에 "재빌드 안 함" 기록), `-SkipAppium`, `-Strict`(건너뜀도 미완료로 처리), `-BuildTimeoutSec`, `-TestTimeoutSec`, `-BootTimeoutSec`.

무선 ADB 예시(Android 11+ 개발자 옵션 → 무선 디버깅):

```powershell
$env:QA_ADB_PAIRING_CODE = Read-Host '페어링 코드'
./mobile/scripts/run-qa.ps1 -Target Device -Pair 192.168.0.12:37123 -Connect 192.168.0.12:41567
Remove-Item Env:QA_ADB_PAIRING_CODE
```

### 환경 변수

| 변수 | 용도 |
|---|---|
| `JAVA_HOME` | JDK 17+ 위치 (없으면 PATH의 `java`) |
| `ANDROID_HOME` / `ANDROID_SDK_ROOT` | SDK 위치 (없으면 `local.properties` → `%LOCALAPPDATA%\Android\Sdk`) |
| `QA_ADB_PAIRING_CODE` | 무선 페어링 코드. 명령 기록·로그에 남기지 않기 위해 인자 대신 사용 |
| `QA_BUILD_TIMEOUT` / `QA_TEST_TIMEOUT` / `QA_BOOT_TIMEOUT` | 기본 3600 / 900(테스트 1개) / 600초 |

### 종료 코드

| 코드 | 의미 |
|---|---|
| 0 | 통과. 설계상 건너뜀(예: 에뮬레이터의 실제 AI)은 허용되며 `PASS_WITH_SKIPS`로 표시 |
| 1 | 테스트 실패 |
| 2 | 잘못된 인자 조합 |
| 3 | 환경 미설치 (JDK, SDK, adb, Appium 등) |
| 4 | 기기 미연결·미승인·여러 대 |
| 5 | 빌드 실패 |
| 6 | 시간 초과 |
| 7 | 미완료: 실패는 없지만 필요한 테스트가 실행되지 않음(`-Strict`면 건너뜀 포함). 실행된 테스트가 0개여도 7 |
| 8 | 테스트는 통과했지만 스크린샷·Logcat 수집 실패 |
| 9 | 자동화 내부 오류 |

여러 문제가 겹치면 원인 순서(인자 → 환경 → 기기 → 빌드 → 시간 초과 → 테스트 → 산출물)로 가장 앞의 코드를 반환합니다.

## 3. 안전 장치

- **정식 앱과 테스트 앱 분리:** `-PstillnoteQaBuild=true`로 빌드한 Debug 앱은 `com.stillnotes.app.qa`(테스트 APK `…qa.test`)로 설치되어 실제 `com.stillnotes.app`와 저장 공간이 다릅니다. AI Lab은 `com.stillnotes.app.ailab`입니다. ADB 래퍼는 이 4개 패키지 외의 설치·제거·계측 실행을 코드에서 거부하며 단위 테스트로 검증합니다. 정식 앱은 설치 여부만 확인합니다.
- **기존 AVD 보존:** 전용 AVD `AJNotes_QA_API35`가 없을 때만 만들고(`--force` 미사용), 다른 AVD는 건드리지 않습니다. 5554가 아닌 빈 포트에서 실행하며 직접 시작한 에뮬레이터만 종료합니다.
- **기기 상태 복원:** 다크 모드와 비행기 모드는 원래 값으로 되돌립니다. IME·오류 대화상자 설정 변경은 전용 에뮬레이터에서만 합니다.
- **개인정보:** Logcat은 `AJNotes*`·`TestRunner` 태그와 QA 패키지의 크래시 블록만 남깁니다. 기기 시리얼은 해시로 기록합니다. 스크린샷 전 QA 앱을 앞으로 가져오고, 잠금 화면이면 촬영하지 않습니다. 실기기에서는 공유 사진 폴더에 저장하는 Play 캡처 테스트를 실행하지 않습니다. 결과물은 Git 제외 폴더 `.qa-local/`에만 저장합니다.
- **모델 다운로드:** `-AllowModelDownload`를 줄 때만 테스트 인자 `allowModelDownload=true`를 전달합니다. 오프라인 검증에는 절대 전달하지 않습니다.

## 4. AI QA 구성

| 구분 | 테스트 | 모드 |
|---|---|---|
| 지원 여부 | `AiCapabilityProbeTest` (상태 확인만, 다운로드·추론 없음), AICore 버전 | `probe` |
| 가상 응답 | `SimulatedAiResponseQaTest`: 한국어 교정 수락, 숫자·URL·이모지·이름 보존, 요약 사실 검사, 빈/과대/답변형 응답 거부, 명시적 승인·실행 취소·저장 전 디스크 불변, 늦은·중복·이전 응답 무시, 미지원 기기 NotReady | `ai-simulated` |
| 입력 가드 | 기존 `AndroidLocalNoteAiTest` | `instrumented` |
| 실제 추론 | `AiRealModelQaTest`(지연 시간·PSS 측정) + 기존 `AndroidLocalNoteAiSmokeTest`, 모델 READY일 때만 | `ai-real` |
| 오프라인 | 실제 추론을 비행기 모드에서 다시 실행 | `ai-real` |
| 사람 확인 | A2, A5, A8, A10, A12 | `manual` (항상 건너뜀으로 표시) |

에뮬레이터에는 AICore가 없으므로 실제 추론 항목은 사유와 함께 `skipped`로 기록됩니다. `ai-simulated` 결과는 앱 쪽 안전 장치 검증일 뿐 모델 품질과 무관하며, 보고서는 두 모드를 별도로 집계합니다.

## 5. 보고서

`.qa-local/results/<runId>-<Target>-<Suite>/`

| 파일 | 내용 |
|---|---|
| `report.json` | 원본 데이터. 테스트별 `id`, `suite`, `mode`, `expected`, `actual`, `status`(passed/failed/not_run/skipped), `failure_reason`, `failure_kind`, `duration_s`, `screenshots`, `logs`, `metrics`; 실행 단위 `commit.sha/dirty/branch`, `environment`(호스트·기기·AICore·AI 지원 상태), `verdict`, `exitCode`, `counts`, `countsByMode`, 산출물 SHA-256 |
| `report.junit.xml` | not_run은 `error`, skipped는 `skipped`로 표기 |
| `report.html` | 사람이 보는 표 |
| `REVIEW.md` | ChatGPT 등 독립 검토자용 사실 요약: 통과가 아닌 항목, AI 모드별 결과, 산출물 해시와 검토 체크리스트 |
| `logs/`, `screenshots/` | 테스트별 계측 원문, 필터링한 Logcat, 스크린샷, Gradle/에뮬레이터/Appium 로그 |

검토 요청 시 결과 폴더를 압축해 `REVIEW.md`와 `report.json`을 함께 전달하면 됩니다.

## 6. iOS

Windows에서는 Xcode·iOS Simulator를 실행하지 않습니다. iPhone 실기기 검증은 PR #52(`feat/windows-ios-debug`)의 `ios-device-test.ps1`(서명된 Debug IPA 설치, RemoteXPC 터널, Appium XCUITest Smoke)을 그대로 사용합니다. 이 브랜치에는 PR #52가 아직 병합되지 않아 `-Target iOS`는 현재 `IOS-TOOLS: not_run`으로 끝납니다. 병합 후에는 Tunnel·Server 창을 띄운 상태에서 `run-qa.ps1 -Target iOS -Udid … -IosVersion …`이 Smoke를 실행하고 `result.json`을 보고서로 변환합니다.

- iPhone 13 mini는 Apple Intelligence 대상이 아니므로 AI는 `unavailable`이 정상이며, 앱 기능이 모두 동작하는지 사람이 확인합니다(I3).
- Siri·App Intents(I7–I9), 다크 모드(I11)는 `manual` 항목입니다.
- iOS 빌드와 Simulator 검증은 최종 단계에서 macOS(`ios-ci.yml`, 별도 승인)로 분리합니다.

## 7. GitHub Actions와 Push

현재 워크플로 중 non-main 브랜치 push로 실행되는 것은 없습니다. 열린 PR이 있는 브랜치에 push하면 `mobile/**` 변경으로 `mobile-ci.yml`, `mobile/scripts/**` 변경으로 `python-automation-ci.yml`이 실행됩니다. 이번 변경은 두 조건에 모두 해당하므로 **승인 전에는 PR을 열거나 PR 브랜치에 push하지 마세요.**
