#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
: "${RUNNER_TEMP:?Run on the GitHub macOS runner}"
ARTIFACTS="$RUNNER_TEMP/stillnote-ios-qa"
if [[ "${1:-}" == --prebuilt ]]; then
    DERIVED="$RUNNER_TEMP/stillnote-ios-derived"
else
    DERIVED="$RUNNER_TEMP/stillnote-ios-ui-derived"
fi
SIMULATOR_ID="$(cat "$ARTIFACTS/simulator-id.txt")"
BUNDLE_ID=com.stillnotes.app
cd "$ROOT"
if [[ "${1:-}" == --prebuilt ]]; then
    [[ "$(cat "$ARTIFACTS/ui-test-build-ready")" == "$SIMULATOR_ID" ]]
    test -x "$DERIVED/Build/Products/Debug-iphonesimulator/Stillnote.app/Stillnote"
else
    trap 'xcrun simctl shutdown "$SIMULATOR_ID" >/dev/null 2>&1 || true' EXIT
    xcrun simctl boot "$SIMULATOR_ID"
    xcrun simctl bootstatus "$SIMULATOR_ID" -b
fi
# Dedicated UI-test scheme; the existing release scheme remains untouched.
args=(-project mobile/iosApp/Stillnote.xcodeproj -scheme StillnoteUITests
      -configuration Debug -destination "platform=iOS Simulator,id=$SIMULATOR_ID"
      -derivedDataPath "$DERIVED" -parallel-testing-enabled NO
      ARCHS=arm64 ONLY_ACTIVE_ARCH=YES CODE_SIGN_IDENTITY=- CODE_SIGNING_REQUIRED=NO)
if [[ "${1:-}" == --prebuilt ]]; then
    # The fresh manifest comes from the generic arm64 simulator build in this job.
    # Do not reload the project or scheme for each theme.
    IFS= read -r test_run < "$ARTIFACTS/ui-test-run-path.txt"
    [[ "$test_run" == "$DERIVED/Build/Products/"*.xctestrun && -s "$test_run" ]]
    plutil -lint "$test_run"
    args=(-xctestrun "$test_run"
          -destination "platform=iOS Simulator,id=$SIMULATOR_ID"
          -parallel-testing-enabled NO)
else
    xcodebuild build-for-testing "${args[@]}" 2>&1 | tee "$ARTIFACTS/ui-test-build.log"
fi
for theme in light dark; do
    started=$SECONDS
    # Only erase the app on this ephemeral hosted simulator. The original
    # storage-preservation checks already ran and their evidence is retained.
    xcrun simctl uninstall "$SIMULATOR_ID" "$BUNDLE_ID"
    xcrun simctl ui "$SIMULATOR_ID" appearance "$theme"
    xcrun simctl ui "$SIMULATOR_ID" appearance | tee "$ARTIFACTS/appearance-$theme.txt"
    grep -w "$theme" "$ARTIFACTS/appearance-$theme.txt"
    result="$ARTIFACTS/ui-$theme.xcresult"
    captures="$ARTIFACTS/ui-screenshots/$theme"
    mkdir -p "$captures"
    status=0
    xcodebuild test-without-building "${args[@]}" -resultBundlePath "$result" \
        -only-testing:StillnoteUITests/ScreenshotUITests/testCaptureHomeSearchSettingsAndEditor \
        2>&1 | tee "$ARTIFACTS/ui-$theme.log" || status=$?
    if [[ -d "$result" ]]; then
        xcrun xcresulttool export attachments --path "$result" --output-path "$captures"
    fi
    if (( status != 0 )); then exit "$status"; fi
    # Keep the original attachment manifest and fail if a required screenshot
    # was not produced. No generated placeholder or synthetic mockup.
    python3 - "$captures" <<'PY'
import json
import shutil
import sys
from pathlib import Path

root = Path(sys.argv[1])
manifest = json.loads((root / "manifest.json").read_text())
expected = {"home", "editor", "search", "settings"}
found = set()
for test in manifest:
    for attachment in test.get("attachments", []):
        name = attachment.get("suggestedHumanReadableName", "")
        filename = attachment.get("exportedFileName", "")
        for screen in expected:
            if (name == screen or name.startswith(screen + "_") or name.startswith(screen + ".")) and filename.lower().endswith(".png"):
                shutil.copyfile(root / filename, root / (screen + ".png"))
                found.add(screen)
assert found == expected, f"Missing named screenshots: {expected - found}"
PY
    echo "- $theme XCUITest and captures: $((SECONDS - started)) seconds" >> "$GITHUB_STEP_SUMMARY"
done
echo '- XCUITest captured home, search, settings and editor in both light and dark appearance.' >> "$GITHUB_STEP_SUMMARY"
