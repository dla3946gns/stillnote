#!/usr/bin/env bash
set -euo pipefail
component="${1:?Expected app or wda}"
: "${RUNNER_TEMP:?Run on a macOS CI runner}"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
work="$RUNNER_TEMP/ios-debug-$component"
mkdir -p "$work/Payload" "$work/output"
cd "$root"
settings=(CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY= ARCHS=arm64 ONLY_ACTIVE_ARCH=YES)
case "$component" in
  app)
    chmod +x mobile/gradlew
    xcodebuild build -project mobile/iosApp/Stillnote.xcodeproj -scheme Stillnote \
      -configuration Debug -destination 'generic/platform=iOS' -derivedDataPath "$work/derived" \
      "${settings[@]}" PRODUCT_BUNDLE_IDENTIFIER=com.stillnotes.app.debug \
      'INFOPLIST_KEY_CFBundleDisplayName=AJ Notes Debug'
    app="$work/derived/Build/Products/Debug-iphoneos/Stillnote.app"
    ;;
  wda)
    npm ci --prefix mobile/scripts/ios_device
    wda="$root/mobile/scripts/ios_device/node_modules/appium-webdriveragent"
    xcodebuild build-for-testing -project "$wda/WebDriverAgent.xcodeproj" -scheme WebDriverAgentRunner \
      -configuration Debug -destination 'generic/platform=iOS' -derivedDataPath "$work/derived" \
      "${settings[@]}" PRODUCT_BUNDLE_IDENTIFIER=com.stillnotes.wda
    app="$work/derived/Build/Products/Debug-iphoneos/WebDriverAgentRunner-Runner.app"
    # Preinstalled WDA loads XCTest from the device's mounted developer image.
    python3 - "$app" <<'PY'
import pathlib
import shutil
import sys
frameworks = pathlib.Path(sys.argv[1]) / 'Frameworks'
for item in frameworks.glob('XC*'):
    shutil.rmtree(item) if item.is_dir() else item.unlink()
PY
    ;;
  *) echo 'Expected app or wda' >&2; exit 1 ;;
esac
executable=$(/usr/libexec/PlistBuddy -c 'Print CFBundleExecutable' "$app/Info.plist")
[[ "$(lipo -archs "$app/$executable")" == arm64 ]]
xcrun vtool -show-build "$app/$executable" | grep -Eq 'platform[[:space:]]+IOS[[:space:]]*$'
ditto "$app" "$work/Payload/$(basename "$app")"
(cd "$work" && zip -qry "output/$component-unsigned.ipa" Payload)
echo "artifact_path=$work/output" >> "$GITHUB_OUTPUT"
