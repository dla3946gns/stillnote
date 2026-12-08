# AJ Notes 로컬 자동 QA (Windows)

GitHub Actions 없이 Windows 노트북에서 Android 빌드·에뮬레이터·실기기·AI·회귀 QA를 실행하고 JSON·JUnit XML·HTML 보고서를 만듭니다. PowerShell 진입점은 얇은 래퍼이며, 실제 로직은 단위 테스트가 있는 Python 패키지 `mobile/scripts/local_qa`(표준 라이브러리만 사용, Appium 스위트만 Appium-Python-Client 필요)에 있습니다.

> 상태: 코드와 자동화 자체 단위 테스트(162개)는 작성·실행했습니다. **실제 Windows·에뮬레이터·휴대전화에서는 아직 한 번도 실행하지 않았습니다.** 아래 "실기기 연결 후 확인할 항목"을 참고하세요.

## 1. 최초 실행 (처음 한 번)

저장소 루트의 PowerShell에서 실행합니다. 스크립트 실행이 막혀 있으면 현재 창에서만 `Set-ExecutionPolicy -Scope Process Bypass`를 실행합니다.

```powershell
git switch work/ai-ondevice-qa
./mobile/scripts/setup-qa.ps1            # 점검만. 아무것도 바꾸지 않음
./mobile/scripts/setup-qa.ps1 -Install   # 없는 것만 설치
./mobile/scripts/run-qa.ps1 -SelfTest    # 자동화 자체 검사 (PowerShell 구문 + Python 162개)
./mobile/scripts/run-qa.ps1 -Suite Unit  # KMP 공통 단위 테스트 (130개 이상 + commonTest 소스의 테스트 ID가 모두 실행됐는지 확인)
./mobile/scripts/run-qa.ps1 -Target Emulator
```

`-Install`이 하는 일(이미 있으면 재사용):

| 항목 | 방법 | 위치 |
|---|---|---|
| Python 3.12, JDK 17, Node.js LTS | `winget` (가능하면 사용자 범위) | 시스템 |
| Android cmdline-tools | Google 공식 zip을 내려받아 압축 해제 | `<SDK>\cmdline-tools\latest` |
| platform-tools(ADB), emulator, build-tools 36.0.0, API 35 Google APIs 이미지 | `sdkmanager` (라이선스는 직접 동의. `-AcceptAndroidLicenses`로 자동 동의 가능) | 기존 SDK 또는 `%LOCALAPPDATA%\Android\Sdk` |
| Python 가상환경 + Appium-Python-Client 6.7.0 | `venv`, `pip` | `.qa-local\venv` |
| Appium 4.0.2 + UiAutomator2 드라이버 | `npm --prefix`, `appium driver install uiautomator2@10.4.3` (전역 설치 없음). 버전은 `local_qa/appium/versions.json`에 고정(드라이버 10.4.3은 Appium `^4.0.0-beta.8`을 요구해 4.0.2와 호환). 이미 다른 버전이 설치돼 있으면 설치를 멈추고 안내 | `.qa-local\appium`, `.qa-local\appium-home` |
| `mobile\local.properties`의 `sdk.dir` | 파일이 없을 때만 작성 (Git 제외 파일) | |

Android 플랫폼 37/37.1은 Gradle이 첫 빌드 때 받습니다. Gradle 자체는 저장소의 wrapper를 사용합니다.

**관리자 권한이 필요해 자동으로 하지 않는 것:** BIOS의 가상화(VT-x/AMD-V) 활성화, Windows 기능 "Windows 하이퍼바이저 플랫폼", USB 드라이버(제조사 ADB 드라이버, iPhone은 Apple Mobile Device). `setup-qa.ps1`이 `emulator -accel-check` 결과와 함께 안내합니다.

## 2. 명령

| 명령 | 내용 |
|---|---|
| `setup-qa.ps1` | 환경 점검 (JDK, SDK, cmdline-tools, Gradle wrapper, ADB, Emulator, 시스템 이미지, QA AVD, 가상화, Appium, UiAutomator2, Python 클라이언트) |
| `setup-qa.ps1 -Install` | 누락 도구 설치 |
| `run-qa.ps1 -Target Emulator` | 빌드 → QA AVD 생성(없을 때만)·부팅 → 설치 → 회귀(라이트·다크) → AI(가상 응답) → Appium → 정리. **KMP 단위 테스트는 포함하지 않음**(`-Suite Unit`으로 따로 실행) |
| `run-qa.ps1 -Target Device` | 연결된 Android 휴대전화에서 같은 흐름(단위 테스트 미포함). 실제 모델 추론이 한 건도 검증되지 않으면 `AI-REAL-COVERAGE`가 미실행이 되어 종료 코드 7 |
| `run-qa.ps1 -Target Device -Suite AI` | 실기기 AI QA만 |
| `run-qa.ps1 -Suite Unit` | `:shared:testAndroidHostTest :androidApp:testDebugUnitTest` (기기 불필요) |
| `run-qa.ps1 -Suite Regression` | 회귀 테스트 (기본 대상 Emulator, `-Target Device` 가능) |
| `run-qa.ps1 -Suite Appium` | Appium 외부 UI 흐름만 |
| `run-qa.ps1 -Target iOS -Udid <UDID> -IosVersion 26.1` | PR #52 도구가 있을 때 iPhone Smoke 결과를 보고서로 변환 |
| `run-qa.ps1 -SelfTest` / `setup-qa.ps1 -SelfTest` | 자동화 자체 검사 |

주요 옵션: `-Serial`(기기 여러 대), `-Connect host:port`(무선 ADB), `-Pair host:port`(무선 페어링, 코드는 환경 변수), `-AllowModelDownload`(모델 다운로드 명시 동의), `-AllowQaAppReplace`(실기기에 이미 설치된 QA 앱의 데이터를 지워도 됨), `-AllowDeviceScreenshots`(실기기 스크린샷 수집 동의, 기본은 수집 안 함 (실기기 page source는 항상 저장하지 않음)), `-Headless`, `-KeepEmulator`, `-KeepApps`, `-SkipBuild`(현재 커밋·깨끗한 작업 트리에서 run-qa.ps1이 빌드한 APK이고 SHA-256이 같을 때만 재사용), `-SkipAppium`, `-Strict`(건너뜀도 미완료로 처리), `-BuildTimeoutSec`, `-TestTimeoutSec`, `-BootTimeoutSec`.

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
| 7 | 미완료: 실패는 없지만 필요한 테스트가 실행되지 않음(`-Strict`면 건너뜀 포함). 빌드·환경 확인(probe)만 통과하고 제품 테스트가 하나도 통과하지 않은 경우도 7 |
| 8 | 테스트는 통과했지만 스크린샷·Logcat 수집 실패 |
| 9 | 자동화 내부 오류 (report.json의 exitCode도 9) |

여러 문제가 겹치면 원인 순서(인자 → 환경 → 기기 → 빌드 → 시간 초과 → 테스트 → 산출물)로 가장 앞의 코드를 반환합니다.

## 3. 안전 장치

- **정식 앱과 테스트 앱 분리:** `-PstillnoteQaBuild=true`로 빌드한 Debug 앱은 `com.stillnotes.app.qa`(테스트 APK `…qa.test`)로 설치되어 실제 `com.stillnotes.app`와 저장 공간이 다릅니다. AI Lab은 `com.stillnotes.app.ailab`입니다.
  - 설치 직전 매번(`-SkipBuild` 포함) `aapt2`로 APK의 실제 패키지 이름과 테스트 APK의 instrumentation `targetPackage`를 확인합니다. 다르면 설치하지 않습니다.
  - 설치 후 기기의 `pm list instrumentation`으로 러너가 QA 패키지를 대상으로 하는지 다시 확인하며, 정식 앱을 대상으로 하는 러너는 실행을 거부합니다.
  - `NotesUiTest`도 실기기에서 대상 패키지가 `com.stillnotes.app`이면 메모 파일을 지우기 전에 중단합니다(에뮬레이터 CI는 기존대로 동작).
  - ADB 래퍼는 QA 패키지 4개 외의 설치·제거·계측 실행을 코드에서 거부합니다.
- **기존 설치 보존:** 실기기에 QA 앱이 이미 있으면 데이터 보호를 위해 중단합니다(`-AllowQaAppReplace`로 허용). 이번 실행 전에 있던 QA·AI Lab 앱은 끝나고 제거하지 않으며, 이번 실행이 설치한 것만 제거합니다.
- **전용 AVD:** QA AVD는 `.qa-local/avd`(`ANDROID_AVD_HOME`)에만 만들고 소유 표식 파일을 남깁니다. 표식이 없거나, 다른 경로를 가리키거나, AVD 폴더·home이 심볼릭 링크/junction이면 사용하지 않습니다. 실행 중에는 잠금 파일(`.qa-lock`)로 동시 실행을 막고, 같은 AVD가 이미 실행 중이면 시작하지 않습니다. 사용자의 `~/.android/avd`는 목록에도 나타나지 않습니다. 5554가 아닌 빈 포트에서 실행하며 직접 시작한 에뮬레이터만 종료합니다.
- **기기 상태 복원:** 원래 값을 읽지 못한 설정은 바꾸지 않습니다(다크 모드를 모르면 현재 테마로 한 번만 실행하고 `REG-THEME`을 미실행 처리, 네트워크 상태를 하나라도 모르면 오프라인 검증을 하지 않음). 바꾼 설정은 항목별로 따로 되돌리고 실제로 돌아왔는지 다시 읽어 확인합니다. 결과는 `DEVICE-RESTORE` 항목으로 보고하며, 복원 실패는 실패로 처리합니다. IME·오류 대화상자 설정 변경은 전용 에뮬레이터에서만 허용합니다.
- **개인정보:**
  - Logcat·`dumpsys` 원문은 `adb.log`에 남기지 않습니다. 테스트별 Logcat 파일에는 `AJNotes*`·`TestRunner` 태그와 QA 패키지의 크래시 블록만 남깁니다.
  - 기기 시리얼·무선 ADB 주소·UDID·페어링 코드·IPv4·사용자 홈 경로는 모든 로그와 보고서에서 가립니다. 에뮬레이터·Appium·Gradle 로그도 보고서 작성 전에 일괄 처리합니다.
  - 실기기에서는 스크린샷과 앱 내부 캡처를 기본으로 수집하지 않습니다. `-AllowDeviceScreenshots`를 준 경우에도 잠금 상태가 명확히 해제되어 있고 QA 앱이 맨 앞에 있는 경우에만 수집하며 캡처 후 다시 확인합니다. 상태가 바뀌면 캡처를 폐기합니다. 실기기 Appium page source는 동의 여부와 관계없이 저장하지 않습니다. 전용 에뮬레이터에서는 기존 증빙을 수집합니다.
  - 에뮬레이터·Appium의 백그라운드 출력은 파이프로 받아 한 줄씩 가린 뒤에만 파일에 씁니다. 강제 종료돼도 원문이 남지 않습니다. 콘솔 요약도 같은 방식으로 가립니다(IPv4·IPv6·MAC 포함).
  - 기기 내 임시 스크린샷 파일명은 실행 ID와 테스트 ID로 구분합니다.
  - 실기기에서는 `sharedMediaCapture=false`를 넘겨 공유 사진 폴더에 아무것도 쓰지 않으며, 사진 폴더를 지우지도 않습니다. Play 캡처 테스트는 에뮬레이터 전용입니다.
  - 결과물은 Git 제외 폴더 `.qa-local/`에만 저장합니다.
- **모델 다운로드:** `-AllowModelDownload`를 줄 때만 `allowModelDownload=true`를 전달합니다. 오프라인 검증에는 Python과 Kotlin 양쪽에서 함께 쓰는 것을 막습니다.

## 4. AI QA 구성

| 구분 | 테스트 | 모드 |
|---|---|---|
| 지원 여부 | `AiCapabilityProbeTest` (상태 확인만, 다운로드·추론 없음), AICore 버전 | `probe` |
| 가상 응답 | `SimulatedAiResponseQaTest`: 한국어 교정 수락, 숫자·URL·이모지·이름 보존, 요약 사실 검사, 빈/과대/답변형 응답 거부, 명시적 승인·실행 취소·저장 전 디스크 불변, 늦은·중복·이전 응답 무시, 미지원 기기 NotReady | `ai-simulated` |
| 입력 가드 | 기존 `AndroidLocalNoteAiTest` | `instrumented` |
| 실제 추론 | `AiRealModelQaTest`(지연 시간·PSS 측정) + 기존 `AndroidLocalNoteAiSmokeTest`, 모델 READY일 때만. 추론 완료(inference)·검증기 수락/거부(validation)·품질(quality=UNVERIFIED)을 따로 기록 | `ai-real` |
| 오프라인 | 원래 상태 3가지를 모두 읽은 경우에만 비행기 모드 켜기·Wi-Fi·모바일 데이터 끄기 → 설정값 재확인, 기본 경로(`ip route get`) 없음, IP·DNS ping 실패를 모두 확인한 뒤 실제 추론 재실행. 확인 실패는 오프라인으로 보지 않음. USB 연결만 | `ai-real` |
| 사람 확인 | 응답 품질(AI-QUALITY), A2, A5, A8, A10, A12 | `manual` (항상 건너뜀으로 표시) |

모든 AI 로그 줄에는 `mode=<probe|ai-simulated|ai-real> run=<runId> test=<testId>`가 붙고, 측정값은 실행·테스트·모드가 모두 같은 줄만 연결합니다. 실제 모델 테스트가 통과했어도 해당 로그가 없으면 미실행(종료 코드 7)으로 처리합니다. 에뮬레이터에는 AICore가 없으므로 실제 추론 항목은 사유와 함께 `skipped`로 기록됩니다. `ai-simulated` 결과는 앱 쪽 안전 장치 검증일 뿐 모델 품질과 무관하며, 보고서는 두 모드를 별도로 집계합니다.

## 5. 보고서

`.qa-local/results/<runId>-<Target>-<Suite>/`

| 파일 | 내용 |
|---|---|
| `report.json` | 원본 데이터. 테스트별 `id`, `suite`, `mode`, `expected`, `actual`, `status`(passed/failed/not_run/skipped), `failure_reason`, `failure_kind`, `duration_s`, `screenshots`, `logs`, `metrics`; 실행 단위 `commit.sha/dirty/branch`, `environment`(호스트·기기·AICore·AI 지원 상태·`git describe`·변경 파일 수·APK SHA-256), `verdict`, `exitCode`, `counts`, `countsByMode`, 산출물 SHA-256 |
| `report.junit.xml` | not_run은 `error`, skipped는 `skipped`로 표기 |
| `report.html` | 사람이 보는 표 |
| `REVIEW.md` | ChatGPT 등 독립 검토자용 사실 요약: 통과가 아닌 항목, AI 모드별 결과, 산출물 해시와 검토 체크리스트 |
| `logs/`, `screenshots/`, `ios/` | 테스트별 계측 원문, 필터링한 Logcat, 스크린샷, Gradle/에뮬레이터/Appium 로그, 복사된 iOS 증빙 |

검토 요청 시 결과 폴더를 압축해 `REVIEW.md`와 `report.json`을 함께 전달하면 됩니다.

## 6. iOS

Windows에서는 Xcode·iOS Simulator를 실행하지 않습니다. iPhone Smoke는 명령 종료 코드 0과 `result.json`의 `passed=true`가 모두 맞아야 통과합니다. iPhone 실기기 검증은 PR #52(`feat/windows-ios-debug`)의 `ios-device-test.ps1`(서명된 Debug IPA 설치, RemoteXPC 터널, Appium XCUITest Smoke)을 그대로 사용합니다. 이 브랜치에는 PR #52가 아직 병합되지 않아 `-Target iOS`는 현재 `IOS-TOOLS: not_run`으로 끝납니다. 병합 후에는 Tunnel·Server 창을 띄운 상태에서 `run-qa.ps1 -Target iOS -Udid … -IosVersion …`이 Smoke를 실행하고 `result.json`을 보고서로 변환합니다.

- iPhone 13 mini는 Apple Intelligence 대상이 아니므로 AI는 `unavailable`이 정상이며, 앱 기능이 모두 동작하는지 사람이 확인합니다(I3).
- Siri·App Intents(I7–I9), 다크 모드(I11)는 `manual` 항목입니다.
- iOS 빌드와 Simulator 검증은 최종 단계에서 macOS(`ios-ci.yml`, 별도 승인)로 분리합니다.

## 7. GitHub Actions와 Push

현재 워크플로 중 non-main 브랜치 push로 실행되는 것은 없습니다. 열린 PR이 있는 브랜치에 push하면 `mobile/**` 변경으로 `mobile-ci.yml`, `mobile/scripts/**` 변경으로 `python-automation-ci.yml`이 실행됩니다. 이번 변경은 두 조건에 모두 해당하므로 **승인 전에는 PR을 열거나 PR 브랜치에 push하지 마세요.**

## 3차 독립 리뷰 후 보강 (44a701f 이후)

- 실기기 로그는 QA 패키지 UID와 구조화된 실행·테스트·PID·모드 일치 조건으로 제한합니다. UID 필터 미지원이나 상태 확인 실패 시 로그를 수집하지 않습니다. 실기기 전체 크래시/다른 앱 로그는 저장하지 않습니다.
- 실기기 내부 PNG 저장도 캡처 동의가 있어야 수행합니다. 메모리 내 배경색 검사는 유지합니다.
- 실제 AI 결과에는 요청별 추론 완료, 검증 상태, 요청 ID, 시간·PSS 증빙이 필요합니다. Smoke에도 동일한 검증을 적용합니다.
- 오프라인 판정은 IPv4·IPv6 경로와 명령 실행 오류를 구분합니다. 확인 불가 시 성공이 아닙니다. Android 제조사별 네트워크 상태 및 VPN 동작은 실기기에서 확인해야 합니다.
- Appium 실행 파일과 드라이버 버전은 설치·실행 시 검사하며 불일치 시 실행하지 않습니다.
- AVD 생성 전부터 잠금을 사용합니다. 강제 종료로 잠금 파일이 남으면 기록된 PID와 ADB의 실행 중인 AVD를 확인하고, 해당 실행과 에뮬레이터가 모두 종료되었음을 직접 확인한 경우에만 잠금 파일을 제거하십시오. 다른 AVD는 종료하지 마십시오.
- 보고서 해시 생성 전 종료된 로그 스레드를 기다리고, 유지 중인 프로세스의 로그는 스냅샷을 고정합니다.
- 44a701f의 162개 테스트 통과는 작성자 검증 결과입니다. 이후 추가한 회귀 테스트의 전체 실행, Ruff, Windows PowerShell, Gradle 및 Kotlin 컴파일, 에뮬레이터·실기기는 아직 확인되지 않았습니다.

## 작업 재개 후 추가 보호

- 화면 잠금 확인 실패 또는 불명확한 현재 포커스는 캡처 금지 상태로 판단합니다. 전체 화면 캡처는 명시적 동의가 있더라도 OS 오버레이 전환을 완전히 배제할 수 없습니다.
- 실기기 Appium 서버의 원문 출력, page source, instrumentation 실패 원문은 보존하지 않습니다. 대신 구조화된 성공/실패 상태와 개인정보 없는 오류를 기록합니다.
- 테스트 목록 조회도 정상 종료 코드와 instrumentation 완료 표시를 모두 요구합니다. 불완전하거나 형식이 잘못된 결과는 성공으로 간주하지 않습니다.
- 최신 추가 회귀 테스트의 실제 실행 결과는 검증 보고서를 참고하십시오.


### 실기기 캡처·테스트 발견 추가 보호

- 동의한 실기기의 전체 화면 ADB 캡처는 `exec-out screencap -p`의 바이너리 stdout을 메모리에서만 수집합니다. 잠금·QA 전면 패키지를 다시 확인하기 전에는 기기 임시 PNG나 호스트 파일을 만들지 않습니다. 에러 출력은 보관하지 않습니다. 사전/사후 확인만으로 화면이 중간에 바뀌었다 돌아오는 경우나 시스템 오버레이를 완전히 배제할 수 없으므로, 개인 화면 캡처 위험이 있으면 동의 옵션을 사용하지 않습니다.
- 테스트 발견은 정상 최종 코드, 시작/종료 이벤트, 중복 여부, 결과 클래스, (제공된 경우) 총 테스트 수를 모두 확인합니다. 일반 실행에서 assumption 후 OK가 와도 기존 실패/skip 상태를 낮추지 않습니다.
- 이 변경의 Windows·실기기 검증은 아직 실행하지 않았습니다.

- 단일 계측 테스트 실행은 요청한 클래스/메서드 결과가 정확히 하나이며 실행 이벤트·광고된 테스트 수(있는 경우)가 일치해야 성공/skip으로 판정합니다. 다른 결과가 섞이거나 중복 실행되면 실패합니다. 정상적인 assumption 후 OK는 skip을 유지합니다.
