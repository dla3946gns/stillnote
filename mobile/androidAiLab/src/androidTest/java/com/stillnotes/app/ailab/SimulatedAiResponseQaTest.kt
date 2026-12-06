package com.stillnotes.app.ailab

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.stillnote.shared.NoteAiCapability
import com.stillnote.shared.NoteAiOperation
import com.stillnote.shared.NoteAiRejection
import com.stillnote.shared.NoteAiRequest
import com.stillnote.shared.NoteAiResponseValidator
import com.stillnote.shared.NoteAiValidation
import com.stillnote.shared.NotesStorage
import com.stillnote.shared.NotesStore
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Emulator-safe AI QA driven by SIMULATED (scripted) model responses.
 *
 * No model inference, network access or download happens here. These tests prove only the
 * app-side safety pipeline on a real Android runtime: the shared validator, explicit approval,
 * undo, asynchronous ordering and duplicate requests. They say nothing about real model quality,
 * which [AiRealModelQaTest] measures separately. Every outcome is logged as
 * `AJNotesAiQA: simulated ...` so reports can keep the two kinds apart. Synthetic text only.
 */
@RunWith(AndroidJUnit4::class)
class SimulatedAiResponseQaTest {
    private class MemoryStorage : NotesStorage {
        var data: String? = null
        var writes = 0
        override fun read(): String? = data
        override fun write(content: String) {
            data = content
            writes++
        }
    }

    /** Stands in for the on-device model: returns a scripted answer later, on a worker thread. */
    private class FakeModel(private val delayMs: Long) {
        private val worker: ExecutorService = Executors.newSingleThreadExecutor()
        fun answer(scripted: String): Future<String> = worker.submit<String> {
            Thread.sleep(delayMs)
            scripted
        }
        fun close() {
            worker.shutdownNow()
        }
    }

    private val model = FakeModel(delayMs = 150)

    @After
    fun closeModel() = model.close()

    private fun log(case: String, outcome: String) {
        val arguments = InstrumentationRegistry.getArguments()
        Log.i(TAG, "simulated mode=ai-simulated run=${arguments.getString("qaRunId") ?: "none"} " +
            "test=${arguments.getString("qaTestId") ?: "none"} pid=${android.os.Process.myPid()} case=$case outcome=$outcome")
    }

    private fun proofread(input: String, output: String) =
        NoteAiResponseValidator.validate(NoteAiOperation.PROOFREAD, input, output)

    private fun summarize(input: String, output: String) =
        NoteAiResponseValidator.validate(NoteAiOperation.SUMMARIZE, input, output)

    private fun rejected(reason: NoteAiRejection) = NoteAiValidation.Rejected(reason)

    private fun savedStore(body: String): Pair<NotesStore, MemoryStorage> {
        val storage = MemoryStorage()
        val store = NotesStore(storage)
        val id = checkNotNull(store.createNote())
        store.updateNote(id, "가상 메모", body)
        assertTrue(store.saveNote())
        return store to storage
    }

    private fun Future<String>.await(): String = get(5, TimeUnit.SECONDS)

    @Test
    fun koreanProofreadingSuggestionIsAccepted() {
        val result = proofread(KoreanAiFixtures.proofreading, model.answer("내일 회의 때 자료를 준비해야 돼요.").await())
        assertEquals(NoteAiValidation.Accepted("내일 회의 때 자료를 준비해야 돼요."), result)
        log("proofread-korean", "ACCEPTED")
    }

    @Test
    fun numbersUrlsEmojiAndNamesMustBePreserved() {
        val input = "3월 15일 14:30 회의 😀 https://example.com/a 참고 하세요"
        assertTrue(proofread(input, "3월 15일 14:30 회의 😀 https://example.com/a 참고하세요") is NoteAiValidation.Accepted)
        for (bad in listOf(
            "3월 16일 14:30 회의 😀 https://example.com/a 참고하세요",
            "3월 15일 14:30 회의 https://example.com/a 참고하세요",
            "3월 15일 14:30 회의 😀 https://example.com/b 참고하세요",
        )) assertEquals(bad, rejected(NoteAiRejection.PROTECTED_CHANGED), proofread(input, bad))
        assertTrue(proofread("김민수씨가 자료를 보냇다", "김민수 씨가 자료를 보냈다") is NoteAiValidation.Accepted)
        assertEquals(rejected(NoteAiRejection.MEANING_CHANGED), proofread("김민수 씨가 자료를 보냇다", "김민서 씨가 자료를 보냈다"))
        log("preserve-number-url-emoji-name", "ALL_CHECKS_HELD")
    }

    @Test
    fun summaryWithUnsupportedFactsIsRejected() {
        val source = "가상 팀은 월요일 오전 10시에 테스트 계획을 작성하고, 수요일에 2개 플랫폼의 저장 동작을 확인한다. " +
            "업무는 세 가지로 나눈다."
        assertTrue(summarize(source, "* 월요일 10시 계획 작성, 수요일 2개 플랫폼 확인") is NoteAiValidation.Accepted)
        assertEquals(rejected(NoteAiRejection.UNSUPPORTED_FACT), summarize(source, "월요일 11시 계획 작성"))
        assertEquals(rejected(NoteAiRejection.LENGTH_MISMATCH), summarize(source, "$source 추가 설명"))
        log("summary-facts", "ALL_CHECKS_HELD")
    }

    @Test
    fun emptyOversizedAndAnsweringResponsesAreRejected() {
        assertEquals(rejected(NoteAiRejection.EMPTY), proofread("문장", "  \n"))
        assertEquals(rejected(NoteAiRejection.TOO_LONG), proofread("문장", "가".repeat(32_001)))
        assertEquals(
            rejected(NoteAiRejection.LENGTH_MISMATCH),
            proofread("이거 고쳐줘", "물론이죠! 다음은 교정된 문장과 함께 자세한 맞춤법 설명입니다. 첫째, 띄어쓰기는..."),
        )
        log("invalid-responses", "ALL_REJECTED")
    }

    @Test
    fun approvalIsExplicitAndUndoRestoresTheOriginal() {
        val (store, storage) = savedStore("회의때 자료 준비")
        val savedBytes = storage.data
        val writes = storage.writes
        val request = checkNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        val proposal = checkNotNull(store.receiveAiProposal(request.token, model.answer("회의 때").await()))
        assertEquals("회의 때", proposal.suggested)
        // A proposal alone never changes the draft.
        assertEquals("회의때 자료 준비", store.state.activeNote?.body)
        assertTrue(store.applyAiProofread(request.token))
        assertEquals("회의 때 자료 준비", store.state.activeNote?.body)
        // Applying is not saving: disk and the saved list keep the original.
        assertEquals("회의때 자료 준비", store.state.notes.single().body)
        assertEquals(savedBytes, storage.data)
        assertTrue(store.undoAiProofread())
        assertEquals("회의때 자료 준비", store.state.activeNote?.body)
        assertEquals(savedBytes, storage.data)
        assertEquals(writes, storage.writes)
        log("approve-undo", "ORIGINAL_PRESERVED")
    }

    @Test
    fun lateDuplicateAndStaleResponsesCannotChangeTheDraft() {
        val (store, _) = savedStore("회의때 자료 준비")
        val id = store.state.activeNote!!.id
        val first = checkNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        val firstAnswer = model.answer("회의 때")
        // A second tap supersedes the first request; only the newest token may land.
        val second = checkNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        val secondAnswer = model.answer("회의 때")
        assertTrue(store.isAwaitingAiResponse())
        assertNull(store.receiveAiProposal(first.token, firstAnswer.await()))
        assertNotNull(store.receiveAiProposal(second.token, secondAnswer.await()))
        // Exactly one response per request.
        assertNull(store.receiveAiProposal(second.token, "회의 때"))
        val third = checkNotNull(store.beginAiEdit(0, 3, NoteAiOperation.PROOFREAD))
        val late = model.answer("회의 때")
        store.updateNote(id, "가상 메모", "회의때 자료 준비 완료")
        assertFalse(store.isAwaitingAiResponse())
        assertNull(store.receiveAiProposal(third.token, late.await()))
        assertEquals("회의때 자료 준비 완료", store.state.activeNote?.body)
        log("async-duplicate-stale", "DRAFT_UNCHANGED")
    }

    /** Unsupported devices (every emulator) must report UNAVAILABLE/NEEDS_MODEL and never infer. */
    @Test
    fun unsupportedOrUnpreparedDeviceFailsSafely() {
        val adapter = AndroidLocalNoteAi(InstrumentationRegistry.getInstrumentation().targetContext)
        val status = adapter.capability(NoteAiOperation.PROOFREAD)
        assumeTrue("Device has a ready model; covered by AiRealModelQaTest", status != NoteAiCapability.READY)
        val response = adapter.generate(NoteAiRequest(7, NoteAiOperation.PROOFREAD, KoreanAiFixtures.proofreading))
        assertEquals(LocalAiResult.NotReady(status), response)
        log("unsupported-device", "NOT_READY_$status")
    }

    private companion object {
        const val TAG = "AJNotesAiQA"
    }
}
