@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package com.stillnote.shared

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** Call the store and its observers on the platform's main/UI thread. */
class NotesStore(storage: NotesStorage, private val trash: NotesTrash?) {
    private val storage = VerifiedNotesStorage(storage)
    /** Without a trash, deleting is permanent (with the in-session undo), exactly as before. */
    constructor(storage: NotesStorage) : this(storage, null)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var notes = emptyList<Note>()
    private var activeId: String? = null
    private var draft: Note? = null
    private var query = ""
    private var pinnedOnly = false
    private var saveFailed = false
    private var saveFailureBeforeDraft: Boolean? = null
    private var loadFailed = false
    private var message: String? = null
    private var deletedNote: Note? = null
    private var deletedIndex = 0
    private var nextObserverToken = 0
    private val observers = linkedMapOf<Int, NotesObserver>()
    private var deletedTrashId: String? = null
    private var listedTrashSource: Pair<List<Note>, List<TrashedNote>>? = null
    private var listedTrashCache = emptyList<TrashedNote>()

    var state: NotesState = snapshot()
        private set

    init {
        load()
        cleanUpTrash()
        publish()
    }

    fun addObserver(observer: NotesObserver): Int {
        val token = nextObserverToken++
        observers[token] = observer
        observer.onChanged(state)
        return token
    }

    fun removeObserver(token: Int) {
        observers.remove(token)
    }

    fun createNote(): String? {
        if (!canWrite()) return null
        val now = Clock.System.now().toEpochMilliseconds()
        val note = Note(Uuid.random().toString(), "", "", now, now)
        activeId = note.id
        draft = note
        query = ""
        pinnedOnly = false
        message = null
        publish()
        return note.id
    }

    /** DraftAutosaver has already persisted the recovery handoff before this single publication. */
    internal fun openRecoveredNote(note: Note) {
        activeId = note.id
        draft = note
        if (notes.none { it.id == note.id }) {
            query = ""
            pinnedOnly = false
        }
        message = null
        publish()
    }

    fun selectNote(id: String) {
        if (activeId == id) return
        val note = notes.find { it.id == id } ?: return
        activeId = id
        draft = note
        publish()
    }

    fun closeNote() {
        activeId = null
        draft = null
        publish()
    }

    fun updateNote(id: String, title: String, body: String) {
        if (!canWrite()) return
        val note = draft?.takeIf { it.id == id } ?: return
        if (note.title == title && note.body == body) return
        draft = note.copy(title = title, body = body)
        message = null
        publish()
    }

    fun saveNote(): Boolean {
        if (!canWrite()) return false
        val note = draft ?: return false
        if (!hasUnsavedChanges()) {
            if (!saveFailed) return true
            val saved = persist()
            if (saved) message = "변경 내용을 저장했어요."
            publish()
            return saved
        }
        val saved = note.copy(updatedAt = Clock.System.now().toEpochMilliseconds())
        val candidate = if (notes.any { it.id == saved.id }) {
            notes.map { if (it.id == saved.id) saved else it }
        } else {
            notes + saved
        }
        if (!persist(candidate, draftSave = true)) {
            publish()
            return false
        }
        notes = candidate
        draft = saved
        message = "메모를 저장했어요."
        publish()
        return true
    }

    fun cancelEdit() {
        draft = notes.find { it.id == activeId }
        if (draft == null) activeId = null
        saveFailureBeforeDraft?.let { saveFailed = it }
        saveFailureBeforeDraft = null
        if (!saveFailed) message = null
        publish()
    }

    fun setQuery(query: String) {
        this.query = query
        publish()
    }

    fun setPinnedOnly(enabled: Boolean) {
        pinnedOnly = enabled
        publish()
    }

    fun togglePinned(id: String) {
        if (!canWrite()) return
        val note = notes.find { it.id == id } ?: return
        val updated = note.copy(pinned = !note.pinned)
        val candidate = notes.map { if (it.id == id) updated else it }
        if (!persist(candidate)) {
            publish()
            return
        }
        notes = candidate
        if (draft?.id == id) draft = draft?.copy(pinned = updated.pinned)
        message = if (updated.pinned) "메모를 고정했어요." else "고정을 해제했어요."
        publish()
    }

    fun duplicateNote(id: String): String? {
        if (!canWrite()) return null
        val note = notes.find { it.id == id } ?: return null
        val now = Clock.System.now().toEpochMilliseconds()
        val suffix = " (복사본)"
        val duplicate = Note(
            id = Uuid.random().toString(),
            title = note.displayTitle.take(120 - suffix.length) + suffix,
            body = note.body,
            createdAt = now,
            updatedAt = now,
        )
        val previousNotes = notes
        val previousActiveId = activeId
        notes = notes + duplicate
        activeId = duplicate.id
        if (!persist()) {
            notes = previousNotes
            activeId = previousActiveId
            publish()
            return null
        }
        if (pinnedOnly) {
            pinnedOnly = false
            query = ""
        }
        draft = duplicate
        message = "메모를 복제했어요."
        publish()
        return duplicate.id
    }

    fun deleteNote(id: String) {
        if (!canWrite()) return
        val index = notes.indexOfFirst { it.id == id }
        if (index < 0) return
        val candidate = notes.filter { it.id != id }
        // With a trash, the note is written there first; the notes file changes only afterwards. If that
        // second write fails, the entry is not rolled back (a write that reports failure may still have
        // replaced the file, and the entry would then be the only copy on disk): it names the note's id in
        // restoredAs, so while the note is in the list it is a leftover, hidden and removed at the next start.
        val trashId = if (trash == null) null else moveToTrash(notes[index]) ?: run {
            publish()
            return
        }
        if (!persist(candidate)) {
            publish()
            return
        }
        deletedNote = notes[index]
        deletedIndex = index
        deletedTrashId = trashId
        notes = candidate
        if (activeId == id) {
            draft = notes.maxByOrNull { it.updatedAt }
            activeId = draft?.id
        }
        message = if (trashId != null) "메모를 휴지통으로 옮겼어요." else "메모를 삭제했어요."
        publish()
    }

    fun undoDelete() {
        if (!canWrite()) return
        val note = deletedNote ?: return
        if (notes.any { it.id == note.id }) {
            deletedNote = null
            message = "이 메모는 이미 목록에 있어요."
            publish()
            return
        }
        val trashId = deletedTrashId
        if (trash != null && trashId != null && !claimId(trash, trashId, note.id)) {
            message = "메모를 되돌리지 못했어요. 다시 시도해 주세요."
            publish()
            return
        }
        val previousNotes = notes
        val previousActiveId = activeId
        notes = notes.toMutableList().apply { add(deletedIndex.coerceAtMost(size), note) }.toList()
        activeId = note.id
        if (!persist()) {
            notes = previousNotes
            activeId = previousActiveId
            publish()
            return
        }
        trashId?.let(::removeTrashEntry)
        deletedTrashId = null
        deletedNote = null
        draft = note
        message = "메모를 복원했어요."
        publish()
    }

    fun retrySave() {
        if (hasUnsavedChanges()) {
            saveNote()
            return
        }
        if (!canWrite()) return
        if (persist()) message = "변경 내용을 저장했어요."
        publish()
    }

    fun retryLoad() {
        if (storage.writeUncertain) {
            if (storage.recheckUnchanged()) {
                message = "저장 파일을 확인했어요. 다시 시도해 주세요."
            } else {
                message = "저장 상태를 확인할 수 없어요. 작성 내용을 보존하고 앱을 다시 실행해 주세요."
            }
            publish()
        } else if (loadFailed) {
            load()
            if (!loadFailed) {
                cleanUpTrash()
                publish()
            }
        }
    }

    fun clearMessage() {
        message = null
        publish()
    }

    fun exportBackup(): String = json.encodeToString(notes)

    /**
     * Puts a trashed note back. An entry whose note is already live again (a leftover of an earlier
     * restore or delete) is only cleared. If a different note uses the same id, the note is restored as a
     * copy with a new id: nothing is overwritten. The entry names the id it is restored under before the
     * notes file changes, so a failed or interrupted restore never shows it again or restores it twice.
     */
    fun restoreFromTrash(trashId: String): Boolean {
        if (!canWrite()) return false
        val bin = trash ?: return false
        if (bin.loadFailed) return trashUnavailable()
        val item = bin.items.find { it.trashId == trashId } ?: return false
        var restored: Note? = null
        if (item.trashId !in leftoverTrashIds(listOf(item))) {
            restored = if (notes.none { it.id == item.note.id }) {
                item.note
            } else {
                item.note.copy(id = item.restoredAs?.takeIf { it != item.note.id } ?: Uuid.random().toString())
            }
            if (!claimId(bin, trashId, restored.id)) {
                message = "메모를 복원하지 못했어요. 다시 시도해 주세요."
                publish()
                return false
            }
            val candidate = notes + restored
            if (!persist(candidate)) {
                publish()
                return false
            }
            notes = candidate
        }
        if (deletedTrashId == trashId) {
            deletedNote = null
            deletedTrashId = null
        }
        val cleared = removeTrashEntry(trashId)
        message = when {
            !cleared -> "메모를 복원했지만 휴지통 목록을 정리하지 못했어요."
            restored == null -> "이미 목록에 있는 메모예요. 휴지통에서 정리했어요."
            restored.id != item.note.id -> "같은 메모가 이미 있어 사본으로 복원했어요."
            else -> "메모를 복원했어요."
        }
        publish()
        return true
    }

    /** Permanent. The platform UI must ask for confirmation first. */
    fun deleteFromTrash(trashId: String): Boolean {
        if (!canWrite()) return false
        val bin = trash ?: return false
        if (bin.loadFailed) return trashUnavailable()
        if (bin.items.none { it.trashId == trashId }) return false
        return replaceTrash(bin, bin.items.filter { it.trashId != trashId }, "메모를 영구 삭제했어요.")
    }

    /** Permanent. The platform UI must ask for confirmation first. */
    fun emptyTrash(): Boolean {
        if (!canWrite()) return false
        val bin = trash ?: return false
        if (bin.loadFailed) return trashUnavailable()
        if (bin.items.isEmpty()) return true
        return replaceTrash(bin, emptyList(), "휴지통을 비웠어요.")
    }

    /**
     * Removes entries older than the retention period and returns how many. Also runs when the store is
     * created. Leftover copies of live notes are dropped at the same time but are not counted.
     */
    fun purgeExpiredTrash(): Int {
        val removed = cleanUpTrash()
        publish()
        return removed ?: 0
    }

    fun retryTrashLoad() {
        val bin = trash ?: return
        if (!bin.reload()) {
            message = "휴지통을 읽을 수 없어요."
        } else {
            cleanUpTrash()
            message = if (bin.loadFailed) "휴지통 저장 상태를 확인할 수 없어요." else null
        }
        publish()
    }

    /**
     * Gives up an unreadable trash file so deleting works again; its old content is lost. Permanent: the
     * platform UI must explain this and ask for confirmation first.
     */
    fun discardUnreadableTrash(): Boolean {
        if (!canWrite()) return false
        val bin = trash ?: return false
        if (!bin.loadFailed) return true
        if (!bin.discardUnreadable()) {
            message = "휴지통을 초기화하지 못했어요. 다시 시도해 주세요."
            publish()
            return false
        }
        message = "휴지통을 초기화했어요."
        publish()
        return true
    }

    fun trashRemainingDays(item: TrashedNote): Int =
        trash?.let { it.remainingDays(item, it.now()) } ?: 0

    fun importBackup(content: String) {
        if (!canWrite()) return
        val imported = try {
            parseNotes(content)
        } catch (_: Exception) {
            message = "올바른 메모 백업 파일이 아니에요."
            publish()
            return
        }
        val ids = notes.mapTo(mutableSetOf()) { it.id }
        val additions = imported.filter { ids.add(it.id) }
        if (additions.isEmpty()) {
            message = "새 메모가 없어요. 기존 메모는 덮어쓰지 않았어요."
            publish()
            return
        }
        if (trash != null && !prepareTrashForImport(trash, additions)) {
            publish()
            return
        }
        val previousNotes = notes
        notes = notes + additions
        if (!persist()) {
            notes = previousNotes
            publish()
            return
        }
        // Deleted notes that came back unchanged with the import are restored by it (best effort).
        trash?.let { bin ->
            val added = additions.toHashSet()
            val restored = bin.items.filter { it.note in added }.mapTo(HashSet()) { it.trashId }
            if (restored.isNotEmpty()) bin.persist(bin.items.filter { it.trashId !in restored })
        }
        if (activeId == null) {
            draft = additions.maxByOrNull { it.updatedAt }
            activeId = draft?.id
        }
        message = "${additions.size}개 메모를 불러왔어요." +
            if (imported.size > additions.size) " 같은 ID의 메모는 건너뛰었어요." else ""
        publish()
    }

    fun textForNote(id: String): String =
        (draft?.takeIf { it.id == id } ?: notes.find { it.id == id })?.textContent.orEmpty()

    private fun load() {
        try {
            val loaded = storage.read()?.let(::parseNotes).orEmpty().distinctBy { it.id }
            notes = loaded
            activeId = loaded.maxByOrNull { it.updatedAt }?.id
            draft = loaded.find { it.id == activeId }
            saveFailed = false
            saveFailureBeforeDraft = null
            loadFailed = false
            message = null
        } catch (_: Exception) {
            loadFailed = true
            message = "저장된 메모를 읽을 수 없어요. 다시 불러오기를 시도해 주세요."
        }
        publish()
    }

    private fun canWrite(): Boolean {
        if (storage.writeUncertain) {
            message = "저장 상태를 확인할 수 없어 변경을 중단했어요. 저장 파일을 다시 확인해 주세요."
            publish()
            return false
        }
        if (!loadFailed) return true
        message = "저장된 메모를 먼저 불러와 주세요."
        publish()
        return false
    }

    private fun persist(candidate: List<Note> = notes, draftSave: Boolean = false): Boolean = try {
        storage.write(json.encodeToString(candidate))
        saveFailed = false
        saveFailureBeforeDraft = null
        true
    } catch (_: Exception) {
        if (draftSave) {
            if (saveFailureBeforeDraft == null) saveFailureBeforeDraft = saveFailed
        } else if (saveFailureBeforeDraft != null) {
            saveFailureBeforeDraft = true
        }
        saveFailed = true
        message = if (storage.writeUncertain) "저장 상태를 확인할 수 없어요. 저장 파일을 다시 확인해 주세요."
            else "메모를 저장하지 못했어요. 저장을 다시 시도해 주세요."
        false
    }

    private fun parseNotes(content: String): List<Note> = NoteJson.parseNoteArray(content)

    /** Returns the new trash id, or null (with a message) when the note could not be written to the trash. */
    private fun moveToTrash(note: Note): String? {
        val bin = trash ?: return null
        if (bin.loadFailed) {
            message = "휴지통을 읽을 수 없어 메모를 삭제하지 않았어요."
            return null
        }
        val now = bin.now()
        val clock = bin.planClock(now)
        // restoredAs = the note's own id: while the note is still in the list (the notes write failed or was
        // interrupted) the entry is a leftover. Leftovers of this very note are replaced by the new entry.
        val item = TrashedNote(Uuid.random().toString(), note, now, restoredAs = note.id, retentionElapsedMillis = 0, retentionCreditVerified = true)
        val replaced = leftoverTrashIds(bin.items).filterTo(HashSet()) { id ->
            bin.items.any { it.trashId == id && (it.note.id == note.id || it.restoredAs == note.id) }
        }
        if (!bin.persist(clock.items.filter { it.trashId !in replaced } + item, clock)) {
            message = "메모를 휴지통으로 옮기지 못했어요. 다시 시도해 주세요."
            return null
        }
        return item.trashId
    }

    /**
     * Entries whose note is in the list again, so they hold nothing the list does not: the note named by
     * [TrashedNote.restoredAs] exists (a delete whose notes write failed or was interrupted, or a restore or
     * undo whose clean-up failed), or a note with the same id and content exists. A different note that merely
     * has the same content is never one of them. This holds after a restart too, because it is on disk.
     */
    private fun leftoverTrashIds(items: List<TrashedNote>): Set<String> {
        if (items.isEmpty()) return emptySet()
        val live = notes.associateBy { it.id }
        return items.filter { item ->
            item.restoredAs?.let(live::containsKey) == true || live[item.note.id] == item.note
        }.mapTo(HashSet()) { it.trashId }
    }

    /**
     * Before a note id becomes live through a restore or undo: [trashId] must name it in restoredAs (so a
     * failed clean-up leaves a recognisable leftover), and no other entry may name it (or that other deleted
     * version would be taken for a leftover). Writes only when something has to change.
     */
    private fun claimId(bin: NotesTrash, trashId: String, id: String): Boolean {
        if (bin.loadFailed || bin.items.none { it.trashId == trashId }) return false
        val needed = bin.items.any { (it.trashId == trashId) != (it.restoredAs == id) }
        if (!needed) return true
        return bin.persist(
            bin.items.map {
                when {
                    it.trashId == trashId -> it.copy(restoredAs = id)
                    it.restoredAs == id -> it.copy(restoredAs = null)
                    else -> it
                }
            },
        )
    }

    /**
     * Imported notes can bring back ids of deleted notes. Before they are added, entries naming those ids
     * stop naming them, so each keeps its deleted version instead of being taken for a leftover. This never
     * removes anything: an entry identical to an imported note is removed only after the import is written.
     * Held back while the trash is unreadable, because its entries cannot be checked.
     */
    private fun prepareTrashForImport(bin: NotesTrash, additions: List<Note>): Boolean {
        if (bin.loadFailed) {
            message = "휴지통을 읽을 수 없어 메모를 가져오지 않았어요. 휴지통을 다시 불러온 뒤 시도해 주세요."
            return false
        }
        val incoming = additions.mapTo(HashSet()) { it.id }
        if (bin.items.none { it.restoredAs in incoming }) return true
        if (bin.persist(bin.items.map { if (it.restoredAs in incoming) it.copy(restoredAs = null) else it })) return true
        message = "휴지통을 정리하지 못해 메모를 가져오지 않았어요. 다시 시도해 주세요."
        return false
    }

    /** Best effort: if this write fails the entry stays a leftover (its note is live), hidden and removed at the next start. */
    private fun removeTrashEntry(trashId: String): Boolean {
        val bin = trash ?: return true
        return bin.persist(bin.items.filter { it.trashId != trashId })
    }

    /**
     * Drops expired entries and leftovers, and dates entries deleted under a reset clock again. Returns how
     * many expired entries were removed, or null when nothing was written. Never runs while either file is
     * unreadable.
     */
    private fun cleanUpTrash(): Int? {
        val bin = trash ?: return null
        if (loadFailed || storage.writeUncertain || bin.loadFailed) return null
        val now = bin.now()
        val clock = bin.planClock(now)
        val leftovers = leftoverTrashIds(bin.items)
        val dated = clock.items
        val kept = dated.filter { !(clock.expiryAllowed && bin.isExpired(it, now)) && it.trashId !in leftovers }
        if (kept == bin.items && !(bin.items.isNotEmpty() && clock.metadataChanged)) return null
        val expired = if (clock.expiryAllowed) dated.count { bin.isExpired(it, now) && it.trashId !in leftovers } else 0
        if (bin.canDeferBookkeeping(kept, clock, now)) return null
        if (!bin.persist(kept, clock)) return null
        if (deletedTrashId != null && kept.none { it.trashId == deletedTrashId }) {
            deletedNote = null
            deletedTrashId = null
        }
        return expired
    }

    private fun replaceTrash(bin: NotesTrash, candidate: List<TrashedNote>, done: String): Boolean {
        if (bin.loadFailed) return trashUnavailable()
        if (!bin.persist(candidate)) {
            message = "휴지통을 정리하지 못했어요. 다시 시도해 주세요."
            publish()
            return false
        }
        if (deletedTrashId != null && candidate.none { it.trashId == deletedTrashId }) {
            deletedNote = null
            deletedTrashId = null
        }
        message = done
        publish()
        return true
    }

    private fun trashUnavailable(): Boolean {
        message = "휴지통을 읽을 수 없어요."
        publish()
        return false
    }

    private fun snapshot(): NotesState {
        val foldedQuery = query.trim().lowercase()
        val visible = notes.sortedWith(compareByDescending<Note> { it.pinned }.thenByDescending { it.updatedAt })
            .filter { (!pinnedOnly || it.pinned) && (foldedQuery.isEmpty() || "${it.title}\n${it.body}".lowercase().contains(foldedQuery)) }
        return NotesState(
            notes = notes.toList(),
            visibleNotes = visible,
            activeNote = draft,
            hasUnsavedChanges = hasUnsavedChanges(),
            isNewNote = draft?.let { note -> notes.none { it.id == note.id } } == true,
            query = query,
            pinnedOnly = pinnedOnly,
            saveFailed = saveFailed,
            loadFailed = loadFailed,
            message = message,
            canUndoDelete = deletedNote != null && !storage.writeUncertain && trash?.loadFailed != true,
            trashEnabled = trash != null,
            trashedNotes = listedTrash(),
            trashLoadFailed = trash?.loadFailed == true,
            trashRetentionDays = trash?.retentionDays ?: NotesTrash.DEFAULT_RETENTION_DAYS,
            storageWriteUncertain = storage.writeUncertain || trash?.writeUncertain == true,
            trashRetentionDeferred = trash?.retentionDeferred == true,
        )
    }

    /**
     * Newest deletion first, in the order entries were added (not by clock, which may have been wrong),
     * without leftovers; startup removes those. Cached so that typing does not recompute it.
     */
    private fun listedTrash(): List<TrashedNote> {
        val items = trash?.items.orEmpty()
        val source = listedTrashSource
        if (source != null && source.first === notes && source.second === items) return listedTrashCache
        val leftovers = leftoverTrashIds(items)
        listedTrashCache = items.asReversed().filter { it.trashId !in leftovers }
        listedTrashSource = notes to items
        return listedTrashCache
    }

    private fun hasUnsavedChanges(): Boolean =
        draft?.let { note -> note != notes.find { it.id == note.id } } == true

    private fun publish() {
        state = snapshot()
        observers.values.toList().forEach { it.onChanged(state) }
    }
}
