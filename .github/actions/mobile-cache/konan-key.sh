#!/usr/bin/env bash
set -euo pipefail

catalog=mobile/gradle/libs.versions.toml
kotlin=$(sed -nE 's/^kotlin[[:space:]]*=[[:space:]]*"([^"]+)".*$/\1/p' "$catalog")
xcode=$(xcodebuild -version | awk '/^Build version / {print $3}')
[[ "$kotlin" =~ ^[0-9][0-9A-Za-z.+-]*$ && "$xcode" =~ ^[0-9A-Za-z]+$ ]] || {
  echo "Cannot identify the Kotlin compiler or Xcode build" >&2
  exit 1
}
prefix="konan-v2-$RUNNER_OS-$RUNNER_ARCH-$kotlin-$xcode-"
digest=$(shasum -a 256 "$catalog" mobile/gradle/wrapper/gradle-wrapper.properties \
  mobile/shared/build.gradle.kts | shasum -a 256 | awk '{print $1}')
{
  echo "prefix=$prefix"
  echo "key=$prefix$digest"
  # Keep extracted dependencies and their installation marker. Omit download archives.
  echo 'paths<<END_PATHS'
  echo '~/.konan/dependencies/*'
  echo '!~/.konan/dependencies/cache'
  echo "~/.konan/kotlin-native-prebuilt-*-$kotlin"
  echo 'END_PATHS'
} >> "$GITHUB_OUTPUT"
