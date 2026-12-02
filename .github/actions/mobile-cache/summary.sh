#!/usr/bin/env bash
set -euo pipefail

# Count restores of this project's main seed. setup-gradle reports its individual
# entries separately, including any usable legacy cache without the seed marker.
hits=0
lookups=1
if [[ "$MOBILE_GRADLE_SEED" != unavailable ]]; then hits=1; fi
if [[ "$MOBILE_NATIVE_RESTORE" != unused ]]; then
  lookups=2
  if [[ "$MOBILE_NATIVE_RESTORE" == exact || "$MOBILE_NATIVE_RESTORE" == fallback ]]; then
    hits=$((hits + 1))
  fi
fi
elapsed=$(( $(date +%s) - MOBILE_CACHE_START ))
{
  echo '### Mobile CI cache and timing'
  printf -- '- Shared cache restores: %d/%d (%d%%)\n' "$hits" "$lookups" "$((100 * hits / lookups))"
  printf -- '- Gradle main seed: `%s`\n' "$MOBILE_GRADLE_SEED"
  if [[ "$MOBILE_NATIVE_RESTORE" != unused ]]; then
    printf -- '- Kotlin/Native restore: %s\n' "$MOBILE_NATIVE_RESTORE"
  fi
  printf -- '- Cache setup: %d s; cache setup through last workflow step: %dm %02ds\n' \
    "$MOBILE_CACHE_RESTORE_SECONDS" "$((elapsed / 60))" "$((elapsed % 60))"
} | tee -a "$GITHUB_STEP_SUMMARY"
