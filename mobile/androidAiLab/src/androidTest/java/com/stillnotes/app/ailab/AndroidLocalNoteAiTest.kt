package com.stillnotes.app.ailab

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.stillnote.shared.NoteAiCapability
import com.stillnote.shared.NoteAiOperation
import com.stillnote.shared.NoteAiRequest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidLocalNoteAiTest {
    private fun adapter() = AndroidLocalNoteAi(
        InstrumentationRegistry.getInstrumentation().targetContext,
    )

    @Test fun unsupportedExtractionDoesNotInvokeModel() {
        val ai = adapter()
        assertEquals(NoteAiCapability.UNAVAILABLE, ai.capability(NoteAiOperation.EXTRACT_TASKS))
        assertEquals(
            LocalAiResult.NotReady(NoteAiCapability.UNAVAILABLE),
            ai.generate(NoteAiRequest(1, NoteAiOperation.EXTRACT_TASKS, "할 일")),
        )
    }

    @Test fun invalidInputIsRejectedBeforeInference() {
        val ai = adapter()
        assertEquals(LocalAiResult.InvalidInput,
            ai.generate(NoteAiRequest(2, NoteAiOperation.PROOFREAD, " ")))
        assertEquals(LocalAiResult.InvalidInput,
            ai.generate(NoteAiRequest(3, NoteAiOperation.PROOFREAD, "가".repeat(241))))
        assertEquals(LocalAiResult.InvalidInput,
            ai.generate(NoteAiRequest(4, NoteAiOperation.SUMMARIZE, "짧은 메모")))
        assertEquals(LocalAiResult.InvalidInput,
            ai.generate(NoteAiRequest(5, NoteAiOperation.SUMMARIZE, "가".repeat(3001))))
    }
}
