package com.stillnote.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * QA re-verification of commit 69852bf. Synthetic Korean data only.
 * `fix*` tests probe variants of each fix and are expected to pass.
 * `defect*` tests state expected behaviour for newly suspected problems; a failure confirms the defect.
 */
class NoteAiQaReverifyTest {
    private class MemoryStorage : NotesStorage {
        var data: String? = null
        var writes = 0
        override fun read(): String? = data
        override fun write(content: String) { data = content; writes++ }
    }

    private fun proofread(input: String, output: String) =
        NoteAiResponseValidator.validate(NoteAiOperation.PROOFREAD, input, output)

    private fun summarize(input: String, output: String) =
        NoteAiResponseValidator.validate(NoteAiOperation.SUMMARIZE, input, output)

    private fun accepted(r: NoteAiValidation) = r is NoteAiValidation.Accepted
    private val protectedChanged = NoteAiValidation.Rejected(NoteAiRejection.PROTECTED_CHANGED)
    private fun note(body: String) = Note("a", "", body, 1, 1)

    // ---------- Fix variants (expected to pass) ----------

    @Test fun fixUrlParticleVariants() {
        assertTrue(accepted(proofread("www.example.com 으로 들어가 보세요", "www.example.com으로 들어가 보세요")))
        assertTrue(accepted(proofread("https://example.com/a?b=1 를 열어 봐요", "https://example.com/a?b=1을 열어 봐요")))
        // a different URL is still rejected even with a particle attached
        assertEquals(protectedChanged, proofread("https://example.com/a 에서 확인 하세요", "https://example.com/b에서 확인하세요"))
    }

    @Test fun fixNumberSpacingVariants() {
        assertTrue(accepted(proofread("10시30분에 만나 요", "10시 30분에 만나요")))
        assertTrue(accepted(proofread("3,4번 문제를 풀었 다", "3, 4번 문제를 풀었다")))
        assertTrue(accepted(proofread("2026.1.5 일정 입니다", "2026. 1. 5. 일정입니다")))
        assertEquals(protectedChanged, proofread("10시30분에 만나 요", "10시 40분에 만나요"))
        assertEquals(protectedChanged, proofread("3월 15일과 4월 2일 회의 했다", "4월 2일과 3월 15일 회의했다"))
    }

    @Test fun fixEmojiVariants() {
        assertEquals(protectedChanged, proofread("👩‍💻 개발 했다", "👩💻 개발했다"))
        assertEquals(protectedChanged, proofread("1️⃣ 첫번째 할일", "1 첫 번째 할 일"))
        assertEquals(protectedChanged, proofread("☺️ 좋아 요", "☺ 좋아요"))
        assertEquals(protectedChanged, proofread("😀 좋다 😢 슬프다 했다", "😢 좋다 😀 슬프다 했다"))
        assertTrue(accepted(proofread("👨‍👩‍👧 🇰🇷 ❤️ 가족 여행 갔다 옴", "👨‍👩‍👧 🇰🇷 ❤️ 가족 여행 갔다 옴.")))
    }

    @Test fun fixTaskMarkerVariants() {
        assertEquals(protectedChanged, proofread("- [x] 보고서 작성 했다", "- [ ] 보고서 작성했다"))
        assertEquals(protectedChanged, proofread("- [ ] 첫째 할일\n- [ ] 둘째 할일", "- [ ] 첫째 할 일\n둘째 할 일"))
        assertTrue(accepted(proofread("- [ ] 보고서 작성 하기\n- [x] 회의 하기", "- [ ] 보고서 작성하기\n- [x] 회의하기")))
    }

    @Test fun fixShortAnswerVariants() {
        assertEquals(NoteAiValidation.Rejected(NoteAiRejection.LENGTH_MISMATCH),
            proofread("안되요", "'안되요'는 '안 돼요'로 써야 맞습니다."))
        // Valid heavy spacing fixes on unspaced text are still accepted under the tighter bound.
        val unspaced = "내일회의때자료를준비해야돼요그리고발표도연습해야해요"
        assertTrue(accepted(proofread(unspaced, "내일 회의 때 자료를 준비해야 돼요. 그리고 발표도 연습해야 해요.")))
    }

    @Test fun fixSpelledOutCounterVariants() {
        val source = "가상 팀은 업무를 세 가지로 나누고 두 명이 한 시간 동안 검토하며 다섯 곳을 방문 한다."
        assertTrue(accepted(summarize(source, "업무 3가지, 2명이 1시간 검토, 5곳 방문")))
        assertEquals(NoteAiValidation.Rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(source, "업무 4가지"))
        val prose = "가상 세상에서 두부를 만들고 네 생각을 들었다며 한국 음식을 열심히 소개했다."
        for (bad in listOf("3개", "2개", "4개", "1개", "10개")) {
            assertEquals(NoteAiValidation.Rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(prose, "음식 $bad 소개"), bad)
        }
    }

    @Test fun fixLineEndingVariants() {
        // same line count, CRLF only
        assertEquals(NoteAiValidation.Accepted("가 나요\r\n다 라요"), proofread("가 나여\r\n다 라여", "가 나요\n다 라요"))
        // line count differs, CRLF only: CRLF kept
        assertEquals(NoteAiValidation.Accepted("가 나요\r\n다 라요\r\n마 바요"), proofread("가 나여\r\n다 라여 마 바여", "가 나요\n다 라요\n마 바요"))
        // line count differs, LF only
        assertEquals(NoteAiValidation.Accepted("가 나요 다 라요"), proofread("가 나여\n다 라여", "가 나요 다 라요"))
        // model emits CRLF into an LF selection
        assertEquals(NoteAiValidation.Accepted("가 나요\n다 라요"), proofread("가 나여\n다 라여", "가 나요\r\n다 라요"))
    }

    @Test fun fixBoundaryVariants() {
        val s = NoteAiEditSession()
        val keycap = note("1️⃣ 할일")       // 1, FE0F, 20E3
        assertNull(s.begin(keycap, 1, 5, NoteAiOperation.PROOFREAD))
        assertNull(s.begin(keycap, 2, 5, NoteAiOperation.PROOFREAD))
        assertNotNull(s.begin(keycap, 3, 6, NoteAiOperation.PROOFREAD))
        val tone = note("👍🏽 좋아요")
        assertNull(s.begin(tone, 2, 7, NoteAiOperation.PROOFREAD))
        assertNotNull(s.begin(tone, 4, 8, NoteAiOperation.PROOFREAD))
        val flag = note("🇰🇷 응원")
        assertNull(s.begin(flag, 2, 7, NoteAiOperation.PROOFREAD))
        assertNotNull(s.begin(flag, 4, 7, NoteAiOperation.PROOFREAD))
        val zwjStart = note("‍가나 다라")
        assertNull(s.begin(zwjStart, 1, 6, NoteAiOperation.PROOFREAD))
        assertNotNull(s.begin(zwjStart, 0, 6, NoteAiOperation.PROOFREAD))
        val zwjEnd = note("가나 다라‍")
        assertNull(s.begin(zwjEnd, 0, 5, NoteAiOperation.PROOFREAD))
        assertNotNull(s.begin(zwjEnd, 0, 6, NoteAiOperation.PROOFREAD))
    }

    @Test fun fixCancelKeepsUndoButNavigationAndEditsClearIt() {
        val storage = MemoryStorage()
        val store = NotesStore(storage)
        val id = assertNotNull(store.createNote())
        store.updateNote(id, "가상", "회의때 자료 준비")
        assertTrue(store.saveNote())
        val writes = storage.writes
        val a = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        assertNotNull(store.receiveAiProposal(a.token, "회의 때"))
        assertTrue(store.applyAiProofread(a.token))
        // in-flight run cancelled: its late response is dropped, undo stays
        val b = assertNotNull(store.beginAiEdit(0, 4, NoteAiOperation.PROOFREAD))
        store.cancelAiEdit()
        assertFalse(store.isAwaitingAiResponse())
        assertNull(store.receiveAiProposal(b.token, "회의 때에"))
        assertTrue(store.canUndoAiProofread())
        // unapplied preview dismissed: cannot be applied afterwards, undo stays
        val c = assertNotNull(store.beginAiEdit(0, 4, NoteAiOperation.PROOFREAD))
        assertNotNull(store.receiveAiProposal(c.token, "회의 때에"))
        store.cancelAiEdit()
        assertFalse(store.applyAiProofread(c.token))
        assertTrue(store.undoAiProofread())
        assertEquals("회의때 자료 준비", store.state.activeNote!!.body)
        assertEquals(writes, storage.writes)
        // apply again, then navigation clears undo
        val d = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        assertNotNull(store.receiveAiProposal(d.token, "회의 때"))
        assertTrue(store.applyAiProofread(d.token))
        store.closeNote()
        assertFalse(store.canUndoAiProofread())
        assertEquals(writes, storage.writes)
    }

    @Test fun fixUndoThroughCancelledRunAfterSecondApply() {
        val store = NotesStore(MemoryStorage())
        val id = assertNotNull(store.createNote())
        store.updateNote(id, "가상", "회의때 자료를 준비 했다")
        assertTrue(store.saveNote())
        val a = assertNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        assertNotNull(store.receiveAiProposal(a.token, "회의 때"))
        assertTrue(store.applyAiProofread(a.token))
        val body = store.state.activeNote!!.body // "회의 때 자료를 준비 했다"
        val start = body.indexOf("준비 했다")
        val b = assertNotNull(store.beginAiEdit(start, start + 5, NoteAiOperation.PROOFREAD))
        assertNotNull(store.receiveAiProposal(b.token, "준비했다"))
        assertTrue(store.applyAiProofread(b.token))
        store.cancelAiEdit()
        assertTrue(store.undoAiProofread())
        assertEquals("회의 때 자료를 준비 했다", store.state.activeNote!!.body)
        assertFalse(store.undoAiProofread()) // single-step only
    }

    // ---------- Suspected new defects (a failure confirms) ----------

    /** Leading zeros are dropped per digit group, so decimal values can change 10x. Regression from 3b923de. */
    @Test fun defectDecimalLeadingZeroChangeIsRejectedInProofread() {
        assertEquals(protectedChanged, proofread("농도는 0.05% 로 맞춘다", "농도는 0.5%로 맞춘다"))
        assertEquals(protectedChanged, proofread("배율은 1.05배 로 한다", "배율은 1.5배로 한다"))
    }

    @Test fun defectDecimalLeadingZeroChangeIsRejectedInSummary() {
        val source = "가상 실험에서 시약 농도를 0.05%로 맞추고 온도를 일정하게 유지하며 결과를 매일 기록하기로 했다."
        assertEquals(NoteAiValidation.Rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(source, "농도 0.5%로 실험"))
    }

    /** Separators are ignored entirely, so a decimal point can be turned into a range or list. */
    @Test fun defectDecimalSeparatorChangeIsRejected() {
        assertEquals(protectedChanged, proofread("기온은 3.5도 였다", "기온은 3~5도였다"))
    }

    /** Adjacent emoji are merged into one cluster, so adding a space between them is rejected. */
    @Test fun defectSpaceBetweenAdjacentEmojiIsAccepted() {
        assertTrue(accepted(proofread("오늘 기분 😀👍 좋았 다", "오늘 기분 😀 👍 좋았다")))
    }

    /** Counter list contains homographs: 세대(generation), 열대(tropical), 한시적(temporary). */
    @Test fun defectCounterHomographsDoNotLicenseNumbers() {
        val source = "가상 보고서는 다음 세대를 위한 열대 과일 재배를 한시적으로 지원하는 계획을 설명한다."
        for (bad in listOf("3대", "10대", "1시")) {
            assertEquals(NoteAiValidation.Rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(source, "과일 $bad 지원"), bad)
        }
    }

    /** Counters missing from the list make valid "세 줄 → 3줄" summaries fail. */
    @Test fun defectCommonCountersOutsideListAreAccepted() {
        val source = "가상 회의에서 문서를 세 쪽으로 줄이고 커피 두 잔을 준비하며 발표는 네 줄로 요약하기로 정했다."
        assertTrue(accepted(summarize(source, "문서 3쪽, 커피 2잔, 발표 4줄 요약")))
    }

    /** Selecting between two consecutive flags is refused although it is a real grapheme boundary. */
    @Test fun defectBoundaryBetweenConsecutiveFlagsIsAllowed() {
        val s = NoteAiEditSession()
        val flags = note("🇰🇷🇯🇵 여행 계획")
        assertNotNull(s.begin(flags, 4, 14, NoteAiOperation.PROOFREAD), "second flag + text should be selectable")
    }

    /** Korean URL paths or IDN domains are cut at the first Hangul, leaving the rest unprotected. */
    @Test fun defectKoreanUrlPathIsProtected() {
        assertEquals(protectedChanged,
            proofread("https://ko.wikipedia.org/wiki/서울 참고 하세요", "https://ko.wikipedia.org/wiki/서을 참고하세요"))
    }

    /** Mixed LF/CRLF selection whose line count changes is flattened to LF, dropping CRLFs. */
    @Test fun defectMixedEndingsWithLineCountChangeKeepCrlf() {
        val r = proofread("가 나여\r\n다 라여\n마 바여 사 아여", "가 나요\n다 라요\n마 바요\n사 아요")
        assertTrue(r is NoteAiValidation.Accepted && "\r\n" in r.text, "CRLF lost: $r")
    }

    /** Short selections still admit brief explanations under the 10-char floor. */
    @Test fun defectBriefExplanationForShortSelectionIsRejected() {
        assertEquals(NoteAiValidation.Rejected(NoteAiRejection.LENGTH_MISMATCH), proofread("됬다", "됬다 → 됐다"))
    }
}
