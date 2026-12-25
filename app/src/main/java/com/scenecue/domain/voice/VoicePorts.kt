package com.scenecue.domain.voice

/** Voice output boundary (currently implemented with Android TextToSpeech). */
interface VoiceOutput {
    /**
     * Speak [text], interrupting any previous utterance. [onDone] is invoked once playback
     * completes, fails, or is superseded/stopped.
     */
    fun speak(text: String, onDone: () -> Unit = {})
    fun stop()
    fun release()
}

enum class SpeechBackend {
    SYSTEM,
    OFFLINE,
    CLOUD,
    NONE
}

data class SpeechRecognition(
    val text: String,
    val backend: SpeechBackend
)

sealed interface SpeechInputResult {
    data class Success(
        val text: String,
        val backend: SpeechBackend = SpeechBackend.NONE
    ) : SpeechInputResult {
        val recognition: SpeechRecognition get() = SpeechRecognition(text, backend)
    }

    data class Failure(val code: String, val message: String) : SpeechInputResult
    data object Unavailable : SpeechInputResult
}

/**
 * Voice input boundary. Backends implement this independently of the UI/director.
 * The real-time loop is intentionally a finite listen -> text -> processDialogue -> speak cycle;
 * callers decide whether to auto-restart listening after a reply.
 */
interface SpeechInput {
    val isAvailable: Boolean
    val backend: SpeechBackend get() = SpeechBackend.NONE
    suspend fun listen(): SpeechInputResult
}

interface StreamingSpeechInput : SpeechInput {
    /** [onPartial] receives interim text while the user is still speaking. */
    suspend fun listen(onPartial: (String) -> Unit): SpeechInputResult

    /** [onRecordingEnd] fires once the recorder has stopped and decoding/upload starts. */
    suspend fun listen(
        onPartial: (String) -> Unit,
        onRecordingEnd: () -> Unit
    ): SpeechInputResult = listen(onPartial)
}

object UnavailableSpeechInput : SpeechInput {
    override val isAvailable: Boolean = false
    override val backend: SpeechBackend = SpeechBackend.NONE
    override suspend fun listen(): SpeechInputResult = SpeechInputResult.Unavailable
}

/**
 * Chooses the first available ASR backend in priority order and exposes it through one interface.
 */
class SpeechInputRouter(
    private val backends: List<SpeechInput>
) : StreamingSpeechInput {
    override val backend: SpeechBackend
        get() = active()?.backend ?: SpeechBackend.NONE
    override val isAvailable: Boolean
        get() = active() != null

    private fun active(): SpeechInput? = backends.firstOrNull { it.isAvailable }

    override suspend fun listen(): SpeechInputResult =
        active()?.listen() ?: SpeechInputResult.Unavailable

    override suspend fun listen(onPartial: (String) -> Unit): SpeechInputResult {
        val selected = active() ?: return SpeechInputResult.Unavailable
        return if (selected is StreamingSpeechInput) {
            selected.listen(onPartial)
        } else {
            selected.listen()
        }
    }

    override suspend fun listen(
        onPartial: (String) -> Unit,
        onRecordingEnd: () -> Unit
    ): SpeechInputResult {
        val selected = active() ?: return SpeechInputResult.Unavailable
        return if (selected is StreamingSpeechInput) {
            selected.listen(onPartial, onRecordingEnd)
        } else {
            selected.listen().also { onRecordingEnd() }
        }
    }
}
