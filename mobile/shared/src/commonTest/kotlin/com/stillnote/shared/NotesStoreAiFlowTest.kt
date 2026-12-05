package com.stillnote.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Async, duplicate and rejection flows through the store. Synthetic data only. */
class NotesStoreAiFlowTest {
    private class MemoryStorage : NotesStorage {
        var data: String? = null
        var writes = 0
        override fun read(): String? = data
        override fun write(content: String) {
            data = content
            writes++
        }
    }

    private fun storeWith(body: String): Pair<NotesStore, MemoryStorage> {
        val storage = MemoryStorage()
        val store = NotesStore(storage)
        val id = assertNotNull(store.createNote())
        store.updateNote(id, "가상 메모", body)
        assertTrue(store.saveNote())
        return store to storage
    }

    @Test fun inFlightFlagCoversDuplicateTapsAndCancellation() {
        val (store, _) = storeWith("회의때 자료 준비")
        assertFalse(store.isAwaitingAiResponse())
        val first = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        assertTrue(store.isAwaitingAiResponse())
        // A second run (double tap) supersedes the first; only the newest token can land.
        val second = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        assertNull(store.receiveAiProposal(first.token, "회의 때"))
        assertTrue(store.isAwaitingAiResponse())
        store.cancelAiEdit()
        assertFalse(store.isAwaitingAiResponse())
        assertNull(store.receiveAiProposal(second.token, "회의 때"))
        assertFalse(store.applyAiProofread(second.token))
    }

    @Test fun rejectedResponseNeverTouchesDraftOrDisk() {
        val (store, storage) = storeWith("3월 15일 회의때 자료 준비")
        val before = storage.data
        val writes = storage.writes
        val request = assertNotNull(store.beginAiEdit(0, store.state.activeNote!!.body.length, NoteAiOperation.PROOFREAD))
        assertNull(store.receiveAiProposal(request.token, "3월 16일 회의 때 자료 준비"))
        assertEquals(NoteAiRejection.PROTECTED_CHANGED, store.lastAiRejection())
        assertFalse(store.applyAiProofread(request.token))
        assertEquals("3월 15일 회의때 자료 준비", store.state.activeNote?.body)
        assertEquals(before, storage.data)
        assertEquals(writes, storage.writes)
    }

    @Test fun editingDuringInferenceDropsLateResponse() {
        val (store, _) = storeWith("회의때 자료 준비")
        val id = store.state.activeNote!!.id
        val request = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        store.updateNote(id, "가상 메모", "회의때 자료 준비 완료")
        assertFalse(store.isAwaitingAiResponse())
        assertNull(store.receiveAiProposal(request.token, "회의 때"))
        assertEquals("회의때 자료 준비 완료", store.state.activeNote?.body)
    }

    @Test fun navigatingAwayDuringInferenceDropsLateResponse() {
        val (store, _) = storeWith("첫 메모 내용")
        val firstId = store.state.activeNote!!.id
        val request = assertNotNull(store.beginAiEdit(0, 2, NoteAiOperation.PROOFREAD))
        store.closeNote()
        store.selectNote(firstId)
        assertNull(store.receiveAiProposal(request.token, "첫째"))
        assertEquals("첫 메모 내용", store.state.activeNote?.body)
    }

    @Test fun undoAvailabilityTracksApplyEditAndSave() {
        val (store, storage) = storeWith("회의때 자료 준비")
        val id = store.state.activeNote!!.id
        val request = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        assertFalse(store.canUndoAiProofread())
        assertEquals("회의 때", assertNotNull(store.receiveAiProposal(request.token, "회의 때")).suggested)
        assertTrue(store.applyAiProofread(request.token))
        assertTrue(store.canUndoAiProofread())
        store.updateNote(id, "가상 메모", "회의 때 자료 준비!")
        assertFalse(store.canUndoAiProofread())
        assertFalse(store.undoAiProofread())
        assertTrue(store.saveNote())
        assertEquals("회의 때 자료 준비!", NotesStore(storage).state.notes.single().body)
    }

    @Test fun summaryProposalIsPreviewOnlyAndWeeklyTasksStillWork() {
        val body = "- [ ] 가상 보고서 작성\n" + "회의 내용 정리 ".repeat(40)
        val (store, _) = storeWith(body)
        val request = assertNotNull(store.beginAiEdit(0, body.length, NoteAiOperation.SUMMARIZE))
        assertNotNull(store.receiveAiProposal(request.token, "* 회의 내용을 정리함"))
        assertFalse(store.applyAiProofread(request.token))
        assertEquals(body, store.state.activeNote?.body)
        val tasks = store.weeklyTasks(0, Long.MAX_VALUE)
        assertEquals(listOf("가상 보고서 작성"), tasks.map { it.text })
    }
}
