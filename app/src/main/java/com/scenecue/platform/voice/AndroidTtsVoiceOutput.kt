package com.scenecue.platform.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import com.scenecue.domain.voice.VoiceOutput
import java.util.Locale

/** Android TextToSpeech adapter (Chinese locale when available; falls back to default). */
class AndroidTtsVoiceOutput(context: Context) : VoiceOutput {

    private val lock = Any()
    private var ready = false
    private var released = false
    private var pendingText: String? = null
    private var tts: TextToSpeech? = null

    init {
        Log.d(TAG, "init start")
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                handleInit(status)
            }
        } catch (e: Exception) {
            Log.w(TAG, "init exception", e)
        }
    }

    private fun handleInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "TTS init failed status=$status")
            return
        }
        val engine = tts
        val langResult = runCatching {
            engine?.setLanguage(Locale.SIMPLIFIED_CHINESE) ?: TextToSpeech.LANG_NOT_SUPPORTED
        }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        if (langResult == TextToSpeech.LANG_MISSING_DATA ||
            langResult == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            runCatching { engine?.setLanguage(Locale.getDefault()) }
        }
        var active = false
        val toSpeak = synchronized(lock) {
            if (released) {
                null
            } else {
                active = true
                ready = true
                val pending = pendingText
                pendingText = null
                pending
            }
        }
        Log.d(TAG, "TTS ready langResult=$langResult active=$active")
        if (active && toSpeak != null) {
            speak(toSpeak)
        }
    }

    override fun speak(text: String) {
        val trimmed = text.trim().take(400)
        if (trimmed.isEmpty()) return
        val engine: TextToSpeech?
        synchronized(lock) {
            if (released) return
            if (!ready) {
                pendingText = trimmed
                return
            }
            engine = tts
        }
        val result = runCatching {
            engine?.speak(trimmed, TextToSpeech.QUEUE_FLUSH, null, "scenecue-${System.nanoTime()}")
        }.getOrNull()
        Log.d(TAG, "speak len=${trimmed.length} result=$result")
    }

    override fun stop() {
        val engine = synchronized(lock) { tts }
        runCatching { engine?.stop() }
    }

    override fun release() {
        val engine = synchronized(lock) {
            if (released) return
            released = true
            ready = false
            pendingText = null
            val current = tts
            tts = null
            current
        }
        runCatching {
            engine?.stop()
            engine?.shutdown()
        }
    }

    companion object {
        private const val TAG = "SceneCueTts"
    }
}
