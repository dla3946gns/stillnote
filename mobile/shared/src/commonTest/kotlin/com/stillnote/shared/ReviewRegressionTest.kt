package com.stillnote.shared

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Independent regression checks written against the review list (writes with unknown outcomes, failed draft
 * writes, clock faults, damaged files). Synthetic notes and in-memory files only.
 */
class ReviewRegressionTest {
    private val notesFile = FakeFile()
    private val trashFile = FakeFile()
    private val draftFile = FakeFile()
    private var now = 1_800_000_000_000L
    private val day = NotesTrash.DAY_MILLIS

    private fun trash(file: NotesStorage = trashFile) =
        NotesTrash(file, NotesTrash.DEFAULT_RETENTION_DAYS, { now }, { now })
    private fun store() = NotesStore(notesFile, trash())
    private fun saver() = DraftAutosaver(draftFile, 2_000) { now }

    private fun NotesStore.saveNew(title: String, body: String): String {
        val id = assertNotNull(createNote())
        updateNote(id, title, body)
        assertTrue(saveNote())
        return id
    }

    private fun NotesStore.timesShown(title: String, body: String) =
        state.notes.count { it.title == title && it.body == body } +
            state.trashedNotes.count { it.note.title == title && it.note.body == body }

    private fun draftBodies(): List<String> =
        (Json.parseToJsonElement(draftFile.data!!).jsonObject["drafts"] as JsonArray)
            .map { it.jsonObject["body"]!!.jsonPrimitive.content }

    // ---------------------------------------------------------------- writes with an unknown outcome

    @Test
    fun deleteAppliedThenReportedAsFailedNeverLetsCleanUpDropTheOnlyCopy() {
        val store = store()
        val id = store.saveNew("유일한 메모", "본문")
        notesFile.failAfterWrite = true

        store.deleteNote(id)
        store.purgeExpiredTrash()
        store.retryTrashLoad()

        assertEquals(1, store().timesShown("유일한 메모", "본문"))
    }

    @Test
    fun whileANotesWriteIsInDoubtNothingDeletesTrashData() {
        val store = store()
        val id = store.saveNew("유일한 메모", "본문")
        val other = store.saveNew("다른 메모", "본문")
        store.deleteNote(other)
        notesFile.failAfterWrite = true
        notesFile.failReadAfterWrite = true

        store.deleteNote(id)

        assertTrue(store.state.storageWriteUncertain)
        store.purgeExpiredTrash()
        store.retryTrashLoad()
        assertFalse(store.emptyTrash())
        assertEquals(2, NotesTrash(trashFile).items.size)
        notesFile.failRead = false
        val restarted = store()
        assertEquals(1, restarted.timesShown("유일한 메모", "본문"))
        assertEquals(1, restarted.timesShown("다른 메모", "본문"))
    }

    /** Every write of each operation, in turn, is applied and then reported as failed; then clean-up and restart. */
    @Test
    fun writesAppliedThenReportedAsFailedAtAnyPointNeverLoseOrDuplicate() {
        val operations = listOf<Pair<String, (NotesStore, String) -> Unit>>(
            "delete" to { s, id -> s.deleteNote(id) },
            "undo" to { s, id -> s.deleteNote(id); s.undoDelete() },
            "restore" to { s, id -> s.deleteNote(id); s.state.trashedNotes.firstOrNull()?.let { s.restoreFromTrash(it.trashId) } },
            "restore copy" to { s, id ->
                val backup = s.exportBackup()
                s.deleteNote(id)
                s.importBackup(backup.replace("본문", "가져온 본문"))
                s.state.trashedNotes.firstOrNull()?.let { s.restoreFromTrash(it.trashId) }
            },
        )
        for ((name, operation) in operations) {
            for (target in listOf("notes", "trash")) {
                for (k in 0 until 8) {
                    for (readFails in listOf(false, true)) {
                        val notes = FakeFile()
                        val bin = FakeFile()
                        val id = NotesStore(notes, trash(bin)).saveNew("대상", "본문")
                        val file = if (target == "notes") notes else bin
                        var counter = 0
                        val wrapped = object : NotesStorage {
                            override fun read() = file.read()
                            override fun write(content: String) {
                                if (counter++ == k) {
                                    file.failAfterWrite = true
                                    file.failReadAfterWrite = readFails
                                }
                                file.write(content)
                            }
                        }
                        val s = NotesStore(if (target == "notes") wrapped else notes, trash(if (target == "trash") wrapped else bin))
                        operation(s, id)
                        s.purgeExpiredTrash()
                        s.retryTrashLoad()
                        s.retryLoad()
                        file.failRead = false
                        val restarted = NotesStore(notes, trash(bin))
                        val label = "$name, $target write #$k applied then failed, read-back fails=$readFails"
                        assertEquals(1, restarted.timesShown("대상", "본문"), label)
                        assertTrue(restarted.timesShown("대상", "가져온 본문") <= 1, label)
                    }
                }
            }
        }
    }

    @Test
    fun deathRightAfterAnyWriteNeverLosesOrDuplicates() {
        val operations = listOf<Pair<String, (NotesStore) -> Unit>>(
            "delete" to { s -> s.deleteNote(s.state.notes.single().id) },
            "undo" to { s -> s.deleteNote(s.state.notes.single().id); s.undoDelete() },
            "restore" to { s ->
                s.deleteNote(s.state.notes.single().id)
                s.restoreFromTrash(s.state.trashedNotes.single().trashId)
            },
            "import" to { s ->
                val backup = s.exportBackup()
                s.deleteNote(s.state.notes.single().id)
                s.importBackup(backup)
            },
        )
        for ((name, operation) in operations) {
            forEveryCrashPoint { k ->
                val disk = FakeDisk()
                val notes = disk.file()
                val bin = disk.file()
                val store = NotesStore(notes, trash(bin))
                store.saveNew("대상", "본문")
                val died = disk.crashingAfter(k) { operation(store) }
                assertEquals(1, NotesStore(notes, trash(bin)).timesShown("대상", "본문"), "$name, died after write $k")
                died
            }
        }
    }

    // ---------------------------------------------------------------- drafts

    /** A damaged draft file must not stop the user from saving the note itself. */
    @Test
    fun anUnreadableDraftFileNeverBlocksSavingTheNote() {
        draftFile.data = "{damaged"
        val store = NotesStore(notesFile)
        val saver = saver()
        store.addObserver(saver)
        val id = assertNotNull(store.createNote())
        store.updateNote(id, "제목", "저장해야 할 내용")

        assertTrue(saver.save(store))

        assertEquals(listOf("저장해야 할 내용"), NotesStore(notesFile).state.notes.map { it.body })
        assertEquals("{damaged", draftFile.data)
    }

    /** Draft writes fail around a successful save; the app dies. Never restored over the saved note. */
    @Test
    fun failedDraftWritesAroundASaveNeverRestoreOverTheSavedNote() {
        run {
            val store = NotesStore(notesFile)
            val saver = saver()
            store.addObserver(saver)
            val id = store.saveNew("메모", "원래")
            now += 5_000
            store.updateNote(id, "메모", "중간")
            now += 500
            store.updateNote(id, "메모", "최종")
            draftFile.failingWrites = 100
            saver.save(store)
        }
        val store = NotesStore(notesFile)
        val offered = saver().checkRecovery(store.state)
        val saved = store.state.notes.single().body
        assertTrue(offered.none { it.kind == DraftRecoveryKind.EDITED_NOTE && saved != "원래" })
        assertTrue(saved == "최종" || offered.any { it.draft.body == "최종" || it.draft.body == "중간" })
    }

    @Test
    fun aRestoreThatCannotBeWrittenChangesNothingAndNeverDuplicates() {
        notesFile.data = """[{"id":"n1","title":"제목","body":"다른 곳에서 저장","createdAt":100,"updatedAt":900,"pinned":false}]"""
        draftFile.data = """{"version":1,"drafts":[{"draftId":"d","noteId":"n1","title":"제목","body":"충돌 수정","createdAt":100,"baseUpdatedAt":200,"savedAt":300}]}"""
        val store = NotesStore(notesFile)
        val saver = saver()
        store.addObserver(saver)
        assertEquals(DraftRecoveryKind.CONFLICT, saver.checkRecovery(store.state).single().kind)
        draftFile.failingWrites = 100

        assertFalse(saver.restore(store, "d"))

        assertFalse(store.state.hasUnsavedChanges)
        draftFile.failingWrites = 0
        assertTrue(saver.restore(store, "d"))
        assertTrue(saver.save(store))
        val restarted = NotesStore(notesFile)
        assertTrue(saver().checkRecovery(restarted.state).isEmpty())
        assertEquals(1, restarted.state.notes.count { it.body == "충돌 수정" })
    }

    @Test
    fun aDiscardThatCannotBeWrittenKeepsTheDraftRecoverable() {
        draftFile.data = """{"version":1,"drafts":[{"draftId":"d","noteId":"n","title":"t","body":"버리려던 작성본","createdAt":1,"baseUpdatedAt":null,"savedAt":2}]}"""
        val saver = saver()
        draftFile.failingWrites = 2

        assertFalse(saver.discard("d"))
        assertFalse(saver.discardAll())

        val state = NotesStore(notesFile).state
        assertEquals(listOf("버리려던 작성본"), saver.checkRecovery(state).map { it.draft.body })
        assertEquals(listOf("버리려던 작성본"), saver().checkRecovery(state).map { it.draft.body })
    }

    @Test
    fun aDifferentSavedNoteWithTheSameUpdatedAtIsAConflict() {
        val store = NotesStore(notesFile)
        store.addObserver(saver())
        val id = store.saveNew("t", "원래")
        now += 5_000
        store.updateNote(id, "t", "수정")
        val saved = store.state.notes.single()
        notesFile.data = """[{"id":"${saved.id}","title":"t","body":"다른 저장","createdAt":${saved.createdAt},"updatedAt":${saved.updatedAt},"pinned":false}]"""

        val kind = saver().checkRecovery(NotesStore(notesFile).state).single().kind

        assertEquals(DraftRecoveryKind.CONFLICT, kind)
    }

    @Test
    fun theFirstChangeOfANewEditingSessionIsWrittenAtOnce() {
        run {
            val store = NotesStore(notesFile)
            store.addObserver(saver())
            val first = store.saveNew("첫 메모", "원래")
            now += 5_000
            store.updateNote(first, "첫 메모", "고침")
            assertTrue(store.saveNote())
            now += 300
            val second = assertNotNull(store.createNote())
            store.updateNote(second, "새 메모", "첫 글자")
        }
        val offered = saver().checkRecovery(NotesStore(notesFile).state)
        assertEquals(listOf("첫 글자"), offered.map { it.draft.body })
    }

    // ---------------------------------------------------------------- clock, expiry, damaged files

    @Test
    fun undoNeverBringsBackAnEntryThatLeftTheTrash() {
        val store = store()
        val id = store.saveNew("메모", "본문")
        store.deleteNote(id)
        assertTrue(store.state.canUndoDelete)
        assertTrue(store.deleteFromTrash(store.state.trashedNotes.single().trashId))

        assertFalse(store.state.canUndoDelete)
        store.undoDelete()
        assertTrue(store.state.notes.isEmpty())
    }

    @Test
    fun emptyAndBlankFilesAreDamagedAndNeverOverwritten() {
        for (content in listOf("", "   \n")) {
            val bin = FakeFile(content)
            val drafts = FakeFile(content)
            val store = NotesStore(FakeFile(), trash(bin))
            val saver = DraftAutosaver(drafts, 2_000) { now }
            store.addObserver(saver)
            val id = store.saveNew("메모", "본문")
            store.updateNote(id, "메모", "고침")
            store.deleteNote(id)
            assertTrue(store.state.trashLoadFailed)
            assertEquals(content, bin.data)
            assertEquals(content, drafts.data)
            assertEquals(listOf(id), store.state.notes.map { it.id })
        }
    }

    @Test
    fun permanentDeletesWaitWhileTheNotesFileCannotBeRead() {
        val store = store()
        store.deleteNote(store.saveNew("휴지통 메모", "본문"))
        val trashBefore = trashFile.data
        notesFile.data = "{broken"
        val broken = store()

        assertFalse(broken.emptyTrash())
        assertFalse(broken.deleteFromTrash(NotesTrash(trashFile).items.single().trashId))
        now += 40 * day
        assertEquals(0, broken.purgeExpiredTrash())
        assertEquals(trashBefore, trashFile.data)
    }
}
