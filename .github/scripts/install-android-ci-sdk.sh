#!/usr/bin/env bash
set -euo pipefail

sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
sdkmanager=$(find "$sdk_root/cmdline-tools" -type f -name sdkmanager -print -quit)
[[ -n "$sdkmanager" ]] || { echo 'Android SDK command-line tools missing' >&2; exit 1; }
missing=()
for package in 'platforms;android-37.0' 'platforms;android-37.1' 'build-tools;36.0.0'; do
  [[ -f "$sdk_root/${package/;/\/}/package.xml" ]] || missing+=("$package")
done
if (( ${#missing[@]} )); then
  yes | "$sdkmanager" --sdk_root="$sdk_root" --licenses >/dev/null || true
  "$sdkmanager" --sdk_root="$sdk_root" "${missing[@]}"
fi
