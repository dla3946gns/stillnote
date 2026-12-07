package com.stillnote.shared

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUUID
import platform.Foundation.create
import platform.Foundation.writeToFile

@OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)
internal actual fun readTemporaryBackupFile(contents: String): String {
    val path = "${NSTemporaryDirectory()}/legacy-backup-${NSUUID().UUIDString}.json"
    try {
        check((contents as NSString).writeToFile(path, true, NSUTF8StringEncoding, null))
        val restored = NSString.create(contentsOfFile = path, encoding = NSUTF8StringEncoding, error = null)
        return checkNotNull(restored).toString()
    } finally {
        NSFileManager.defaultManager.removeItemAtPath(path, error = null)
    }
}
