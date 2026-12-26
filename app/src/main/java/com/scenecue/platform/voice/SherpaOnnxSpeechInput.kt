package com.scenecue.platform.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.scenecue.domain.voice.SpeechBackend
import com.scenecue.domain.voice.SpeechInputResult
import com.scenecue.domain.voice.StreamingSpeechInput
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Fully on-device Chinese ASR: records 16k mono PCM with local endpointing, then decodes
 * with sherpa-onnx (Paraformer) using a model packaged in assets. No network or PC needed.
 */
class SherpaOnnxSpeechInput(context: Context) : StreamingSpeechInput {

    private val appContext = context.applicationContext
    private val initLock = Any()

    @Volatile
    private var recognizer: OfflineRecognizer? = null

    override val backend: SpeechBackend = SpeechBackend.OFFLINE

    override val isAvailable: Boolean = true

    fun warmUp() {
        if (recognizer != null) return
        Thread({
            runCatching { ensureRecognizer() }
                .onFailure { Log.w(TAG, "warmUp failed: ${it.message}") }
        }, "sherpa-warmup").start()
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
            if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return@withContext SpeechInputResult.Failure("PERMISSION", "没有麦克风权限")
            }
            val recordStartedAt = SystemClock.elapsedRealtime()
            val samples = recordSamples()
            Log.i(
                TAG,
                "record finished samples=${samples?.size ?: 0} elapsedMs=${SystemClock.elapsedRealtime() - recordStartedAt}"
            )
            if (samples == null) {
                return@withContext SpeechInputResult.Failure(
                    "NO_SPEECH",
                    "没有检测到说话声"
                )
            }
            onRecordingEnd()
            val engine = try {
                ensureRecognizer()
            } catch (e: Throwable) {
                return@withContext SpeechInputResult.Failure(
                    "MODEL_INIT",
                    e.message ?: e.javaClass.simpleName
                )
            }
            val stream = try {
                engine.createStream()
            } catch (e: Throwable) {
                return@withContext SpeechInputResult.Failure(
                    "STREAM_INIT",
                    e.message ?: e.javaClass.simpleName
                )
            }
            try {
                val decodeStartedAt = SystemClock.elapsedRealtime()
                stream.acceptWaveform(samples, SAMPLE_RATE)
                engine.decode(stream)
                val text = engine.getResult(stream).text.trim()
                Log.i(
                    TAG,
                    "decode finished elapsedMs=${SystemClock.elapsedRealtime() - decodeStartedAt} text=$text"
                )
                if (text.isBlank()) {
                    SpeechInputResult.Failure("EMPTY_RESULT", "识别结果为空")
                } else {
                    SpeechInputResult.Success(text, SpeechBackend.OFFLINE)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                SpeechInputResult.Failure("DECODE", e.message ?: e.javaClass.simpleName)
            } finally {
                runCatching { stream.release() }
            }
        }

    private fun ensureRecognizer(): OfflineRecognizer {
        recognizer?.let { return it }
        synchronized(initLock) {
            recognizer?.let { return it }
            val modelDir = File(appContext.filesDir, MODEL_DIR_NAME)
            val modelFile = File(modelDir, MODEL_FILE_NAME)
            val tokensFile = File(modelDir, TOKENS_FILE_NAME)
            if (!modelFile.isFile || modelFile.length() != MODEL_BYTES) {
                copyAssetFile("$ASSET_DIR/$MODEL_FILE_NAME", modelFile)
            }
            if (!tokensFile.isFile || tokensFile.length() == 0L) {
                copyAssetFile("$ASSET_DIR/$TOKENS_FILE_NAME", tokensFile)
            }
            val started = SystemClock.elapsedRealtime()
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(
                    sampleRate = SAMPLE_RATE,
                    featureDim = 80
                ),
                modelConfig = OfflineModelConfig(
                    paraformer = OfflineParaformerModelConfig(model = modelFile.absolutePath),
                    tokens = tokensFile.absolutePath,
                    numThreads = 2,
                    provider = "cpu",
                    debug = false
                )
            )
            val created = OfflineRecognizer(assetManager = null, config = config)
            recognizer = created
            Log.i(TAG, "model loaded in ${SystemClock.elapsedRealtime() - started}ms")
            return created
        }
    }

    private fun copyAssetFile(assetPath: String, destination: File) {
        destination.parentFile?.mkdirs()
        val temp = File(destination.parentFile, "${destination.name}.tmp")
        appContext.assets.open(assetPath).use { input ->
            temp.outputStream().use { output -> input.copyTo(output) }
        }
        if (!temp.renameTo(destination)) {
            temp.copyTo(destination, overwrite = true)
            temp.delete()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun recordSamples(): FloatArray? {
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
            val buffer = ShortArray(1600)
            val startedAt = SystemClock.elapsedRealtime()
            var speechStarted = false
            var speechStartedAt = 0L
            var lastVoiceAt = 0L
            var noiseFloor = 0f
            var speechThreshold = 500f
            var speechPeak = 0f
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
                val rms = sqrt(sumSq / read).toFloat()
                val now = SystemClock.elapsedRealtime()
                if (!speechStarted) {
                    if (noiseFloor == 0f) noiseFloor = rms
                    noiseFloor = noiseFloor * 0.92f + rms * 0.08f
                    speechThreshold = maxOf(450f, noiseFloor * 2.5f + 80f)
                    if (rms > speechThreshold) {
                        speechStarted = true
                        speechStartedAt = now
                        lastVoiceAt = now
                        speechPeak = rms
                    } else if (now - startedAt > MAX_WAIT_SPEECH_MS) {
                        return null
                    }
                } else {
                    if (rms > speechPeak) speechPeak = rms
                    val silenceThreshold = maxOf(
                        240f,
                        noiseFloor * 1.5f + 60f,
                        speechPeak * 0.12f
                    )
                    if (rms > silenceThreshold) lastVoiceAt = now
                    val silenceMs = now - lastVoiceAt
                    val duration = now - speechStartedAt
                    if (silenceMs >= END_SILENCE_MS || duration >= MAX_UTTERANCE_MS) break
                }
            }
            if (!speechStarted || pcm.size() < MIN_PCM_BYTES) return null
            val bytes = pcm.toByteArray()
            val shorts = ShortArray(bytes.size / 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
            return FloatArray(shorts.size) { index -> shorts[index] / 32768f }
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }
    }

    companion object {
        private const val TAG = "SherpaSpeechInput"
        private const val ASSET_DIR = "sherpa-paraformer-zh"
        private const val MODEL_DIR_NAME = "sherpa-paraformer-zh"
        private const val MODEL_FILE_NAME = "model.int8.onnx"
        private const val TOKENS_FILE_NAME = "tokens.txt"
        private const val MODEL_BYTES = 81_828_675L
        private const val SAMPLE_RATE = 16_000
        private const val END_SILENCE_MS = 650L
        private const val MAX_WAIT_SPEECH_MS = 8_000L
        private const val MAX_UTTERANCE_MS = 6_000L
        private const val MIN_PCM_BYTES = 3200
    }
}
