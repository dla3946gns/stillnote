package com.stillnote.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regression tests for defects found in independent QA review (each failed before its fix).
 * Synthetic data only.
 */
class NoteAiQaRegressionTest {
    private class MemoryStorage : NotesStorage {
        var data: String? = null
        override fun read(): String? = data
        override fun write(content: String) { data = content }
    }

    private fun proofread(input: String, output: String) =
        NoteAiResponseValidator.validate(NoteAiOperation.PROOFREAD, input, output)

    private fun summarize(input: String, output: String) =
        NoteAiResponseValidator.validate(NoteAiOperation.SUMMARIZE, input, output)

    private val protectedChanged = NoteAiValidation.Rejected(NoteAiRejection.PROTECTED_CHANGED)

    // ---- False positives: valid Korean corrections rejected ----

    @Test fun particleAttachedToUrlIsAccepted() {
        val output = "https://example.com/a에서 확인하세요"
        assertEquals(NoteAiValidation.Accepted(output), proofread("https://example.com/a 에서 확인 하세요", output))
    }

    @Test fun commaSpacingBetweenNumbersIsAccepted() {
        val output = "1, 2, 3번 항목을 확인했다"
        assertEquals(NoteAiValidation.Accepted(output), proofread("1,2,3번 항목을 확인 했다", output))
    }

    @Test fun koreanStandardDateSpacingIsAccepted() {
        val output = "2026. 12. 5. 회의를 했다"
        assertEquals(NoteAiValidation.Accepted(output), proofread("2026.12.5 회의를 했다", output))
    }

    @Test fun summaryRestatingTimeIsAccepted() {
        val source = "가상 팀 회의는 14:30에 시작하고 발표 자료와 테스트 계획을 함께 검토한 뒤 다음 일정을 정한다."
        assertTrue(summarize(source, "14시 30분 회의에서 자료 검토") is NoteAiValidation.Accepted)
    }

    // ---- False negatives: harmful changes accepted ----

    @Test fun swappedNumbersAreRejected() {
        assertEquals(protectedChanged, proofread("3월 15일 회의 했다", "15월 3일 회의했다"))
    }

    @Test fun zwjRemovalBreakingFamilyEmojiIsRejected() {
        assertEquals(protectedChanged, proofread("가족 👨‍👩‍👧 사진 보냈다 ", "가족 👨👩👧 사진 보냈다."))
    }

    @Test fun variationSelectorRemovalIsRejected() {
        assertEquals(protectedChanged, proofread("고마워 ❤️ 정말 고마워 요", "고마워 ❤ 정말 고마워요"))
    }

    @Test fun reorderedFlagIsRejected() {
        assertEquals(protectedChanged, proofread("🇰🇷 팀 응원 해요", "🇷🇰 팀 응원해요"))
    }

    @Test fun shortSelectionAnsweredInsteadOfCorrectedIsRejected() {
        assertEquals(
            NoteAiValidation.Rejected(NoteAiRejection.LENGTH_MISMATCH),
            proofread("됬다", "됬다는 됐다로 고쳐야 합니다."),
        )
    }

    @Test fun markdownTaskMarkerRemovalIsRejected() {
        val result = proofread("- [ ] 보고서 작성 하기", "보고서 작성하기")
        assertTrue(result is NoteAiValidation.Rejected, "task marker dropped but accepted: $result")
    }

    @Test fun commonWordsDoNotLicenseInventedSummaryNumbers() {
        // "열심히" and "한국" must not count as spelled-out 10 and 1.
        val source = "가상 팀은 한국 지사와 함께 열심히 자료를 정리했고 다음 주에 검토 회의를 열기로 했다."
        assertEquals(NoteAiValidation.Rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(source, "자료 10건 정리"))
        assertEquals(NoteAiValidation.Rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(source, "1개 지사와 정리"))
    }

    // ---- Wrapper / whitespace handling ----

    @Test fun curlyQuoteConversionDoesNotStripRealQuotes() {
        val result = proofread("\"가상\"과 \"예시\"를 비교 했다\"", "“가상”과 “예시”를 비교했다”")
        // input ends with a stray quote so is not treated as wrapped; output must not lose its first/last quote
        assertNotEquals<NoteAiValidation>(NoteAiValidation.Accepted("가상”과 “예시”를 비교했다"), result)
    }

    @Test fun lineEndingOnlyChangeIsNoChange() {
        assertEquals(
            NoteAiValidation.Rejected(NoteAiRejection.NO_CHANGE),
            proofread("가상 첫 줄이에요.\r\n둘째 줄이에요.", "가상 첫 줄이에요.\n둘째 줄이에요."),
        )
    }

    @Test fun mixedLineEndingsArePreserved() {
        assertEquals(
            NoteAiValidation.Accepted("첫 줄이에요\n둘째 줄이에요\r\n셋째"),
            proofread("첫 줄이예요\n둘째 줄이예요\r\n셋째", "첫 줄이에요\n둘째 줄이에요\n셋째"),
        )
    }

    @Test fun selectionInsideZwjSequenceIsRefused() {
        val session = NoteAiEditSession()
        val note = Note("a", "", "👨‍👩‍👧 가족", 1, 1)
        // offset 2 is after 👨 but before the ZWJ: a valid surrogate boundary inside one grapheme
        assertNull(session.begin(note, 0, 2, NoteAiOperation.PROOFREAD))
    }

    // ---- Session / store ----

    @Test fun cancellingLaterRunKeepsUndoOfAppliedProofread() {
        val store = NotesStore(MemoryStorage())
        val id = assertNotNull(store.createNote())
        store.updateNote(id, "가상", "회의때 자료 준비")
        assertTrue(store.saveNote())
        val r = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        assertNotNull(store.receiveAiProposal(r.token, "회의 때"))
        assertTrue(store.applyAiProofread(r.token))
        assertTrue(store.canUndoAiProofread())
        assertNotNull(store.beginAiEdit(0, 4, NoteAiOperation.SUMMARIZE))
        store.cancelAiEdit() // user cancels the new run / dismisses its preview
        assertTrue(store.canUndoAiProofread(), "undo of the earlier apply was silently discarded")
    }
}
