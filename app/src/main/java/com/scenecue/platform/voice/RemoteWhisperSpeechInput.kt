package com.scenecue.platform.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.scenecue.domain.voice.SpeechBackend
import com.scenecue.domain.voice.SpeechInputResult
import com.scenecue.domain.voice.StreamingSpeechInput
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Record a short 16k mono WAV locally, then POST it to a faster-whisper HTTP endpoint
 * (LAN service or adb reverse). Endpointing is local: stop after ~0.7s of silence once speech
 * has started, or after a maximum utterance length.
 */
class RemoteWhisperSpeechInput(
    context: Context,
    private val endpoint: String = DEFAULT_ENDPOINT
) : StreamingSpeechInput {

    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    override val backend: SpeechBackend = SpeechBackend.CLOUD

    override val isAvailable: Boolean
        get() = endpoint.startsWith("http://") || endpoint.startsWith("https://")

    fun healthCheck(): Pair<Boolean, String> {
        return runCatching {
            val request = Request.Builder().url(healthUrl()).get().build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    false to "HTTP ${response.code}"
                } else {
                    val obj = json.parseToJsonElement(body).jsonObject
                    val modelName = obj["model"]?.jsonPrimitive?.contentOrNull ?: "faster-whisper"
                    val device = obj["device"]?.jsonPrimitive?.contentOrNull ?: "cpu"
                    true to "$modelName ($device)"
                }
            }
        }.getOrElse { e -> false to (e.message ?: e.javaClass.simpleName) }
    }

    override suspend fun listen(): SpeechInputResult = listen({}, {})

    override suspend fun listen(onPartial: (String) -> Unit): SpeechInputResult =
        listen(onPartial) {}

    @SuppressLint("MissingPermission")
    override suspend fun listen(
        onPartial: (String) -> Unit,
        onRecordingEnd: () -> Unit
    ): SpeechInputResult =
        withContext(Dispatchers.IO) {
            if (!isAvailable) return@withContext SpeechInputResult.Unavailable
            if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return@withContext SpeechInputResult.Failure("PERMISSION", "没有麦克风权限")
            }
            val recorded = recordWav() ?: return@withContext SpeechInputResult.Failure(
                "NO_SPEECH",
                "没有检测到说话声"
            )
            onRecordingEnd()
            val request = Request.Builder()
                .url(endpoint)
                .post(recorded.toRequestBody(WAV_MEDIA_TYPE))
                .build()
            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext SpeechInputResult.Failure(
                            "HTTP_${response.code}",
                            body.take(200).ifBlank { "本地 ASR 服务错误" }
                        )
                    }
                    val text = runCatching {
                        json.parseToJsonElement(body).jsonObject["text"]
                            ?.jsonPrimitive
                            ?.contentOrNull
                            .orEmpty()
                            .trim()
                    }.getOrDefault("")
                    if (text.isBlank()) {
                        SpeechInputResult.Failure("EMPTY_RESULT", "识别结果为空")
                    } else {
                        SpeechInputResult.Success(text, SpeechBackend.CLOUD)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                SpeechInputResult.Failure(
                    "NETWORK",
                    e.message ?: e.javaClass.simpleName
                )
            }
        }

    @SuppressLint("MissingPermission")
    private suspend fun recordWav(): ByteArray? {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return null
        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, 8192)
            )
        }.getOrNull() ?: return null
        val pcm = ByteArrayOutputStream()
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) return null
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) return null
            val buffer = ShortArray(1600) // 100ms @ 16kHz
            val startedAt = SystemClock.elapsedRealtime()
            var speechStarted = false
            var speechStartedAt = 0L
            var lastVoiceAt = 0L
            var noiseFloor = 0f
            var speechThreshold = 500f
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = recorder.read(buffer, 0, buffer.size)
                if (read < 0) break
                if (read == 0) continue
                var sumSq = 0.0
                for (i in 0 until read) {
                    val s = buffer[i]
                    sumSq += (s * s).toDouble()
                    pcm.write(s.toInt() and 0xFF)
                    pcm.write((s.toInt() shr 8) and 0xFF)
                }
                val rms = (sqrt(sumSq / read)).toFloat()
                val now = SystemClock.elapsedRealtime()
                if (!speechStarted) {
                    if (noiseFloor == 0f) noiseFloor = rms
                    noiseFloor = noiseFloor * 0.92f + rms * 0.08f
                    speechThreshold = maxOf(450f, noiseFloor * 2.5f + 80f)
                    if (rms > speechThreshold) {
                        speechStarted = true
                        speechStartedAt = now
                        lastVoiceAt = now
                    } else if (now - startedAt > MAX_WAIT_SPEECH_MS) {
                        return null
                    }
                } else {
                    val silenceThreshold = maxOf(250f, speechThreshold * 0.45f)
                    if (rms > silenceThreshold) lastVoiceAt = now
                    val silenceMs = now - lastVoiceAt
                    val duration = now - speechStartedAt
                    if (silenceMs >= END_SILENCE_MS || duration >= MAX_UTTERANCE_MS) break
                }
            }
            if (!speechStarted || pcm.size() < MIN_PCM_BYTES) return null
            return wrapWav(pcm.toByteArray())
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }
    }

    private fun wrapWav(pcm: ByteArray): ByteArray {
        val dataSize = pcm.size
        val totalSize = 44 + dataSize
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(totalSize - 8)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(1) // mono
        header.putInt(SAMPLE_RATE)
        header.putInt(SAMPLE_RATE * 2)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)
        val out = ByteArrayOutputStream(44 + dataSize)
        out.write(header.array())
        out.write(pcm)
        return out.toByteArray()
    }

    private fun healthUrl(): String {
        val trimmed = endpoint.trimEnd('/')
        return if (trimmed.endsWith("/transcribe")) {
            trimmed.removeSuffix("/transcribe") + "/health"
        } else {
            "$trimmed/health"
        }
    }

    companion object {
        const val DEFAULT_ENDPOINT = "http://127.0.0.1:8010/transcribe"
        private val WAV_MEDIA_TYPE = "audio/wav".toMediaType()
        private const val SAMPLE_RATE = 16_000
        private const val END_SILENCE_MS = 700L
        private const val MAX_WAIT_SPEECH_MS = 10_000L
        private const val MAX_UTTERANCE_MS = 12_000L
        private const val MIN_PCM_BYTES = 3200 // ~100ms
    }
}
