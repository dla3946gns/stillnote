package com.stillnote.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotesStoreAiTest {
    private class MemoryStorage : NotesStorage {
        var data: String? = null
        var failWrite = false
        var failRead = false
        var writes = 0
        override fun read(): String? {
            if (failRead) error("read failed")
            return data
        }
        override fun write(content: String) {
            if (failWrite) error("write failed")
            data = content
            writes++
        }
    }

    private fun NotesStore.saved(body: String): String {
        val id = assertNotNull(createNote())
        updateNote(id, "제목", body)
        assertTrue(saveNote())
        return id
    }

    private fun NotesStore.propose(): Long {
        val request = assertNotNull(beginAiEdit(0, 2, NoteAiOperation.PROOFREAD))
        assertNotNull(receiveAiProposal(request.token, "교정"))
        return request.token
    }

    @Test fun applyAndUndoDoNotPersistUntilSave() {
        val storage = MemoryStorage()
        val store = NotesStore(storage)
        store.saved("원문 유지")
        val bytes = storage.data
        val writes = storage.writes
        val token = store.propose()
        assertTrue(store.applyAiProofread(token))
        assertFalse(store.applyAiProofread(token))
        assertEquals("교정 유지", store.state.activeNote?.body)
        assertEquals("원문 유지", store.state.notes.single().body)
        assertEquals(bytes, storage.data)
        assertTrue(store.undoAiProofread())
        assertFalse(store.undoAiProofread())
        assertEquals("원문 유지", store.state.activeNote?.body)
        assertEquals(writes, storage.writes)
        assertTrue(store.applyAiProofread(store.propose()))
        assertTrue(store.saveNote())
        assertFalse(store.undoAiProofread())
        assertEquals("교정 유지", NotesStore(storage).state.notes.single().body)
    }

    @Test fun editAndNavigationInvalidateEvenWhenReturningToSameText() {
        val store = NotesStore(MemoryStorage())
        val first = store.saved("원문 유지")
        val second = store.saved("다른 메모")
        store.selectNote(first)
        val token = store.propose()
        store.updateNote(first, "제목", "변경")
        store.updateNote(first, "제목", "원문 유지")
        assertFalse(store.applyAiProofread(token))
        val request = assertNotNull(store.beginAiEdit(0, 2, NoteAiOperation.PROOFREAD))
        store.selectNote(second)
        store.selectNote(first)
        assertNull(store.receiveAiProposal(request.token, "늦은 응답"))
        val next = store.propose()
        store.cancelEdit()
        assertFalse(store.applyAiProofread(next))
        val last = store.propose()
        store.closeNote()
        assertFalse(store.applyAiProofread(last))
    }

    @Test fun failedSavePreservesBothCommittedDataAndRetryableDraft() {
        val storage = MemoryStorage()
        val store = NotesStore(storage)
        store.saved("원문 유지")
        val bytes = storage.data
        assertTrue(store.applyAiProofread(store.propose()))
        storage.failWrite = true
        assertFalse(store.saveNote())
        assertEquals(bytes, storage.data)
        assertEquals("교정 유지", store.state.activeNote?.body)
        assertEquals("원문 유지", store.state.notes.single().body)
        assertTrue(store.state.saveFailed)
        storage.failWrite = false
        assertTrue(store.saveNote())
        assertEquals("교정 유지", NotesStore(storage).state.notes.single().body)
    }

    @Test fun weeklyDraftDoesNotOverwriteUnsavedDraftOrPersistAutomatically() {
        val storage = MemoryStorage()
        val store = NotesStore(storage)
        val id = store.saved("- [ ] 회의 준비\n- [x] 완료\n- [ ] 보고서")
        val tasks = store.weeklyTasks(0, Long.MAX_VALUE)
        assertEquals(2, tasks.size)
        val bytes = storage.data
        store.updateNote(id, "제목", "미저장")
        assertNull(store.createWeeklyTaskDraft(tasks, 0, Long.MAX_VALUE))
        assertEquals("미저장", store.state.activeNote?.body)
        store.cancelEdit()
        assertNotNull(store.createWeeklyTaskDraft(listOf(tasks.last()), 0, Long.MAX_VALUE))
        assertEquals("- [ ] 보고서", store.state.activeNote?.body)
        assertEquals(bytes, storage.data)
        assertTrue(store.state.isNewNote)
        assertEquals(1, store.state.notes.size)
    }

    @Test fun staleTaskSelectionIsRejected() {
        val store = NotesStore(MemoryStorage())
        val id = store.saved("- [ ] 회의 준비")
        val tasks = store.weeklyTasks(0, Long.MAX_VALUE)
        store.updateNote(id, "제목", "- [x] 회의 준비")
        assertTrue(store.saveNote())
        assertNull(store.createWeeklyTaskDraft(tasks, 0, Long.MAX_VALUE))
        assertEquals(id, store.state.activeNote?.id)
    }

    @Test fun loadFailureBlocksAiAndTaskDraft() {
        val storage = MemoryStorage().apply { failRead = true }
        val store = NotesStore(storage)
        assertNull(store.beginAiEdit(0, 2, NoteAiOperation.PROOFREAD))
        assertFalse(store.applyAiProofread(1))
        assertTrue(store.weeklyTasks(0, Long.MAX_VALUE).isEmpty())
        assertNull(store.createWeeklyTaskDraft(listOf(WeeklyNoteTask("a", 0, "할 일")), 0, Long.MAX_VALUE))
        assertEquals(0, storage.writes)
    }
}
