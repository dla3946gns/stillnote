package com.stillnotes.app.ailab

import android.content.Context
import android.os.Looper
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.DownloadCallback
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.proofreading.ProofreaderOptions
import com.google.mlkit.genai.proofreading.Proofreading
import com.google.mlkit.genai.proofreading.ProofreadingRequest
import com.google.mlkit.genai.summarization.SummarizerOptions
import com.google.mlkit.genai.summarization.Summarization
import com.google.mlkit.genai.summarization.SummarizationRequest
import com.stillnote.shared.NoteAiCapability
import com.stillnote.shared.NoteAiOperation
import com.stillnote.shared.NoteAiRejection
import com.stillnote.shared.NoteAiRequest
import com.stillnote.shared.NoteAiResponseValidator
import com.stillnote.shared.NoteAiValidation
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

sealed interface LocalAiResult {
    data class Success(val token: Long, val suggestion: String) : LocalAiResult
    data class NotReady(val capability: NoteAiCapability) : LocalAiResult
    data object InvalidInput : LocalAiResult
    data object Failed : LocalAiResult
}

/**
 * Internal Korean-only experiment. Invoke on a worker thread, serially.
 * No cloud fallback, note storage, logging, or implicit model download by this adapter.
 * Only an explicit prepareModel call may request model preparation.
 */
class AndroidLocalNoteAi(context: Context) {
    private val appContext = context.applicationContext

    /** Why the last generate() returned Failed after the model answered; null otherwise. Worker thread only. */
    @Volatile
    var lastRejection: NoteAiRejection? = null
        private set

    private fun proofreader() = Proofreading.getClient(
        ProofreaderOptions.builder(appContext)
            .setInputType(ProofreaderOptions.InputType.KEYBOARD)
            .setLanguage(ProofreaderOptions.Language.KOREAN)
            .build(),
    )

    private fun summarizer() = Summarization.getClient(
        SummarizerOptions.builder(appContext)
            .setInputType(SummarizerOptions.InputType.ARTICLE)
            .setOutputType(SummarizerOptions.OutputType.ONE_BULLET)
            .setLanguage(SummarizerOptions.Language.KOREAN)
            .build(),
    )

    fun capability(operation: NoteAiOperation): NoteAiCapability {
        requireWorkerThread()
        return try {
            when (operation) {
                NoteAiOperation.PROOFREAD -> proofreader().let { client ->
                    try { mapStatus(await(client.checkFeatureStatus(), 20)) }
                    finally { client.close() }
                }
                NoteAiOperation.SUMMARIZE -> summarizer().let { client ->
                    try { mapStatus(await(client.checkFeatureStatus(), 20)) }
                    finally { client.close() }
                }
                else -> NoteAiCapability.UNAVAILABLE
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            NoteAiCapability.UNAVAILABLE
        } catch (_: Exception) {
            NoteAiCapability.UNAVAILABLE
        }
    }

    /** Explicit consent required by caller; may use network data to download model assets. */
    fun prepareModel(operation: NoteAiOperation): NoteAiCapability {
        requireWorkerThread()
        return try {
            when (operation) {
                NoteAiOperation.PROOFREAD -> proofreader().let { client ->
                    try {
                        val initial = await(client.checkFeatureStatus(), 20)
                        if (initial == FeatureStatus.DOWNLOADABLE) {
                            await(client.downloadFeature(object : DownloadCallback {
                                override fun onDownloadStarted(bytesToDownload: Long) {}
                                override fun onDownloadProgress(totalBytesDownloaded: Long) {}
                                override fun onDownloadCompleted() {}
                                override fun onDownloadFailed(e: GenAiException) {}
                            }), 600)
                        }
                        mapStatus(await(client.checkFeatureStatus(), 20))
                    } finally { client.close() }
                }
                NoteAiOperation.SUMMARIZE -> summarizer().let { client ->
                    try {
                        val initial = await(client.checkFeatureStatus(), 20)
                        if (initial == FeatureStatus.DOWNLOADABLE) {
                            await(client.downloadFeature(object : DownloadCallback {
                                override fun onDownloadStarted(bytesToDownload: Long) {}
                                override fun onDownloadProgress(totalBytesDownloaded: Long) {}
                                override fun onDownloadCompleted() {}
                                override fun onDownloadFailed(e: GenAiException) {}
                            }), 600)
                        }
                        mapStatus(await(client.checkFeatureStatus(), 20))
                    } finally { client.close() }
                }
                else -> NoteAiCapability.UNAVAILABLE
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            NoteAiCapability.UNAVAILABLE
        } catch (_: Exception) {
            NoteAiCapability.UNAVAILABLE
        }
    }

    fun generate(request: NoteAiRequest): LocalAiResult {
        requireWorkerThread()
        lastRejection = null
        val input = request.input
        if (request.operation == NoteAiOperation.EXTRACT_TASKS) {
            return LocalAiResult.NotReady(NoteAiCapability.UNAVAILABLE)
        }
        // Conservative character caps for the experiment, not exact token counts.
        // The SDK still enforces its own token and safety limits.
        val valid = when (request.operation) {
            NoteAiOperation.PROOFREAD -> input.isNotBlank() && input.length <= 240
            NoteAiOperation.SUMMARIZE -> input.isNotBlank() && input.length in 401..3000
            else -> false
        }
        if (!valid) return LocalAiResult.InvalidInput
        return try {
            when (request.operation) {
                NoteAiOperation.PROOFREAD -> proofreader().let { client ->
                    try {
                        val status = mapStatus(await(client.checkFeatureStatus(), 20))
                        if (status != NoteAiCapability.READY) LocalAiResult.NotReady(status)
                        else result(request, await(client.runInference(
                            ProofreadingRequest.builder(input).build(),
                        ), 90).results.firstOrNull()?.text)
                    } finally { client.close() }
                }
                NoteAiOperation.SUMMARIZE -> summarizer().let { client ->
                    try {
                        val status = mapStatus(await(client.checkFeatureStatus(), 20))
                        if (status != NoteAiCapability.READY) LocalAiResult.NotReady(status)
                        else result(request, await(client.runInference(
                            SummarizationRequest.builder(input).build(),
                        ), 90).summary)
                    } finally { client.close() }
                }
                else -> LocalAiResult.NotReady(NoteAiCapability.UNAVAILABLE)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            LocalAiResult.Failed
        } catch (_: Exception) {
            LocalAiResult.Failed
        }
    }

    /** Same shared checks the editor session applies; rejected output is never shown as a suggestion. */
    private fun result(request: NoteAiRequest, text: String?): LocalAiResult =
        when (val checked = NoteAiResponseValidator.validate(request.operation, request.input, text.orEmpty())) {
            is NoteAiValidation.Accepted -> LocalAiResult.Success(request.token, checked.text)
            is NoteAiValidation.Rejected -> {
                lastRejection = checked.reason
                LocalAiResult.Failed
            }
        }

    private fun requireWorkerThread() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "AI Lab requires a worker thread" }
    }

    private fun <T> await(future: Future<T>, seconds: Long): T = try {
        future.get(seconds, TimeUnit.SECONDS)
    } catch (e: Exception) {
        future.cancel(true)
        throw e
    }

    private fun mapStatus(status: Int): NoteAiCapability = when (status) {
        FeatureStatus.AVAILABLE -> NoteAiCapability.READY
        FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING -> NoteAiCapability.NEEDS_MODEL
        else -> NoteAiCapability.UNAVAILABLE
    }
}
