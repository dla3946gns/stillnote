package com.stillnote.shared

import java.nio.file.Files

internal actual fun readTemporaryBackupFile(contents: String): String {
    val file = Files.createTempFile("legacy-backup-", ".json")
    try {
        Files.writeString(file, contents, Charsets.UTF_8)
        return Files.readString(file, Charsets.UTF_8)
    } finally {
        Files.deleteIfExists(file)
    }
}
