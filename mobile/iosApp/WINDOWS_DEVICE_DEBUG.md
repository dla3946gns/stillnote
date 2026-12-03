# Windows에서 AJ Notes iPhone Debug 테스트

GitHub Actions의 macOS 러너가 Debug 앱과 WebDriverAgent를 빌드하고 개발용 인증서로 서명합니다. Windows의 Appium이 USB로 연결된 iPhone을 조작합니다. 최초 실기기 호환성은 아래 설치와 Smoke 실행으로 확인합니다.

## 구성과 지원 범위

| 항목 | 구성 |
| --- | --- |
| 테스트 앱 | `com.stillnotes.app.debug`, 표시 이름 `AJ Notes Debug` |
| WDA | `com.stillnotes.wda.xctrunner` |
| 기기 | Developer Mode가 켜진 iOS 18 이상 iPhone |
| Windows | Python 3.12, Node.js 24.15 이상 24.x, npm 10 이상, GitHub CLI |
| 기기 드라이버 | Apple Mobile Device 드라이버와 서비스. Appium 문서가 안내하는 Apple 배포 iTunes 설치 패키지로 설치 가능 |
| 자동화 | Appium 4.0.2, XCUITest Driver 13.8.5, WDA 17.2.0 |
| Python | pymobiledevice3 11.69.0, Appium-Python-Client 6.7.0, cryptography 51.0.0 |
| CI | `ios-debug-device.yml`, `ios-wda.yml`, `ios-device-tools.yml` |
| 로컬 결과 | 저장소의 `.ios-device/` 아래 로그, 스크린샷, JSON 결과 |

테스트 앱은 독립된 앱 저장 공간을 사용합니다. Smoke는 고유 이름의 합성 메모로 작성, 재열기, 수정, 앱 재실행 후 복원, 검색, 삭제를 검증합니다. 실패하면 합성 메모가 남을 수 있으며 실패 화면과 접근성 트리가 저장됩니다. 해당 파일에는 테스트 앱 화면 내용이 포함되므로 Git에서 제외합니다.

현재 구현한 진단 범위는 UI 자동화, 스크린샷과 syslog입니다. CPU·메모리 측정, LLDB 중단점, 변수 검사와 Hot Reload는 추가 검증이 필요합니다. 기기 잠금 해제, 컴퓨터 신뢰, Developer Mode 활성화 및 재부팅 확인은 iPhone에서 수행합니다.

## 1. Windows 도구 설치

Python 3.12, Node.js 24.x 및 GitHub CLI를 설치하고 저장소를 로컬 폴더에 체크아웃합니다. 로컬 Codex 세션에서 아래 진입점을 사용합니다.

```powershell
./mobile/scripts/ios-device-test.ps1 -Action Setup
./mobile/scripts/ios-device-test.ps1 -Action Doctor
```

iPhone을 USB로 연결하고 잠금을 해제한 뒤 컴퓨터를 신뢰합니다. `Doctor`의 기기 목록에서 UDID를 확인합니다. UDID는 Apple 등록과 로컬 명령에서 사용합니다. 공개 이슈나 PR에 게시하지 않습니다. Developer Mode는 iPhone의 설정 → 개인정보 보호 및 보안에서 켭니다. 설정 → 개발자에서 UI Automation도 켭니다.

## 2. 최초 개발용 서명 준비

Apple Developer 팀 `R8P3TN6FZS`에 iPhone의 UDID를 등록합니다. Apple Development 인증서와 해당 기기를 포함한 iOS App Development 프로파일 두 개를 준비합니다.

- 앱 프로파일의 App ID는 `com.stillnotes.app.debug`입니다.
- WDA 프로파일은 `com.stillnotes.wda.*` wildcard App ID로 만들 수 있습니다. 최종 러너 식별자는 `com.stillnotes.wda.xctrunner`입니다.
- 두 프로파일에 같은 개발용 인증서와 테스트 iPhone을 선택합니다.

Windows에서 새 인증서를 준비하려면 다음 명령으로 비밀번호로 보호된 개인 키와 CSR을 만듭니다.

```powershell
./.ios-device/venv/Scripts/python.exe mobile/scripts/ios_device/signing_identity.py csr
```

Apple Developer의 Certificates에서 Apple Development 인증서를 생성하면서 `.ios-device/identity/development.csr`을 업로드합니다. 발급된 `.cer`을 내려받아 다음 명령으로 P12를 만듭니다.

```powershell
./.ios-device/venv/Scripts/python.exe mobile/scripts/ios_device/signing_identity.py p12 --certificate C:/Downloads/development.cer
```

GitHub 저장소의 `ios-debug-device` environment에 아래 secrets를 등록합니다. 파일의 base64는 `[Convert]::ToBase64String([IO.File]::ReadAllBytes($path))`로 변환할 수 있습니다. 키와 비밀번호는 채팅·PR·커밋에 넣지 않습니다.

| Secret | 값 |
| --- | --- |
| `IOS_DEV_P12_BASE64` | 개발용 인증서와 개인 키를 포함한 P12의 base64 |
| `IOS_DEV_P12_PASSWORD` | P12 생성 시 지정한 비밀번호 |
| `IOS_DEV_APP_PROFILE_BASE64` | 앱 Development 프로파일의 base64 |
| `IOS_DEV_WDA_PROFILE_BASE64` | WDA Development 프로파일의 base64 |
| `IOS_DEVICE_ARTIFACT_KEY` | 무작위 32바이트의 base64. 로컬 복호화에 같은 값 사용 |

`IOS_DEVICE_ARTIFACT_KEY`는 Python `base64.b64encode(os.urandom(32)).decode()`로 생성하여 비밀번호 관리자에 보관할 수 있습니다. 공개 저장소의 Actions 산출물에는 등록 기기 정보가 포함될 수 있어 서명된 IPA와 프로파일 메타데이터를 AES-256-GCM으로 암호화하여 업로드합니다. 유효한 개발용 프로파일·인증서 조합인지 서명 전에 검사하고, 임시 키체인은 종료 시 삭제합니다.

## 3. 빌드와 다운로드

PR 검증은 앱과 WDA의 Debug arm64 빌드 및 Windows 오프라인 검사를 수행합니다. 개발용 서명은 Actions의 `AJ Notes iPhone Debug`와 `AJ Notes WebDriverAgent`를 각각 수동 실행하면서 `sign`을 체크합니다. 선택한 브랜치의 소스로 빌드합니다. WDA는 도구 버전·프로파일이 바뀔 때 다시 빌드하고 앱은 코드 변경마다 빌드할 수 있습니다.

두 실행의 `sign` job 성공을 확인합니다. GitHub CLI에 로그인한 Windows에서 실행 번호를 넣어 다운로드합니다.

```powershell
./mobile/scripts/ios-device-test.ps1 -Action Download -AppRunId 123456 -WdaRunId 123457
```

로컬 PowerShell에 암호화 키를 입력합니다. 다음 입력은 화면에 표시되지 않습니다.

```powershell
$secret = Read-Host 'Artifact key' -AsSecureString
$env:IOS_DEVICE_ARTIFACT_KEY = [Net.NetworkCredential]::new('', $secret).Password
./mobile/scripts/ios-device-test.ps1 -Action Install -Udid YOUR_UDID -Component app
./mobile/scripts/ios-device-test.ps1 -Action Install -Udid YOUR_UDID -Component wda
Remove-Item Env:IOS_DEVICE_ARTIFACT_KEY
```

설치 전에 암호화 무결성, IPA 해시, 번들 ID, 프로파일 만료, 대상 UDID 포함 여부를 확인합니다. 복호화한 임시 파일은 설치 시도가 끝나면 삭제됩니다. 서명된 앱을 처음 실행할 때 iPhone에서 개발자 신뢰 확인이 필요할 수 있습니다.

## 4. UI 자동화

같은 Windows 계정의 관리자 PowerShell에서 터널을 실행하고 창을 유지합니다. Developer Disk Image는 이 단계에서 자동 마운트합니다.

```powershell
./mobile/scripts/ios-device-test.ps1 -Action Tunnel -Udid YOUR_UDID
```

다른 PowerShell에서 Appium 서버를 실행하고 창을 유지합니다. 서버는 `127.0.0.1:4723`에 바인딩합니다.

```powershell
./mobile/scripts/ios-device-test.ps1 -Action Server
```

세 번째 창이나 로컬 Codex에서 현재 iOS 버전을 지정합니다.

```powershell
./mobile/scripts/ios-device-test.ps1 -Action Smoke -Udid YOUR_UDID -IosVersion 26.1
```

터널 API `127.0.0.1:43000`가 해당 UDID를 제공해야 세션을 시작합니다. USB 재연결·기기 재부팅 후에는 터널을 다시 시작합니다. 작업 종료 시 Server와 Tunnel 창에서 Ctrl+C로 종료합니다.

로그를 확인하려면 다음 명령을 실행하고 Ctrl+C로 종료합니다.

```powershell
./mobile/scripts/ios-device-test.ps1 -Action Logs -Udid YOUR_UDID
```

## 검증 단계

Windows 오프라인 CI는 PowerShell 구문, Python 패키지 설치, 암호화·프로파일·capability 회귀 검사를 실행합니다. macOS CI는 실제 iPhoneOS Debug 컴파일과 패키징을 검증합니다. 서명 job의 성공은 개발용 서명과 암호화 결과를 의미합니다. 최종 실기기 통과 여부는 로컬 `result.json`의 `passed` 값과 단계별 캡처로 확인합니다.

## 공식 참고 자료

- [Appium Windows 및 Linux 호스트](https://appium.github.io/appium-xcuitest-driver/latest/guides/non-macos-hosts/)
- [RemoteXPC 연결](https://appium.github.io/appium-xcuitest-driver/latest/guides/remotexpc-tunnels-real-devices/)
- [사전 설치 WDA](https://appium.github.io/appium-xcuitest-driver/latest/guides/run-preinstalled-wda/)
- [pymobiledevice3](https://github.com/doronz88/pymobiledevice3)
- [Apple 개발용 프로파일 생성](https://developer.apple.com/help/account/provisioning-profiles/create-a-development-provisioning-profile/)
