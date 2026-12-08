package com.stillnote.shared

import android.os.SystemClock

/** Time since boot including deep sleep; the user cannot change it and it identifies nothing. */
internal actual fun platformUptimeClock(): TrashElapsedClock? = TrashElapsedClock {
    try {
        TrashElapsedReading("android-elapsed-realtime", SystemClock.elapsedRealtime())
    } catch (_: RuntimeException) {
        null // e.g. JVM host tests without the Android runtime
    }
}
