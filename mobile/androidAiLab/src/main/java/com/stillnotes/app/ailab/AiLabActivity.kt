package com.stillnotes.app.ailab

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.stillnote.shared.NoteAiCapability
import com.stillnote.shared.NoteAiOperation
import com.stillnote.shared.NoteAiRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Internal QA only. No access to production notes or account data. */
class AiLabActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val adapter = AndroidLocalNoteAi(applicationContext)
        setContent { MaterialTheme { AiLabScreen(adapter) } }
    }
}

@Composable
private fun AiLabScreen(adapter: AndroidLocalNoteAi) {
    val scope = rememberCoroutineScope()
    var accepted by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var proofreading by remember { mutableStateOf<NoteAiCapability?>(null) }
    var summarization by remember { mutableStateOf<NoteAiCapability?>(null) }
    var original by remember { mutableStateOf("") }
    var suggestion by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("검사 대기") }

    fun runOperation(operation: NoteAiOperation, action: Int) {
        if (!accepted || busy) return
        busy = true
        original = ""
        suggestion = ""
        status = "처리 중"
        scope.launch {
            try {
                val capability = withContext(Dispatchers.IO) {
                    if (action == 1) adapter.prepareModel(operation) else adapter.capability(operation)
                }
                if (operation == NoteAiOperation.PROOFREAD) proofreading = capability
                else summarization = capability
                status = capability.name
                if (action == 2 && capability == NoteAiCapability.READY) {
                    val input = if (operation == NoteAiOperation.PROOFREAD)
                        KoreanAiFixtures.proofreading else KoreanAiFixtures.summarization
                    original = input
                    val response = withContext(Dispatchers.IO) {
                        adapter.generate(NoteAiRequest(1L, operation, input))
                    }
                    when (response) {
                        is LocalAiResult.Success -> {
                            suggestion = response.suggestion
                            status = "응답 확인 필요"
                        }
                        is LocalAiResult.NotReady -> status = response.capability.name
                        LocalAiResult.InvalidInput -> status = "입력 제한 초과"
                        LocalAiResult.Failed -> status = "실행 실패"
                    }
                }
            } finally {
                busy = false
            }
        }
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("AJ Notes AI Lab", style = MaterialTheme.typography.headlineSmall)
            Text("성인 내부 테스터용 · 가상 문장만 사용 · 모델 준비는 Wi-Fi 권장")
            Row {
                Checkbox(checked = accepted, enabled = !busy, onCheckedChange = { accepted = it })
                Text("만 18세 이상 내부 테스터이며 실험에 동의합니다.")
            }
            for ((operation, label, capability) in listOf(
                Triple(NoteAiOperation.PROOFREAD, "한국어 교정", proofreading),
                Triple(NoteAiOperation.SUMMARIZE, "한국어 요약", summarization),
            )) {
                HorizontalDivider()
                Text(label, style = MaterialTheme.typography.titleMedium)
                Text("지원 상태: ${capability?.name ?: "미확인"}")
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { runOperation(operation, 0) }, enabled = accepted && !busy) {
                        Text("확인")
                    }
                    OutlinedButton(onClick = { runOperation(operation, 1) },
                        enabled = accepted && !busy && capability == NoteAiCapability.NEEDS_MODEL) {
                        Text("모델 준비")
                    }
                    Button(onClick = { runOperation(operation, 2) },
                        enabled = accepted && !busy && capability == NoteAiCapability.READY) {
                        Text("실행")
                    }
                }
            }
            Text(status)
            if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            if (original.isNotEmpty()) {
                Text("가상 원문", style = MaterialTheme.typography.titleMedium)
                Text(original)
            }
            if (suggestion.isNotEmpty()) {
                Text("AI 제안 (저장되지 않음)", style = MaterialTheme.typography.titleMedium)
                Text(suggestion)
            }
        }
    }
}
