package com.stillnote.shared

/**
 * The platform's since-boot clock for trash retention, or null where it is not enabled. Android uses
 * `SystemClock.elapsedRealtime` (no permission, not an identifier). iOS returns null for now: the Darwin
 * clock is available ([IosTrashUptimeClock]) but the app must first declare it in its privacy manifest.
 */
internal expect fun platformUptimeClock(): TrashElapsedClock?
