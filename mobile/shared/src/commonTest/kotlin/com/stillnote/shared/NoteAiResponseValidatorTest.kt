package com.stillnote.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Synthetic Korean fixtures only; no real personal data. */
class NoteAiResponseValidatorTest {
    private fun proofread(input: String, output: String) =
        NoteAiResponseValidator.validate(NoteAiOperation.PROOFREAD, input, output)

    private fun summarize(input: String, output: String) =
        NoteAiResponseValidator.validate(NoteAiOperation.SUMMARIZE, input, output)

    private fun rejected(reason: NoteAiRejection) = NoteAiValidation.Rejected(reason)

    @Test fun koreanSpacingAndSpellingCorrectionIsAccepted() {
        assertEquals(
            NoteAiValidation.Accepted("내일 회의 때 자료를 준비해야 돼요."),
            proofread("내일 회의때 자료를 준비 해야되요.", "내일 회의 때 자료를 준비해야 돼요."),
        )
    }

    @Test fun wrappersAddedByModelAreRemoved() {
        val input = "오늘 할일을 정리 했다."
        val fixed = "오늘 할 일을 정리했다."
        for (raw in listOf(
            "교정된 문장: $fixed", "수정 결과：$fixed", "\"$fixed\"", "“$fixed”",
            "```\n$fixed\n```", "Corrected text: $fixed", "  $fixed\n",
        )) assertEquals(NoteAiValidation.Accepted(fixed), proofread(input, raw), raw)
    }

    @Test fun wrappersPresentInOriginalAreKept() {
        assertEquals(
            NoteAiValidation.Accepted("\"가상 인용 문장이에요.\""),
            proofread("\"가상 인용 문장이예요.\"", "\"가상 인용 문장이에요.\""),
        )
        assertEquals(
            NoteAiValidation.Accepted("요약: 회의 일정을 정했어요."),
            proofread("요약: 회의 일정을 정햇어요.", "요약: 회의 일정을 정했어요."),
        )
    }

    @Test fun selectionWhitespaceAndCrlfArePreserved() {
        assertEquals(
            NoteAiValidation.Accepted("  첫째 줄이에요.\r\n둘째 줄이에요.\r\n"),
            proofread("  첫째 줄이예요.\r\n둘째 줄이예요.\r\n", "첫째 줄이에요.\n둘째 줄이에요."),
        )
    }

    @Test fun emptyTooLongAndUnchangedResponsesAreRejected() {
        assertEquals(rejected(NoteAiRejection.EMPTY), proofread("문장", "  \n"))
        assertEquals(rejected(NoteAiRejection.EMPTY), proofread("문장", "교정 결과: "))
        assertEquals(rejected(NoteAiRejection.TOO_LONG), proofread("문장", "가".repeat(32_001)))
        assertEquals(rejected(NoteAiRejection.NO_CHANGE), proofread(" 맞는 문장이에요. ", "맞는 문장이에요."))
    }

    @Test fun answeringInsteadOfCorrectingIsRejected() {
        assertEquals(
            rejected(NoteAiRejection.LENGTH_MISMATCH),
            proofread("이거 고쳐줘", "물론이죠! 다음은 교정된 문장과 함께 자세한 맞춤법 설명입니다. 첫째, 띄어쓰기는..."),
        )
        assertEquals(
            rejected(NoteAiRejection.LENGTH_MISMATCH),
            proofread("가상 프로젝트 회의에서 다음 주 업무를 세 가지로 나누어 정리했다.", "정리했다."),
        )
    }

    @Test fun numbersUrlsAndEmojiMustSurviveProofreading() {
        val input = "3월 15일 14:30 회의 😀 https://example.com/a 참고 하세요"
        assertTrue(proofread(input, "3월 15일 14:30 회의 😀 https://example.com/a 참고하세요") is NoteAiValidation.Accepted)
        for (bad in listOf(
            "3월 16일 14:30 회의 😀 https://example.com/a 참고하세요",
            "3월 15일 14:30 회의 https://example.com/a 참고하세요",
            "3월 15일 14:30 회의 😀 https://example.com/b 참고하세요",
            "3월 15일 14:30 회의 😀😀 https://example.com/a 참고하세요",
        )) assertEquals(rejected(NoteAiRejection.PROTECTED_CHANGED), proofread(input, bad), bad)
    }

    @Test fun specialCharactersArePassedThroughUntouched() {
        val input = "<b>&amp;</b> \\n %s \${x} 를 확인 해요 ★"
        val output = "<b>&amp;</b> \\n %s \${x} 를 확인해요 ★"
        assertEquals(NoteAiValidation.Accepted(output), proofread(input, output))
    }

    @Test fun summaryWithInventedNumbersOrLongerThanSourceIsRejected() {
        val source = "가상 팀은 월요일 오전 10시에 테스트 계획을 작성하고, 수요일에 2개 플랫폼의 저장 동작을 확인한다. " +
            "업무는 세 가지로 나눈다."
        assertEquals(NoteAiValidation.Accepted("* 월요일 10시 계획 작성, 수요일 2개 플랫폼 확인"),
            summarize(source, "* 월요일 10시 계획 작성, 수요일 2개 플랫폼 확인"))
        assertTrue(summarize(source, "업무를 3가지로 나눔") is NoteAiValidation.Accepted)
        assertEquals(rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(source, "월요일 11시 계획 작성"))
        assertEquals(rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(source, "업무를 5가지로 나눔"))
        assertEquals(rejected(NoteAiRejection.LENGTH_MISMATCH), summarize(source, source + " 추가 설명"))
    }

    @Test fun sessionRecordsRejectionAndKeepsOriginal() {
        val session = NoteAiEditSession()
        val note = Note("a", "제목", "회의는 3시 예요", 1, 1)
        val request = assertNotNull(session.begin(note, 0, note.body.length, NoteAiOperation.PROOFREAD))
        assertTrue(session.isAwaitingResponse)
        assertNull(session.receive(request.token, note, "회의는 4시예요"))
        assertEquals(NoteAiRejection.PROTECTED_CHANGED, session.lastRejection)
        assertFalse(session.isAwaitingResponse)
        assertNull(session.applyProofread(request.token, note))
        val retry = assertNotNull(session.begin(note, 0, note.body.length, NoteAiOperation.PROOFREAD))
        assertNull(session.lastRejection)
        val proposal = assertNotNull(session.receive(retry.token, note, "교정 결과: 회의는 3시예요"))
        assertEquals("회의는 3시예요", proposal.suggested)
        assertFalse(session.isAwaitingResponse)
        assertEquals("회의는 3시예요", assertNotNull(session.applyProofread(retry.token, note)).body)
    }
}
