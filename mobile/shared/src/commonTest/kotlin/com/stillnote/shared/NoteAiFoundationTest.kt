package com.stillnote.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFailsWith

class NoteAiFoundationTest {
    private fun note(body: String = "앞 문장 뒷", id: String = "a", created: Long = 10) =
        Note(id, "제목", body, created, created)

    @Test fun applyOnlyAfterReviewAndUndoOnce() {
        val session = NoteAiEditSession()
        val original = note()
        val request = assertNotNull(session.begin(original, 2, 4, NoteAiOperation.PROOFREAD))
        assertEquals("문장", request.input)
        assertNull(session.applyProofread(request.token, original))
        assertNotNull(session.receive(request.token, original, "수정"))
        assertNull(session.receive(request.token, original, "중복"))
        val changed = assertNotNull(session.applyProofread(request.token, original))
        assertEquals("앞 수정 뒷", changed.body)
        assertEquals(original.title, changed.title)
        assertEquals(original, session.undo(changed))
        assertNull(session.undo(changed))
        assertNull(session.applyProofread(request.token, original))
    }

    @Test fun staleResponsesAndOtherNotesAreRejected() {
        val session = NoteAiEditSession()
        val original = note()
        val first = assertNotNull(session.begin(original, 2, 4, NoteAiOperation.PROOFREAD))
        val second = assertNotNull(session.begin(original, 2, 4, NoteAiOperation.PROOFREAD))
        assertNull(session.receive(first.token, original, "수정"))
        assertNull(session.receive(second.token, original.copy(id = "b"), "수정"))
        assertNull(session.receive(second.token, original.copy(body = "변경"), "수정"))
        assertNotNull(session.receive(second.token, original, "수정"))
        assertNull(session.applyProofread(second.token, original.copy(title = "변경")))
        session.invalidate()
        assertNull(session.applyProofread(second.token, original))
    }

    @Test fun invalidationRejectsResponseEvenIfTextReturnsToOriginal() {
        val session = NoteAiEditSession()
        val original = note()
        val request = assertNotNull(session.begin(original, 2, 4, NoteAiOperation.PROOFREAD))
        session.invalidate()
        assertNull(session.receive(request.token, original, "수정"))
    }

    @Test fun invalidSelectionsAndBlankOutputAreRejected() {
        val session = NoteAiEditSession()
        val original = note("가😀나")
        assertNull(session.begin(original, 1, 2, NoteAiOperation.PROOFREAD))
        assertNull(session.begin(original, -1, 1, NoteAiOperation.PROOFREAD))
        assertNull(session.begin(original, 0, 5, NoteAiOperation.PROOFREAD))
        assertNull(session.begin(original, 2, 2, NoteAiOperation.PROOFREAD))
        val request = assertNotNull(session.begin(original, 1, 3, NoteAiOperation.PROOFREAD))
        assertEquals("😀", request.input)
        assertNull(session.receive(request.token, original, " "))
        assertNull(session.applyProofread(request.token, original))
    }

    @Test fun summariesAndTasksCannotReplaceOriginal() {
        for (operation in listOf(NoteAiOperation.SUMMARIZE, NoteAiOperation.EXTRACT_TASKS)) {
            val session = NoteAiEditSession()
            val original = note()
            val request = assertNotNull(session.begin(original, 2, 4, operation))
            assertNotNull(session.receive(request.token, original, "제안"))
            assertNull(session.applyProofread(request.token, original))
        }
    }

    @Test fun undoDoesNotOverwriteInterveningEdit() {
        val session = NoteAiEditSession()
        val original = note()
        val request = assertNotNull(session.begin(original, 2, 4, NoteAiOperation.PROOFREAD))
        assertNotNull(session.receive(request.token, original, "수정"))
        val changed = assertNotNull(session.applyProofread(request.token, original))
        assertNull(session.undo(changed.copy(body = "다른 내용")))
    }

    @Test fun weeklyTasksRespectCreationTimeAndCompletedItems() {
        val notes = listOf(
            note("- [ ] 다음 주", "end", 20),
            note("- [ ] 이전 주", "old", 9),
            note("일반 메모\n- [ ] 회의 준비\n- [x] 완료\n* [ ] 보고서\n- [ ]   ", "a", 10),
            note("+ [ ] 이메일", "b", 19),
        )
        val tasks = WeeklyNoteTasks.collect(notes, 10, 20)
        assertEquals(listOf("회의 준비", "보고서", "이메일"), tasks.map { it.text })
        assertEquals(listOf(1, 3, 0), tasks.map { it.lineIndex })
        assertEquals("- [ ] 이메일\n- [ ] 회의 준비",
            WeeklyNoteTasks.draftBody(listOf(tasks[2], tasks[0], tasks[2])))
        assertFailsWith<IllegalArgumentException> { WeeklyNoteTasks.collect(notes, 20, 20) }
    }

    @Test fun taskMarkingPreservesCompletedItemsAndLineEndings() {
        val original = "회의 준비\r\n\r\n  * 보고서\n- [x] 완료\n- [ ] 확인\n  \n이메일"
        val expected = "- [ ] 회의 준비\r\n\r\n  - [ ] 보고서\n- [x] 완료\n- [ ] 확인\n  \n- [ ] 이메일"
        val marked = WeeklyNoteTasks.markBodyAsTasks(original)
        assertEquals(expected, marked)
        assertEquals(marked, WeeklyNoteTasks.markBodyAsTasks(marked))
        assertEquals(" \r\n\t", WeeklyNoteTasks.markBodyAsTasks(" \r\n\t"))
    }
}
