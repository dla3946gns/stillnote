package com.stillnotes.app.ailab

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.stillnote.shared.NoteAiCapability
import com.stillnote.shared.NoteAiOperation
import com.stillnote.shared.NoteAiRequest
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
        val adapter = AndroidLocalNoteAi(instrumentation.targetContext)
        var status = adapter.capability(operation)
        if (status == NoteAiCapability.NEEDS_MODEL &&
            arguments.getString("allowModelDownload") == "true") {
            status = adapter.prepareModel(operation)
        }
        assertTrue("Feature not ready: $operation / $status", status == NoteAiCapability.READY)
        val response = adapter.generate(NoteAiRequest(41, operation, text))
        assertTrue("Inference did not produce a successful result", response is LocalAiResult.Success)
        val result = response as LocalAiResult.Success
        assertTrue(result.token == 41L)
        assertTrue(result.suggestion.isNotBlank())
        // Semantic quality is scored separately by a human. Never log note contents.
    }

    @Test fun koreanProofreading() {
        check(NoteAiOperation.PROOFREAD, "내일 회의때 자료를 준비 해야되요.")
    }

    @Test fun koreanSummarization() {
        val sentences = listOf(
            "가상 프로젝트 회의에서는 다음 주 업무를 세 가지로 나누어 정리했다.",
            "첫 번째 업무는 월요일 오전까지 테스트 계획을 작성하는 것이다.",
            "두 번째 업무는 수요일에 Android와 iOS의 메모 저장 동작을 각각 확인하는 것이다.",
            "세 번째 업무는 금요일에 발견한 오류를 분류하고 수정 우선순위를 정하는 것이다.",
            "테스트에는 실제 고객 정보가 아닌 가상의 문장만 사용하기로 했다.",
            "저장 실패가 발생하면 기존 메모를 보존하고 재시도할 수 있는지 확인한다.",
            "실험 기능은 정식 앱과 분리하고 검증이 끝날 때까지 배포하지 않는다.",
            "모든 결과는 기능별로 기록하고 성공 여부와 미확인 항목을 구분한다.",
            "회의에서는 모델 다운로드가 끝난 이후 비행기 모드에서도 같은 검사를 진행하기로 했다.",
            "최종 검토에서는 일정과 담당 업무가 요약에서 누락되지 않았는지 확인한다.",
        )
        val text = sentences.joinToString(" ")
        assertTrue(text.length > 400)
        check(NoteAiOperation.SUMMARIZE, text)
    }
}
