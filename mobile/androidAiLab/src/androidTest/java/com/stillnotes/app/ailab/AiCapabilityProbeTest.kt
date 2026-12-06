package com.stillnotes.app.ailab

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.stillnote.shared.NoteAiCapability
import com.stillnote.shared.NoteAiOperation
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Reports ML Kit GenAI / AICore readiness for each operation. Status checks only:
 * never downloads a model and never runs inference, so it is safe on every device and emulator.
 * Output: `AJNotesAiQA: capability run=… test=… op=PROOFREAD status=READY ms=42`.
 */
@RunWith(AndroidJUnit4::class)
class AiCapabilityProbeTest {
    @Test
    fun reportCapabilityWithoutDownloadOrInference() {
        val adapter = AndroidLocalNoteAi(InstrumentationRegistry.getInstrumentation().targetContext)
        val arguments = InstrumentationRegistry.getArguments()
        val ids = "run=${arguments.getString("qaRunId") ?: "none"} test=${arguments.getString("qaTestId") ?: "none"}"
        for (operation in listOf(NoteAiOperation.PROOFREAD, NoteAiOperation.SUMMARIZE)) {
            val start = SystemClock.elapsedRealtime()
            val status = adapter.capability(operation)
            Log.i("AJNotesAiQA", "capability mode=probe $ids pid=${android.os.Process.myPid()} op=$operation status=$status ms=${SystemClock.elapsedRealtime() - start}")
        }
        // Task extraction has no on-device backend; it must stay unavailable.
        assertEquals(NoteAiCapability.UNAVAILABLE, adapter.capability(NoteAiOperation.EXTRACT_TASKS))
    }
}
