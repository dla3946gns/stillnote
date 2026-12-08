@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, kotlin.time.ExperimentalTime::class)

package com.stillnote.shared

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.TimeSource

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
    /** Separate retention anchor: the recorded deletion date need not be rewritten after a clock jump. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val retentionAnchorAt: Long? = null,
)

@Serializable
private data class TrashFile(
    val version: Int,
    val items: List<TrashedNote>,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val lastSeenAt: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val clockSuspended: Boolean = false,
)

internal data class TrashClockPlan(
    val items: List<TrashedNote>,
    val seenAt: Long?,
    val suspended: Boolean,
    val expiryAllowed: Boolean,
    val metadataChanged: Boolean,
)

private fun monotonicClock(): () -> Long {
    val origin = TimeSource.Monotonic.markNow()
    return { origin.elapsedNow().inWholeMilliseconds }
}

/**
 * Trash persistence in its own file (for example `stillnote-trash.json`), separate from the notes file,
 * so the notes file and JSON backups keep exactly their existing format and older app versions never see
 * deleted notes as live ones.
 *
 * An unreadable or newer-format trash file sets [loadFailed]; it is then never overwritten unless the user
 * explicitly gives it up ([discardUnreadable]). Call on the same main/UI thread as [NotesStore].
 */
class NotesTrash internal constructor(
    storage: NotesStorage,
    val retentionDays: Int,
    private val wallClock: () -> Long,
    private val elapsedClock: () -> Long,
) {
    private val storage = VerifiedNotesStorage(storage)
    internal val writeUncertain: Boolean get() = storage.writeUncertain
    constructor(storage: NotesStorage, retentionDays: Int) : this(
        storage, retentionDays, { Clock.System.now().toEpochMilliseconds() }, monotonicClock(),
    )
    constructor(storage: NotesStorage) : this(storage, DEFAULT_RETENTION_DAYS)

    private var lastSeenAt: Long? = null
    private var clockSuspended = false
    private var sample: Pair<Long, Long>? = null
    private var pendingClockAnomaly = false

    internal fun now(): Long = wallClock()
    val retentionDeferred: Boolean get() = clockSuspended || pendingClockAnomaly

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
            acceptLoaded(storage.read()?.let(::parse) ?: TrashFile(FILE_VERSION, emptyList()))
        } catch (_: Exception) {
            items = emptyList()
            loadFailed = true
        }
        return !loadFailed
    }

    private fun acceptLoaded(loaded: TrashFile) {
        items = loaded.items
        lastSeenAt = loaded.lastSeenAt
        clockSuspended = loaded.clockSuspended
        sample = null
        pendingClockAnomaly = false
        loadFailed = false
    }

    /**
     * Written so that no timestamp in a damaged or hand-edited file can overflow. An entry deleted while the
     * device clock was reset (before [EARLIEST_DELETED_AT]) never counts as expired; see [withPlausibleTime].
     */
    fun isExpired(item: TrashedNote, now: Long): Boolean {
        val anchor = item.retentionAnchorAt ?: item.deletedAt
        return now >= EARLIEST_DELETED_AT && anchor >= EARLIEST_DELETED_AT &&
            anchor <= now - retentionMillis
    }

    /**
     * Whole days left before automatic removal, rounded up; 0 once due. Never more than [retentionDays]:
     * an entry deleted "in the future" (the clock was moved back since) or while the clock was reset keeps
     * the full period.
     */
    fun remainingDays(item: TrashedNote, now: Long): Int {
        if (retentionDeferred || now < EARLIEST_DELETED_AT) return retentionDays
        if (isExpired(item, now)) return 0
        val anchor = item.retentionAnchorAt ?: item.deletedAt
        if (anchor >= now || anchor < EARLIEST_DELETED_AT) return retentionDays
        val left = retentionMillis - (now - anchor)
        return ((left + DAY_MILLIS - 1) / DAY_MILLIS).toInt().coerceIn(1, retentionDays)
    }

    /**
     * An entry deleted while the device clock was reset (for example to 1970) is dated again once the clock
     * is plausible, so its full retention period starts then instead of the entry being purged as decades
     * old. Entries dated in the future are left alone: the current clock may be the wrong one, and moving
     * them back could expire them early.
     */
    internal fun withPlausibleTime(item: TrashedNote, now: Long): TrashedNote =
        if (item.deletedAt < EARLIEST_DELETED_AT && now >= EARLIEST_DELETED_AT)
            item.copy(deletedAt = now, retentionAnchorAt = now) else item

    /**
     * An offline app cannot distinguish a large wall-clock jump during downtime from real elapsed time.
     * Prefer keeping deleted notes longer: re-anchor on a backward jump, an implausible date, an
     * unexplained gap over seven days across sessions, or a five-minute wall/monotonic discrepancy.
     * Existing v1 trash without a clock record is also retained for a fresh period. The anomaly remains
     * pending until the transformed items and clock record commit together.
     */
    internal fun planClock(now: Long): TrashClockPlan {
        val elapsed = elapsedClock()
        val prior = sample
        val plausible = now >= EARLIEST_DELETED_AT
        val sessionJump = prior?.let { (wall, mono) ->
            !plausible || wall < EARLIEST_DELETED_AT || now < wall || elapsed < mono ||
                abs((now.toDouble() - wall.toDouble()) - (elapsed.toDouble() - mono.toDouble())) > CLOCK_SKEW_MILLIS
        } ?: false
        val persisted = lastSeenAt
        val restartJump = prior == null && if (persisted == null) items.isNotEmpty() else
            persisted < EARLIEST_DELETED_AT || now < persisted ||
                now.toDouble() - persisted.toDouble() > MAX_UNOBSERVED_GAP_MILLIS
        val belowLastSeen = persisted != null && now < persisted
        val suspect = !plausible || belowLastSeen || sessionJump || restartJump || clockSuspended || pendingClockAnomaly
        if (suspect) pendingClockAnomaly = true
        sample = now to elapsed
        val dated = when {
            !plausible -> items
            suspect -> items.map { withPlausibleTime(it, now).copy(retentionAnchorAt = now) }
            else -> items.map { withPlausibleTime(it, now) }
        }
        // Retain the previous observation while the wall clock is behind it, including across restarts.
        val seen = if (plausible && !belowLastSeen) now else persisted
        val suspended = !plausible || belowLastSeen
        return TrashClockPlan(dated, seen, suspended, plausible && !suspect,
            seen != lastSeenAt || suspended != clockSuspended)
    }

    /**
     * The user chose to give up an unreadable trash file: it is replaced by an empty trash so deleting works
     * again. Its old content is lost, so the platform UI must explain this and ask first.
     */
    fun discardUnreadable(): Boolean {
        if (!loadFailed) return true
        if (storage.writeUncertain) return false
        // A transient I/O failure may have cleared; verify the SAME raw snapshot before resetting.
        val raw = try { storage.read() } catch (_: Exception) { return false }
        val readable = try { raw?.let(::parse) ?: TrashFile(FILE_VERSION, emptyList()) } catch (_: Exception) { null }
        if (readable != null) {
            acceptLoaded(readable)
            return false
        }
        return try {
            storage.write(NoteJson.json.encodeToString(TrashFile(FILE_VERSION, emptyList())))
            items = emptyList()
            lastSeenAt = null
            clockSuspended = false
            sample = null
            pendingClockAnomaly = false
            loadFailed = false
            true
        } catch (_: Exception) {
            if (storage.writeUncertain) loadFailed = true
            false
        }
    }

    /** Writes [candidate]; in-memory items change only after a successful write. */
    internal fun persist(candidate: List<TrashedNote>, clock: TrashClockPlan? = null): Boolean {
        if (loadFailed) return false
        val seen = if (clock != null) clock.seenAt else lastSeenAt
        val suspended = clock?.suspended ?: clockSuspended
        return try {
            storage.write(NoteJson.json.encodeToString(TrashFile(FILE_VERSION, candidate, seen, suspended)))
            items = candidate
            lastSeenAt = seen
            clockSuspended = suspended
            if (clock != null) pendingClockAnomaly = false
            true
        } catch (_: Exception) {
            if (storage.writeUncertain) loadFailed = true
            false
        }
    }

    private fun parse(content: String): TrashFile {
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
                retentionAnchorAt = item["retentionAnchorAt"]?.takeUnless { it is JsonNull }
                    ?.let { NoteJson.requireTimestamp(item, "retentionAnchorAt") },
            )
        }
        require(parsed.map { it.trashId }.toSet().size == parsed.size) { "Duplicate trash ids" }
        val seen = root["lastSeenAt"]?.takeUnless { it is JsonNull }
            ?.let { NoteJson.requireTimestamp(root, "lastSeenAt") }
        val suspended = root["clockSuspended"]?.let {
            require(it is JsonPrimitive && !it.isString && it.booleanOrNull != null) { "Invalid clockSuspended" }
            it.booleanOrNull == true
        } ?: false
        return TrashFile(FILE_VERSION, parsed, seen, suspended)
    }

    companion object {
        const val DEFAULT_RETENTION_DAYS = 30
        const val DAY_MILLIS = 86_400_000L

        /** 2020-01-01T00:00:00Z. The app did not exist before, so an earlier deletion time is a reset clock. */
        const val EARLIEST_DELETED_AT = 1_577_836_800_000L
        private const val MAX_RETENTION_DAYS = 3650
        private const val CLOCK_SKEW_MILLIS = 5 * 60 * 1_000L
        private const val MAX_UNOBSERVED_GAP_MILLIS = 7 * DAY_MILLIS
        private const val FILE_VERSION = 1
    }
}
