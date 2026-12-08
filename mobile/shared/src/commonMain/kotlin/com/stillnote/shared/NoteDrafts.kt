@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package com.stillnote.shared

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import kotlin.time.Clock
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
class DraftAutosaver(
    private val storage: NotesStorage,
    private val minIntervalMillis: Long,
    private val clock: () -> Long,
) : NotesObserver {
    constructor(storage: NotesStorage) : this(
        storage,
        DEFAULT_MIN_INTERVAL_MILLIS,
        { Clock.System.now().toEpochMilliseconds() },
    )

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
        get() = dirty && !unreadable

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
            )
            dirty = true
        }
        // When an explicit save fails, the edits are secured once, right away; later keystrokes are throttled
        // as usual, so a full disk does not turn every keystroke into a write attempt.
        val secureNow = state.saveFailed && !saveFailureSecured
        if (state.saveFailed) saveFailureSecured = true
        if (dirty && (secureNow || intervalPassed())) write()
    }

    /** Writes a pending edit once [minIntervalMillis] has passed since the last write. */
    fun tick() {
        if (dirty && intervalPassed()) write()
    }

    /** Writes a pending edit now. Call when the app moves to the background or the editor closes. */
    fun flush(): Boolean = if (dirty) write() else !lastWriteFailed

    /**
     * Saves the open note through the store after writing any pending draft. Use it for the platform's
     * save action, including a retry after a failed save: the draft on disk is then always as new as the
     * save attempt, and if the app dies between the note file and the draft file, the leftover draft equals
     * the saved note and is dropped silently instead of being offered as an older conflicting version.
     */
    fun save(store: NotesStore): Boolean {
        flush()
        return store.saveNote()
    }

    /**
     * Drafts from an earlier session that still differ from the saved notes. Drafts whose content is
     * already saved are removed from the file. Call before showing the editor; while the notes file cannot
     * be read nothing is reported or removed, so call again after a successful [NotesStore.retryLoad].
     */
    fun checkRecovery(state: NotesState): List<RecoverableDraft> {
        if (state.loadFailed) return emptyList()
        val notes = state.notes
        val classified = pending.map { it to classify(it, notes) }
        val obsolete = classified.filter { it.second == null }.map { it.first.draftId }.toSet()
        if (obsolete.isNotEmpty()) {
            pending = pending.filter { it.draftId !in obsolete }
            dirty = true
            write()
        }
        return classified.mapNotNull { (draft, kind) -> kind?.let { RecoverableDraft(draft, it) } }
    }

    /**
     * Puts a recovered draft back into the editor as unsaved content; the user still saves explicitly.
     * Refuses while the store is unreadable or another edit is unsaved, so nothing is silently replaced
     * (a new note that is still completely blank holds nothing and is closed instead).
     */
    fun restore(store: NotesStore, draftId: String): Boolean {
        val draft = pending.find { it.draftId == draftId } ?: return false
        val state = store.state
        if (state.loadFailed) return false
        if (state.hasUnsavedChanges) {
            val open = state.activeNote
            if (!state.isNewNote || open == null || open.title.isNotBlank() || open.body.isNotBlank()) return false
            store.cancelEdit()
        }
        val kind = classify(draft, store.state.notes)
        // The recovered entry is handed over to the live session in a single write of the draft file, so a
        // crash can never leave it on disk twice.
        val before = pending
        pending = pending.filter { it.draftId != draftId }
        when (kind) {
            null -> Unit
            DraftRecoveryKind.EDITED_NOTE -> {
                store.selectNote(draft.noteId)
                store.updateNote(draft.noteId, draft.title, draft.body)
            }
            else -> {
                val id = store.createNote() ?: run {
                    pending = before
                    return false
                }
                store.updateNote(id, draft.title, draft.body)
            }
        }
        // Also when this autosaver is not (yet) registered as an observer of the store.
        onChanged(store.state)
        dirty = true
        write()
        return true
    }

    fun discard(draftId: String): Boolean {
        if (pending.none { it.draftId == draftId }) return false
        pending = pending.filter { it.draftId != draftId }
        dirty = true
        return write()
    }

    fun discardAll(): Boolean {
        if (pending.isEmpty()) return true
        pending = emptyList()
        dirty = true
        return write()
    }

    /** Re-reads an unreadable draft file (for example after a temporary I/O error). */
    fun retryLoad(): Boolean {
        if (unreadable) load()
        return !unreadable
    }

    /** The user chose to give up an unreadable draft file; autosave resumes and overwrites it. */
    fun discardUnreadable() {
        if (!unreadable) return
        unreadable = false
        pending = emptyList()
        lastWritten = null
        dirty = true
        write()
    }

    private fun classify(draft: NoteDraft, notes: List<Note>): DraftRecoveryKind? {
        val saved = notes.find { it.id == draft.noteId }
        return when {
            saved == null && draft.baseUpdatedAt == null ->
                if (draft.title.isBlank() && draft.body.isBlank()) null else DraftRecoveryKind.NEW_NOTE
            saved == null -> DraftRecoveryKind.NOTE_MISSING
            saved.title == draft.title && saved.body == draft.body -> null
            saved.updatedAt == draft.baseUpdatedAt -> DraftRecoveryKind.EDITED_NOTE
            else -> DraftRecoveryKind.CONFLICT
        }
    }

    /** A clock that moved backwards (manual change, network time) counts as elapsed and never stalls autosave. */
    private fun intervalPassed(): Boolean {
        val last = lastWriteAt ?: return true
        val elapsed = clock() - last
        return elapsed < 0 || elapsed >= minIntervalMillis
    }

    private fun write(): Boolean {
        if (unreadable) return false
        val content = NoteJson.json.encodeToString(DraftFile(FILE_VERSION, pending + listOfNotNull(current)))
        if (content == lastWritten) {
            dirty = false
            return true
        }
        val now = clock()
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
            pending = content?.takeIf { it.isNotBlank() }?.let(::parse).orEmpty()
            lastWritten = content
            unreadable = false
        } catch (_: Exception) {
            pending = emptyList()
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
