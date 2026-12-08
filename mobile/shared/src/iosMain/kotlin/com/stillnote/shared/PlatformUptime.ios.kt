@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.stillnote.shared

import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.CLOCK_MONOTONIC
import platform.posix.clock_gettime
import platform.posix.timespec

/** Not enabled by default until the app declares the system boot time API (reason 35F9.1) in its privacy manifest. */
internal actual fun platformUptimeClock(): TrashElapsedClock? = null

/**
 * Darwin's `CLOCK_MONOTONIC`: time since boot that keeps counting during sleep and that the user cannot set.
 * Used only on the device to measure elapsed time; it is not sent anywhere. Pass it to
 * `NotesTrash(storage, retentionDays, bootClock)` once the privacy manifest declares reason 35F9.1.
 */
class IosTrashUptimeClock : TrashElapsedClock {
    override fun read(): TrashElapsedReading? = memScoped {
        val time = alloc<timespec>()
        if (clock_gettime(CLOCK_MONOTONIC.convert(), time.ptr) != 0) return@memScoped null
        val millis = time.tv_sec * 1_000L + time.tv_nsec / 1_000_000L
        if (millis < 0) null else TrashElapsedReading("darwin-clock-monotonic", millis)
    }
}
