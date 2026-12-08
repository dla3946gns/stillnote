@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.stillnote.shared

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull

/**
 * A deleted note kept for [NotesTrash.retentionDays]. [trashId] identifies the entry, so two deleted
 * versions of a note with the same id (for example after re-importing a backup) never overwrite each other.
 *
 * [restoredAs] is the id under which this note is in the list when a delete, restore or undo has not been
 * completed on disk: its own id from the moment it is deleted, or the new id of a copy being restored.
 * While a note with that id exists, the entry is a leftover: it is hidden, never restored twice and removed
 * at the next start. Before an import or another restore brings that id back, the entry stops naming it.
 */
@Serializable
data class TrashedNote(
    val trashId: String,
    val note: Note,
    val deletedAt: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val restoredAs: String? = null,
)

@Serializable
private data class TrashFile(val version: Int, val items: List<TrashedNote>)

/**
 * Trash persistence in its own file (for example `stillnote-trash.json`), separate from the notes file,
 * so the notes file and JSON backups keep exactly their existing format and older app versions never see
 * deleted notes as live ones.
 *
 * An unreadable or newer-format trash file sets [loadFailed]; it is then never overwritten unless the user
 * explicitly gives it up ([discardUnreadable]). Call on the same main/UI thread as [NotesStore].
 */
class NotesTrash(storage: NotesStorage, val retentionDays: Int) {
    private val storage = VerifiedNotesStorage(storage)
    internal val writeUncertain: Boolean get() = storage.writeUncertain
    constructor(storage: NotesStorage) : this(storage, DEFAULT_RETENTION_DAYS)

    var items: List<TrashedNote> = emptyList()
        private set
    var loadFailed: Boolean = false
        private set

    val retentionMillis: Long
        get() = retentionDays * DAY_MILLIS

    init {
        require(retentionDays in 1..MAX_RETENTION_DAYS) { "retentionDays must be 1..$MAX_RETENTION_DAYS" }
        reload()
    }

    /** Re-reads the file. Returns false (and blocks every write) when it cannot be read or parsed. */
    fun reload(): Boolean {
        try {
            items = storage.read()?.let(::parse).orEmpty()
            loadFailed = false
        } catch (_: Exception) {
            items = emptyList()
            loadFailed = true
        }
        return !loadFailed
    }

    /**
     * Written so that no timestamp in a damaged or hand-edited file can overflow. An entry deleted while the
     * device clock was reset (before [EARLIEST_DELETED_AT]) never counts as expired; see [withPlausibleTime].
     */
    fun isExpired(item: TrashedNote, now: Long): Boolean =
        item.deletedAt >= EARLIEST_DELETED_AT && item.deletedAt <= now - retentionMillis

    /**
     * Whole days left before automatic removal, rounded up; 0 once due. Never more than [retentionDays]:
     * an entry deleted "in the future" (the clock was moved back since) or while the clock was reset keeps
     * the full period.
     */
    fun remainingDays(item: TrashedNote, now: Long): Int {
        if (isExpired(item, now)) return 0
        if (item.deletedAt >= now || item.deletedAt < EARLIEST_DELETED_AT) return retentionDays
        val left = retentionMillis - (now - item.deletedAt)
        return ((left + DAY_MILLIS - 1) / DAY_MILLIS).toInt().coerceIn(1, retentionDays)
    }

    /**
     * An entry deleted while the device clock was reset (for example to 1970) is dated again once the clock
     * is plausible, so its full retention period starts then instead of the entry being purged as decades
     * old. Entries dated in the future are left alone: the current clock may be the wrong one, and moving
     * them back could expire them early.
     */
    internal fun withPlausibleTime(item: TrashedNote, now: Long): TrashedNote =
        if (item.deletedAt < EARLIEST_DELETED_AT && now >= EARLIEST_DELETED_AT) item.copy(deletedAt = now) else item

    /**
     * The user chose to give up an unreadable trash file: it is replaced by an empty trash so deleting works
     * again. Its old content is lost, so the platform UI must explain this and ask first.
     */
    fun discardUnreadable(): Boolean {
        if (!loadFailed) return true
        if (storage.writeUncertain) return false
        // Reload the raw bytes first if the initial read itself failed. A confirmed reset
        // may replace a readable but invalid file, not an unverified I/O failure.
        try { storage.read() } catch (_: Exception) { return false }
        return try {
            storage.write(NoteJson.json.encodeToString(TrashFile(FILE_VERSION, emptyList())))
            items = emptyList()
            loadFailed = false
            true
        } catch (_: Exception) {
            if (storage.writeUncertain) loadFailed = true
            false
        }
    }

    /** Writes [candidate]; in-memory items change only after a successful write. */
    internal fun persist(candidate: List<TrashedNote>): Boolean {
        if (loadFailed) return false
        return try {
            storage.write(NoteJson.json.encodeToString(TrashFile(FILE_VERSION, candidate)))
            items = candidate
            true
        } catch (_: Exception) {
            if (storage.writeUncertain) loadFailed = true
            false
        }
    }

    private fun parse(content: String): List<TrashedNote> {
        val root = NoteJson.requireObject(NoteJson.json.parseToJsonElement(content), "trash file")
        NoteJson.requireSupportedVersion(root, FILE_VERSION)
        val parsed = NoteJson.requireArray(root["items"], "trash items").map { element ->
            val item = NoteJson.requireObject(element, "trash item")
            val restoredAs = item["restoredAs"]
            TrashedNote(
                trashId = NoteJson.requireString(item, "trashId"),
                note = NoteJson.parseNote(item["note"] ?: throw IllegalArgumentException("Missing note")),
                deletedAt = NoteJson.requireTimestamp(item, "deletedAt"),
                restoredAs = if (restoredAs == null || restoredAs is JsonNull) null else NoteJson.requireString(item, "restoredAs"),
            )
        }
        require(parsed.map { it.trashId }.toSet().size == parsed.size) { "Duplicate trash ids" }
        return parsed
    }

    companion object {
        const val DEFAULT_RETENTION_DAYS = 30
        const val DAY_MILLIS = 86_400_000L

        /** 2020-01-01T00:00:00Z. The app did not exist before, so an earlier deletion time is a reset clock. */
        const val EARLIEST_DELETED_AT = 1_577_836_800_000L
        private const val MAX_RETENTION_DAYS = 3650
        private const val FILE_VERSION = 1
    }
}
