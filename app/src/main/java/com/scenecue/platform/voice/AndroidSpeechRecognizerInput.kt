package com.scenecue.platform.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.scenecue.domain.voice.SpeechBackend
import com.scenecue.domain.voice.SpeechInputResult
import com.scenecue.domain.voice.StreamingSpeechInput
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Android system SpeechRecognizer adapter. It remains unavailable when the device has no
 * RecognitionService; callers fall back to text input without crashing.
 */
class AndroidSpeechRecognizerInput(context: Context) : StreamingSpeechInput {

    private val appContext = context.applicationContext

    override val backend: SpeechBackend = SpeechBackend.SYSTEM

    override val isAvailable: Boolean
        get() = runCatching { SpeechRecognizer.isRecognitionAvailable(appContext) }.getOrDefault(false)

    override suspend fun listen(): SpeechInputResult = listen { }

    override suspend fun listen(onPartial: (String) -> Unit): SpeechInputResult = withContext(Dispatchers.Main.immediate) {
        if (!isAvailable) return@withContext SpeechInputResult.Unavailable
        suspendCancellableCoroutine<SpeechInputResult> { continuation ->
            var finished = false
            var recognizer: SpeechRecognizer? = null
            fun finish(result: SpeechInputResult) {
                if (finished) return
                finished = true
                runCatching { recognizer?.destroy() }
                if (continuation.isActive) continuation.resume(result)
            }
            try {
                val r = SpeechRecognizer.createSpeechRecognizer(appContext)
                recognizer = r
                r.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        if (partial.isNotEmpty()) onPartial(partial)
                    }
                    override fun onResults(results: Bundle?) {
                        val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            .orEmpty()
                        val text = texts.firstOrNull()?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            finish(SpeechInputResult.Success(text, SpeechBackend.SYSTEM))
                        } else {
                            finish(SpeechInputResult.Failure("NO_MATCH", "没有识别到语音内容"))
                        }
                    }

                    override fun onError(error: Int) {
                        finish(
                            SpeechInputResult.Failure(
                                code = errorCodeName(error),
                                message = errorMessage(error)
                            )
                        )
                    }
                })
                continuation.invokeOnCancellation {
                    runCatching { recognizer?.cancel() }
                    runCatching { recognizer?.destroy() }
                }
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.SIMPLIFIED_CHINESE.toLanguageTag())
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                }
                r.startListening(intent)
            } catch (e: Throwable) {
                finish(
                    SpeechInputResult.Failure(
                        "START_FAILED",
                        e.message ?: e.javaClass.simpleName
                    )
                )
            }
        }
    }

    private fun errorCodeName(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "AUDIO"
        SpeechRecognizer.ERROR_CLIENT -> "CLIENT"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "PERMISSION"
        SpeechRecognizer.ERROR_NETWORK -> "NETWORK"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "BUSY"
        SpeechRecognizer.ERROR_SERVER -> "SERVER"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT"
        else -> "ERROR_$error"
    }

    private fun errorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "录音失败"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "没有麦克风权限"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "语音识别网络异常"
        SpeechRecognizer.ERROR_NO_MATCH -> "没有识别到语音内容"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "等待语音超时"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "语音识别器忙，请稍后重试"
        else -> "语音识别失败（$error）"
    }
}
