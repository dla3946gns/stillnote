package com.stillnotes.app.ailab

import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.stillnote.shared.NoteAiCapability
import com.stillnote.shared.NoteAiOperation
import com.stillnote.shared.NoteAiRequest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in real-device smoke checks. Never run inference or download by default. */
@RunWith(AndroidJUnit4::class)
class AndroidLocalNoteAiSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()

    private fun enabled() {
        assumeTrue("Real-model smoke test requires aiSmoke=true",
            arguments.getString("aiSmoke") == "true")
    }

    private fun check(operation: NoteAiOperation, text: String) {
        enabled()
        val offline = arguments.getString("offline") == "true"
        val downloadRequested = arguments.getString("allowModelDownload") == "true"
        assertFalse("Model download is forbidden in offline QA", offline && downloadRequested)
        ActivityScenario.launch(AiLabActivity::class.java).use {
            val adapter = AndroidLocalNoteAi(instrumentation.targetContext)
            var status = adapter.capability(operation)
            if (status == NoteAiCapability.NEEDS_MODEL && downloadRequested && !offline) {
                status = adapter.prepareModel(operation)
            }
            assertTrue("Feature not ready: $operation / $status", status == NoteAiCapability.READY)
            val request = NoteAiRequest(41, operation, text)
            val pssBefore = Debug.getPss()
            val start = SystemClock.elapsedRealtime()
            val response = adapter.generate(request)
            val elapsed = SystemClock.elapsedRealtime() - start
            val pssAfter = Debug.getPss()
            assertTrue("Inference did not produce a successful result", response is LocalAiResult.Success)
            val result = response as LocalAiResult.Success
            assertTrue(result.token == 41L)
            assertTrue(result.suggestion.isNotBlank())
            // Semantic quality is scored separately by a human. Never log note contents.
            val runId = arguments.getString("qaRunId") ?: "none"
            val testId = arguments.getString("qaTestId") ?: "none"
            val label = if (operation == NoteAiOperation.PROOFREAD) "smoke-proofread" else "smoke-summarize"
            Log.i("AJNotesAiQA", "real mode=ai-real run=$runId test=$testId pid=${android.os.Process.myPid()} op=$operation case=$label " +
                "request_id=${request.token} inference=COMPLETED validation=ACCEPTED quality=UNVERIFIED " +
                "outcome=SUCCESS ms=$elapsed pss_kib_before=$pssBefore pss_kib_after=$pssAfter offline=$offline")
        }
    }

    @Test fun koreanProofreading() {
        check(NoteAiOperation.PROOFREAD, KoreanAiFixtures.proofreading)
    }

    @Test fun koreanSummarization() {
        val text = KoreanAiFixtures.summarization
        assertTrue(text.length > 400)
        check(NoteAiOperation.SUMMARIZE, text)
    }
}
