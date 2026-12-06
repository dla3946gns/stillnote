package com.stillnotes.app.ailab

import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.stillnote.shared.NoteAiCapability
import com.stillnote.shared.NoteAiOperation
import com.stillnote.shared.NoteAiRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * REAL on-device inference with latency and memory measurements. Opt-in only (`aiSmoke=true`),
 * exactly like [AndroidLocalNoteAiSmokeTest]. A model download happens only when the tester also
 * passes `allowModelDownload=true`, and never when `offline=true`. Tests are skipped (not passed) when the model is not ready.
 *
 * Pass criteria are app-safety criteria: the adapter must return either an accepted suggestion or a
 * validator rejection — never an SDK failure, crash or invalid-input error for valid fixtures.
 * Korean quality, omissions and distortions are still judged by a human (A3–A5 in the checklist).
 * Log lines contain no note text: `AJNotesAiQA: real op=… case=… outcome=… ms=… pss_kib_before=…`.
 */
@RunWith(AndroidJUnit4::class)
class AiRealModelQaTest {
    private val arguments = InstrumentationRegistry.getArguments()
    private val adapter = AndroidLocalNoteAi(InstrumentationRegistry.getInstrumentation().targetContext)
    private val offline = arguments.getString("offline") == "true"
    private val runId = arguments.getString("qaRunId") ?: "none"
    private val testId = arguments.getString("qaTestId") ?: "none"
    private var token = 100L

    private fun requireReady(operation: NoteAiOperation) {
        assumeTrue("Real-model QA requires aiSmoke=true", arguments.getString("aiSmoke") == "true")
        val downloadRequested = arguments.getString("allowModelDownload") == "true"
        // An offline run proves inference without network; combining it with a download is a runner bug.
        assertFalse("allowModelDownload must never be combined with offline=true", offline && downloadRequested)
        var status = adapter.capability(operation)
        if (status == NoteAiCapability.NEEDS_MODEL && downloadRequested && !offline) {
            status = adapter.prepareModel(operation)
        }
        if (status != NoteAiCapability.READY) {
            Log.i(TAG, "real mode=ai-real run=$runId test=$testId pid=${android.os.Process.myPid()} op=$operation case=capability inference=NOT_RUN " +
                "validation=NONE quality=UNVERIFIED outcome=NOT_READY_$status offline=$offline")
        }
        assumeTrue("Model not ready: $operation / $status", status == NoteAiCapability.READY)
    }

    /** Runs one inference and returns the logged outcome label. */
    private fun measure(case: String, operation: NoteAiOperation, input: String): String {
        val request = NoteAiRequest(++token, operation, input)
        val pssBefore = Debug.getPss()
        val start = SystemClock.elapsedRealtime()
        val result = adapter.generate(request)
        val elapsed = SystemClock.elapsedRealtime() - start
        val pssAfter = Debug.getPss()
        // inference: did the model produce output; validation: did the app accept it;
        // quality: Korean correctness/faithfulness, which only a person can confirm.
        val (outcome, inference, validation) = when (result) {
            is LocalAiResult.Success -> {
                assertEquals("Response must carry its own request token", request.token, result.token)
                Triple("SUCCESS", "COMPLETED", "ACCEPTED")
            }
            is LocalAiResult.NotReady -> Triple("NOT_READY_${result.capability}", "NOT_RUN", "NONE")
            LocalAiResult.InvalidInput -> Triple("INVALID_INPUT", "NOT_RUN", "NONE")
            LocalAiResult.Failed -> adapter.lastRejection?.let { Triple("REJECTED_$it", "COMPLETED", "REJECTED_$it") }
                ?: Triple("FAILED", "FAILED", "NONE")
        }
        Log.i(TAG, "real mode=ai-real run=$runId test=$testId pid=${android.os.Process.myPid()} op=$operation case=$case request_id=${request.token} inference=$inference " +
            "validation=$validation quality=UNVERIFIED outcome=$outcome ms=$elapsed " +
            "pss_kib_before=$pssBefore pss_kib_after=$pssAfter offline=$offline")
        return outcome
    }

    private fun assertSafe(outcome: String) {
        assertTrue("Unexpected adapter outcome $outcome", outcome == "SUCCESS" || outcome.startsWith("REJECTED_"))
    }

    @Test
    fun koreanProofreading() {
        requireReady(NoteAiOperation.PROOFREAD)
        assertSafe(measure("proofread-korean", NoteAiOperation.PROOFREAD, KoreanAiFixtures.proofreading))
    }

    @Test
    fun protectedTokensSurviveOrAreRejected() {
        requireReady(NoteAiOperation.PROOFREAD)
        assertSafe(measure("proofread-protected", NoteAiOperation.PROOFREAD,
            "3월 15일 14:30 회의 😀 https://example.com/a 참고 하세요"))
        assertSafe(measure("proofread-name", NoteAiOperation.PROOFREAD, "김민수씨가 내일 회의때 자료를 보냇다"))
    }

    @Test
    fun koreanSummarization() {
        requireReady(NoteAiOperation.SUMMARIZE)
        assertSafe(measure("summarize-korean", NoteAiOperation.SUMMARIZE, KoreanAiFixtures.summarization))
    }

    /** Repeated (duplicate) requests complete independently; second call shows warm latency. */
    @Test
    fun repeatedRequestsCompleteIndependently() {
        requireReady(NoteAiOperation.PROOFREAD)
        assertSafe(measure("proofread-repeat-1", NoteAiOperation.PROOFREAD, KoreanAiFixtures.proofreading))
        assertSafe(measure("proofread-repeat-2", NoteAiOperation.PROOFREAD, KoreanAiFixtures.proofreading))
    }

    private companion object {
        const val TAG = "AJNotesAiQA"
    }
}
