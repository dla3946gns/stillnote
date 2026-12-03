#!/usr/bin/env bash
set -euo pipefail

# This validates the simulator build only. No Apple account, signing identity,
# device provisioning, App Store upload, or production archive is involved.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
: "${RUNNER_TEMP:?Run this check on the GitHub macOS runner}"
ARTIFACTS="$RUNNER_TEMP/stillnote-ios-qa"
DERIVED_DATA="$RUNNER_TEMP/stillnote-ios-derived"
APP="$DERIVED_DATA/Build/Products/Debug-iphonesimulator/Stillnote.app"
BUNDLE_ID="com.stillnotes.app"
mkdir -p "$ARTIFACTS"
cd "$ROOT"

select_simulator() {
    xcrun simctl list devices available --json > "$ARTIFACTS/simulators.json"
    SIMULATOR_ID="$(python3 - "$ARTIFACTS/simulators.json" <<'PY'
import json
import re
import sys

with open(sys.argv[1], encoding="utf-8") as source:
    devices = json.load(source)["devices"]

def version(runtime):
    match = re.search(r"iOS-([\d-]+)$", runtime)
    return tuple(map(int, match.group(1).split("-"))) if match else ()

for runtime in sorted(devices, key=version, reverse=True):
    if not version(runtime) or version(runtime) < (17,):
        continue
    for device in devices[runtime]:
        if device.get("isAvailable") and device["name"].startswith("iPhone"):
            print(device["udid"])
            raise SystemExit(0)
raise SystemExit("No available iPhone simulator running iOS 17 or later")
PY
)"
    printf '%s\n' "$SIMULATOR_ID" > "$ARTIFACTS/simulator-id.txt"
}

case "${1:-}" in
  build|build-for-testing)
    {
      sw_vers
      uname -m
      sysctl hw.ncpu hw.memsize
      xcode-select -p
      xcodebuild -version
      xcodebuild -showsdks
      java -version 2>&1
    } | tee "$ARTIFACTS/environment.txt"
    if [[ "$(uname -m)" != arm64 ]]; then
      echo 'Stillnote currently defines the iosSimulatorArm64 target; an Apple silicon runner is required.' >&2
      exit 1
    fi
    chmod +x mobile/gradlew
    if [[ "$1" == build-for-testing ]]; then
      # Boot concurrently, but compile for the generic simulator SDK rather than
      # asking Xcode to resolve the concrete device while CoreSimulator is booting.
      rm -f "$ARTIFACTS/ui-test-build-ready" "$ARTIFACTS/ui-test-run-path.txt" "$ARTIFACTS/simulator-boot-seconds.txt"
      # Never consume a manifest left by an earlier build on this runner.
      if [[ -d "$DERIVED_DATA/Build/Products" ]]; then
        find "$DERIVED_DATA/Build/Products" -maxdepth 1 -type f -name "*.xctestrun" -delete
      fi
      select_simulator
      started=$SECONDS
      (
        boot_started=$SECONDS
        xcrun simctl bootstatus "$SIMULATOR_ID" -b
        printf '%s\n' "$((SECONDS - boot_started))" > "$ARTIFACTS/simulator-boot-seconds.txt"
      ) > "$ARTIFACTS/simulator-boot.log" 2>&1 &
      boot_pid=$!
      trap 'kill "$boot_pid" >/dev/null 2>&1 || true' EXIT
      build_started=$SECONDS
      xcodebuild build-for-testing \
        -showBuildTimingSummary \
        -project mobile/iosApp/Stillnote.xcodeproj \
        -scheme StillnoteUITests \
        -configuration Debug \
        -sdk iphonesimulator \
        -destination "generic/platform=iOS Simulator" \
        -derivedDataPath "$DERIVED_DATA" \
        -resultBundlePath "$ARTIFACTS/build.xcresult" \
        -parallel-testing-enabled NO \
        ARCHS=arm64 ONLY_ACTIVE_ARCH=NO CODE_SIGN_IDENTITY=- CODE_SIGNING_REQUIRED=NO \
        2>&1 | tee "$ARTIFACTS/ui-test-build.log"
      build_seconds=$((SECONDS - build_started))
      # Maintain the existing build-log artifact for consumers.
      ln "$ARTIFACTS/ui-test-build.log" "$ARTIFACTS/build.log"
      if ! wait "$boot_pid"; then
        cat "$ARTIFACTS/simulator-boot.log"
        exit 1
      fi
      trap - EXIT
      cat "$ARTIFACTS/simulator-boot.log"
      test -x "$APP/Stillnote"
      # Use the fresh manifest emitted by this build. Fail on ambiguity rather than
      # selecting a stale or unrelated test product.
      shopt -s nullglob
      test_runs=("$DERIVED_DATA"/Build/Products/*.xctestrun)
      shopt -u nullglob
      if [[ "${#test_runs[@]}" != 1 || ! -s "${test_runs[0]:-}" ]]; then
        echo "::error::Expected exactly one fresh xctestrun manifest, found ${#test_runs[@]}"
        exit 1
      fi
      plutil -lint "${test_runs[0]}"
      printf '%s\n' "${test_runs[0]}" > "$ARTIFACTS/ui-test-run-path.txt"
      # Only mark this exact build ready after both compilation and boot succeed.
      {
        echo '### Simulator build phases'
        echo "- Xcode build-for-testing: $build_seconds seconds"
        echo "- Simulator boot: $(cat "$ARTIFACTS/simulator-boot-seconds.txt") seconds (overlaps build)"
        echo "- Combined simulator build and boot: $((SECONDS - started)) seconds"
        echo '- Xcode task timings: see Build Timing Summary in ui-test-build.log (parallel tasks overlap).'
      } | tee -a "$ARTIFACTS/build-phase-timing.txt" "$GITHUB_STEP_SUMMARY"
      printf '%s\n' "$SIMULATOR_ID" > "$ARTIFACTS/ui-test-build-ready"
    else
      xcodebuild build \
      -project mobile/iosApp/Stillnote.xcodeproj \
      -scheme Stillnote \
      -configuration Debug \
      -sdk iphonesimulator \
      -destination 'generic/platform=iOS Simulator' \
      -derivedDataPath "$DERIVED_DATA" \
      -resultBundlePath "$ARTIFACTS/build.xcresult" \
      ARCHS=arm64 ONLY_ACTIVE_ARCH=YES \
      CODE_SIGN_IDENTITY='' CODE_SIGNING_REQUIRED=NO CODE_SIGNING_ALLOWED=NO \
      2>&1 | tee "$ARTIFACTS/build.log"
    fi
    test -x "$APP/Stillnote"
    file "$APP/Stillnote" | tee "$ARTIFACTS/app-binary.txt"
    lipo -archs "$APP/Stillnote" | grep -qw arm64
    ditto -c -k --sequesterRsrc --keepParent "$APP" "$ARTIFACTS/Stillnote-iOS-Simulator.zip"
    ;;
  launch)
    started=$SECONDS
    test -x "$APP/Stillnote"
    if [[ "${2:-}" == --keep-booted ]]; then
      SIMULATOR_ID="$(cat "$ARTIFACTS/simulator-id.txt")"
      [[ "$(cat "$ARTIFACTS/ui-test-build-ready")" == "$SIMULATOR_ID" ]]
    else
      select_simulator
      trap 'xcrun simctl shutdown "$SIMULATOR_ID" >/dev/null 2>&1 || true' EXIT
      xcrun simctl boot "$SIMULATOR_ID"
      xcrun simctl bootstatus "$SIMULATOR_ID" -b
    fi
    xcrun simctl install "$SIMULATOR_ID" "$APP"
    launch_and_capture() {
      local scenario="$1"
      local attempt log
      for attempt in 1 2 3; do
        log="$ARTIFACTS/$scenario-launch-attempt-$attempt.txt"
        if xcrun simctl launch --terminate-running-process "$SIMULATOR_ID" "$BUNDLE_ID" \
            2>&1 | tee "$log"; then
          cp "$log" "$ARTIFACTS/$scenario-launch.txt"
          break
        fi
        # Retry ONLY the observed simctl/CoreSimulator device-pair crash.
        # Do not retry application launch errors, discard fixture data, or
        # bypass the process and storage assertions below.
        if [[ "$attempt" == 3 ]] || ! grep -Fq 'Invalid parameter not satisfying: devicePair' "$log"; then
          echo "::error::iOS simulator launch failed ($scenario, attempt $attempt)"
          return 1
        fi
        echo "::warning::CoreSimulator device-pair notification crash; retrying ($scenario, attempt $attempt)"
        sleep 5
      done
      sleep 5
      xcrun simctl spawn "$SIMULATOR_ID" launchctl list > "$ARTIFACTS/$scenario-processes.txt"
      awk -v bundle="$BUNDLE_ID" \
        'index($0, bundle) && $1 ~ /^[0-9]+$/ { found=1 } END { exit !found }' \
        "$ARTIFACTS/$scenario-processes.txt"
      xcrun simctl io "$SIMULATOR_ID" screenshot "$ARTIFACTS/$scenario.png"
    }
    launch_and_capture launch

    # Use only synthetic fixtures in this ephemeral simulator's app container.
    # Exercise Swift -> Kotlin storage callbacks, including a real UTF-8 I/O error.
    CONTAINER="$(xcrun simctl get_app_container "$SIMULATOR_ID" "$BUNDLE_ID" data)"
    NOTES_FILE="$CONTAINER/Library/Application Support/Stillnote/stillnote-notes.json"
    xcrun simctl terminate "$SIMULATOR_ID" "$BUNDLE_ID"
    python3 - "$NOTES_FILE" <<'PY'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
path.parent.mkdir(parents=True, exist_ok=True)
path.write_text(json.dumps([{
    "id": "ios-ci-synthetic-note",
    "title": "iOS CI 저장 확인",
    "body": "클라우드 Mac에서 저장된 메모를 다시 읽었어요.",
    "createdAt": 1700000000000,
    "updatedAt": 1700000000000,
    "pinned": False,
}], ensure_ascii=False), encoding="utf-8")
PY
    cp "$NOTES_FILE" "$ARTIFACTS/synthetic-note.json"
    launch_and_capture restored-note
    cmp "$NOTES_FILE" "$ARTIFACTS/synthetic-note.json"

    xcrun simctl terminate "$SIMULATOR_ID" "$BUNDLE_ID"
    python3 - "$NOTES_FILE" <<'PY'
import sys
from pathlib import Path

Path(sys.argv[1]).write_bytes(b"\xff\xfeinvalid-utf8")
PY
    launch_and_capture read-error
    python3 - "$NOTES_FILE" <<'PY'
import sys
from pathlib import Path

assert Path(sys.argv[1]).read_bytes() == b"\xff\xfeinvalid-utf8", "Unreadable notes were overwritten"
PY
    {
      echo '### iOS simulator check'
      echo "- Launch and storage validation: $((SECONDS - started)) seconds"
      echo '- KMP framework and SwiftUI app compiled for arm64 iOS Simulator.'
      echo '- Installed and launched com.stillnotes.app; startup passed with empty storage, a synthetic saved note, and unreadable UTF-8.'
      echo '- Existing and unreadable storage bytes remained unchanged after launch.'
      echo '- Artifact contains the simulator-only app, environment, build log and launch screenshot.'
      echo '- Physical iPhone installation and TestFlight signing still require a separate release workflow.'
    } >> "$GITHUB_STEP_SUMMARY"
    ;;
  *)
    echo 'Usage: check-ios-simulator.sh build|build-for-testing|launch [--keep-booted]' >&2
    exit 2
    ;;
esac
