package com.stillnote.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regression tests for the 13 findings of the external (ChatGPT) QA review, plus guards that valid
 * Korean corrections and summaries are still accepted. Synthetic data only.
 */
class NoteAiExternalQaRegressionTest {
    private fun proofread(input: String, output: String) =
        NoteAiResponseValidator.validate(NoteAiOperation.PROOFREAD, input, output)

    private fun summarize(input: String, output: String) =
        NoteAiResponseValidator.validate(NoteAiOperation.SUMMARIZE, input, output)

    private fun rejected(reason: NoteAiRejection) = NoteAiValidation.Rejected(reason)
    private fun accepted(v: NoteAiValidation) = v is NoteAiValidation.Accepted

    private val summarySource =
        "가상 팀 회의는 3월 15일 오후 2시에 열렸고, 다음 회의는 4월 2일로 잡았다. 김민수 씨가 발표를 맡았으며 " +
            "출시 일정은 아직 미확정이다. 예산 변동은 -5%로 기록했고 기능 취소는 하지 않기로 했다."

    // 1. 음수 부호 유실
    @Test fun p1NegativeSignLossIsRejected() {
        assertEquals(rejected(NoteAiRejection.PROTECTED_CHANGED), proofread("기온이 -5도 까지 내려 갔다", "기온이 5도까지 내려갔다"))
        assertEquals(rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(summarySource, "예산 변동 5%"))
        assertTrue(accepted(summarize(summarySource, "예산 변동 -5%")))
    }

    // 2. 소수점 변경
    @Test fun p1DecimalSeparatorChangeIsRejected() {
        assertEquals(rejected(NoteAiRejection.PROTECTED_CHANGED), proofread("비율은 1.25 배 였다", "비율은 1,25배였다"))
        assertEquals(rejected(NoteAiRejection.PROTECTED_CHANGED), proofread("농도는 0.05% 로 맞춘다", "농도는 0.5%로 맞춘다"))
    }

    // 3. 숫자 앞자리 유실
    @Test fun p1LeadingZeroLossIsRejected() {
        assertEquals(rejected(NoteAiRejection.PROTECTED_CHANGED), proofread("코드 0012 를 입력 하세요", "코드 12를 입력하세요"))
    }

    // 4. 한글 URL 변경
    @Test fun p1KoreanUrlChangeIsRejectedButParticleSpacingAllowed() {
        assertEquals(rejected(NoteAiRejection.PROTECTED_CHANGED),
            proofread("https://ko.wikipedia.org/wiki/서울 참고 하세요", "https://ko.wikipedia.org/wiki/서을 참고하세요"))
        assertEquals(rejected(NoteAiRejection.PROTECTED_CHANGED),
            proofread("https://예시.한국/가이드 참고 하세요", "https://예시.한국/가이두 참고하세요"))
        assertTrue(accepted(proofread("https://ko.wikipedia.org/wiki/서울 에서 확인 하세요",
            "https://ko.wikipedia.org/wiki/서울에서 확인하세요")))
    }

    // 5. 한글 자모 분리 (NFD 조합형)
    @Test fun p1SelectionCannotSplitConjoiningJamo() {
        val session = NoteAiEditSession()
        val nfd = "한글 메모" // 한글 in conjoining jamo
        val note = Note("a", "", nfd, 1, 1)
        assertNull(session.begin(note, 0, 1, NoteAiOperation.PROOFREAD)) // L | V
        assertNull(session.begin(note, 0, 2, NoteAiOperation.PROOFREAD)) // LV | T
        assertNotNull(session.begin(note, 0, 3, NoteAiOperation.PROOFREAD)) // whole syllable 한
        val precomposedT = Note("b", "", "한ᆫ 끝", 1, 1) // syllable + trailing jamo
        assertNull(session.begin(precomposedT, 0, 1, NoteAiOperation.PROOFREAD))
    }

    // 6. 결합 문자 분리
    @Test fun p1SelectionCannotSplitCombiningMarks() {
        val session = NoteAiEditSession()
        val note = Note("a", "", "café 메뉴 a⃝", 1, 1)
        assertNull(session.begin(note, 0, 4, NoteAiOperation.PROOFREAD)) // before U+0301
        assertNotNull(session.begin(note, 0, 5, NoteAiOperation.PROOFREAD))
        assertNull(session.begin(note, 9, 10, NoteAiOperation.PROOFREAD)) // before enclosing mark
    }

    // 7. 사람 이름 변경
    @Test fun p1PersonNameChangeIsRejected() {
        assertEquals(rejected(NoteAiRejection.MEANING_CHANGED), proofread("김민수 씨가 자료를 보냇다", "김민서 씨가 자료를 보냈다"))
        assertEquals(rejected(NoteAiRejection.MEANING_CHANGED), proofread("Jisoo 와 회의 했다", "Jisu와 회의했다"))
        assertTrue(accepted(proofread("김민수씨가 자료를 보냇다", "김민수 씨가 자료를 보냈다")))
    }

    // 8. 부정문 의미 반전
    @Test fun p1NegationFlipIsRejected() {
        assertEquals(rejected(NoteAiRejection.MEANING_CHANGED), proofread("예약은 취소 안 함", "예약은 취소함"))
        assertEquals(rejected(NoteAiRejection.MEANING_CHANGED), proofread("오늘은 못 간다고 햇다", "오늘은 간다고 했다"))
        assertEquals(rejected(NoteAiRejection.MEANING_CHANGED), proofread("문제가 없엇다", "문제가 있었다"))
        // Spacing and 안/않 spelling fixes keep the negation.
        assertTrue(accepted(proofread("그건 안되요", "그건 안 돼요")))
        assertTrue(accepted(proofread("하지않았다", "하지 않았다")))
    }

    // 9. 요약 날짜 왜곡 (재조합)
    @Test fun p1SummaryRecombinedDateIsRejected() {
        assertEquals(rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(summarySource, "3월 2일 회의"))
        assertEquals(rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(summarySource, "4월 15일 다음 회의"))
        assertEquals(rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(summarySource, "3월 15일 오후 3시 회의"))
        assertTrue(accepted(summarize(summarySource, "3월 15일 14시 회의, 다음은 4월 2일")))
    }

    // 10. 요약 인물 변경
    @Test fun p1SummaryPersonChangeIsRejected() {
        assertEquals(rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(summarySource, "박민수 씨가 발표"))
        assertTrue(accepted(summarize(summarySource, "김민수 씨가 발표, 출시 일정 미확정")))
    }

    // 11. 요약 사실 왜곡 (미확정 → 확정, 부정 누락)
    @Test fun p1SummaryCertaintyAndNegationFlipIsRejected() {
        assertEquals(rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(summarySource, "출시 일정 확정"))
        assertEquals(rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(summarySource, "기능 취소하기로 함"))
        assertTrue(accepted(summarize(summarySource, "출시 일정 미확정, 기능 취소는 하지 않음")))
    }

    // 12. 요약 숫자 부호 변경 (see also 1)
    @Test fun p1SummarySignChangeIsRejected() {
        val source = "가상 측정값은 영하 기준 -12도였고, 이후 3일 동안 기록을 계속 남기기로 팀원들이 합의했다."
        assertEquals(rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(source, "측정값 12도, 3일 기록"))
        assertTrue(accepted(summarize(source, "측정값 -12도, 3일 기록")))
    }

    // 13. 서식 문자 변경
    @Test fun p2FormatPlaceholderChangeIsRejected() {
        for ((input, bad) in listOf(
            "%s 님 반갑 습니다" to "%d 님 반갑습니다",
            "{name} 님께 보냄 니다" to "{이름} 님께 보냅니다",
            "\${count}개 남앗다" to "\${total}개 남았다",
            "%1\$s 와 %2\$s 비교" to "%2\$s와 %1\$s 비교",
        )) assertEquals(rejected(NoteAiRejection.PROTECTED_CHANGED), proofread(input, bad), input)
        assertTrue(accepted(proofread("%s 님 반갑 습니다", "%s 님 반갑습니다")))
    }

    // False-positive guards: realistic valid corrections stay accepted.
    @Test fun validKoreanCorrectionsStayAccepted() {
        for ((input, output) in listOf(
            "내일 회의때 자료를 준비 해야되요." to "내일 회의 때 자료를 준비해야 돼요.",
            "어의없게 금새 끝났다" to "어이없게 금세 끝났다",
            "2026.12.5 회의를 했다" to "2026. 12. 5. 회의를 했다",
            "1,2,3번 항목 확인 했다" to "1, 2, 3번 항목 확인했다",
            "오늘 기분 😀👍 좋았 다" to "오늘 기분 😀 👍 좋았다",
            "- [ ] 보고서 작성 하기" to "- [ ] 보고서 작성하기",
            "10시30분에 만나요 ⏰" to "10시 30분에 만나요 ⏰",
            "웬지 됬다" to "왠지 됐다",
        )) assertTrue(accepted(proofread(input, output)), input)
    }

    @Test fun validSummariesStayAccepted() {
        val source = "가상 팀은 2026.12.05에 회의를 하고 14:30부터 세 가지 업무를 나누었다. Android와 iOS 담당은 " +
            "각각 두 명이며, 최종 검토는 다음 주에 진행한다."
        assertTrue(accepted(summarize(source, "12월 5일 14시 30분 회의, 업무 3가지, Android·iOS 각 2명")))
        assertTrue(accepted(summarize(source, "2026년 12월 5일 회의")))
        assertEquals(rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(source, "12월 6일 회의"))
        assertEquals(rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(source, "Windows 담당 2명"))
    }

    // Android and iOS adapters validate first and the store validates again: must be stable.
    @Test fun validationIsIdempotentAcrossAdapterAndStore() {
        for ((op, input, raw) in listOf(
            Triple(NoteAiOperation.PROOFREAD, "  회의때 자료 준비\r\n", "교정 결과: \"회의 때 자료 준비\""),
            Triple(NoteAiOperation.PROOFREAD, "3월 15일 회의 😀 했다", "```\n3월 15일 회의 😀 했다.\n```"),
            Triple(NoteAiOperation.SUMMARIZE, summarySource, "요약: 3월 15일 회의, 김민수 씨 발표"),
        )) {
            val first = NoteAiResponseValidator.validate(op, input, raw)
            val text = (first as NoteAiValidation.Accepted).text
            assertEquals(first, NoteAiResponseValidator.validate(op, input, text), raw)
        }
    }
}
