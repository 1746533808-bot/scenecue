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

sealed interface SpeechInputResult {
    data class Success(val text: String) : SpeechInputResult
    data class Failure(val code: String, val message: String) : SpeechInputResult
    data object Unavailable : SpeechInputResult
}

/**
 * Voice input boundary reserved for ASR (system recognizer or cloud transcription).
 * Planned continuous-session contract: local VAD gates capture, only speech segments are
 * transcribed/uploaded while the session is active, and mic state is always visible.
 * Until an ASR backend is configured the app uses the dialogue text fallback.
 */
interface SpeechInput {
    val isAvailable: Boolean
    suspend fun listen(): SpeechInputResult
}

object UnavailableSpeechInput : SpeechInput {
    override val isAvailable: Boolean = false
    override suspend fun listen(): SpeechInputResult = SpeechInputResult.Unavailable
}
