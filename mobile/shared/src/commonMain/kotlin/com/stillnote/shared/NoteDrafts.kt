@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package com.stillnote.shared

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/**
 * Unsaved editor content kept in its own file (for example `stillnote-drafts.json`), never in the notes file.
 * [baseUpdatedAt] is the saved note's `updatedAt` when this editing session began (null for a new note), so
 * recovery can tell whether the saved note changed after the draft was written.
 */
@Serializable
data class NoteDraft(
    val draftId: String,
    val noteId: String,
    val title: String,
    val body: String,
    val createdAt: Long,
    val baseUpdatedAt: Long?,
    val savedAt: Long,
    // Exact baseline text avoids timestamp collisions; absent in older draft files.
    val baseTitle: String? = null,
    val baseBody: String? = null,
)

enum class DraftRecoveryKind {
    /** A note that was never saved. Restored as a new note. */
    NEW_NOTE,

    /** Unsaved edits of a saved note that has not changed since. Restored into that note's editor. */
    EDITED_NOTE,

    /** The saved note changed after the draft was written. Restored as a separate new note, never over it. */
    CONFLICT,

    /** The saved note no longer exists (deleted or moved to the trash). Restored as a new note. */
    NOTE_MISSING,
}

data class RecoverableDraft(val draft: NoteDraft, val kind: DraftRecoveryKind)

@Serializable
private data class DraftFile(val version: Int, val drafts: List<NoteDraft>)

private fun draftElapsedClock(): () -> Long {
    val origin = TimeSource.Monotonic.markNow()
    return { origin.elapsedNow().inWholeMilliseconds }
}

/**
 * Keeps the editor's unsaved content on disk so it survives a crash, a killed process or the app being
 * swapped out, without changing explicit save/cancel. Register it with [NotesStore.addObserver].
 *
 * - The first change is written immediately, later changes at most every [minIntervalMillis]. The platform
 *   calls [tick] after that interval while editing and [flush] when the app goes to the background.
 * - A failed explicit save writes the draft at once, so both the last saved note and the edits survive;
 *   later keystrokes are throttled as usual, also while storage is full.
 * - Saving, cancelling or discarding (the store no longer reports unsaved changes) removes the draft. The
 *   platform saves through [save], so a crash right after saving never leaves an older draft behind.
 * - Drafts found at startup are kept untouched until [restore] or [discard], even while new edits are saved.
 * - An unreadable or newer-format draft file is never overwritten until [discardUnreadable].
 *
 * Call on the same main/UI thread as [NotesStore].
 */
class DraftAutosaver internal constructor(
    storage: NotesStorage,
    private val minIntervalMillis: Long,
    private val clock: () -> Long,
    private val intervalClock: () -> Long,
) : NotesObserver {
    constructor(storage: NotesStorage) : this(
        storage,
        DEFAULT_MIN_INTERVAL_MILLIS,
        { Clock.System.now().toEpochMilliseconds() },
        draftElapsedClock(),
    )

    /** Preserve the existing injected-clock constructor for callers and tests. */
    constructor(storage: NotesStorage, minIntervalMillis: Long, clock: () -> Long) : this(
        storage, minIntervalMillis, clock, clock,
    )

    private val storage = VerifiedNotesStorage(storage)
    val writeUncertain: Boolean get() = storage.writeUncertain

    private var pending: List<NoteDraft> = emptyList()
    private var current: NoteDraft? = null
    private var dirty = false
    private var lastWriteAt: Long? = null
    private var lastWritten: String? = null
    private var saveFailureSecured = false

    /** The draft file exists but could not be read or parsed. Autosave is paused so it is not overwritten. */
    var unreadable: Boolean = false
        private set

    /** The last write failed (for example, storage full). The draft stays in memory and is retried. */
    var lastWriteFailed: Boolean = false
        private set

    /** True while an edit has not reached the disk yet; the platform should call [tick] or [flush]. */
    val hasPendingWrite: Boolean
        get() = dirty && !unreadable && !writeUncertain

    init {
        require(minIntervalMillis >= 0) { "minIntervalMillis must not be negative" }
        load()
    }

    override fun onChanged(state: NotesState) {
        if (state.loadFailed) return
        if (!state.saveFailed) saveFailureSecured = false
        val active = state.activeNote
        val saved = active?.let { note -> state.notes.find { it.id == note.id } }
        val worthKeeping = active != null && state.hasUnsavedChanges &&
            (saved != null || active.title.isNotBlank() || active.body.isNotBlank())
        if (!worthKeeping) {
            if (current != null) {
                current = null
                dirty = true
                write()
            }
            return
        }
        val session = current?.takeIf { it.noteId == active.id }
        if (session == null || session.title != active.title || session.body != active.body) {
            current = NoteDraft(
                draftId = session?.draftId ?: Uuid.random().toString(),
                noteId = active.id,
                title = active.title,
                body = active.body,
                createdAt = active.createdAt,
                baseUpdatedAt = if (session != null) session.baseUpdatedAt else saved?.updatedAt,
                savedAt = clock(),
                baseTitle = if (session != null) session.baseTitle else saved?.title,
                baseBody = if (session != null) session.baseBody else saved?.body,
            )
            dirty = true
        }
        // When an explicit save fails, the edits are secured once, right away; later keystrokes are throttled
        // as usual, so a full disk does not turn every keystroke into a write attempt.
        val secureNow = state.saveFailed && !saveFailureSecured
        if (state.saveFailed) saveFailureSecured = true
        val firstEdit = session == null && !lastWriteFailed
        if (dirty && (secureNow || firstEdit || intervalPassed())) write()
    }

    /** Writes a pending edit once [minIntervalMillis] has passed since the last write. */
    fun tick() {
        if (dirty && intervalPassed()) write()
    }

    /** Writes a pending edit now. Call when the app moves to the background or the editor closes. */
    fun flush(): Boolean = if (unreadable || writeUncertain) false else if (dirty) write() else !lastWriteFailed

    /**
     * Saves the open note through the store after writing any pending draft. Use it for the platform's
     * save action, including a retry after a failed save: the draft on disk is then always as new as the
     * save attempt, and if the app dies between the note file and the draft file, the leftover draft equals
     * the saved note and is dropped silently instead of being offered as an older conflicting version.
     */
    fun save(store: NotesStore): Boolean {
        if (store.state.loadFailed || store.state.storageWriteUncertain) return false
        // Bring the draft file up to date first (best effort). If the draft file cannot be written (full,
        // damaged or uncertain), the explicit save still runs: the user's text must reach the notes file. An
        // older draft left behind is then classified against its exact baseline text, so it can only be
        // offered as a CONFLICT (a separate note), never restored over the saved one.
        pruneSaved(store.state.notes)
        flush()
        return store.saveNote()
    }

    /**
     * Drafts from an earlier session that still differ from the saved notes. Drafts whose content is
     * already saved are removed from the file. Call before showing the editor; while the notes file cannot
     * be read nothing is reported or removed, so call again after a successful [NotesStore.retryLoad].
     */
    fun checkRecovery(state: NotesState): List<RecoverableDraft> {
        if (state.loadFailed || state.storageWriteUncertain || unreadable || writeUncertain) return emptyList()
        pruneSaved(state.notes)
        return pending.mapNotNull { draft -> classify(draft, state.notes)?.let { RecoverableDraft(draft, it) } }
    }

    private fun pruneSaved(notes: List<Note>): Boolean {
        val retained = pending.filter { classify(it, notes) != null }
        if (retained == pending) return true
        return commitSnapshot(retained, current)
    }

    /**
     * Puts a recovered draft back into the editor as unsaved content; the user still saves explicitly.
     * Refuses while the store is unreadable or another edit is unsaved, so nothing is silently replaced
     * (a new note that is still completely blank holds nothing and is closed instead).
     */
    fun restore(store: NotesStore, draftId: String): Boolean {
        if (unreadable || writeUncertain) return false
        val draft = pending.find { it.draftId == draftId } ?: return false
        val state = store.state
        if (state.loadFailed || state.storageWriteUncertain) return false
        if (state.hasUnsavedChanges) {
            val open = state.activeNote
            if (!state.isNewNote || open == null || open.title.isNotBlank() || open.body.isNotBlank()) return false
        }
        val remaining = pending.filter { it.draftId != draftId }
        val kind = classify(draft, state.notes)
        if (kind == null) return commitSnapshot(remaining, current)

        val saved = if (kind == DraftRecoveryKind.EDITED_NOTE) state.notes.find { it.id == draft.noteId } else null
        val now = clock()
        val note = saved?.copy(title = draft.title, body = draft.body)
            ?: Note(Uuid.random().toString(), draft.title, draft.body, now, now)
        val recovered = draft.copy(
            noteId = note.id,
            createdAt = note.createdAt,
            baseUpdatedAt = saved?.updatedAt,
            baseTitle = saved?.title,
            baseBody = saved?.body,
            savedAt = now,
        )
        // Transfer the original draft id to the editor in ONE durable write before publishing.
        // If a write is ambiguous, neither the editor nor the pending list is changed.
        if (!commitSnapshot(remaining, recovered)) return false
        store.openRecoveredNote(note)
        return true
    }

    fun discard(draftId: String): Boolean {
        if (unreadable || writeUncertain || pending.none { it.draftId == draftId }) return false
        return commitSnapshot(pending.filter { it.draftId != draftId }, current)
    }

    fun discardAll(): Boolean {
        if (unreadable || writeUncertain) return false
        if (pending.isEmpty()) return true
        return commitSnapshot(emptyList(), current)
    }

    /** Use for explicit discard of the editor: do not dismiss a draft if its removal failed. */
    fun cancel(store: NotesStore): Boolean {
        if (current != null && !commitSnapshot(pending, null)) return false
        store.cancelEdit()
        return true
    }

    /** Re-read a failed load, or resume writes only after the previous durable bytes are verified. */
    fun retryLoad(): Boolean {
        if (writeUncertain && !storage.recheckUnchanged()) return false
        if (unreadable) load()
        return !unreadable && !writeUncertain
    }

    /** Explicitly confirmed reset; a failed write leaves the protection state intact. */
    fun discardUnreadable(): Boolean {
        if (writeUncertain) return false
        if (!unreadable) return true
        val raw = try { storage.read() } catch (_: Exception) { return false }
        // A transient read error may have cleared. Recover the original instead of resetting it.
        val readable = try { raw?.let(::parse).orEmpty() } catch (_: Exception) { null }
        if (readable != null) {
            pending = readable
            lastWritten = raw
            unreadable = false
            dirty = current != null
            return false
        }
        lastWritten = raw
        if (!writeSnapshot(emptyList(), current, allowUnreadable = true)) return false
        pending = emptyList()
        unreadable = false
        return true
    }

    private fun classify(draft: NoteDraft, notes: List<Note>): DraftRecoveryKind? {
        val saved = notes.find { it.id == draft.noteId }
        return when {
            saved == null && draft.baseUpdatedAt == null ->
                if (draft.title.isBlank() && draft.body.isBlank()) null else DraftRecoveryKind.NEW_NOTE
            saved == null -> DraftRecoveryKind.NOTE_MISSING
            saved.title == draft.title && saved.body == draft.body -> null
            saved.updatedAt == draft.baseUpdatedAt && saved.title == draft.baseTitle && saved.body == draft.baseBody ->
                DraftRecoveryKind.EDITED_NOTE
            else -> DraftRecoveryKind.CONFLICT
        }
    }

    /** Production throttling uses elapsed monotonic time; injected clocks may still move backwards. */
    private fun intervalPassed(): Boolean {
        val last = lastWriteAt ?: return true
        val elapsed = intervalClock() - last
        return elapsed < 0 || elapsed >= minIntervalMillis
    }

    private fun write(): Boolean = writeSnapshot(pending, current)

    private fun commitSnapshot(nextPending: List<NoteDraft>, nextCurrent: NoteDraft?): Boolean {
        if (!writeSnapshot(nextPending, nextCurrent)) return false
        pending = nextPending
        current = nextCurrent
        return true
    }

    private fun writeSnapshot(
        nextPending: List<NoteDraft>,
        nextCurrent: NoteDraft?,
        allowUnreadable: Boolean = false,
    ): Boolean {
        if ((unreadable && !allowUnreadable) || writeUncertain) return false
        val content = NoteJson.json.encodeToString(DraftFile(FILE_VERSION, nextPending + listOfNotNull(nextCurrent)))
        if (content == lastWritten) {
            dirty = false
            lastWriteFailed = false
            return true
        }
        val now = intervalClock()
        return try {
            storage.write(content)
            lastWritten = content
            lastWriteAt = now
            dirty = false
            lastWriteFailed = false
            true
        } catch (_: Exception) {
            lastWriteAt = now
            lastWriteFailed = true
            false
        }
    }

    private fun load() {
        try {
            val content = storage.read()
            val loaded = content?.let(::parse).orEmpty()
            pending = loaded
            lastWritten = content
            unreadable = false
            dirty = current != null
            lastWriteFailed = false
        } catch (_: Exception) {
            unreadable = true
        }
    }

    private fun parse(content: String): List<NoteDraft> {
        val root = NoteJson.requireObject(NoteJson.json.parseToJsonElement(content), "draft file")
        NoteJson.requireSupportedVersion(root, FILE_VERSION)
        val drafts = NoteJson.requireArray(root["drafts"], "drafts").map { element ->
            val item = NoteJson.requireObject(element, "draft")
            val base = item["baseUpdatedAt"]
            NoteDraft(
                draftId = NoteJson.requireString(item, "draftId"),
                noteId = NoteJson.requireString(item, "noteId"),
                title = NoteJson.requireString(item, "title"),
                body = NoteJson.requireString(item, "body"),
                createdAt = NoteJson.requireTimestamp(item, "createdAt"),
                baseUpdatedAt = if (base == null || base is JsonNull) null else NoteJson.requireTimestamp(item, "baseUpdatedAt"),
                savedAt = NoteJson.requireTimestamp(item, "savedAt"),
                baseTitle = item["baseTitle"]?.takeUnless { it is JsonNull }?.let { NoteJson.requireString(item, "baseTitle") },
                baseBody = item["baseBody"]?.takeUnless { it is JsonNull }?.let { NoteJson.requireString(item, "baseBody") },
            )
        }
        require(drafts.map { it.draftId }.toSet().size == drafts.size) { "Duplicate draft ids" }
        return drafts
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_MILLIS = 2_000L
        private const val FILE_VERSION = 1
    }
}
