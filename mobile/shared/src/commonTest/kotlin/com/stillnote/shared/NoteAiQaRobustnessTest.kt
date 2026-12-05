package com.stillnote.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** QA: edge cases that the current implementation is expected to handle. Synthetic Korean data only. */
class NoteAiQaRobustnessTest {
    private class MemoryStorage : NotesStorage {
        var data: String? = null
        var writes = 0
        override fun read(): String? = data
        override fun write(content: String) {
            data = content
            writes++
        }
    }

    private fun storeWith(body: String, title: String = "가상 메모"): Pair<NotesStore, MemoryStorage> {
        val storage = MemoryStorage()
        val store = NotesStore(storage)
        val id = assertNotNull(store.createNote())
        store.updateNote(id, title, body)
        assertTrue(store.saveNote())
        return store to storage
    }

    private fun proofread(input: String, output: String) =
        NoteAiResponseValidator.validate(NoteAiOperation.PROOFREAD, input, output)

    @Test fun emptyNoteAndEmptyResponses() {
        val storage = MemoryStorage()
        val store = NotesStore(storage)
        assertNull(store.beginAiEdit(0, 0, NoteAiOperation.PROOFREAD))
        assertNotNull(store.createNote())
        assertNull(store.beginAiEdit(0, 0, NoteAiOperation.PROOFREAD))
        assertNull(store.beginAiEdit(0, 1, NoteAiOperation.PROOFREAD))
        assertEquals(NoteAiValidation.Rejected(NoteAiRejection.EMPTY), proofread("가상", ""))
        assertEquals(NoteAiValidation.Rejected(NoteAiRejection.EMPTY), proofread("가상", "```\n\n```"))
        assertEquals(NoteAiValidation.Rejected(NoteAiRejection.EMPTY), proofread("가상", "\"\""))
        assertEquals(0, storage.writes)
    }

    @Test fun inputLimitAt16000AndBeyond() {
        val body = "가상 문장을 씁니다. ".repeat(1_700) // 18,700 chars
        val (store, storage) = storeWith(body)
        val writes = storage.writes
        assertNotNull(store.beginAiEdit(0, 16_000, NoteAiOperation.SUMMARIZE))
        assertNull(store.beginAiEdit(0, 16_001, NoteAiOperation.SUMMARIZE))
        assertNull(store.beginAiEdit(0, body.length, NoteAiOperation.PROOFREAD))
        assertNull(store.beginAiEdit(0, body.length + 1, NoteAiOperation.PROOFREAD))
        // A selection near the end of a very long note is still exact.
        val start = body.length - 12
        val request = assertNotNull(store.beginAiEdit(start, body.length, NoteAiOperation.PROOFREAD))
        assertEquals("가상 문장을 씁니다. ", request.input)
        assertNotNull(store.receiveAiProposal(request.token, "가상의 문장을 씁니다."))
        assertTrue(store.applyAiProofread(request.token))
        val revised = store.state.activeNote!!.body
        assertEquals(body.substring(0, start) + "가상의 문장을 씁니다. ", revised)
        assertEquals(writes, storage.writes)
    }

    @Test fun validatorHandlesMaximumSizedProofread() {
        val input = "회의때 자료를 준비 했다. ".repeat(1_000).take(16_000)
        val output = input.replace("회의때", "회의 때").replace("준비 했다", "준비했다")
        assertTrue(proofread(input, output) is NoteAiValidation.Accepted)
    }

    @Test fun emojiSequencesSurviveApplyByteForByte() {
        val emoji = "👨‍👩‍👧 🇰🇷 👍🏽 ❤️ 1️⃣ "
        val body = emoji + "가족 여행을 다녀 왔다" + " 🇯🇵"
        val (store, storage) = storeWith(body)
        val start = emoji.length
        val end = start + "가족 여행을 다녀 왔다".length
        val request = assertNotNull(store.beginAiEdit(start, end, NoteAiOperation.PROOFREAD))
        assertNotNull(store.receiveAiProposal(request.token, "가족 여행을 다녀왔다"))
        assertTrue(store.applyAiProofread(request.token))
        assertEquals(emoji + "가족 여행을 다녀왔다 🇯🇵", store.state.activeNote!!.body)
        assertTrue(store.saveNote())
        assertEquals(emoji + "가족 여행을 다녀왔다 🇯🇵", NotesStore(storage).state.notes.single().body)
    }

    @Test fun selectionSplittingSurrogatePairIsRefused() {
        val (store, _) = storeWith("😀가상")
        assertNull(store.beginAiEdit(1, 3, NoteAiOperation.PROOFREAD))
        assertNull(store.beginAiEdit(0, 1, NoteAiOperation.PROOFREAD))
    }

    @Test fun skinToneOrFlagRemovalIsRejected() {
        assertEquals(NoteAiValidation.Rejected(NoteAiRejection.PROTECTED_CHANGED),
            proofread("좋아요 👍🏽 확인 했어요", "좋아요 👍 확인했어요"))
        assertEquals(NoteAiValidation.Rejected(NoteAiRejection.PROTECTED_CHANGED),
            proofread("🇰🇷 팀 응원 해요", "팀 응원해요"))
    }

    @Test fun specialCharactersAndEmojiSeedFromChecklist() {
        val input = "👨‍👩‍👧 🇰🇷 ❤️ <b>&amp;</b> %s \${x} 확인 해요"
        val output = "👨‍👩‍👧 🇰🇷 ❤️ <b>&amp;</b> %s \${x} 확인해요"
        assertEquals(NoteAiValidation.Accepted(output), proofread(input, output))
    }

    @Test fun duplicateResponsesAndApplyAreIgnored() {
        val (store, _) = storeWith("회의때 자료 준비")
        val request = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        assertNotNull(store.receiveAiProposal(request.token, "회의 때"))
        assertNull(store.receiveAiProposal(request.token, "회의 때에"))
        assertTrue(store.applyAiProofread(request.token))
        assertFalse(store.applyAiProofread(request.token))
        assertEquals("회의 때 자료 준비", store.state.activeNote!!.body)
        assertTrue(store.undoAiProofread())
        assertFalse(store.undoAiProofread())
        assertEquals("회의때 자료 준비", store.state.activeNote!!.body)
        assertFalse(store.state.hasUnsavedChanges)
    }

    @Test fun editThatReturnsToSameTextStillDropsLateResponse() {
        val (store, _) = storeWith("회의때 자료 준비")
        val id = store.state.activeNote!!.id
        val request = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        store.updateNote(id, "가상 메모", "회의때 자료 준비!")
        store.updateNote(id, "가상 메모", "회의때 자료 준비")
        assertNull(store.receiveAiProposal(request.token, "회의 때"))
        assertFalse(store.applyAiProofread(request.token))
    }

    @Test fun titleEditPinDeleteAndSaveDuringInferenceDropResponse() {
        val (store, storage) = storeWith("회의때 자료 준비")
        val id = store.state.activeNote!!.id
        var request = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        store.updateNote(id, "다른 제목", "회의때 자료 준비")
        assertNull(store.receiveAiProposal(request.token, "회의 때"))

        request = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        assertTrue(store.saveNote())
        assertNull(store.receiveAiProposal(request.token, "회의 때"))

        request = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        store.togglePinned(id)
        assertNull(store.receiveAiProposal(request.token, "회의 때"))

        request = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        store.deleteNote(id)
        assertNull(store.receiveAiProposal(request.token, "회의 때"))
        store.undoDelete()
        assertNull(store.receiveAiProposal(request.token, "회의 때"))
        assertEquals("회의때 자료 준비", NotesStore(storage).state.notes.single().body)
    }

    @Test fun noAiPathWritesStorage() {
        val (store, storage) = storeWith("3월 15일 회의때 자료 준비 했다")
        val snapshot = storage.data
        val writes = storage.writes
        val len = store.state.activeNote!!.body.length
        // rejected
        var r = assertNotNull(store.beginAiEdit(0, len, NoteAiOperation.PROOFREAD))
        store.receiveAiProposal(r.token, "3월 16일 회의 때 자료 준비했다")
        // summary preview
        r = assertNotNull(store.beginAiEdit(0, len, NoteAiOperation.SUMMARIZE))
        store.receiveAiProposal(r.token, "3월 15일 회의 준비")
        assertFalse(store.applyAiProofread(r.token))
        // extract tasks preview
        r = assertNotNull(store.beginAiEdit(0, len, NoteAiOperation.EXTRACT_TASKS))
        store.receiveAiProposal(r.token, "- [ ] 자료 준비")
        // apply + undo + apply + cancel
        r = assertNotNull(store.beginAiEdit(0, len, NoteAiOperation.PROOFREAD))
        assertNotNull(store.receiveAiProposal(r.token, "3월 15일 회의 때 자료 준비했다"))
        assertTrue(store.applyAiProofread(r.token))
        assertTrue(store.undoAiProofread())
        r = assertNotNull(store.beginAiEdit(0, len, NoteAiOperation.PROOFREAD))
        assertNotNull(store.receiveAiProposal(r.token, "3월 15일 회의 때 자료 준비했다"))
        assertTrue(store.applyAiProofread(r.token))
        store.cancelAiEdit()
        assertEquals(writes, storage.writes)
        assertEquals(snapshot, storage.data)
        assertTrue(store.state.hasUnsavedChanges)
        // Exported backup reflects only persisted notes, never the AI-applied draft.
        assertEquals(snapshot, store.exportBackup())
        // Discarding the draft restores the persisted original.
        store.cancelEdit()
        assertEquals("3월 15일 회의때 자료 준비 했다", store.state.activeNote!!.body)
    }

    @Test fun backupRoundTripAfterAiApply() {
        val body = "👨‍👩‍👧 가상 메모\r\n- [ ] 보고서 작성 하기\r\n- [x] 완료 🇰🇷"
        val (store, _) = storeWith(body)
        val start = body.indexOf("보고서")
        val end = start + "보고서 작성 하기".length
        val r = assertNotNull(store.beginAiEdit(start, end, NoteAiOperation.PROOFREAD))
        assertNotNull(store.receiveAiProposal(r.token, "보고서 작성하기"))
        assertTrue(store.applyAiProofread(r.token))
        assertTrue(store.saveNote())
        val expected = "👨‍👩‍👧 가상 메모\r\n- [ ] 보고서 작성하기\r\n- [x] 완료 🇰🇷"
        val backup = store.exportBackup()

        val restoredStorage = MemoryStorage()
        val restored = NotesStore(restoredStorage)
        restored.importBackup(backup)
        val note = restored.state.notes.single()
        assertEquals(expected, note.body)
        assertEquals(store.state.notes.single(), note)
        assertEquals(listOf("보고서 작성하기"), restored.weeklyTasks(0, Long.MAX_VALUE).map { it.text })
        // Importing the same backup again adds nothing and overwrites nothing.
        restored.importBackup(backup)
        assertEquals(listOf(note), restored.state.notes)
    }

    @Test fun searchSeesSavedAiEditOnly() {
        val (store, _) = storeWith("회의때 자료 준비")
        val r = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        assertNotNull(store.receiveAiProposal(r.token, "회의 때"))
        assertTrue(store.applyAiProofread(r.token))
        store.setQuery("회의 때")
        assertTrue(store.state.visibleNotes.isEmpty())
        assertTrue(store.saveNote())
        assertEquals(1, store.state.visibleNotes.size)
        store.setQuery("회의때")
        assertTrue(store.state.visibleNotes.isEmpty())
    }

    @Test fun selectionEndingBetweenCrAndLfKeepsLineBreak() {
        val body = "가나 다라 했다\r\n마바"
        val (store, _) = storeWith(body)
        val end = body.indexOf('\n') // after \r, before \n
        val r = assertNotNull(store.beginAiEdit(0, end, NoteAiOperation.PROOFREAD))
        assertNotNull(store.receiveAiProposal(r.token, "가나다라 했다"))
        assertTrue(store.applyAiProofread(r.token))
        assertEquals("가나다라 했다\r\n마바", store.state.activeNote!!.body)
    }

    @Test fun loadFailureBlocksAiFlow() {
        val storage = object : NotesStorage {
            override fun read(): String? = "not json"
            override fun write(content: String) = error("must not write")
        }
        val store = NotesStore(storage)
        assertTrue(store.state.loadFailed)
        assertNull(store.beginAiEdit(0, 1, NoteAiOperation.PROOFREAD))
        assertNull(store.receiveAiProposal(1, "가"))
        assertFalse(store.applyAiProofread(1))
        assertFalse(store.undoAiProofread())
    }
}
