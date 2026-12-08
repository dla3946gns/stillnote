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

/** Autosave and crash recovery of unsaved editor content; synthetic notes and in-memory files only. */
class DraftAutosaverTest {
    private val notesFile = FakeFile()
    private val draftFile = FakeFile()
    private val clock = FakeClock()

    private fun autosaver() = DraftAutosaver(draftFile, 2_000) { clock.now }

    /** A running app: a store with an autosaver observing it. */
    private fun app(): Pair<NotesStore, DraftAutosaver> {
        val store = NotesStore(notesFile)
        val saver = autosaver()
        store.addObserver(saver)
        return store to saver
    }

    private fun NotesStore.saveNew(title: String, body: String): String {
        val id = assertNotNull(createNote())
        updateNote(id, title, body)
        assertTrue(saveNote())
        return id
    }

    private fun storedBodies(): List<String> =
        (Json.parseToJsonElement(draftFile.data!!).jsonObject["drafts"] as JsonArray)
            .map { it.jsonObject["body"]!!.jsonPrimitive.content }

    private fun draftJson(vararg drafts: String) = """{"version":1,"drafts":[${drafts.joinToString(",")}]}"""

    private fun draft(draftId: String, noteId: String, body: String, base: Long?, title: String = "제목") =
        """{"draftId":"$draftId","noteId":"$noteId","title":"$title","body":"$body",""" +
            """"createdAt":100,"baseUpdatedAt":${base ?: "null"},"savedAt":300""" +
            (if (base == null) "}" else ""","baseTitle":"제목","baseBody":"저장본"}""")

    private fun savedNote(id: String, body: String, updatedAt: Long) =
        """{"id":"$id","title":"제목","body":"$body","createdAt":100,"updatedAt":$updatedAt,"pinned":false}"""

    @Test
    fun independentElapsedClockThrottlesDespiteWallClockJump() {
        val elapsed = FakeClock(0)
        val store = NotesStore(notesFile)
        val saver = DraftAutosaver(draftFile, 2_000, { clock.now }, { elapsed.now })
        store.addObserver(saver)
        val id = assertNotNull(store.createNote())
        store.updateNote(id, "note", "a")
        clock.advance(86_400_000)
        store.updateNote(id, "note", "b")
        assertEquals(listOf("a"), storedBodies())
        elapsed.advance(2_000)
        saver.tick()
        assertEquals(listOf("b"), storedBodies())
    }

    @Test
    fun retryDraftLoadPreservesDiskDraftAndNewInMemoryEdit() {
        draftFile.data = draftJson(draft("d", "n", "previous", base = null))
        draftFile.failRead = true
        val (store, saver) = app()
        val id = assertNotNull(store.createNote())
        store.updateNote(id, "new", "current")
        draftFile.failRead = false
        assertTrue(saver.retryLoad())
        assertTrue(saver.flush())
        assertEquals(listOf("previous", "current"), storedBodies())
    }

    @Test
    fun failedFlushStillSavesAndNeverOffersTheStaleDraftOverTheSavedNote() {
        val (store, saver) = app()
        val id = store.saveNew("note", "saved")
        store.updateNote(id, "note", "old draft")
        store.updateNote(id, "note", "new draft")
        draftFile.failingWrites = 1 // the flush before saving fails; the clean-up after it works

        assertTrue(saver.save(store)) // the user's text still reaches the notes file

        assertEquals("new draft", NotesStore(notesFile).state.notes.single().body)
        assertTrue(autosaver().checkRecovery(NotesStore(notesFile).state).isEmpty())
    }

    @Test
    fun failedFlushAndFailedCleanUpLeaveTheStaleDraftOnlyAsAConflict() {
        val (store, saver) = app()
        val id = store.saveNew("note", "saved")
        store.updateNote(id, "note", "old draft")
        store.updateNote(id, "note", "new draft")
        draftFile.failingWrites = 2

        assertTrue(saver.save(store))

        val restarted = NotesStore(notesFile)
        assertEquals("new draft", restarted.state.notes.single().body)
        assertEquals(
            listOf("old draft" to DraftRecoveryKind.CONFLICT),
            autosaver().checkRecovery(restarted.state).map { it.draft.body to it.kind },
        )
    }

    @Test
    fun restoreFailureKeepsPendingDraftAndEditorUntouched() {
        draftFile.data = draftJson(draft("d", "n", "recovery", base = null))
        val (store, saver) = app()
        draftFile.failingWrites = 1
        assertFalse(saver.restore(store, "d"))
        assertEquals(null, store.state.activeNote)
        assertEquals("d", saver.checkRecovery(store.state).single().draft.draftId)
        assertTrue(saver.restore(store, "d"))
        assertEquals("recovery", store.state.activeNote?.body)
        assertEquals(listOf("recovery"), storedBodies())
    }

    @Test
    fun failedDiscardRetainsPendingDraftForRetry() {
        draftFile.data = draftJson(draft("d", "n", "recovery", base = null))
        val (store, saver) = app()
        draftFile.failingWrites = 2
        assertFalse(saver.discard("d"))
        assertFalse(saver.discardAll())
        assertEquals("d", saver.checkRecovery(store.state).single().draft.draftId)
        assertEquals("d", autosaver().checkRecovery(store.state).single().draft.draftId)
        assertTrue(saver.discard("d"))
        assertTrue(autosaver().checkRecovery(store.state).isEmpty())
    }

    @Test
    fun failedUnreadableResetKeepsProtectionEnabled() {
        draftFile.data = " "
        val (store, saver) = app()
        val id = assertNotNull(store.createNote())
        store.updateNote(id, "note", "draft")
        draftFile.failingWrites = 1
        assertFalse(saver.discardUnreadable())
        assertTrue(saver.unreadable)
        assertEquals(" ", draftFile.data)
        assertTrue(saver.discardUnreadable())
        assertEquals(listOf("draft"), storedBodies())
    }

    @Test
    fun equalTimestampWithChangedBaselineIsConflict() {
        notesFile.data = "[${savedNote("n", "different", 200)}]"
        draftFile.data = draftJson(draft("d", "n", "recovery", base = 200))
        val (store, saver) = app()
        assertEquals(DraftRecoveryKind.CONFLICT, saver.checkRecovery(store.state).single().kind)
    }

    @Test
    fun legacyDraftWithoutBaselineIsConservativelyClassified() {
        notesFile.data = "[${savedNote("n", "저장본", 200)}]"
        draftFile.data = draftJson("""{"draftId":"d","noteId":"n","title":"제목","body":"recovery","createdAt":100,"baseUpdatedAt":200,"savedAt":300}""")
        val (store, saver) = app()
        assertEquals(DraftRecoveryKind.CONFLICT, saver.checkRecovery(store.state).single().kind)
    }

    @Test
    fun firstEditOfNextSessionWritesImmediately() {
        val (store, _) = app()
        store.saveNew("a", "saved")
        val id = assertNotNull(store.createNote())
        store.updateNote(id, "b", "new")
        assertEquals(listOf("new"), storedBodies())
    }

    @Test
    fun firstEditIsWrittenAtOnceAndLaterEditsAreThrottled() {
        val (store, saver) = app()
        val id = assertNotNull(store.createNote())
        assertEquals(0, draftFile.writes) // an empty new note is not worth a write

        store.updateNote(id, "제목", "a")
        assertEquals(1, draftFile.writes)
        assertEquals(listOf("a"), storedBodies())

        clock.advance(500)
        store.updateNote(id, "제목", "ab")
        store.updateNote(id, "제목", "abc")
        assertEquals(1, draftFile.writes)
        assertTrue(saver.hasPendingWrite)
        saver.tick()
        assertEquals(1, draftFile.writes)

        clock.advance(1_500)
        saver.tick()
        assertEquals(2, draftFile.writes)
        assertEquals(listOf("abc"), storedBodies())

        store.updateNote(id, "제목", "abcd")
        assertTrue(saver.flush())
        assertEquals(listOf("abcd"), storedBodies())
        assertFalse(saver.hasPendingWrite)
        assertEquals(null, notesFile.data) // autosave never touches the notes file
    }

    @Test
    fun unchangedContentAndMessageOnlyUpdatesAreNotWritten() {
        val (store, saver) = app()
        val id = assertNotNull(store.createNote())
        store.updateNote(id, "제목", "본문")
        val writes = draftFile.writes

        clock.advance(10_000)
        store.clearMessage()
        store.setQuery("검색")
        saver.tick()
        saver.flush()

        assertEquals(writes, draftFile.writes)
    }

    @Test
    fun explicitSaveAndCancelRemoveTheDraft() {
        val (store, _) = app()
        val id = assertNotNull(store.createNote())
        store.updateNote(id, "새 메모", "내용")
        assertTrue(store.saveNote())
        assertEquals(emptyList(), storedBodies())

        clock.advance(5_000)
        store.updateNote(id, "새 메모", "고친 내용")
        assertEquals(listOf("고친 내용"), storedBodies())
        store.cancelEdit()
        assertEquals(emptyList(), storedBodies())
        assertEquals("내용", NotesStore(notesFile).state.notes.single().body)
    }

    @Test
    fun switchingAwayWithoutSavingDiscardsTheDraft() {
        val (store, _) = app()
        val first = store.saveNew("첫째", "원래")
        store.saveNew("둘째", "본문")
        store.selectNote(first)
        clock.advance(5_000)
        store.updateNote(first, "첫째", "버릴 수정")
        assertEquals(listOf("버릴 수정"), storedBodies())

        store.closeNote()

        assertEquals(emptyList(), storedBodies())
    }

    @Test
    fun failedSaveSecuresTheEditsAtOnceAndKeepsTheSavedNote() {
        val (store, _) = app()
        val id = store.saveNew("메모", "원래")
        val committed = notesFile.data
        clock.advance(5_000)
        store.updateNote(id, "메모", "수정 1")
        store.updateNote(id, "메모", "수정 2") // still inside the throttle window
        assertEquals(listOf("수정 1"), storedBodies())
        notesFile.failingWrites = 1

        assertFalse(store.saveNote())

        assertTrue(store.state.saveFailed)
        assertEquals(committed, notesFile.data)
        assertEquals(listOf("수정 2"), storedBodies())
    }

    @Test
    fun keystrokesAfterAFailedSaveAreThrottledAgain() {
        val (store, _) = app()
        val id = store.saveNew("메모", "원래")
        clock.advance(5_000)
        store.updateNote(id, "메모", "수정")
        notesFile.failingWrites = 1
        assertFalse(store.saveNote())
        val afterFailure = draftFile.writes

        repeat(20) { i ->
            clock.advance(100) // ten keystrokes a second for two seconds
            store.updateNote(id, "메모", "수정" + "!".repeat(i + 1))
        }

        assertTrue(draftFile.writes - afterFailure <= 1, "${draftFile.writes - afterFailure} writes")
        assertTrue(store.state.saveFailed)
    }

    @Test
    fun fullStorageDoesNotTurnEveryKeystrokeIntoAWriteAttempt() {
        var full = false
        var attempts = 0
        class SharedStorageFile(val file: FakeFile = FakeFile()) : NotesStorage {
            override fun read() = file.read()
            override fun write(content: String) {
                attempts++
                if (full) error("disk full")
                file.write(content)
            }
        }
        val store = NotesStore(SharedStorageFile())
        store.addObserver(DraftAutosaver(SharedStorageFile(), 2_000) { clock.now })
        val id = store.saveNew("메모", "원래")
        clock.advance(5_000)
        store.updateNote(id, "메모", "수정")
        full = true // the notes file and the draft file share the full storage
        assertFalse(store.saveNote())
        val before = attempts

        repeat(20) { i ->
            clock.advance(100)
            store.updateNote(id, "메모", "수정" + "!".repeat(i + 1))
        }

        assertTrue(attempts - before <= 1, "${attempts - before} failing write attempts")
    }

    @Test
    fun aClockMovedBackwardsDoesNotStallAutosave() {
        val (store, saver) = app()
        val id = store.saveNew("메모", "원래")
        clock.advance(5_000)
        store.updateNote(id, "메모", "수정 1")
        assertEquals(listOf("수정 1"), storedBodies())

        clock.advance(-60 * 60 * 1_000L) // network time or the user moves the clock back an hour
        clock.advance(5_000)
        store.updateNote(id, "메모", "수정 2")
        saver.tick()

        assertEquals(listOf("수정 2"), storedBodies())
    }

    @Test
    fun aCrashAtAnyWriteOfARestoreNeverLeavesTheDraftTwice() {
        val saved = "[${savedNote("n1", "저장본", 200)}]"
        val recovered = draftJson(draft("d1", "n1", "복구할 수정", base = 200))
        forEveryCrashPoint { k ->
            val disk = FakeDisk()
            val notes = disk.file(saved)
            val drafts = disk.file(recovered)
            val store = NotesStore(notes)
            val saver = DraftAutosaver(drafts, 2_000) { clock.now }
            store.addObserver(saver)
            saver.checkRecovery(store.state)
            val died = disk.crashingAt(k) { saver.restore(store, "d1") }

            val offered = DraftAutosaver(drafts, 2_000) { clock.now }.checkRecovery(NotesStore(notes).state)
            assertEquals(listOf("복구할 수정"), offered.map { it.draft.body }, "process died at write $k")
            died
        }
    }

    @Test
    fun savingThroughTheAutosaverLeavesNoStaleDraftWhenTheProcessDiesRightAfter() {
        forEveryCrashPoint { k ->
            val disk = FakeDisk()
            val notes = disk.file()
            val drafts = disk.file()
            val store = NotesStore(notes)
            val saver = DraftAutosaver(drafts, 2_000) { clock.now }
            store.addObserver(saver)
            val id = store.saveNew("메모", "원래")
            clock.advance(5_000)
            store.updateNote(id, "메모", "중간 상태") // written
            clock.advance(500)
            store.updateNote(id, "메모", "최종 상태") // inside the throttle window: memory only
            val died = disk.crashingAt(k) { saver.save(store) }

            val restarted = NotesStore(notes)
            val offered = DraftAutosaver(drafts, 2_000) { clock.now }.checkRecovery(restarted.state)
            val savedBody = restarted.state.notes.single().body
            if (savedBody == "최종 상태") {
                assertEquals(emptyList(), offered.map { it.draft.body }, "process died at write $k")
            } else {
                // Died before the note file changed: the newest text that reached the disk is offered for its
                // own note (at write 0 the pending draft itself never reached it).
                assertEquals("원래", savedBody)
                val expected = if (k == 0) "중간 상태" else "최종 상태"
                assertEquals(listOf(expected to DraftRecoveryKind.EDITED_NOTE), offered.map { it.draft.body to it.kind }, "process died at write $k")
            }
            died
        }
    }

    @Test
    fun aBlankNewNoteDoesNotBlockRestoring() {
        draftFile.data = draftJson(draft("d", "n", "되살릴 내용", base = null))
        val (store, saver) = app()
        val blank = assertNotNull(store.createNote())

        assertTrue(saver.restore(store, "d"))

        assertEquals("되살릴 내용", store.state.activeNote?.body)
        assertTrue(store.state.activeNote?.id != blank)
    }

    @Test
    fun recoveryWaitsUntilTheNotesFileCanBeRead() {
        notesFile.data = "{broken"
        draftFile.data = draftJson(draft("d", "n1", "수정", base = 200))
        val (store, saver) = app()

        assertTrue(saver.checkRecovery(store.state).isEmpty()) // not misreported as a missing note
        assertTrue(draftFile.data!!.contains("\"d\""))

        notesFile.data = "[${savedNote("n1", "저장본", 200)}]"
        store.retryLoad()
        assertEquals(listOf(DraftRecoveryKind.EDITED_NOTE), saver.checkRecovery(store.state).map { it.kind })
    }

    @Test
    fun newNoteIsRecoveredAfterACrashAndClearedOnceSaved() {
        run {
            val (store, _) = app()
            val id = assertNotNull(store.createNote())
            store.updateNote(id, "작성 중", "저장 전에 앱이 종료됨 🌙")
        } // process killed: nothing saved explicitly

        val (store, saver) = app()
        assertTrue(store.state.notes.isEmpty())
        val recoverable = saver.checkRecovery(store.state).single()
        assertEquals(DraftRecoveryKind.NEW_NOTE, recoverable.kind)

        assertTrue(saver.restore(store, recoverable.draft.draftId))

        assertTrue(store.state.isNewNote)
        assertTrue(store.state.hasUnsavedChanges)
        assertEquals("저장 전에 앱이 종료됨 🌙", store.state.activeNote?.body)
        assertEquals(listOf("저장 전에 앱이 종료됨 🌙"), storedBodies()) // now the live session's draft
        assertTrue(store.saveNote())
        assertEquals(emptyList(), storedBodies())
        assertTrue(autosaver().checkRecovery(store.state).isEmpty())
    }

    @Test
    fun editsOfASavedNoteAreRecoveredIntoThatNote() {
        val id = run {
            val (store, _) = app()
            val id = store.saveNew("메모", "저장본")
            clock.advance(5_000)
            store.updateNote(id, "메모", "저장 안 한 수정")
            id
        }

        val (store, saver) = app()
        val recoverable = saver.checkRecovery(store.state).single()
        assertEquals(DraftRecoveryKind.EDITED_NOTE, recoverable.kind)
        assertTrue(saver.restore(store, recoverable.draft.draftId))

        assertEquals(id, store.state.activeNote?.id)
        assertEquals("저장 안 한 수정", store.state.activeNote?.body)
        assertEquals("저장본", store.state.notes.single().body)
        assertTrue(store.state.hasUnsavedChanges)
    }

    @Test
    fun recoveryClassifiesEachCaseAndNeverOverwritesAChangedNote() {
        notesFile.data = "[${savedNote("n-edit", "저장본", 200)},${savedNote("n-changed", "다른 곳에서 저장", 900)}," +
            "${savedNote("n-same", "이미 저장", 200)}]"
        draftFile.data = draftJson(
            draft("d-new", "n-new", "새 메모", base = null),
            draft("d-edit", "n-edit", "수정", base = 200),
            draft("d-conflict", "n-changed", "충돌 수정", base = 200),
            draft("d-missing", "n-gone", "지워진 메모의 수정", base = 200),
            draft("d-same", "n-same", "이미 저장", base = 100),
        )
        val (store, saver) = app()

        val kinds = saver.checkRecovery(store.state).associate { it.draft.draftId to it.kind }

        assertEquals(
            mapOf(
                "d-new" to DraftRecoveryKind.NEW_NOTE,
                "d-edit" to DraftRecoveryKind.EDITED_NOTE,
                "d-conflict" to DraftRecoveryKind.CONFLICT,
                "d-missing" to DraftRecoveryKind.NOTE_MISSING,
            ),
            kinds,
        )
        assertFalse(draftFile.data!!.contains("d-same")) // already saved: pruned

        assertTrue(saver.restore(store, "d-conflict"))
        assertEquals("다른 곳에서 저장", store.state.notes.single { it.id == "n-changed" }.body)
        assertTrue(store.state.isNewNote)
        assertEquals("충돌 수정", store.state.activeNote?.body)
    }

    @Test
    fun restoredTextStaysOnDiskEvenWhenTheAutosaverIsNotObservingTheStore() {
        draftFile.data = draftJson(draft("d-new", "n-new", "되살린 내용", base = null))
        val store = NotesStore(notesFile)
        val saver = autosaver() // not registered with addObserver

        assertTrue(saver.restore(store, "d-new"))

        assertEquals(listOf("되살린 내용"), storedBodies())
        assertTrue(saver.checkRecovery(store.state).isEmpty())
        assertEquals("되살린 내용", autosaver().checkRecovery(store.state).single().draft.body)
    }

    @Test
    fun missingNoteDraftIsRestoredAsANewNote() {
        draftFile.data = draftJson(draft("d-missing", "n-gone", "휴지통으로 간 메모의 수정", base = 200))
        val (store, saver) = app()

        assertTrue(saver.restore(store, "d-missing"))

        assertTrue(store.state.isNewNote)
        assertTrue(store.state.activeNote?.id != "n-gone")
        assertEquals("휴지통으로 간 메모의 수정", store.state.activeNote?.body)
    }

    @Test
    fun recoveredDraftsStayUntilResolvedEvenWhileNewEditsAreSaved() {
        notesFile.data = "[${savedNote("n1", "저장본", 200)}]"
        draftFile.data = draftJson(draft("d-old", "n-old", "지난번 작성본", base = null))
        val (store, saver) = app()
        assertEquals(listOf("지난번 작성본"), storedBodies()) // startup does not clear it

        store.updateNote("n1", "제목", "새 수정")
        assertEquals(listOf("지난번 작성본", "새 수정"), storedBodies())
        assertFalse(saver.restore(store, "d-old")) // another edit is unsaved: refuse rather than replace it
        assertEquals(listOf("지난번 작성본", "새 수정"), storedBodies())

        assertTrue(saver.discard("d-old"))
        assertEquals(listOf("새 수정"), storedBodies())
        store.cancelEdit()
        assertEquals(emptyList(), storedBodies())
    }

    @Test
    fun discardAllRemovesRecoveredDrafts() {
        draftFile.data = draftJson(draft("a", "n-a", "가", base = null), draft("b", "n-b", "나", base = null))
        val (_, saver) = app()

        assertTrue(saver.discardAll())

        assertEquals(emptyList(), storedBodies())
    }

    @Test
    fun unreadableDraftFileIsNeverOverwrittenUntilTheUserGivesItUp() {
        draftFile.data = "{garbled"
        val (store, saver) = app()
        assertTrue(saver.unreadable)
        val id = assertNotNull(store.createNote())

        store.updateNote(id, "제목", "새 내용")
        saver.flush()
        assertEquals("{garbled", draftFile.data)
        assertTrue(saver.checkRecovery(store.state).isEmpty())

        saver.discardUnreadable()
        assertFalse(saver.unreadable)
        assertEquals(listOf("새 내용"), storedBodies())
    }

    @Test
    fun newerDraftFormatIsNotOverwritten() {
        val newer = """{"version":2,"drafts":[]}"""
        draftFile.data = newer
        val (store, saver) = app()
        val id = assertNotNull(store.createNote())

        store.updateNote(id, "제목", "내용")

        assertTrue(saver.unreadable)
        assertEquals(newer, draftFile.data)
    }

    @Test
    fun temporaryReadErrorCanBeRetried() {
        draftFile.data = draftJson(draft("d", "n", "보존된 작성본", base = null))
        draftFile.failRead = true
        val saver = autosaver()
        assertTrue(saver.unreadable)

        draftFile.failRead = false
        assertTrue(saver.retryLoad())

        assertEquals(1, saver.checkRecovery(NotesStore(notesFile).state).size)
    }

    @Test
    fun failedDraftWritesAreRetriedWithoutLosingTheEdit() {
        val (store, saver) = app()
        val id = assertNotNull(store.createNote())
        draftFile.failingWrites = 1

        store.updateNote(id, "제목", "디스크가 가득 참")
        assertTrue(saver.lastWriteFailed)
        assertTrue(saver.hasPendingWrite)
        assertEquals(null, draftFile.data)

        saver.tick() // too soon after the failed attempt
        assertEquals(null, draftFile.data)
        clock.advance(2_000)
        saver.tick()

        assertFalse(saver.lastWriteFailed)
        assertEquals(listOf("디스크가 가득 참"), storedBodies())
    }

    @Test
    fun nothingIsWrittenWhileTheNotesFileIsUnreadable() {
        notesFile.data = "{broken"
        val (store, saver) = app()

        assertTrue(store.state.loadFailed)
        assertEquals(null, store.createNote())
        assertEquals(0, draftFile.writes)
        assertFalse(saver.hasPendingWrite)
    }

    @Test
    fun restoreIsRefusedWhileTheNotesFileIsUnreadable() {
        notesFile.data = "{broken"
        draftFile.data = draftJson(draft("d", "n", "작성본", base = null))
        val (store, saver) = app()

        assertFalse(saver.restore(store, "d"))
        assertTrue(draftFile.data!!.contains("작성본"))
    }

    @Test
    fun largeUnicodeDraftsRoundTripExactly() {
        val body = buildString {
            repeat(5_000) { append("한글 English 😀 \"따옴표\" \\ 역슬래시\t탭\n") }
        }
        run {
            val (store, _) = app()
            val id = assertNotNull(store.createNote())
            store.updateNote(id, "큰 메모 ✍️", body)
        }

        val (store, saver) = app()
        val recovered = saver.checkRecovery(store.state).single().draft

        assertEquals("큰 메모 ✍️", recovered.title)
        assertEquals(body, recovered.body)
    }
}
