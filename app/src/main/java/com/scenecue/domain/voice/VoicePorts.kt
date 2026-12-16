package com.scenecue.domain.voice

/** Voice output boundary (currently implemented with Android TextToSpeech). */
interface VoiceOutput {
    fun speak(text: String)
    fun stop()
    fun release()
}

sealed interface SpeechInputResult {
    data class Success(val text: String) : SpeechInputResult
    data class Failure(val code: String, val message: String) : SpeechInputResult
    data object Unavailable : SpeechInputResult
}

/**
 * Voice input boundary reserved for G1.3 ASR (system recognizer or cloud transcription).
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
