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
    /** Accumulated eligible elapsed time. Unknown gaps never reset or advance this value. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val retentionElapsedMillis: Long? = null,
)

@Serializable
private data class TrashFile(
    val version: Int,
    val items: List<TrashedNote>,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val lastSeenAt: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val clockSuspended: Boolean = false,
    // Always encode false: older suspended files without this field require conservative migration.
    val rollbackPending: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val bootSession: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val bootElapsedMillis: Long? = null,
)

internal data class TrashClockPlan(
    val items: List<TrashedNote>,
    val seenAt: Long?,
    val suspended: Boolean,
    val rollbackPending: Boolean,
    val expiryAllowed: Boolean,
    val metadataChanged: Boolean,
    val sample: Pair<Long, Long>,
    val boot: TrashElapsedReading?,
)

/**
 * A reading of a platform clock that counts time since boot, including sleep, and that the user cannot set
 * (Android `SystemClock.elapsedRealtime`, Darwin `CLOCK_MONOTONIC`).
 *
 * [bootSession] names the clock that produced [elapsedMillis]; readings are compared only when it is equal.
 * It need not identify the boot: the clock restarts at every boot, so a smaller reading than the stored one
 * proves a reboot in between (and that at least [elapsedMillis] has passed since), and a larger one proves at
 * least the difference has passed. Either way the credit is a lower bound on real time, never more.
 */
data class TrashElapsedReading(val bootSession: String, val elapsedMillis: Long)

fun interface TrashElapsedClock {
    /** Return null when no such clock is available. Never derive the reading from wall time. */
    fun read(): TrashElapsedReading?
}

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
    private val bootClock: TrashElapsedClock? = null,
) {
    private val storage = VerifiedNotesStorage(storage)
    internal val writeUncertain: Boolean get() = storage.writeUncertain
    constructor(storage: NotesStorage, retentionDays: Int) : this(
        storage, retentionDays, { Clock.System.now().toEpochMilliseconds() }, monotonicClock(), platformUptimeClock(),
    )
    constructor(storage: NotesStorage) : this(storage, DEFAULT_RETENTION_DAYS)
    constructor(storage: NotesStorage, retentionDays: Int, bootClock: TrashElapsedClock) : this(
        storage, retentionDays, { Clock.System.now().toEpochMilliseconds() }, monotonicClock(), bootClock,
    )

    private var lastSeenAt: Long? = null
    private var clockSuspended = false
    private var rollbackPending = false
    private var sample: Pair<Long, Long>? = null
    private var pendingClockAnomaly = false
    private var lastBoot: TrashElapsedReading? = null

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
        rollbackPending = loaded.rollbackPending
        lastBoot = loaded.bootSession?.let { session -> loaded.bootElapsedMillis?.let { TrashElapsedReading(session, it) } }
        sample = null
        pendingClockAnomaly = false
        loadFailed = false
    }

    /**
     * Written so that no timestamp in a damaged or hand-edited file can overflow. An entry deleted while the
     * device clock was reset (before [EARLIEST_DELETED_AT]) never counts as expired; see [withPlausibleTime].
     */
    fun isExpired(item: TrashedNote, now: Long): Boolean {
        if (now < EARLIEST_DELETED_AT) return false
        item.retentionElapsedMillis?.let { return it >= retentionMillis }
        val anchor = item.retentionAnchorAt ?: item.deletedAt
        return anchor >= EARLIEST_DELETED_AT &&
            anchor <= now - retentionMillis
    }

    /**
     * Whole days left before automatic removal, rounded up; 0 once due. Never more than [retentionDays]:
     * an entry deleted "in the future" (the clock was moved back since) or while the clock was reset keeps
     * the full period.
     */
    fun remainingDays(item: TrashedNote, now: Long): Int {
        item.retentionElapsedMillis?.let { age ->
            val left = retentionMillis - age.coerceIn(0, retentionMillis)
            return ((left + DAY_MILLIS - 1) / DAY_MILLIS).toInt()
        }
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

    /** Keep the deletion anchor and credit elapsed time rather than restarting retention after each gap.
     * Same-session monotonic evidence and matching independent boot evidence can validate long intervals.
     * Without boot evidence, retain the previous <=7 day wall-gap policy as a bounded fallback; a longer
     * gap contributes zero and defers expiry. It cannot be safely recovered from wall time alone.
     * The candidate observation and age are committed together, so a failed write cannot double-credit.
     */
    internal fun planClock(now: Long): TrashClockPlan {
        val elapsed = elapsedClock()
        val prior = sample
        val persisted = lastSeenAt
        val plausible = now >= EARLIEST_DELETED_AT
        val belowLastSeen = persisted != null && now < persisted
        val boot = try { bootClock?.read()?.takeIf { it.bootSession.isNotBlank() && it.elapsedMillis >= 0 } }
            catch (_: Exception) { null }
        val savedBoot = lastBoot
        val wallDelta = persisted?.let { now.toDouble() - it.toDouble() }
        // Same process: the monotonic clock gives the exact time since the observation it was paired with.
        val processProof = prior?.takeIf { persisted == it.first }?.let { elapsed.toDouble() - it.second.toDouble() }
            ?.takeIf { it >= 0 }
        // Since-boot clock: a larger reading proves at least the difference has passed (exactly, if there was no
        // reboot); a smaller one proves a reboot, so at least the current reading has passed.
        val comparableUptime = boot != null && savedBoot != null && boot.bootSession == savedBoot.bootSession
        val rebooted = comparableUptime && boot.elapsedMillis < savedBoot.elapsedMillis
        val uptimeProof = if (!comparableUptime) null else if (rebooted) {
            boot.elapsedMillis.toDouble()
        } else {
            boot.elapsedMillis.toDouble() - savedBoot.elapsedMillis.toDouble()
        }
        val unverifiedGapAllowed = wallDelta != null && wallDelta in 0.0..MAX_UNOBSERVED_GAP_MILLIS.toDouble()
        // Never credit more than the wall clock shows, and never more than a since-boot proof allows. Only across
        // a reboot (or with no proof at all) may an unverified wall gap of up to 7 days be credited, as before.
        val creditMillis: Double? = when {
            wallDelta == null || wallDelta < 0 -> null
            processProof != null -> minOf(wallDelta, processProof)
            uptimeProof != null && !rebooted -> minOf(wallDelta, uptimeProof)
            uptimeProof != null && unverifiedGapAllowed -> wallDelta
            uptimeProof != null -> minOf(wallDelta, uptimeProof)
            unverifiedGapAllowed -> wallDelta
            else -> null
        }
        // A deletion while the wall clock was behind the retained observation must never
        // inherit time from before that deletion when the clock later catches up.
        val recoveringRollback = rollbackPending && plausible && !belowLastSeen
        val usable = plausible && !belowLastSeen && !recoveringRollback && persisted != null &&
            persisted >= EARLIEST_DELETED_AT && creditMillis != null
        // A failed write leaves the durable observation unchanged, so recomputation is safe.
        val credit = creditMillis?.takeIf { usable }?.coerceIn(0.0, retentionMillis.toDouble())?.toLong() ?: 0L
        // Existing records without a credit field are migrated using the last previously recorded
        // observation, not the current wall clock. No observation/suspended state means zero credit.
        val dated = items.map { original ->
            val anchor = original.retentionAnchorAt ?: original.deletedAt
            val base = original.retentionElapsedMillis ?: if (!clockSuspended &&
                persisted != null && anchor >= EARLIEST_DELETED_AT && persisted >= anchor) {
                (persisted - anchor).coerceAtMost(retentionMillis)
            } else 0L
            withPlausibleTime(original, now).copy(
                retentionElapsedMillis = (base.coerceIn(0, retentionMillis) + credit).coerceAtMost(retentionMillis),
            )
        }
        // The wall clock disagrees with a since-boot proof (set forward, or behind real progress): only the proven
        // time is credited, and automatic removal waits until the clocks agree again.
        val proof = processProof ?: uptimeProof
        val disagrees = proof != null && wallDelta != null &&
            (if (processProof == null && rebooted) wallDelta < proof - CLOCK_SKEW_MILLIS else abs(wallDelta - proof) > CLOCK_SKEW_MILLIS)
        val suspect = !plausible || belowLastSeen || (!usable && items.isNotEmpty()) || (disagrees && items.isNotEmpty())
        val suspended = suspect || ((clockSuspended || pendingClockAnomaly) && credit == 0L)
        val nextRollback = belowLastSeen || !plausible || (rollbackPending && !recoveringRollback)
        if (suspect) pendingClockAnomaly = true
        val seen = if (plausible && !belowLastSeen) now else persisted
        val nextBoot = if (seen == now) boot else savedBoot
        // If wall time was retained on rollback, do not pair the retained wall observation with a new
        // monotonic reading. The next interval can only use a matching durable observation.
        val nextSample = if (seen == now) now to elapsed else prior ?: (Long.MIN_VALUE to elapsed)
        return TrashClockPlan(dated, seen, suspended, nextRollback, usable && !suspended,
            seen != lastSeenAt || suspended != clockSuspended || nextRollback != rollbackPending || nextBoot != lastBoot,
            nextSample, nextBoot)
    }

    /**
     * True when [candidate] differs from [items] only in retention credit, the clock state is unchanged and the
     * durable observation is less than an hour old. The write can then wait: credit is always recomputed from
     * the durable observation, so nothing is lost and nothing is counted twice.
     */
    internal fun canDeferBookkeeping(candidate: List<TrashedNote>, plan: TrashClockPlan, now: Long): Boolean {
        val seen = lastSeenAt ?: return false
        if (plan.suspended != clockSuspended || plan.rollbackPending != rollbackPending) return false
        if (now - seen !in 0 until BOOKKEEPING_INTERVAL_MILLIS) return false
        return candidate.size == items.size &&
            candidate.zip(items).all { (next, old) -> next.copy(retentionElapsedMillis = old.retentionElapsedMillis) == old }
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
            rollbackPending = false
            lastBoot = null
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
        val boot = if (clock != null) clock.boot else lastBoot
        val rollback = clock?.rollbackPending ?: rollbackPending
        return try {
            storage.write(NoteJson.json.encodeToString(TrashFile(FILE_VERSION, candidate, seen, suspended,
                rollback, boot?.bootSession, boot?.elapsedMillis)))
            items = candidate
            lastSeenAt = seen
            clockSuspended = suspended
            rollbackPending = rollback
            lastBoot = boot
            if (clock != null) {
                sample = clock.sample
                pendingClockAnomaly = false
            }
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
                retentionElapsedMillis = item["retentionElapsedMillis"]?.takeUnless { it is JsonNull }
                    ?.let { NoteJson.requireTimestamp(item, "retentionElapsedMillis").also { age -> require(age >= 0) } },
            )
        }
        require(parsed.map { it.trashId }.toSet().size == parsed.size) { "Duplicate trash ids" }
        val seen = root["lastSeenAt"]?.takeUnless { it is JsonNull }
            ?.let { NoteJson.requireTimestamp(root, "lastSeenAt") }
        val suspended = root["clockSuspended"]?.let {
            require(it is JsonPrimitive && !it.isString && it.booleanOrNull != null) { "Invalid clockSuspended" }
            it.booleanOrNull == true
        } ?: false
        val rollback = root["rollbackPending"]?.let {
            require(it is JsonPrimitive && !it.isString && it.booleanOrNull != null) { "Invalid rollbackPending" }
            it.booleanOrNull == true
        } ?: suspended // old suspended files are conservatively treated as recovering a rollback
        val boot = root["bootSession"]?.takeUnless { it is JsonNull }?.let { NoteJson.requireString(root, "bootSession") }
        val elapsed = root["bootElapsedMillis"]?.takeUnless { it is JsonNull }?.let { NoteJson.requireTimestamp(root, "bootElapsedMillis") }
        require((boot == null) == (elapsed == null) && (boot == null || boot.isNotBlank()) &&
            (elapsed == null || elapsed >= 0)) { "Invalid boot observation" }
        return TrashFile(FILE_VERSION, parsed, seen, suspended, rollback, boot, elapsed)
    }

    companion object {
        const val DEFAULT_RETENTION_DAYS = 30
        const val DAY_MILLIS = 86_400_000L

        /** 2020-01-01T00:00:00Z. The app did not exist before, so an earlier deletion time is a reset clock. */
        const val EARLIEST_DELETED_AT = 1_577_836_800_000L
        private const val MAX_RETENTION_DAYS = 3650
        private const val CLOCK_SKEW_MILLIS = 5 * 60 * 1_000L
        private const val MAX_UNOBSERVED_GAP_MILLIS = 7 * DAY_MILLIS
        private const val BOOKKEEPING_INTERVAL_MILLIS = 60 * 60 * 1_000L
        private const val FILE_VERSION = 1
    }
}
