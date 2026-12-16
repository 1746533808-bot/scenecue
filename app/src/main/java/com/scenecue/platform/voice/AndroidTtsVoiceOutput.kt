package com.scenecue.platform.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.scenecue.domain.voice.VoiceOutput
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Android TextToSpeech adapter (Chinese locale when available; falls back to default). */
class AndroidTtsVoiceOutput(context: Context) : VoiceOutput {

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbacks = ConcurrentHashMap<String, () -> Unit>()
    private var ready = false
    private var released = false
    private var pendingText: String? = null
    private var pendingDone: (() -> Unit)? = null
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
            finishPending()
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
        runCatching {
            engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit

                override fun onDone(utteranceId: String?) {
                    dispatchCallback(utteranceId)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    dispatchCallback(utteranceId)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    dispatchCallback(utteranceId)
                }
            })
        }
        var active = false
        val toSpeak: Pair<String, (() -> Unit)?>? = synchronized(lock) {
            if (released) {
                null
            } else {
                active = true
                ready = true
                val pending = pendingText
                val done = pendingDone
                pendingText = null
                pendingDone = null
                if (pending != null) pending to done else null
            }
        }
        Log.d(TAG, "TTS ready langResult=$langResult active=$active")
        if (active && toSpeak != null) {
            speakInternal(toSpeak.first, toSpeak.second)
        }
    }

    override fun speak(text: String, onDone: () -> Unit) {
        val trimmed = text.trim().take(400)
        if (trimmed.isEmpty()) {
            dispatchToMain(onDone)
            return
        }
        val shouldSpeakNow: Boolean
        synchronized(lock) {
            if (released) {
                dispatchToMain(onDone)
                return
            }
            if (!ready) {
                pendingText = trimmed
                pendingDone = onDone
                return
            }
            shouldSpeakNow = true
        }
        if (shouldSpeakNow) {
            speakInternal(trimmed, onDone)
        }
    }

    private fun speakInternal(trimmed: String, onDone: (() -> Unit)?) {
        val engine: TextToSpeech?
        synchronized(lock) {
            if (released) {
                dispatchToMain(onDone)
                return
            }
            engine = tts
        }
        if (engine == null) {
            dispatchToMain(onDone)
            return
        }
        val utteranceId = "scenecue-${System.nanoTime()}"
        if (onDone != null) {
            callbacks[utteranceId] = onDone
        }
        val result = runCatching {
            engine.speak(trimmed, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)
        Log.d(TAG, "speak len=${trimmed.length} result=$result")
        if (result == TextToSpeech.ERROR) {
            callbacks.remove(utteranceId)?.let { dispatchToMain(it) }
        }
    }

    override fun stop() {
        callbacks.clear()
        synchronized(lock) {
            pendingText = null
            pendingDone = null
        }
        val engine = synchronized(lock) { tts }
        runCatching { engine?.stop() }
    }

    override fun release() {
        callbacks.clear()
        val engine = synchronized(lock) {
            if (released) return
            released = true
            ready = false
            pendingText = null
            pendingDone = null
            val current = tts
            tts = null
            current
        }
        runCatching {
            engine?.stop()
            engine?.shutdown()
        }
    }

    private fun dispatchCallback(utteranceId: String?) {
        val callback = callbacks.remove(utteranceId) ?: return
        dispatchToMain(callback)
    }

    private fun finishPending() {
        val done = synchronized(lock) {
            val pending = pendingDone
            pendingText = null
            pendingDone = null
            pending
        }
        if (done != null) dispatchToMain(done)
    }

    private fun dispatchToMain(callback: (() -> Unit)?) {
        if (callback == null) return
        mainHandler.post(callback)
    }

    companion object {
        private const val TAG = "SceneCueTts"
    }
}
