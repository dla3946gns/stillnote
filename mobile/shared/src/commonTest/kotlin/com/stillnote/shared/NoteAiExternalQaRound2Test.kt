package com.stillnote.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Regression tests for the 8 findings of the second external (ChatGPT) QA round. Each item pairs the
 * failing case with a valid correction or summary that must stay accepted. Synthetic data only.
 */
class NoteAiExternalQaRound2Test {
    private fun proofread(input: String, output: String) =
        NoteAiResponseValidator.validate(NoteAiOperation.PROOFREAD, input, output)

    private fun summarize(input: String, output: String) =
        NoteAiResponseValidator.validate(NoteAiOperation.SUMMARIZE, input, output)

    private fun rejected(reason: NoteAiRejection) = NoteAiValidation.Rejected(reason)
    private fun accepted(v: NoteAiValidation) = v is NoteAiValidation.Accepted
    private val unsupported = rejected(NoteAiRejection.UNSUPPORTED_FACT)

    // 1. 존칭 없는 이름의 요약 왜곡
    @Test fun bareNameSubstitutionInSummaryIsRejected() {
        val source = "가상 프로젝트에서 김민수가 발표를 맡고 이영희는 테스트 계획을 정리하기로 했으며 다음 주에 결과를 공유한다."
        assertEquals(unsupported, summarize(source, "박민수가 발표, 이영희는 테스트 계획"))
        assertEquals(unsupported, summarize(source, "김민서가 발표 담당"))
        assertTrue(accepted(summarize(source, "김민수가 발표, 이영희는 테스트 계획 정리")))
        assertTrue(accepted(summarize(source, "발표와 테스트 계획을 나눠 맡고 다음 주 결과 공유")))
        val solo = "가상 회의에서 김민수가 발표 자료를 준비했고 팀원들은 다음 일정과 역할을 함께 검토하기로 했다."
        assertEquals(unsupported, summarize(solo, "최지훈이 발표 자료 준비"))
    }

    // 2. 연도 검증
    @Test fun yearChangeIsRejected() {
        val source = "가상 팀은 2026년 12월 5일에 회의를 열고 2026.12.20까지 테스트 결과를 정리하기로 한 일정을 확인했다."
        assertEquals(unsupported, summarize(source, "2027년 12월 5일 회의"))
        assertEquals(unsupported, summarize(source, "2027.12.20까지 정리"))
        assertEquals(unsupported, summarize(source, "2027년 회의"))
        assertTrue(accepted(summarize(source, "2026년 12월 5일 회의, 12월 20일까지 정리")))
        assertTrue(accepted(summarize(source, "2026년 회의, 2026.12.20 마감")))
        assertEquals(rejected(NoteAiRejection.PROTECTED_CHANGED), proofread("2026년 회의 했다", "2027년 회의했다"))
    }

    // 3. 한글 URL 끝부분을 조사로 오인
    @Test fun hangulUrlEndingIsNotStrippedAsParticle() {
        val changed = rejected(NoteAiRejection.PROTECTED_CHANGED)
        assertEquals(changed, proofread("https://예시.kr/사과 참고 하세요", "https://예시.kr/사는 참고하세요"))
        assertEquals(changed, proofread("https://예시.kr/사과 참고 하세요", "https://예시.kr/사 참고하세요"))
        assertEquals(changed, proofread("https://예시.kr/길이 확인 해요", "https://예시.kr/길 확인해요"))
        assertTrue(accepted(proofread("https://예시.kr/사과 를 참고 하세요", "https://예시.kr/사과를 참고하세요")))
        assertTrue(accepted(proofread("https://예시.kr/사과 에서 확인 해요", "https://예시.kr/사과에서 확인해요")))
    }

    // 4. 공백 없이 붙은 음수 부호
    @Test fun attachedNegativeSignIsProtected() {
        val changed = rejected(NoteAiRejection.PROTECTED_CHANGED)
        assertEquals(changed, proofread("기온이-5도 였다", "기온이5도였다"))
        assertEquals(changed, proofread("기온이-5도 였다", "기온이 5도였다"))
        assertTrue(accepted(proofread("기온이-5도 였다", "기온이 -5도였다")))
        assertTrue(accepted(proofread("범위는 3-5개 였다", "범위는 3-5개였다")))
        val source = "가상 측정에서 기온이-5도로 내려갔고 이후 3일 동안 같은 방식으로 기록을 남기기로 팀이 합의했다."
        assertEquals(unsupported, summarize(source, "기온 5도, 3일 기록"))
    }

    // 5. 양수 부호
    @Test fun positiveSignIsProtected() {
        assertEquals(rejected(NoteAiRejection.PROTECTED_CHANGED), proofread("변동은 +5% 였다", "변동은 5%였다"))
        assertEquals(rejected(NoteAiRejection.PROTECTED_CHANGED), proofread("변동은 +5% 였다", "변동은 -5%였다"))
        assertTrue(accepted(proofread("변동은 +5% 였다", "변동은 +5%였다")))
        val source = "가상 보고서에서 매출 변동은 +5%였고 비용 변동은 -2%였으며 다음 분기에도 같은 기준으로 확인한다."
        assertEquals(unsupported, summarize(source, "매출 5%, 비용 -2%"))
        assertTrue(accepted(summarize(source, "매출 +5%, 비용 -2%")))
    }

    // 6. 오전 12시 = 00:00
    @Test fun midnightIsMappedCorrectly() {
        val source = "가상 점검은 오전 12시에 시작해서 오후 12시 30분에 끝났고 결과는 다음 날 아침 회의에서 공유한다."
        assertEquals(unsupported, summarize(source, "12:00 시작"))
        assertTrue(accepted(summarize(source, "00:00 시작, 12:30 종료")))
        assertTrue(accepted(summarize(source, "자정에 시작, 오후 12시 30분 종료")))
        assertEquals(unsupported, summarize(source, "0:30 종료"))
    }

    // 7. 부정 표현의 대상·위치 변경
    @Test fun movedNegationIsRejected() {
        val meaning = rejected(NoteAiRejection.MEANING_CHANGED)
        assertEquals(meaning, proofread("회의는 취소 안 함. 예약은 변경 함.", "회의는 취소함. 예약은 변경 안 함."))
        assertEquals(meaning, proofread("A안은 못 쓰고 B안은 쓴다", "A안은 쓰고 B안은 못 쓴다"))
        assertTrue(accepted(proofread("어의없게 금새 끝났다", "어이없게 금세 끝났다")))
        assertTrue(accepted(proofread("그건 안되요. 이건 되요.", "그건 안 돼요. 이건 돼요.")))
        val source = "가상 회의에서 기능 A의 출시는 연기하지 않기로 했고 기능 B의 출시는 다음 달로 연기하기로 결정했다."
        assertEquals(unsupported, summarize(source, "기능 A 출시 연기, 기능 B는 연기하지 않음"))
        assertTrue(accepted(summarize(source, "기능 A는 연기하지 않고 기능 B는 다음 달로 연기")))
    }

    // Over-blocking guard: a broader corpus of realistic valid results must stay accepted.
    @Test fun realisticValidCorpusStaysAccepted() {
        for ((input, output) in listOf(
            "오늘은 왠만하면 일찍 잘께요" to "오늘은 웬만하면 일찍 잘게요",
            "몇일 뒤에 다시 연락 할께" to "며칠 뒤에 다시 연락할게",
            "김민수씨 한테 자료 보냇어요" to "김민수 씨한테 자료 보냈어요",
            "회의 시간은 오후 3시 입니다" to "회의 시간은 오후 3시입니다",
            "할수 있는 만큼 해보자" to "할 수 있는 만큼 해 보자",
            "그렇게 하면 안돼" to "그렇게 하면 안 돼",
            "아무것도 하지않고 쉬었다" to "아무것도 하지 않고 쉬었다",
            "비용은 1,500원 정도 들어요" to "비용은 1,500원 정도 들어요.",
            "https://example.com 에 정리 했어요 📌" to "https://example.com에 정리했어요 📌",
            "- [x] 장보기 완료 했음\n- [ ] 청소 하기" to "- [x] 장보기 완료했음\n- [ ] 청소하기",
            "Android 랑 iOS 둘다 확인 해야됨" to "Android랑 iOS 둘 다 확인해야 됨",
        )) assertTrue(accepted(proofread(input, output)), input)

        val fixture = "가상 프로젝트 회의에서는 다음 주 업무를 세 가지로 나누어 정리했다. 첫 번째 업무는 월요일 오전까지 " +
            "테스트 계획을 작성하는 것이다. 두 번째 업무는 수요일에 Android와 iOS의 메모 저장 동작을 각각 확인하는 것이다. " +
            "세 번째 업무는 금요일에 발견한 오류를 분류하고 수정 우선순위를 정하는 것이다. 실제 고객 정보는 사용하지 않는다."
        for (summary in listOf(
            "* 다음 주 업무는 3가지: 월요일 테스트 계획, 수요일 Android·iOS 저장 확인, 금요일 오류 분류",
            "* 업무를 세 가지로 나누고 실제 고객 정보는 사용하지 않음",
            "* 월요일까지 테스트 계획 작성, 수요일 저장 동작 확인, 금요일 우선순위 결정",
        )) assertTrue(accepted(summarize(fixture, summary)), summary)
        assertEquals(unsupported, summarize(fixture, "* 실제 고객 정보를 사용함"))
    }

    // 8. 국기 및 복합 이모지 grapheme cluster
    @Test fun emojiGraphemeClustersArePreserved() {
        val changed = rejected(NoteAiRejection.PROTECTED_CHANGED)
        assertEquals(changed, proofread("🇰🇷 팀 응원 해요", "🇰 🇷 팀 응원해요"))
        assertEquals(changed, proofread("👩‍💻 작업 했다", "👩 💻 작업했다"))
        assertEquals(changed, proofread("👍🏽 좋아 요", "👍 🏽 좋아요"))
        assertEquals(changed, proofread("1️⃣ 번 확인", "1 ⃣ 번 확인"))
        assertTrue(accepted(proofread("🇰🇷🇯🇵 여행 계획 짯다", "🇰🇷 🇯🇵 여행 계획 짰다")))
        assertTrue(accepted(proofread("오늘 기분 😀👍 좋았 다", "오늘 기분 😀 👍 좋았다")))
    }
}
